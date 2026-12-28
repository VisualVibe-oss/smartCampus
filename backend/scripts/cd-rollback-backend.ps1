<#
.SYNOPSIS
    Execute un retour arriere (rollback) applicatif securise des Deployments 'smartcampus'
    et 'smartcampus-frontend' (SC-49 / Mission 30B).
.DESCRIPTION
    Protections integrees :
      - Exige la preuve de mutation attribuable a ce build (-MutationReceiptPath).
        * Si mutationState = NOT_APPLIED ou PLAN_ONLY -> ROLLBACK_SKIPPED_NO_MUTATION (0 ecriture).
        * Si mutationState = APPLY_UNCERTAIN -> ROLLBACK_BLOCKED_UNCERTAIN_MUTATION (0 ecriture, reprise manuelle).
      - Avant toute restauration, relit deployment/smartcampus et verifie qu'il correspond toujours
        a l'operation de ce build (smartcampus.io/cd-operation-id == receipt.operationId et revision concordante).
        En cas de remplacement concurrent -> ROLLBACK_BLOCKED_CONCURRENT_CHANGE (0 ecriture).
      - Ne touche JAMAIS a PostgreSQL, son PVC, son Secret ni le ConfigMap (aucun retour arriere de base).
      - Controle OBLIGATOIREMENT la compatibilite du schema Flyway (exige flywayVerified=true et schema inchange).
        Sinon -> ROLLBACK_BLOCKED_SCHEMA_INCOMPATIBLE (0 ecriture).
      - Restaure de maniere atomique (kubectl patch) les images precedentes verifiees ET la coherence des
        annotations de provenance (deployed-git-sha, deployed-ci-build, deployed-image-id, deployed-at-utc)
        pour le backend et, si un instantane precedent existe, pour le frontend Next.js.
      - Ne touche JAMAIS au PVC, ni au Secret, ni a PostgreSQL, ni a l'etat Terraform.
      - Distingue clairement tentative, blocage, execution reussie (DEPLOY_FAILED_ROLLBACK_SUCCEEDED) et
        echec du rollback (DEPLOY_FAILED_ROLLBACK_FAILED). Ne transforme jamais une livraison echouee en SUCCESS.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$PreviousReleasePath,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$MutationReceiptPath,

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
    param([System.Collections.IDictionary]$ReportObj)
    if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
        $oDir = Split-Path -Parent $OutputJson
        if ($oDir -and -not (Test-Path -LiteralPath $oDir)) { New-Item -ItemType Directory -Path $oDir -Force | Out-Null }
        $ReportObj | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
    }
}

Write-Output "=== Procedure de retour arriere securise SmartCampus (SC-49 / Mission 30B) ==="

# 0. Verifier la preuve de mutation attribuable a ce build AVANT toute lecture/ecriture cluster
if (-not (Test-Path -LiteralPath $MutationReceiptPath -PathType Leaf)) {
    $skipReport = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        outcome             = "ROLLBACK_SKIPPED_NO_MUTATION"
        rollbackStatus      = "SKIPPED_NO_MUTATION"
        deploymentSucceeded = $false
        rollbackAttempted   = $false
        rollbackExecuted    = $false
        rollbackSucceeded   = $false
        databaseRollback    = $false
        failureReason       = $FailureReason
        blockReason         = "Aucun recu de mutation ($MutationReceiptPath) : ce build n'a pas applique de changement cluster."
    }
    Write-RollbackReport -ReportObj $skipReport
    throw "ROLLBACK IGNORE (AUCUNE MUTATION) : Recu de mutation absent ($MutationReceiptPath). Aucune ecriture cluster effectuee."
}

$receipt = Get-Content -LiteralPath $MutationReceiptPath -Raw -Encoding UTF8 | ConvertFrom-Json
$mutState = [string]$receipt.mutationState
$opId     = [string]$receipt.operationId

