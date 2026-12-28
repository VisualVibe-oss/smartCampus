<#
.SYNOPSIS
    Verifie strictement la provenance et l'integrite d'un build CI Jenkins avant toute livraison CD (SC-47).
.DESCRIPTION
    Refuse toute livraison si :
      - Le job source n'est pas le job principal autorise (par defaut 'SmartCampus-CI').
      - Le build source est en cours (building=true), non SUCCESS (FAILURE, UNSTABLE, ABORTED, etc.)
        ou obsolete (numero de build inferieur au dernier build SUCCESS ou SHA different du HEAD main courant).
      - La branche source n'est pas main de confiance (refuse PR, CHANGE_ID, CHANGE_FORK, feature/*, cd/*, etc.).
      - L'URL du depot Git ne correspond pas au depot autorise (VisualVibe-oss/smartCampus).
      - Les artefacts obligatoires (ci-summary.json, junit-summary.json, docker-image-summary.json,
        frontend-checks-summary.json, frontend-image-summary.json, local-cluster-summary.json,
        compose-smoke-summary.json, terraform-validate-summary.json) sont manquants, incoherents ou en echec.
      - Les deux images (backend et frontend) ne portent pas exactement le meme SHA ni la meme
        provenance OCI, ou le prerequis local docker-desktop/smartcampus-test n'est pas valide.
      - Le nettoyage Docker Compose n'est pas PASSED ou signale une anomalie.
      - La validation Terraform est fausse ou a execute un apply/acces cluster.
      - Le scenario d'echec volontaire (controlledFailureDrill) etait actif.
    Ne fait jamais confiance a un simple parametre de branche ou de SHA sans recoupement avec
    les metadonnees Jenkins du build source et tous les artefacts JSON archives.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ArtifactsDir,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ExpectedGitSha,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$LatestMainSha,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$SourceBuildNumber,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$LatestSuccessBuildNumber,

    [string]$SourceJobName = "SmartCampus-CI",
    [string]$ExpectedJobName = "SmartCampus-CI",
    [string]$ExpectedRepoSlug = "VisualVibe-oss/smartCampus",
    [string]$JenkinsBuildResult = "SUCCESS",
    [bool]$JenkinsBuildIsBuilding = $false,
    [string]$JenkinsSourceBranch = "",
    [string]$JenkinsSourceRepoUrl = "",
    [string]$BaselineFile = "",
    [string]$OutputJson = ""
)

$ErrorActionPreference = 'Stop'

function Assert-Condition {
    param(
        [bool]$Condition,
        [string]$Message
    )
    if (-not $Condition) {
        throw "REFUS PROVENANCE CI : $Message"
    }
}

function Read-RequiredJson {
    param([string]$FileName)
    $path = Join-Path $ArtifactsDir $FileName
    Assert-Condition (Test-Path -LiteralPath $path -PathType Leaf) "Artefact CI obligatoire introuvable : $FileName ($path)"
    $raw = Get-Content -LiteralPath $path -Raw -Encoding UTF8
    Assert-Condition (-not [string]::IsNullOrWhiteSpace($raw)) "Artefact CI vide : $FileName"
    try {
        return ($raw | ConvertFrom-Json)
    } catch {
        throw "REFUS PROVENANCE CI : JSON invalide dans $FileName : $($_.Exception.Message)"
    }
}

function Test-TrustedMainBranch {
    param([string]$BranchValue)
    if ([string]::IsNullOrWhiteSpace($BranchValue)) {
        return $false
    }
    $trimmed = $BranchValue.Trim()
    return ($trimmed -in @("main", "origin/main", "refs/heads/main", "refs/remotes/origin/main"))
}

function Test-TrustedRepoUrl {
    param(
        [string]$RepoUrl,
        [string]$ExpectedSlug
    )
    if ([string]::IsNullOrWhiteSpace($RepoUrl)) {
        return $false
    }
    $escaped = [Regex]::Escape($ExpectedSlug)
    return ($RepoUrl.Trim() -match "(?i)^(https://github\.com/|git@github\.com:)$escaped(\.git)?/?$")
}

