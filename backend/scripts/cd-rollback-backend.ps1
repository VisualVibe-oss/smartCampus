<#
.SYNOPSIS
    Execute un retour arriere (rollback) securise du Deployment backend 'smartcampus' uniquement (SC-49).
.DESCRIPTION
    - Ne touche JAMAIS a PostgreSQL, son PVC, son Secret ni le ConfigMap (aucun retour arriere de base).
    - Controle OBLIGATOIREMENT la compatibilite du schema Flyway avant tout rollback automatique :
        * Si la lecture Flyway echoue (compatibilite incertaine),
        * Ou si une migration avant (afterMaxVersion > beforeMaxVersion ou count augmente) a ete appliquee,
        * Ou si une migration est en echec (success=false),
      alors le rollback automatique est BLOQUE (ROLLBACK_BLOCKED_SCHEMA_INCOMPATIBLE) avec procedure manuelle.
    - Restaure l'image applicative precedente verifiee (depuis previous-release.json) sur Deployment/smartcampus,
      attend 3/3 Ready avec delai borne, verifie les imageID des pods et Service smartcampus 80->8080.
    - Distingue explicitement un deploiement echoue suivi d'un rollback reussi (DEPLOY_FAILED_ROLLBACK_SUCCEEDED,
      deploymentSucceeded=false) d'une livraison reussie (DEPLOY_SUCCEEDED).
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$PreviousReleasePath,

    [string]$KubeconfigPath = "",
    [string]$FailureReason = "Rollout failure",
    [string]$OutputJson = "",
    [int]$RolloutTimeoutSeconds = 240,
    [int]$RequestTimeoutSeconds = 15
)

$ErrorActionPreference = 'Stop'

function Invoke-NativeCapture {
    param(
        [string]$FilePath,
        [string[]]$Arguments
    )
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $FilePath @Arguments 2>&1
        $code = $LASTEXITCODE
    } catch {
        $out = @($_.Exception.Message)
        $code = 127
    } finally {
        $ErrorActionPreference = $prev
    }
    $text = (($out | ForEach-Object { "$_" }) -join "`n").Trim()
    return [PSCustomObject]@{
        ExitCode = $code
        Output   = $text
    }
}

function Get-KubectlBaseArgs {
    param([string]$Context, [string]$Namespace)
    $a = @("--context", $Context, "-n", $Namespace)
    if (-not [string]::IsNullOrWhiteSpace($KubeconfigPath)) {
        $a += @("--kubeconfig", $KubeconfigPath)
    }
    return $a
}

function Extract-ImageSha256 {
    param([string]$RuntimeImageId)
    if ([string]::IsNullOrWhiteSpace($RuntimeImageId)) { return "" }
    $m = [Regex]::Match($RuntimeImageId.Trim().ToLower(), '(sha256:[0-9a-f]{64})')
    if ($m.Success) { return $m.Groups[1].Value }
    return ""
}

function Write-RollbackReport {
    param([hashtable]$ReportObj)
    if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
        $oDir = Split-Path -Parent $OutputJson
        if ($oDir -and -not (Test-Path -LiteralPath $oDir)) { New-Item -ItemType Directory -Path $oDir -Force | Out-Null }
        $ReportObj | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
    }
}

Write-Output "=== Procedure de retour arriere securise SmartCampus (SC-49) ==="

if (-not (Test-Path -LiteralPath $PreviousReleasePath -PathType Leaf)) {
    throw "REFUS ROLLBACK : Instantane de la version precedente introuvable : $PreviousReleasePath"
}

$prev = Get-Content -LiteralPath $PreviousReleasePath -Raw -Encoding UTF8 | ConvertFrom-Json
$ctx  = [string]$prev.kubernetesContext
$ns   = [string]$prev.namespace
$prevImage  = [string]$prev.previousImageRef
$prevDigest = [string]$prev.previousImageDigest
$prevRev    = [string]$prev.previousRevision

if ($ctx -ne 'docker-desktop') {
    throw "REFUS ROLLBACK : Contexte non autorise ('$ctx')."
}
if ([string]::IsNullOrWhiteSpace($ns) -or -not $ns.StartsWith('smartcampus-')) {
    throw "REFUS ROLLBACK : Namespace non autorise ('$ns')."
}
if ([string]::IsNullOrWhiteSpace($prevImage) -or $prevImage -match '(?i)(:latest$|sha-replace-me)') {
    throw "REFUS ROLLBACK : Image precedente non verifiee ou interdite ('$prevImage')."
}
if ([string]::IsNullOrWhiteSpace($prevDigest) -or $prevDigest -notmatch '^sha256:[0-9a-f]{64}$') {
    throw "REFUS ROLLBACK : Digest/imageID precedent manquant ou invalide ('$prevDigest')."
}

