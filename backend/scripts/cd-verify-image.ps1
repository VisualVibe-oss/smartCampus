<#
.SYNOPSIS
    Verifie la tracabilite stricte de l'image Docker validee par la CI sans jamais la reconstruire (SC-47 / Mission 30B).
.DESCRIPTION
    - Ne lance JAMAIS 'docker build'.
    - Lit docker-image-summary.json, controle SHA Git complet (40 hex), tag 'sha-<SHA>' et imageId (sha256:...).
    - Refuse 'latest', 'sha-replace-me', tout tag mutable et toute publication vers un registre public.
    - En mode 'registry' :
        * Verifie OBLIGATOIREMENT la liste positive versionnee (infra/cd/contracts/registry-allowlist.json,
          geree hors parametres de build) AVANT tout acces aux credentials ou appel docker login/push.
        * Bloque immediatement si registryModeEnabled != true ou si l'hote n'est pas dans allowedPrivateRegistries.
        * En mode -VerifyOnly (utilise en DRY_RUN_ONLY ou avant approbation humaine) : verifie uniquement
          l'image locale et la politique sans jamais executer docker login/tag/push.
        * Sans -VerifyOnly (post-approbation uniquement) : pousse l'image locale deja verifiee via stdin,
          capture le digest immuable (@sha256:...) et retourne la reference deployable par digest.
    - En mode 'local-docker-desktop' :
        * Verifie l'image locale (ID + labels OCI) et le noeud Kubernetes docker-desktop (docker://...).
        * Marque externalRegistryPublish = false et sc47PublishCriterionMet = false.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$DockerImageSummaryPath,

    [string]$FrontendImageSummaryPath = "",

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ExpectedGitSha,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$KubernetesContext,

    [ValidateSet("local-docker-desktop", "registry")]
    [string]$DeliveryMode = "local-docker-desktop",

    [string]$RegistryAllowlistPath = "",
    [string]$PrivateRegistryHost = "",
    [string]$PrivateRegistryNamespace = "smartcampus",
    [string]$RegistryUsername = "",
    [string]$RegistryPasswordEnvVar = "",
    [string]$KubeconfigPath = "",
    [switch]$VerifyOnly,
    [string]$OutputJson = ""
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

Write-Output "=== Verification de l'identite d'image Docker (mode=$DeliveryMode, verifyOnly=$([bool]$VerifyOnly), sans reconstruction) ==="

if ($ExpectedGitSha -notmatch '^[0-9a-f]{40}$') {
    throw "REFUS IMAGE : ExpectedGitSha invalide (40 caracteres hex requis) : '$ExpectedGitSha'."
}
if ($KubernetesContext -ne 'docker-desktop') {
    throw "REFUS IMAGE : Contexte Kubernetes non autorise ('$KubernetesContext'). Seul 'docker-desktop' est autorise."
}
if (-not (Test-Path -LiteralPath $DockerImageSummaryPath -PathType Leaf)) {
    throw "REFUS IMAGE : docker-image-summary.json introuvable : $DockerImageSummaryPath"
}

$imgSummary = Get-Content -LiteralPath $DockerImageSummaryPath -Raw -Encoding UTF8 | ConvertFrom-Json
$expectedTag = "sha-$ExpectedGitSha"
$expectedRef = "smartcampus-backend:$expectedTag"

if ($imgSummary.verified -ne $true) {
    throw "REFUS IMAGE : docker-image-summary.json indique verified != true."
}
if ([string]$imgSummary.vcsRef -ne $ExpectedGitSha) {
    throw "REFUS IMAGE : vcsRef incoherent dans docker-image-summary.json ('$($imgSummary.vcsRef)' != '$ExpectedGitSha')."
}
if ([string]$imgSummary.imageTag -ne $expectedTag -or [string]$imgSummary.imageRef -ne $expectedRef) {
    throw "REFUS IMAGE : Reference d'image incoherente dans docker-image-summary.json ('$($imgSummary.imageRef)' != '$expectedRef')."
}
if ([string]$imgSummary.imageRef -match '(?i)(:latest$|sha-replace-me)') {
    throw "REFUS IMAGE : Tag interdit detecte ('$($imgSummary.imageRef)')."
}
$expectedImageId = ([string]$imgSummary.imageId).Trim().ToLower()
if ($expectedImageId -notmatch '^sha256:[0-9a-f]{64}$') {
    throw "REFUS IMAGE : Format d'imageId invalide dans docker-image-summary.json : '$expectedImageId'."
}

# 1. Inspecter l'image locale dans Docker (sans jamais reconstruire)
$inspectRes = Invoke-NativeCapture -FilePath "docker" -Arguments @("image", "inspect", $expectedRef)
if ($inspectRes.ExitCode -ne 0) {
    throw "REFUS IMAGE : L'image validee par la CI '$expectedRef' est introuvable localement sur le demon Docker (aucune reconstruction autorisee en CD) : $($inspectRes.Output)"
}