Write-Output "=== Verification stricte de la provenance CI (SC-47) ==="

# 1. Verifications cote metadonnees Jenkins (job, statut final, completude, fraicheur)
Assert-Condition ($SourceJobName -eq $ExpectedJobName) "Job source non autorise : '$SourceJobName' (seul '$ExpectedJobName' est autorise pour la CD)."
Assert-Condition (-not $JenkinsBuildIsBuilding) "Le build source '$SourceJobName #$SourceBuildNumber' est encore en cours d'execution (build incomplet)."
Assert-Condition ($JenkinsBuildResult -eq "SUCCESS") "Statut final du build source refuse : '$JenkinsBuildResult' (seul 'SUCCESS' est autorise ; UNSTABLE, FAILURE et ABORTED sont interdits)."

Assert-Condition ($ExpectedGitSha -match '^[0-9a-f]{40}$') "ExpectedGitSha invalide (SHA Git complet 40 caracteres requis) : '$ExpectedGitSha'"
Assert-Condition ($LatestMainSha -match '^[0-9a-f]{40}$') "LatestMainSha invalide (SHA Git complet 40 caracteres requis) : '$LatestMainSha'"
Assert-Condition ($SourceBuildNumber -match '^\d+$' -and $LatestSuccessBuildNumber -match '^\d+$') "Numeros de build invalides : source='$SourceBuildNumber', latestSuccess='$LatestSuccessBuildNumber'"

Assert-Condition ([int]$SourceBuildNumber -eq [int]$LatestSuccessBuildNumber) "Build CI obsolete : #$SourceBuildNumber n'est pas le dernier build SUCCESS (#$LatestSuccessBuildNumber) de $ExpectedJobName."
Assert-Condition ($ExpectedGitSha -eq $LatestMainSha) "Build CI obsolete ou hors tete de branche : SHA '$ExpectedGitSha' different du HEAD courant de origin/main ('$LatestMainSha')."

# Rejeter tout contexte PR/fork passe dans l'environnement
if (-not [string]::IsNullOrWhiteSpace($env:CHANGE_ID) -or -not [string]::IsNullOrWhiteSpace($env:CHANGE_FORK)) {
    throw "REFUS PROVENANCE CI : Contexte Pull Request / fork detecte (CHANGE_ID='$($env:CHANGE_ID)', CHANGE_FORK='$($env:CHANGE_FORK)')."
}

# 2. Chargement des 6 artefacts CI obligatoires (cd-release-manifest.json strictement obligatoire en Mission 30B)
$ciSummary           = Read-RequiredJson "ci-summary.json"
$cdManifest          = Read-RequiredJson "cd-release-manifest.json"
$junitSummary        = Read-RequiredJson "junit-summary.json"
$imageSummary        = Read-RequiredJson "docker-image-summary.json"
$frontendChecks      = Read-RequiredJson "frontend-checks-summary.json"
$frontendImage       = Read-RequiredJson "frontend-image-summary.json"
$localClusterSummary = Read-RequiredJson "local-cluster-summary.json"
$composeSummary      = Read-RequiredJson "compose-smoke-summary.json"
$tfSummary           = Read-RequiredJson "terraform-validate-summary.json"