if ($mutState -in @("NOT_APPLIED", "PLAN_ONLY")) {
    $skipReport = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        outcome             = "ROLLBACK_SKIPPED_NO_MUTATION"
        rollbackStatus      = "SKIPPED_NO_MUTATION"
        operationId         = $opId
        mutationState       = $mutState
        deploymentSucceeded = $false
        rollbackAttempted   = $false
        rollbackExecuted    = $false
        rollbackSucceeded   = $false
        databaseRollback    = $false
        failureReason       = $FailureReason
        blockReason         = "Le recu indique mutationState='$mutState' : aucune ecriture cluster effectuee par ce build, rollback interdit."
    }
    Write-RollbackReport -ReportObj $skipReport
    throw "ROLLBACK IGNORE (AUCUNE MUTATION) : mutationState='$mutState' pour operation '$opId'. Aucune ecriture cluster effectuee."
}

if ($mutState -eq "APPLY_UNCERTAIN") {
    $uncertainReport = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        outcome             = "ROLLBACK_BLOCKED_UNCERTAIN_MUTATION"
        rollbackStatus      = "BLOCKED_UNCERTAIN_MUTATION"
        operationId         = $opId
        mutationState       = $mutState
        deploymentSucceeded = $false
        rollbackAttempted   = $true
        rollbackExecuted    = $false
        rollbackSucceeded   = $false
        databaseRollback    = $false
        failureReason       = $FailureReason
        blockReason         = "Resultat d'application incertain (APPLY_UNCERTAIN). Reconcilier en lecture seule (kubectl get deploy smartcampus) avant toute reprise manuelle."
    }
    Write-RollbackReport -ReportObj $uncertainReport
    throw "ROLLBACK BLOQUE (MUTATION INCERTAINE) : mutationState='APPLY_UNCERTAIN' pour operation '$opId'. Reconciliation manuelle en lecture seule requise."
}

if ($mutState -notin @("APPLIED_CONFIRMED", "ROLLOUT_FAILED")) {
    throw "REFUS ROLLBACK : Etat de mutation non eligible au rollback : '$mutState'."
}

if (-not (Test-Path -LiteralPath $PreviousReleasePath -PathType Leaf)) {
    throw "REFUS ROLLBACK : Instantane de la version precedente introuvable : $PreviousReleasePath"
}

$prev = Get-Content -LiteralPath $PreviousReleasePath -Raw -Encoding UTF8 | ConvertFrom-Json
$ctx  = [string]$prev.kubernetesContext
$ns   = [string]$prev.namespace
$prevImage  = [string]$prev.previousImageRef
$prevDigest = [string]$prev.previousImageDigest
$prevRev    = [string]$prev.previousRevision
$prevSha    = if ($prev.PSObject.Properties['previousGitSha']) { [string]$prev.previousGitSha } else { "" }
$prevBuild  = if ($prev.PSObject.Properties['previousCiBuild']) { [string]$prev.previousCiBuild } else { "" }
$prevAtUtc  = if ($prev.PSObject.Properties['previousDeployedAtUtc']) { [string]$prev.previousDeployedAtUtc } else { "" }
$fePrevImage  = if ($prev.PSObject.Properties['previousFrontendImageRef']) { [string]$prev.previousFrontendImageRef } else { "" }
$fePrevDigest = if ($prev.PSObject.Properties['previousFrontendImageDigest']) { [string]$prev.previousFrontendImageDigest } else { "" }
$fePrevSha    = if ($prev.PSObject.Properties['previousFrontendGitSha']) { [string]$prev.previousFrontendGitSha } else { "" }
$fePrevBuild  = if ($prev.PSObject.Properties['previousFrontendCiBuild']) { [string]$prev.previousFrontendCiBuild } else { "" }
$fePrevAtUtc  = if ($prev.PSObject.Properties['previousFrontendDeployedAtUtc']) { [string]$prev.previousFrontendDeployedAtUtc } else { "" }
$feRollbackStatus = "SKIPPED_NO_PREVIOUS_FRONTEND"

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