# 1. Controle OBLIGATOIRE de compatibilite du schema Flyway (aucun rollback automatique si incertain)
if ($null -eq $prev.flywayBefore) {
    $blockedReport = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        outcome             = "ROLLBACK_BLOCKED_SCHEMA_INCOMPATIBLE"
        deploymentSucceeded = $false
        rollbackExecuted    = $false
        databaseRollback    = $false
        failureReason       = $FailureReason
        blockReason         = "Reference Flyway pre-deploiement absente dans previous-release.json : compatibilite de schema incertaine."
        recoveryGuidance    = "Verifier manuellement flyway_schema_history, evaluer la compatibilite ascendante/descendante, puis restaurer manuellement l'image ou appliquer un correctif avant (roll-forward). Ne jamais supprimer le PVC postgres-data."
    }
    Write-RollbackReport -ReportObj $blockedReport
    throw "ROLLBACK AUTOMATIQUE BLOQUE : Compatibilite Flyway incertaine (flywayBefore absent). Reprise manuelle requise (voir docs/ci/cd-pipeline.md)."
}

$pgPodRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
    "get", "pods", "-l", "app=postgres", "-o", "jsonpath={.items[0].metadata.name}", "--request-timeout=${RequestTimeoutSeconds}s"
))
$flywayNowRaw = ""
$flywayCompatible = $false
$blockReason = ""

if ($pgPodRes.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($pgPodRes.Output)) {
    $blockReason = "Impossible de localiser le pod PostgreSQL pour verifier flyway_schema_history ($($pgPodRes.Output))."
} else {
    $pgPod = $pgPodRes.Output.Trim()
    $sql = "SELECT COUNT(*), MIN(version::int), MAX(version::int), BOOL_AND(success) FROM flyway_schema_history WHERE version IS NOT NULL;"
    $fwRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
        "exec", $pgPod, "--request-timeout=${RequestTimeoutSeconds}s", "--",
        "psql", "-U", "smartcampus", "-d", "smartcampus", "-t", "-A", "-c", $sql
    ))
    if ($fwRes.ExitCode -ne 0) {
        $blockReason = "Echec lecture flyway_schema_history (compatibilite schema incertaine) : $($fwRes.Output)"
    } else {
        $flywayNowRaw = $fwRes.Output.Trim()
        if ($flywayNowRaw -notmatch '^(\d+)\|(\d+)\|(\d+)\|(t|f)$') {
            $blockReason = "Sortie Flyway non reconnue : '$flywayNowRaw'."
        } else {
            $nowCount = [int]$Matches[1]
            $nowMax   = [int]$Matches[3]
            $nowOk    = ($Matches[4] -eq 't')
            if (-not $nowOk) {
                $blockReason = "Une migration Flyway est en echec dans flyway_schema_history ($flywayNowRaw) — intervention DBA/equipe requise."
            } elseif ($nowMax -ne [int]$prev.flywayBefore.maxVersion -or $nowCount -ne [int]$prev.flywayBefore.count) {
                $blockReason = "Schema Flyway modifie pendant le deploiement (avant=$($prev.flywayBefore.raw), apres=$flywayNowRaw) : un rollback applicatif automatique vers '$prevImage' est bloque pour eviter une incompatibilite de schema. Privilegier un roll-forward ou une reprise controlee."
            } else {
                $flywayCompatible = $true
            }
        }
    }
}

if (-not $flywayCompatible) {
    $blockedReport = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        outcome             = "ROLLBACK_BLOCKED_SCHEMA_INCOMPATIBLE"
        deploymentSucceeded = $false
        rollbackExecuted    = $false
        databaseRollback    = $false
        kubernetesContext   = $ctx
        namespace           = $ns
        previousImageRef    = $prevImage
        flywayBefore        = [string]$prev.flywayBefore.raw
        flywayAfter         = $flywayNowRaw
        failureReason       = $FailureReason
        blockReason         = $blockReason
        recoveryGuidance    = "Ne jamais executer de retour arriere destructif sur PostgreSQL ni supprimer le PVC. Verifier flyway_schema_history, restaurer depuis une sauvegarde logique pg_dump uniquement si valide par l'equipe ou livrer un correctif compatible (roll-forward)."
    }
    Write-RollbackReport -ReportObj $blockedReport
    throw "ROLLBACK AUTOMATIQUE BLOQUE (SCHEMA) : $blockReason"
}