# 3. Controle ci-summary.json
Assert-Condition ([string]$ciSummary.jobName -eq $ExpectedJobName) "ci-summary.json jobName invalide : '$($ciSummary.jobName)' (attendu '$ExpectedJobName')."
Assert-Condition ([string]$ciSummary.buildNumber -eq $SourceBuildNumber) "ci-summary.json buildNumber incoherent : '$($ciSummary.buildNumber)' != '$SourceBuildNumber'."
Assert-Condition ([string]$ciSummary.result -eq "SUCCESS") "ci-summary.json result refuse : '$($ciSummary.result)' (attendu 'SUCCESS')."
Assert-Condition ($ciSummary.controlledFailureDrill -eq $false) "ci-summary.json indique controlledFailureDrill=true : livraison interdite."
Assert-Condition ([string]$ciSummary.cleanupStatus -eq "PASSED") "ci-summary.json cleanupStatus invalide : '$($ciSummary.cleanupStatus)' (attendu 'PASSED')."
Assert-Condition ($ciSummary.cleanupAnomaly -eq $false) "ci-summary.json signale une anomalie de nettoyage (cleanupAnomaly=true)."
Assert-Condition ($ciSummary.terraformValidated -eq $true) "ci-summary.json indique terraformValidated != true."
Assert-Condition ($ciSummary.terraformApplyEnabled -eq $false) "ci-summary.json indique terraformApplyEnabled != false."
Assert-Condition ([string]$ciSummary.gitCommitSha -eq $ExpectedGitSha) "ci-summary.json gitCommitSha incoherent : '$($ciSummary.gitCommitSha)' != '$ExpectedGitSha'."
Assert-Condition ($ciSummary.frontendValidated -eq $true) "ci-summary.json frontendValidated != true."
Assert-Condition ($ciSummary.localClusterReady -eq $true) "ci-summary.json localClusterReady != true."
Assert-Condition ([string]$ciSummary.kubernetesContext -eq "docker-desktop") "ci-summary.json kubernetesContext invalide : '$($ciSummary.kubernetesContext)' (attendu 'docker-desktop')."
Assert-Condition ([string]$ciSummary.namespace -eq "smartcampus-test") "ci-summary.json namespace invalide : '$($ciSummary.namespace)' (attendu 'smartcampus-test')."
Assert-Condition ($ciSummary.remoteRegistryRequired -eq $false) "ci-summary.json remoteRegistryRequired != false (registre distant interdit pour la cible locale)."

# Controle branche et depot (provenance Jenkins prioritaire + recoupement ci-summary / cd-release-manifest)
$resolvedBranch = if (-not [string]::IsNullOrWhiteSpace($JenkinsSourceBranch)) {
    $JenkinsSourceBranch.Trim()
} elseif ($ciSummary.PSObject.Properties['gitBranch'] -and -not [string]::IsNullOrWhiteSpace([string]$ciSummary.gitBranch)) {
    ([string]$ciSummary.gitBranch).Trim()
} elseif ($null -ne $cdManifest -and $cdManifest.PSObject.Properties['gitBranch']) {
    ([string]$cdManifest.gitBranch).Trim()
} else {
    ""
}
Assert-Condition (Test-TrustedMainBranch -BranchValue $resolvedBranch) "Branche source non autorisee ou non verifiee : '$resolvedBranch' (seule main de confiance est autorisee ; branche PR refusee)."

if ($ciSummary.PSObject.Properties['gitBranch'] -and -not [string]::IsNullOrWhiteSpace([string]$ciSummary.gitBranch)) {
    Assert-Condition (Test-TrustedMainBranch -BranchValue ([string]$ciSummary.gitBranch)) "ci-summary.json indique une branche non autorisee : '$($ciSummary.gitBranch)'."
}

$resolvedRepoUrl = if (-not [string]::IsNullOrWhiteSpace($JenkinsSourceRepoUrl)) {
    $JenkinsSourceRepoUrl.Trim()
} elseif ($ciSummary.PSObject.Properties['gitRepoUrl'] -and -not [string]::IsNullOrWhiteSpace([string]$ciSummary.gitRepoUrl)) {
    ([string]$ciSummary.gitRepoUrl).Trim()
} elseif ($null -ne $cdManifest -and $cdManifest.PSObject.Properties['gitRepoUrl']) {
    ([string]$cdManifest.gitRepoUrl).Trim()
} else {
    ""
}
Assert-Condition (Test-TrustedRepoUrl -RepoUrl $resolvedRepoUrl -ExpectedSlug $ExpectedRepoSlug) "Depot Git source non autorise ou non verifie : '$resolvedRepoUrl' (attendu '$ExpectedRepoSlug')."