# 1. Verifier que le Deployment courant correspond toujours a l'operation de ce build (aucun remplacement concurrent)
$liveDepRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
    "get", "deployment", "smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($liveDepRes.ExitCode -ne 0) {
    $blockConc = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        outcome             = "ROLLBACK_BLOCKED_UNCERTAIN_MUTATION"
        rollbackStatus      = "BLOCKED_UNCERTAIN_MUTATION"
        operationId         = $opId
        deploymentSucceeded = $false
        rollbackAttempted   = $true
        rollbackExecuted    = $false
        rollbackSucceeded   = $false
        databaseRollback    = $false
        failureReason       = $FailureReason
        blockReason         = "Impossible de relire deployment/smartcampus avant rollback : $($liveDepRes.Output)"
    }
    Write-RollbackReport -ReportObj $blockConc
    throw "ROLLBACK BLOQUE : Impossible de verifier l'identite du Deployment live avant rollback : $($liveDepRes.Output)"
}
$liveDep = $liveDepRes.Output | ConvertFrom-Json
$liveOpId = if ($liveDep.metadata.annotations -and $liveDep.metadata.annotations.PSObject.Properties['smartcampus.io/cd-operation-id']) {
    [string]$liveDep.metadata.annotations.'smartcampus.io/cd-operation-id'
} else { "" }
$liveRev = if ($liveDep.metadata.annotations -and $liveDep.metadata.annotations.PSObject.Properties['deployment.kubernetes.io/revision']) {
    [string]$liveDep.metadata.annotations.'deployment.kubernetes.io/revision'
} else { "" }
$expectedAppliedRev = [string]$receipt.appliedRevision

if ([string]::IsNullOrWhiteSpace($opId) -or $liveOpId -ne $opId -or (-not [string]::IsNullOrWhiteSpace($expectedAppliedRev) -and $liveRev -ne $expectedAppliedRev)) {
    $concReport = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        outcome             = "ROLLBACK_BLOCKED_CONCURRENT_CHANGE"
        rollbackStatus      = "BLOCKED_CONCURRENT_CHANGE"
        operationId         = $opId
        liveOperationId     = $liveOpId
        expectedAppliedRev  = $expectedAppliedRev
        liveRevision        = $liveRev
        deploymentSucceeded = $false
        rollbackAttempted   = $true
        rollbackExecuted    = $false
        rollbackSucceeded   = $false
        databaseRollback    = $false
        failureReason       = $FailureReason
        blockReason         = "Le Deployment smartcampus a ete modifie par une autre operation (liveOp='$liveOpId' != '$opId', liveRev='$liveRev' != '$expectedAppliedRev'). Rollback bloque pour ne pas ecraser une livraison concurrente."
    }
    Write-RollbackReport -ReportObj $concReport
    throw "ROLLBACK BLOQUE (CHANGEMENT CONCURRENT) : deployment/smartcampus appartient desormais a '$liveOpId' (rev=$liveRev) et non a '$opId' (rev=$expectedAppliedRev). Aucune ecriture effectuee."
}
Write-Output "[PASS] Attribution du Deployment confirmee (operationId=$opId, revision=$liveRev)."

# 2. Controle OBLIGATOIRE de compatibilite du schema Flyway (aucun rollback automatique si non verifie ou modifie)
$flywayPreVerified = ($prev.PSObject.Properties['flywayVerified'] -and $prev.flywayVerified -eq $true)
if (-not $flywayPreVerified -or $null -eq $prev.flywayBefore) {
    $blockedReport = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        outcome             = "ROLLBACK_BLOCKED_SCHEMA_INCOMPATIBLE"
        rollbackStatus      = "BLOCKED_SCHEMA_INCOMPATIBLE"
        operationId         = $opId
        deploymentSucceeded = $false
        rollbackAttempted   = $true
        rollbackExecuted    = $false
        rollbackSucceeded   = $false
        databaseRollback    = $false
        failureReason       = $FailureReason
        blockReason         = "Reference Flyway pre-deploiement absente ou non verifiee (flywayVerified=$flywayPreVerified) : compatibilite de schema incertaine."
        recoveryGuidance    = "Verifier manuellement flyway_schema_history, evaluer la compatibilite ascendante/descendante, puis restaurer manuellement l'image ou appliquer un correctif avant (roll-forward). Ne jamais supprimer le PVC postgres-data."
    }
    Write-RollbackReport -ReportObj $blockedReport
    throw "ROLLBACK AUTOMATIQUE BLOQUE : Compatibilite Flyway non verifiee avant deploiement. Reprise manuelle requise."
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
                $blockReason = "Schema Flyway modifie pendant le deploiement (avant=$($prev.flywayBefore.raw), apres=$flywayNowRaw) : un rollback applicatif automatique vers '$prevImage' est bloque pour eviter une incompatibilite de schema."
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
        rollbackStatus      = "BLOCKED_SCHEMA_INCOMPATIBLE"
        operationId         = $opId
        deploymentSucceeded = $false
        rollbackAttempted   = $true
        rollbackExecuted    = $false
        rollbackSucceeded   = $false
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