$inspectedArr = $inspectRes.Output | ConvertFrom-Json
$inspected = if ($inspectedArr -is [System.Array]) { $inspectedArr[0] } else { $inspectedArr }
$localId = ([string]$inspected.Id).Trim().ToLower()
if ($localId -ne $expectedImageId) {
    throw "REFUS IMAGE : Incoherence critique d'identifiant d'image ! docker-image-summary.json='$expectedImageId', image locale='$localId'."
}

$lblRev = [string]$inspected.Config.Labels.'org.opencontainers.image.revision'
$lblVer = [string]$inspected.Config.Labels.'org.opencontainers.image.version'
if ($lblRev -ne $ExpectedGitSha -or $lblVer -ne $expectedTag) {
    throw "REFUS IMAGE : Labels OCI incoherents sur l'image locale (revision='$lblRev', version='$lblVer')."
}
Write-Output "[PASS] Image locale identique au build CI : $expectedRef ($localId)"

# 1b. Verifier la seconde image (frontend) du MEME SHA, sans reconstruction ni registre distant
$frontendRef = ""
$frontendLocalId = ""
$frontendExpectedDigest = ""
$frontendRequired = -not [string]::IsNullOrWhiteSpace($FrontendImageSummaryPath)
if (-not $frontendRequired) {
    throw "REFUS IMAGE : frontend-image-summary.json obligatoire (CD deux images du meme SHA)."
}
if ($DeliveryMode -eq "registry") {
    throw "REFUS IMAGE : Le mode 'registry' n'est pas pris en charge pour la livraison locale backend+frontend (consommation directe des deux images du daemon Docker local, sans registre distant)."
}
if (-not (Test-Path -LiteralPath $FrontendImageSummaryPath -PathType Leaf)) {
    throw "REFUS IMAGE : frontend-image-summary.json introuvable : $FrontendImageSummaryPath"
}
$feSummary = Get-Content -LiteralPath $FrontendImageSummaryPath -Raw -Encoding UTF8 | ConvertFrom-Json
$expectedFrontendRef = "smartcampus-frontend:$expectedTag"
if ($feSummary.verified -ne $true) {
    throw "REFUS IMAGE : frontend-image-summary.json indique verified != true."
}
if ([string]$feSummary.vcsRef -ne $ExpectedGitSha -or [string]$feSummary.imageTag -ne $expectedTag -or [string]$feSummary.imageRef -ne $expectedFrontendRef) {
    throw "REFUS IMAGE : Reference frontend incoherente avec le SHA '$ExpectedGitSha' ('$($feSummary.imageRef)' != '$expectedFrontendRef')."
}
$frontendExpectedDigest = ([string]$feSummary.imageId).Trim().ToLower()
if ($frontendExpectedDigest -notmatch '^sha256:[0-9a-f]{64}$') {
    throw "REFUS IMAGE : Format d'imageId frontend invalide : '$frontendExpectedDigest'."
}
$feInspect = Invoke-NativeCapture -FilePath "docker" -Arguments @("image", "inspect", $expectedFrontendRef)
if ($feInspect.ExitCode -ne 0) {
    throw "REFUS IMAGE : L'image frontend validee par la CI '$expectedFrontendRef' est introuvable localement (aucune reconstruction autorisee en CD) : $($feInspect.Output)"
}
$feArr = $feInspect.Output | ConvertFrom-Json
$feInspected = if ($feArr -is [System.Array]) { $feArr[0] } else { $feArr }
$frontendLocalId = ([string]$feInspected.Id).Trim().ToLower()
if ($frontendLocalId -ne $frontendExpectedDigest) {
    throw "REFUS IMAGE : Incoherence critique d'identifiant d'image frontend ! CI='$frontendExpectedDigest', locale='$frontendLocalId'."
}
$feLblRev = [string]$feInspected.Config.Labels.'org.opencontainers.image.revision'
$feLblVer = [string]$feInspected.Config.Labels.'org.opencontainers.image.version'
if ($feLblRev -ne $ExpectedGitSha -or $feLblVer -ne $expectedTag) {
    throw "REFUS IMAGE : Labels OCI incoherents sur l'image frontend locale (revision='$feLblRev', version='$feLblVer')."
}
$frontendRef = $expectedFrontendRef
Write-Output "[PASS] Image frontend locale identique au build CI : $expectedFrontendRef ($frontendLocalId)"

# 2. Verifier le mode de livraison
$deployImageRef = $expectedRef
$expectedPodDigest = $expectedImageId
$externalPublished = $false
$nodeRuntime = ""