# 3b. Verification stricte et obligatoire de cd-release-manifest.json (coherence complete avec Jenkins et tous les bilans)
Assert-Condition ($cdManifest.eligibleForCd -eq $true) "cd-release-manifest.json marque eligibleForCd != true (livraison refusee)."
Assert-Condition ([string]$cdManifest.ciResult -eq "SUCCESS") "cd-release-manifest.json ciResult refuse : '$($cdManifest.ciResult)' (attendu 'SUCCESS')."
Assert-Condition ([string]$cdManifest.sourceJobName -eq $ExpectedJobName) "cd-release-manifest.json sourceJobName incoherent : '$($cdManifest.sourceJobName)' != '$ExpectedJobName'."
Assert-Condition ([string]$cdManifest.sourceBuildNumber -eq $SourceBuildNumber) "cd-release-manifest.json sourceBuildNumber incoherent : '$($cdManifest.sourceBuildNumber)' != '$SourceBuildNumber'."
Assert-Condition ([string]$cdManifest.sourceBuildUrl -eq [string]$ciSummary.buildUrl) "cd-release-manifest.json sourceBuildUrl incoherent avec ci-summary.json."
Assert-Condition ([string]$cdManifest.gitCommitSha -eq $ExpectedGitSha) "cd-release-manifest.json gitCommitSha incoherent : '$($cdManifest.gitCommitSha)' != '$ExpectedGitSha'."
Assert-Condition (Test-TrustedMainBranch -BranchValue ([string]$cdManifest.gitBranch)) "cd-release-manifest.json indique une branche non autorisee : '$($cdManifest.gitBranch)'."
Assert-Condition (Test-TrustedRepoUrl -RepoUrl ([string]$cdManifest.gitRepoUrl) -ExpectedSlug $ExpectedRepoSlug) "cd-release-manifest.json indique un depot Git non autorise : '$($cdManifest.gitRepoUrl)'."
Assert-Condition ([string]$cdManifest.imageRef -eq [string]$imageSummary.imageRef) "cd-release-manifest.json imageRef incoherent avec docker-image-summary.json."
Assert-Condition ([string]$cdManifest.imageTag -eq [string]$imageSummary.imageTag) "cd-release-manifest.json imageTag incoherent avec docker-image-summary.json."
Assert-Condition ([string]$cdManifest.imageId -eq [string]$imageSummary.imageId) "cd-release-manifest.json imageId incoherent avec docker-image-summary.json."
Assert-Condition ($cdManifest.terraformValidated -eq $true) "cd-release-manifest.json terraformValidated != true."
Assert-Condition ([string]$cdManifest.cleanupStatus -eq "PASSED" -and $cdManifest.cleanupAnomaly -eq $false) "cd-release-manifest.json cleanupStatus/cleanupAnomaly non conforme."
Assert-Condition ($cdManifest.controlledFailureDrill -eq $false) "cd-release-manifest.json controlledFailureDrill != false."
Assert-Condition ([string]$cdManifest.kubernetesContext -eq "docker-desktop") "cd-release-manifest.json kubernetesContext invalide : '$($cdManifest.kubernetesContext)'."
Assert-Condition ([string]$cdManifest.namespace -eq "smartcampus-test") "cd-release-manifest.json namespace invalide : '$($cdManifest.namespace)'."
Assert-Condition ($cdManifest.remoteRegistryRequired -eq $false) "cd-release-manifest.json remoteRegistryRequired != false."