Write-Output "[PASS] Schema Flyway inchange et compatible ($flywayNowRaw) — restauration atomique de l'image precedente '$prevImage' et de ses annotations de provenance."

# 3. Restaurer atomiquement l'image ET les annotations de provenance sur deployment/smartcampus (kubectl patch)
$rollbackAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
$patchObj = [ordered]@{
    metadata = [ordered]@{
        annotations = [ordered]@{
            "smartcampus.io/deployed-git-sha"           = $prevSha
            "smartcampus.io/deployed-ci-build"          = $prevBuild
            "smartcampus.io/deployed-image-id"          = $prevDigest
            "smartcampus.io/deployed-at-utc"            = $prevAtUtc
            "smartcampus.io/cd-operation-id"            = "rollback-$opId"
            "smartcampus.io/rollback-from-operation-id" = $opId
            "smartcampus.io/rollback-at-utc"            = $rollbackAtUtc
        }
    }
    spec = [ordered]@{
        template = [ordered]@{
            spec = [ordered]@{
                containers = @(
                    [ordered]@{
                        name  = "smartcampus"
                        image = $prevImage
                    }
                )
            }
        }
    }
}

$tmpPatchFile = Join-Path ([System.IO.Path]::GetTempPath()) ("sc-cd-rollback-patch-" + [Guid]::NewGuid().ToString("N").Substring(0, 8) + ".json")
$patchObj | ConvertTo-Json -Depth 8 | Set-Content -Path $tmpPatchFile -Encoding UTF8