if ($DeliveryMode -eq "registry") {
    throw "REFUS IMAGE : Mode 'registry' refuse pour la cible locale (voir controle 1b)."
    # Liste positive versionnee obligatoire hors parametres de build
    if ([string]::IsNullOrWhiteSpace($RegistryAllowlistPath)) {
        $repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
        $RegistryAllowlistPath = Join-Path $repoRoot "infra\cd\contracts\registry-allowlist.json"
    }
    if (-not (Test-Path -LiteralPath $RegistryAllowlistPath -PathType Leaf)) {
        throw "REFUS PUBLICATION : Fichier de liste positive des registres prives introuvable : $RegistryAllowlistPath"
    }
    $allowCfg = Get-Content -LiteralPath $RegistryAllowlistPath -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($allowCfg.registryModeEnabled -ne $true) {
        throw "REFUS PUBLICATION : Le mode registre prive est desactive dans la liste positive versionnee ($RegistryAllowlistPath). Aucun credential demande ni aucune publication effectuee."
    }

    $allowedHosts = @()
    foreach ($entry in @($allowCfg.allowedPrivateRegistries)) {
        if ($entry -is [string] -and -not [string]::IsNullOrWhiteSpace($entry)) {
            $allowedHosts += $entry.Trim().ToLower()
        } elseif ($null -ne $entry -and $entry.PSObject.Properties['host'] -and -not [string]::IsNullOrWhiteSpace([string]$entry.host)) {
            $allowedHosts += ([string]$entry.host).Trim().ToLower()
        }
    }
    if ($allowedHosts.Count -eq 0) {
        throw "REFUS PUBLICATION : Aucun registre prive autorise dans '$RegistryAllowlistPath'. Publication bloquee avant acces aux credentials."
    }

    $regHost = if (-not [string]::IsNullOrWhiteSpace($PrivateRegistryHost)) {
        $PrivateRegistryHost.Trim().ToLower()
    } else {
        $allowedHosts[0]
    }

    # Interdire toute publication publique accidentelle
    $forbiddenPublic = @("docker.io", "index.docker.io", "registry-1.docker.io", "hub.docker.com", "ghcr.io", "quay.io", "gcr.io")
    if ($regHost -in $forbiddenPublic -or $regHost -match '(^|\.)docker\.io$') {
        throw "REFUS SECURITE : Publication publique strictement interdite ('$regHost'). Seul un registre prive de test autorise peut etre utilise."
    }
    if ($regHost -notin $allowedHosts) {
        throw "REFUS PUBLICATION : Le registre '$regHost' ne figure pas dans la liste positive versionnee ($RegistryAllowlistPath). Publication bloquee avant acces aux credentials."
    }

    if ($VerifyOnly) {
        Write-Output "[PASS] Mode -VerifyOnly : registre prive '$regHost' autorise dans la liste positive ; aucune authentification ni publication executee avant approbation humaine."
        $deployImageRef = "${regHost}/${PrivateRegistryNamespace}/smartcampus-backend:${expectedTag}"
    } else {
        if ([string]::IsNullOrWhiteSpace($RegistryUsername) -or [string]::IsNullOrWhiteSpace($RegistryPasswordEnvVar)) {
            throw "REFUS PUBLICATION : Identifiant Jenkins dedie requis pour le registre prive ('$regHost')."
        }
        $regPassword = [Environment]::GetEnvironmentVariable($RegistryPasswordEnvVar)
        if ([string]::IsNullOrWhiteSpace($regPassword)) {
            throw "REFUS PUBLICATION : Variable d'environnement d'identifiant registre '$RegistryPasswordEnvVar' absente ou vide."
        }

        $remoteTagRef = "${regHost}/${PrivateRegistryNamespace}/smartcampus-backend:${expectedTag}"

        # Login via stdin (jamais en argument), tag + push de l'image deja verifiee, logout dans finally
        $prev = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $loginOut = $regPassword | & docker login $regHost -u $RegistryUsername --password-stdin 2>&1
            $loginCode = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prev
            $regPassword = $null
        }
        if ($loginCode -ne 0) {
            throw "REFUS PUBLICATION : Echec authentification sur le registre prive '$regHost' (exit=$loginCode)."
        }

        try {
            $tagRes = Invoke-NativeCapture -FilePath "docker" -Arguments @("tag", $localId, $remoteTagRef)
            if ($tagRes.ExitCode -ne 0) {
                throw "Echec docker tag vers '$remoteTagRef' : $($tagRes.Output)"
            }
            $pushRes = Invoke-NativeCapture -FilePath "docker" -Arguments @("push", $remoteTagRef)
            if ($pushRes.ExitCode -ne 0) {
                throw "Echec docker push vers '$remoteTagRef' : $($pushRes.Output)"
            }
            $pushedInspect = Invoke-NativeCapture -FilePath "docker" -Arguments @("image", "inspect", "--format", "{{json .RepoDigests}}", $remoteTagRef)
            if ($pushedInspect.ExitCode -ne 0) {
                throw "Impossible de lire le RepoDigest apres publication : $($pushedInspect.Output)"
            }
            $parsedDigests = $pushedInspect.Output | ConvertFrom-Json
            $repoDigests = @()
            foreach ($item in $parsedDigests) {
                if ($item -is [System.Array]) {
                    foreach ($sub in $item) { if ($null -ne $sub) { $repoDigests += [string]$sub } }
                } elseif ($null -ne $item) {
                    $repoDigests += [string]$item
                }
            }
            $matchingDigest = [string]($repoDigests | Where-Object { $_ -like "${regHost}/${PrivateRegistryNamespace}/smartcampus-backend@sha256:*" } | Select-Object -First 1)
            if ([string]::IsNullOrWhiteSpace($matchingDigest)) {
                throw "REFUS PUBLICATION : Digest immuable introuvable apres push sur '$regHost'."
            }
            $deployImageRef = $matchingDigest
            if ($matchingDigest -match '(sha256:[0-9a-f]{64})$') {
                $expectedPodDigest = $Matches[1]
            } else {
                throw "REFUS PUBLICATION : Format de digest invalide : '$matchingDigest'."
            }
            $externalPublished = $true
            Write-Output "[PASS] Image validee publiee sur registre prive et verrouillee par digest : $deployImageRef"
        } finally {
            $null = Invoke-NativeCapture -FilePath "docker" -Arguments @("logout", $regHost)
        }
    }
} else {
    # Mode local-docker-desktop : verifier que le noeud docker-desktop accede bien au runtime Docker local
    $kArgs = @("--context", $KubernetesContext)
    if (-not [string]::IsNullOrWhiteSpace($KubeconfigPath)) {
        $kArgs += @("--kubeconfig", $KubeconfigPath)
    }
    $nodeRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ($kArgs + @("get", "nodes", "-o", "json", "--request-timeout=15s"))
    if ($nodeRes.ExitCode -ne 0) {
        throw "REFUS IMAGE : Impossible de verifier le runtime du noeud '$KubernetesContext' (droits manquants ou cluster inaccessible) : $($nodeRes.Output)"
    }
    $nodesJson = $nodeRes.Output | ConvertFrom-Json
    $nodeItems = @($nodesJson.items)
    if ($nodeItems.Count -eq 0) {
        throw "REFUS IMAGE : Aucun noeud Kubernetes retourne pour le contexte '$KubernetesContext'."
    }
    $ddNode = $nodeItems | Where-Object { $_.metadata.name -eq "docker-desktop" } | Select-Object -First 1
    if ($null -eq $ddNode) {
        throw "REFUS IMAGE : Le noeud 'docker-desktop' est introuvable dans le cluster '$KubernetesContext' ; identite de l'image locale incertaine."
    }
    $nodeRuntime = [string]$ddNode.status.nodeInfo.containerRuntimeVersion
    if ($nodeRuntime -notmatch '^docker://') {
        throw "REFUS IMAGE : Runtime du noeud '$KubernetesContext' inattendu ('$nodeRuntime'). Seul un noeud Docker Desktop partageant le demon Docker local (docker://...) garantit l'acces direct a l'image locale sans registre prive."
    }
    Write-Output "[PASS] Noeud 'docker-desktop' confirme sur runtime '$nodeRuntime' (partage direct du demon Docker local, aucune publication publique)."
}

$result = [ordered]@{
    verifiedAtUtc           = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    passed                  = $true
    deliveryMode            = $DeliveryMode
    verifyOnly              = [bool]$VerifyOnly
    rebuiltForCd            = $false
    externalRegistryPublish = $externalPublished
    sc47PublishCriterionMet = $externalPublished
    sourceImageRef          = $expectedRef
    sourceImageId           = $localId
    deployImageRef           = $deployImageRef
    expectedPodDigest        = $expectedPodDigest
    frontendDeployImageRef   = $frontendRef
    frontendExpectedPodDigest = $frontendExpectedDigest
    vcsRef                   = $ExpectedGitSha
    nodeRuntime              = $nodeRuntime
}

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $outDir = Split-Path -Parent $OutputJson
    if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
        New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    }
    $result | ConvertTo-Json -Depth 5 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "[PASS] Tracabilite d'images CD verrouillee : backend=$deployImageRef ($expectedPodDigest) | frontend=$frontendRef ($frontendExpectedDigest)"
exit 0