# 4. Controle junit-summary.json contre la reference centralisee (232 + 163 = 395 par defaut)
$minSurefire = 232
$minFailsafe = 163
$minTotal    = 395
if (-not [string]::IsNullOrWhiteSpace($BaselineFile) -and (Test-Path -LiteralPath $BaselineFile -PathType Leaf)) {
    $bl = Get-Content -LiteralPath $BaselineFile -Raw -Encoding UTF8 | ConvertFrom-Json
    $minSurefire = [int]$bl.minSurefireTests
    $minFailsafe = [int]$bl.minFailsafeTests
    $minTotal    = [int]$bl.minTotalTests
}

Assert-Condition ($junitSummary.passed -eq $true) "junit-summary.json passed != true."
Assert-Condition ([int]$junitSummary.surefire.tests -ge $minSurefire) "Surefire insuffisant : $($junitSummary.surefire.tests) < $minSurefire."
Assert-Condition ([int]$junitSummary.failsafe.tests -ge $minFailsafe) "Failsafe insuffisant : $($junitSummary.failsafe.tests) < $minFailsafe."
Assert-Condition ([int]$junitSummary.totalUnique.tests -ge $minTotal) "Total tests uniques insuffisant : $($junitSummary.totalUnique.tests) < $minTotal."
Assert-Condition ([int]$junitSummary.totalUnique.failures -eq 0 -and [int]$junitSummary.totalUnique.errors -eq 0) "Echecs ou erreurs JUnit detectes."
Assert-Condition ([int]$junitSummary.totalUnique.skipped -eq 0) "Tests ignores (skipped) detectes dans junit-summary.json."
Assert-Condition ([int]$junitSummary.totalUnique.overlap -eq 0) "Double comptage JUnit (overlap != 0) detecte."

# 5. Controle docker-image-summary.json & recoupement exact avec ci-summary.json
$expectedTag = "sha-$ExpectedGitSha"
$expectedRef = "smartcampus-backend:$expectedTag"

Assert-Condition ($imageSummary.verified -eq $true) "docker-image-summary.json verified != true."
Assert-Condition ([string]$imageSummary.vcsRef -eq $ExpectedGitSha) "docker-image-summary.json vcsRef incoherent : '$($imageSummary.vcsRef)' != '$ExpectedGitSha'."
Assert-Condition ([string]$imageSummary.imageTag -eq $expectedTag) "docker-image-summary.json imageTag incoherent : '$($imageSummary.imageTag)' != '$expectedTag'."
Assert-Condition ([string]$imageSummary.imageRef -eq $expectedRef) "docker-image-summary.json imageRef incoherent : '$($imageSummary.imageRef)' != '$expectedRef'."
Assert-Condition ([string]$imageSummary.imageId -match '^sha256:[0-9a-f]{64}$') "docker-image-summary.json imageId invalide : '$($imageSummary.imageId)'."
Assert-Condition ([string]$ciSummary.imageId -eq [string]$imageSummary.imageId) "Incoherence imageId entre ci-summary.json et docker-image-summary.json."
Assert-Condition ([string]$ciSummary.imageRef -eq [string]$imageSummary.imageRef) "Incoherence imageRef entre ci-summary.json et docker-image-summary.json."