try {
    try {
        $patchRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
            "patch", "deployment", "smartcampus", "--type=strategic", "--patch-file", $tmpPatchFile, "--request-timeout=${RequestTimeoutSeconds}s"
        ))
        if ($patchRes.ExitCode -ne 0) {
            throw "Echec kubectl patch de rollback sur deployment/smartcampus : $($patchRes.Output)"
        }
        Write-Output "[PASS] Patch de retour arriere applique (image + annotations de provenance) : $prevImage"

        $rolloutRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
            "rollout", "status", "deployment/smartcampus", "--timeout=${RolloutTimeoutSeconds}s"
        ))
        if ($rolloutRes.ExitCode -ne 0) {
            throw "Le rollout de retour arriere n'a pas converge dans ${RolloutTimeoutSeconds}s : $($rolloutRes.Output)"
        }

        $depRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
            "get", "deployment", "smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
        ))
        $depObj = $depRes.Output | ConvertFrom-Json
        $restoredRev = [string]$depObj.metadata.annotations.'deployment.kubernetes.io/revision'
        $restoredAnnSha   = [string]$depObj.metadata.annotations.'smartcampus.io/deployed-git-sha'
        $restoredAnnBuild = [string]$depObj.metadata.annotations.'smartcampus.io/deployed-ci-build'
        $restoredAnnImgId = [string]$depObj.metadata.annotations.'smartcampus.io/deployed-image-id'

        if ([int]$depObj.status.readyReplicas -ne 3 -or [int]$depObj.status.availableReplicas -ne 3) {
            throw "deployment/smartcampus n'est pas 3/3 Ready apres retour arriere."
        }
        if ($restoredAnnSha -ne $prevSha -or $restoredAnnBuild -ne $prevBuild -or $restoredAnnImgId -ne $prevDigest) {
            throw "Annotations de provenance incoherentes apres rollback (sha='$restoredAnnSha', build='$restoredAnnBuild', imgId='$restoredAnnImgId')."
        }

        $podsRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
            "get", "pods", "-l", "app=smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
        ))
        $runningPods = @((($podsRes.Output | ConvertFrom-Json).items) | Where-Object { $_.status.phase -eq 'Running' -and -not $_.metadata.deletionTimestamp })
        if ($runningPods.Count -ne 3) {
            throw "Attendu 3 pods actifs apres rollback, trouve $($runningPods.Count)."
        }
        foreach ($pod in $runningPods) {
            $cs = $pod.status.containerStatuses | Where-Object { $_.name -eq 'smartcampus' } | Select-Object -First 1
            $digest = Extract-ImageSha256 -RuntimeImageId ([string]$cs.imageID)
            if ($cs.ready -ne $true -or $digest -ne $prevDigest) {
                throw "Pod '$($pod.metadata.name)' non conforme apres rollback (ready=$($cs.ready), digest='$digest', attendu='$prevDigest')."
            }
        }

        # 3b. Retour arriere applicatif du frontend UNIQUEMENT si un instantane precedent verifie existe
        if (-not [string]::IsNullOrWhiteSpace($fePrevImage)) {
            if ($fePrevImage -match '(?i)(:latest$|sha-replace-me)' -or $fePrevDigest -notmatch '^sha256:[0-9a-f]{64}$') {
                throw "REFUS ROLLBACK FRONTEND : Instantane precedent invalide (image='$fePrevImage', digest='$fePrevDigest')."
            }
            $fePatchObj = [ordered]@{
                metadata = [ordered]@{
                    annotations = [ordered]@{
                        "smartcampus.io/deployed-git-sha"           = $fePrevSha
                        "smartcampus.io/deployed-ci-build"          = $fePrevBuild
                        "smartcampus.io/deployed-image-id"          = $fePrevDigest
                        "smartcampus.io/deployed-at-utc"            = $fePrevAtUtc
                        "smartcampus.io/cd-operation-id"            = "rollback-$opId"
                        "smartcampus.io/rollback-from-operation-id" = $opId
                        "smartcampus.io/rollback-at-utc"            = $rollbackAtUtc
                    }
                }
                spec = [ordered]@{
                    template = [ordered]@{
                        spec = [ordered]@{
                            containers = @(
                                [ordered]@{
                                    name  = "smartcampus-frontend"
                                    image = $fePrevImage
                                }
                            )
                        }
                    }
                }
            }
            $fePatchFile = Join-Path ([System.IO.Path]::GetTempPath()) ("sc-cd-rollback-fe-" + [Guid]::NewGuid().ToString("N").Substring(0, 8) + ".json")
            try {
                $fePatchObj | ConvertTo-Json -Depth 8 | Set-Content -Path $fePatchFile -Encoding UTF8
                $fePatchRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
                    "patch", "deployment", "smartcampus-frontend", "--type=strategic", "--patch-file", $fePatchFile, "--request-timeout=${RequestTimeoutSeconds}s"
                ))
                if ($fePatchRes.ExitCode -ne 0) {
                    throw "Echec kubectl patch de rollback sur deployment/smartcampus-frontend : $($fePatchRes.Output)"
                }
                $feRollRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
                    "rollout", "status", "deployment/smartcampus-frontend", "--timeout=${RolloutTimeoutSeconds}s"
                ))
                if ($feRollRes.ExitCode -ne 0) {
                    throw "Le rollout de retour arriere frontend n'a pas converge : $($feRollRes.Output)"
                }
                $feDepRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
                    "get", "deployment", "smartcampus-frontend", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
                ))
                $feDep = $feDepRes.Output | ConvertFrom-Json
                if ([int]$feDep.status.readyReplicas -ne 2) {
                    throw "deployment/smartcampus-frontend n'est pas 2/2 Ready apres retour arriere."
                }
                $fePodsRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
                    "get", "pods", "-l", "app=smartcampus-frontend", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
                ))
                $feRunning = @((($fePodsRes.Output | ConvertFrom-Json).items) | Where-Object { $_.status.phase -eq 'Running' -and -not $_.metadata.deletionTimestamp })
                if ($feRunning.Count -ne 2) {
                    throw "Attendu 2 pods frontend actifs apres rollback, trouve $($feRunning.Count)."
                }
                foreach ($fePod in $feRunning) {
                    $feCs = $fePod.status.containerStatuses | Where-Object { $_.name -eq 'smartcampus-frontend' } | Select-Object -First 1
                    $feDigest = Extract-ImageSha256 -RuntimeImageId ([string]$feCs.imageID)
                    if ($feCs.ready -ne $true -or $feDigest -ne $fePrevDigest) {
                        throw "Pod frontend '$($fePod.metadata.name)' non conforme apres rollback (digest='$feDigest', attendu='$fePrevDigest')."
                    }
                }
                $feRollbackStatus = "EXECUTED_SUCCEEDED"
                Write-Output "[PASS] Rollback frontend applique : $fePrevImage ($fePrevDigest), 2/2 Ready."
            } finally {
                Remove-Item -LiteralPath $fePatchFile -Force -ErrorAction SilentlyContinue
            }
        } else {
            Write-Output "[INFO] Aucun instantane frontend precedent : rollback frontend ignore (aucune image inventee)."
        }

        $pgDepRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $ctx -Namespace $ns) + @(
            "get", "deployment", "postgres", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
        ))
        $pgDep = $pgDepRes.Output | ConvertFrom-Json
        if ([int]$pgDep.status.readyReplicas -ne 1) {
            throw "Deployment postgres n'est plus 1/1 apres rollback."
        }
    } catch {
        $errMsg = $_.Exception.Message
        $failedRollbackReport = [ordered]@{
            generatedAtUtc        = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
            outcome               = "DEPLOY_FAILED_ROLLBACK_FAILED"
            rollbackStatus        = "EXECUTED_FAILED"
            operationId           = $opId
            deploymentSucceeded   = $false
            rollbackAttempted     = $true
            rollbackExecuted      = $true
            rollbackSucceeded     = $false
            databaseRollback      = $false
            kubernetesContext     = $ctx
            namespace             = $ns
            failureReason         = $FailureReason
            rollbackError         = $errMsg
            targetRestoredImage   = $prevImage
            frontendRollbackStatus = $feRollbackStatus
            flywayBefore          = [string]$prev.flywayBefore.raw
            flywayAfter           = $flywayNowRaw
        }
        Write-RollbackReport -ReportObj $failedRollbackReport
        throw "ECHEC ROLLBACK (DEPLOY_FAILED_ROLLBACK_FAILED) : $errMsg"
    }
} finally {
    Remove-Item -LiteralPath $tmpPatchFile -Force -ErrorAction SilentlyContinue
}

$rollbackReport = [ordered]@{
    generatedAtUtc        = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    outcome               = "DEPLOY_FAILED_ROLLBACK_SUCCEEDED"
    rollbackStatus        = "EXECUTED_SUCCEEDED"
    operationId           = $opId
    deploymentSucceeded   = $false
    rollbackAttempted     = $true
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
    restoredGitSha        = $prevSha
    restoredCiBuild       = $prevBuild
    restoredFrontendImageRef    = $(if ($feRollbackStatus -eq 'EXECUTED_SUCCEEDED') { $fePrevImage } else { '' })
    frontendRollbackStatus      = $feRollbackStatus
    backendReadyReplicas  = 3
    postgresReadyReplicas = 1
    flywayBefore          = [string]$prev.flywayBefore.raw
    flywayAfter           = $flywayNowRaw
}
Write-RollbackReport -ReportObj $rollbackReport

Write-Output "[PASS] Rollback applicatif reussi vers $prevImage ($prevDigest, annotations restaurees, 3/3 Ready, PostgreSQL 1/1 intact). IMPORTANT : Le deploiement cible reste en ECHEC (outcome=DEPLOY_FAILED_ROLLBACK_SUCCEEDED)."
exit 0