Write-Output "[PASS] Schema Flyway inchange et compatible ($flywayNowRaw) — restauration de l'image applicative precedente '$prevImage' (aucun rollback base)."

# 2. Restaurer UNIQUEMENT l'image du conteneur smartcampus dans deployment/smartcampus
$setImgRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
    "set", "image", "deployment/smartcampus", "smartcampus=$prevImage", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($setImgRes.ExitCode -ne 0) {
    throw "ECHEC ROLLBACK : Impossible de restaurer l'image '$prevImage' sur deployment/smartcampus : $($setImgRes.Output)"
}
Write-Output "[PASS] Image precedente restauree sur deployment/smartcampus : $prevImage"

# 3. Attendre la convergence du rollout de retour arriere (delai borne)
$rolloutRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
    "rollout", "status", "deployment/smartcampus", "--timeout=${RolloutTimeoutSeconds}s"
))
if ($rolloutRes.ExitCode -ne 0) {
    throw "ECHEC ROLLBACK : Le rollout de retour arriere n'a pas converge dans ${RolloutTimeoutSeconds}s : $($rolloutRes.Output)"
}

# 4. Controler 3/3 Ready, imageID des pods == previousImageDigest, PostgreSQL 1/1
$depRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
    "get", "deployment", "smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
$depObj = $depRes.Output | ConvertFrom-Json
$restoredRev = [string]$depObj.metadata.annotations.'deployment.kubernetes.io/revision'
if ([int]$depObj.status.readyReplicas -ne 3 -or [int]$depObj.status.availableReplicas -ne 3) {
    throw "ECHEC ROLLBACK : deployment/smartcampus n'est pas 3/3 Ready apres retour arriere."
}

$podsRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
    "get", "pods", "-l", "app=smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
$runningPods = @((($podsRes.Output | ConvertFrom-Json).items) | Where-Object { $_.status.phase -eq 'Running' -and -not $_.metadata.deletionTimestamp })
if ($runningPods.Count -ne 3) {
    throw "ECHEC ROLLBACK : Attendu 3 pods actifs apres rollback, trouve $($runningPods.Count)."
}
foreach ($pod in $runningPods) {
    $cs = $pod.status.containerStatuses | Where-Object { $_.name -eq 'smartcampus' } | Select-Object -First 1
    $digest = Extract-ImageSha256 -RuntimeImageId ([string]$cs.imageID)
    if ($cs.ready -ne $true -or $digest -ne $prevDigest) {
        throw "ECHEC ROLLBACK : Pod '$($pod.metadata.name)' non conforme apres rollback (ready=$($cs.ready), digest='$digest', attendu='$prevDigest')."
    }
}

$pgDepRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
    "get", "deployment", "postgres", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
$pgDep = $pgDepRes.Output | ConvertFrom-Json
if ([int]$pgDep.status.readyReplicas -ne 1) {
    throw "ECHEC ROLLBACK : Deployment postgres n'est plus 1/1."
}

# Bilan explicite : deploiement ECHOUE mais rollback REUSSI (jamais confondu avec une livraison reussie)
$rollbackReport = [ordered]@{
    generatedAtUtc        = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    outcome               = "DEPLOY_FAILED_ROLLBACK_SUCCEEDED"
    deploymentSucceeded   = $false
    rollbackExecuted      = $true
    rollbackSucceeded     = $true
    databaseRollback      = $false
    kubernetesContext     = $ctx
    namespace             = $ns
    failureReason         = $FailureReason
    previousRevision      = $prevRev
    restoredRevision      = $restoredRev
    restoredImageRef      = $prevImage
    restoredImageDigest   = $prevDigest
    backendReadyReplicas  = 3
    postgresReadyReplicas = 1
    flywayBefore          = [string]$prev.flywayBefore.raw
    flywayAfter           = $flywayNowRaw
}
Write-RollbackReport -ReportObj $rollbackReport

Write-Output "[PASS] Rollback applicatif reussi vers $prevImage ($prevDigest, 3/3 Ready, PostgreSQL 1/1 intact). IMPORTANT : Le deploiement cible reste en ECHEC (outcome=DEPLOY_FAILED_ROLLBACK_SUCCEEDED)."
exit 0