# 5b. Controle du frontend reel (npm ci / lint / typecheck / Vitest / build) et de la seconde image du meme SHA
$expectedFrontendRef = "smartcampus-frontend:$expectedTag"
Assert-Condition ($frontendChecks.passed -eq $true) "frontend-checks-summary.json passed != true."
Assert-Condition (-not [string]::IsNullOrWhiteSpace([string]$frontendChecks.lockfileVersion)) "frontend-checks-summary.json lockfileVersion absent."
Assert-Condition ([string]$frontendChecks.internalApiOrigin -eq "http://smartcampus:80") "frontend-checks-summary.json internalApiOrigin invalide : '$($frontendChecks.internalApiOrigin)' (rewrite same-origin /api attendu)."
Assert-Condition ([int]$frontendChecks.unitTestCount -gt 0) "frontend-checks-summary.json unitTestCount invalide : '$($frontendChecks.unitTestCount)'."
foreach ($key in @("npmCi", "lint", "typecheck", "unitTests", "nextBuild")) {
    Assert-Condition ([string]$frontendChecks.checks.$key.status -eq "PASS") "frontend-checks-summary.json : etape '$key' non PASS (aucun succes fictif accepte)."
}
Assert-Condition ($frontendImage.verified -eq $true) "frontend-image-summary.json verified != true."
Assert-Condition ([string]$frontendImage.vcsRef -eq $ExpectedGitSha) "frontend-image-summary.json vcsRef incoherent : '$($frontendImage.vcsRef)' != '$ExpectedGitSha'."
Assert-Condition ([string]$frontendImage.imageTag -eq $expectedTag) "frontend-image-summary.json imageTag incoherent : '$($frontendImage.imageTag)' != '$expectedTag'."
Assert-Condition ([string]$frontendImage.imageRef -eq $expectedFrontendRef) "frontend-image-summary.json imageRef incoherent : '$($frontendImage.imageRef)' != '$expectedFrontendRef'."
Assert-Condition ([string]$frontendImage.imageId -match '^sha256:[0-9a-f]{64}$') "frontend-image-summary.json imageId invalide : '$($frontendImage.imageId)'."
Assert-Condition ([string]$frontendImage.dockerfile -eq "frontend/Dockerfile") "frontend-image-summary.json dockerfile incoherent : '$($frontendImage.dockerfile)'."
Assert-Condition ([string]$ciSummary.frontendImageRef -eq $expectedFrontendRef) "ci-summary.json frontendImageRef incoherent : '$($ciSummary.frontendImageRef)' != '$expectedFrontendRef'."
Assert-Condition ([string]$ciSummary.frontendImageId -eq [string]$frontendImage.imageId) "Incoherence frontendImageId entre ci-summary.json et frontend-image-summary.json."
Assert-Condition ([string]$cdManifest.frontendImageRef -eq $expectedFrontendRef) "cd-release-manifest.json frontendImageRef incoherent."
Assert-Condition ([string]$cdManifest.frontendImageTag -eq $expectedTag) "cd-release-manifest.json frontendImageTag incoherent."
Assert-Condition ([string]$cdManifest.frontendImageId -eq [string]$frontendImage.imageId) "cd-release-manifest.json frontendImageId incoherent."

# 5c. Prerequis local explicite (daemon Docker + noeud docker-desktop, sans registre distant)
Assert-Condition ($localClusterSummary.passed -eq $true) "local-cluster-summary.json passed != true (prerequis local non valide)."
Assert-Condition ([string]$localClusterSummary.kubernetesContext -eq "docker-desktop") "local-cluster-summary.json kubernetesContext invalide : '$($localClusterSummary.kubernetesContext)'."
Assert-Condition ([string]$localClusterSummary.namespace -eq "smartcampus-test") "local-cluster-summary.json namespace invalide : '$($localClusterSummary.namespace)'."
Assert-Condition ($localClusterSummary.remoteRegistryRequired -eq $false) "local-cluster-summary.json remoteRegistryRequired != false."
Assert-Condition ($localClusterSummary.checks.docker_daemon.status -eq "PASS" -and $localClusterSummary.checks.docker_desktop_kubernetes_nodes.status -eq "PASS") "local-cluster-summary.json : daemon Docker ou noeuds docker-desktop non verifies."

# 6. Controle compose-smoke-summary.json (prouve que l'image exacte a ete validee par Docker Compose)
Assert-Condition ($composeSummary.passed -eq $true) "compose-smoke-summary.json passed != true."
Assert-Condition ([string]$composeSummary.imageRef -eq $expectedRef) "compose-smoke-summary.json imageRef incoherent : '$($composeSummary.imageRef)' != '$expectedRef'."
Assert-Condition ([string]$composeSummary.runningImageId -eq [string]$imageSummary.imageId) "compose-smoke-summary.json runningImageId incoherent avec docker-image-summary.json."
Assert-Condition ($composeSummary.checks.running_image_id_matches -eq $true) "compose-smoke-summary.json running_image_id_matches != true."
Assert-Condition ($composeSummary.checks.services_healthy -eq $true) "compose-smoke-summary.json services_healthy != true."
Assert-Condition ([string]$composeSummary.checks.flyway_v1_to_v10 -eq "10|1|10|t") "compose-smoke-summary.json Flyway inattendu : '$($composeSummary.checks.flyway_v1_to_v10)'."
Assert-Condition ($composeSummary.checks.readiness_http_200 -eq $true) "compose-smoke-summary.json readiness_http_200 != true."
Assert-Condition ($composeSummary.checks.anonymous_rooms_401 -eq $true) "compose-smoke-summary.json anonymous_rooms_401 != true."
Assert-Condition ($composeSummary.checks.student_admin_forbidden_403 -eq $true) "compose-smoke-summary.json student_admin_forbidden_403 != true."

# 7. Controle terraform-validate-summary.json
Assert-Condition ($tfSummary.passed -eq $true) "terraform-validate-summary.json passed != true."
Assert-Condition ($tfSummary.applyExecuted -eq $false) "terraform-validate-summary.json indique applyExecuted != false."
Assert-Condition ($tfSummary.clusterAccessUsed -eq $false) "terraform-validate-summary.json indique clusterAccessUsed != false."
Assert-Condition ($tfSummary.checks.terraform_fmt_check -eq $true) "terraform-validate-summary.json terraform_fmt_check != true."
Assert-Condition ($tfSummary.checks.terraform_validate -eq $true) "terraform-validate-summary.json terraform_validate != true."
Assert-Condition ($tfSummary.checks.hygiene_no_state_or_secrets -eq $true) "terraform-validate-summary.json hygiene_no_state_or_secrets != true."

$provenanceReport = [ordered]@{
    verifiedAtUtc        = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    passed               = $true
    sourceJobName        = $ExpectedJobName
    sourceBuildNumber    = $SourceBuildNumber
    sourceBuildUrl       = [string]$ciSummary.buildUrl
    gitRepoUrl           = $resolvedRepoUrl
    gitBranch            = $resolvedBranch
    gitCommitSha         = $ExpectedGitSha
    imageRef             = [string]$imageSummary.imageRef
    imageTag             = [string]$imageSummary.imageTag
    imageId              = [string]$imageSummary.imageId
    frontendImageRef     = [string]$frontendImage.imageRef
    frontendImageTag     = [string]$frontendImage.imageTag
    frontendImageId      = [string]$frontendImage.imageId
    frontendUnitTests    = [int]$frontendChecks.unitTestCount
    kubernetesContext    = "docker-desktop"
    namespace            = "smartcampus-test"
    remoteRegistryRequired = $false
    junitTotalUnique     = [int]$junitSummary.totalUnique.tests
    junitSurefire        = [int]$junitSummary.surefire.tests
    junitFailsafe        = [int]$junitSummary.failsafe.tests
    composeVerified      = $true
    terraformValidated   = $true
    cleanupStatus        = [string]$ciSummary.cleanupStatus
    cleanupAnomaly       = $false
}

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $outDir = Split-Path -Parent $OutputJson
    if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
        New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    }
    $provenanceReport | ConvertTo-Json -Depth 5 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "[PASS] Provenance CI verifiee : $ExpectedJobName #$SourceBuildNumber ($ExpectedGitSha, backend=$($imageSummary.imageId), frontend=$($frontendImage.imageId), $($junitSummary.totalUnique.tests)+$($frontendChecks.unitTestCount) tests, Compose/local-cluster/Terraform/Cleanup PASS)."
exit 0
