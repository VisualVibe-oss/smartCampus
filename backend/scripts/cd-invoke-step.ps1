<#
.SYNOPSIS
    Point d'entree unique pilote par variables d'environnement pour infra/cd/Jenkinsfile.cd (Mission 30B).
.DESCRIPTION
    Elimine toute interpolation Groovy dans les commandes PowerShell/shell :
    Jenkinsfile.cd transmet toutes les donnees via withEnv/withCredentials et appelle ce script
    avec un bloc littéral sans interpolation. Ce script valide strictement CD_STEP, les listes
    positives (cibles approuvees, registres prives versionnes) et les formats avant de deleguer
    par splatting PowerShell (jamais d'Invoke-Expression) aux scripts backend/scripts/cd-*.ps1.
#>
$ErrorActionPreference = 'Stop'

$step = [Environment]::GetEnvironmentVariable("CD_STEP")
$allowedSteps = @(
    "clean-artifacts",
    "resolve-remote-main",
    "check-registry-policy",
    "fetch-ci",
    "verify-provenance",
    "acquire-lock",
    "release-lock",
    "verify-image-only",
    "check-deployment-state",
    "render-kustomize",
    "apply-kustomize-bootstrap",
    "publish-image-approved",
    "prepare-terraform",
    "plan-deploy",
    "apply-deploy",
    "rollback",
    "smoke"
)
if ([string]::IsNullOrWhiteSpace($step) -or $step -notin $allowedSteps) {
    throw "REFUS DISPATCH CD : Etape CD_STEP invalide ou non autorisee : '$step'."
}

$wsRoot = [Environment]::GetEnvironmentVariable("CD_WORKSPACE_ROOT")
if ([string]::IsNullOrWhiteSpace($wsRoot)) {
    $wsRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
}
$artifactsDir = [Environment]::GetEnvironmentVariable("CD_ARTIFACTS_DIR")
if ([string]::IsNullOrWhiteSpace($artifactsDir)) {
    $artifactsDir = "cd-artifacts"
}
$artifactsFull = if ([System.IO.Path]::IsPathRooted($artifactsDir)) { $artifactsDir } else { Join-Path $wsRoot $artifactsDir }

# Liste positive fixe des cibles approuvees (jamais un chemin libre fourni en parametre)
$approvedTargets = @{
    "smartcampus-test" = (Join-Path $wsRoot "infra\cd\contracts\smartcampus-test.contract.json")
}

function Resolve-ApprovedContractPath {
    $targetEnv = [Environment]::GetEnvironmentVariable("CD_TARGET_ENV")
    if ([string]::IsNullOrWhiteSpace($targetEnv)) { $targetEnv = "smartcampus-test" }
    $targetEnv = $targetEnv.Trim()
    if (-not $approvedTargets.ContainsKey($targetEnv)) {
        throw "REFUS CIBLE : Environnement cible '$targetEnv' absent de la liste positive approuvee ($(($approvedTargets.Keys) -join ', '))."
    }
    return $approvedTargets[$targetEnv]
}

function Get-ReqEnv {
    param([string]$Name)
    $v = [Environment]::GetEnvironmentVariable($Name)
    if ([string]::IsNullOrWhiteSpace($v)) {
        throw "REFUS PARAMETRE CD : Variable d'environnement obligatoire absente : '$Name'."
    }
    return $v.Trim()
}

function Get-OptEnv {
    param([string]$Name, [string]$Default = "")
    $v = [Environment]::GetEnvironmentVariable($Name)
    if ([string]::IsNullOrWhiteSpace($v)) { return $Default }
    return $v.Trim()
}

function Invoke-ScriptChecked {
    param(
        [string]$ScriptFile,
        [hashtable]$NamedParams
    )
    $fullScript = if ([System.IO.Path]::IsPathRooted($ScriptFile)) { $ScriptFile } else { Join-Path $PSScriptRoot $ScriptFile }
    if (-not (Test-Path -LiteralPath $fullScript -PathType Leaf)) {
        throw "Script CD introuvable : $fullScript"
    }
    & $fullScript @NamedParams
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
}

switch ($step) {
    "clean-artifacts" {
        if (Test-Path -LiteralPath $artifactsFull) {
            Remove-Item -LiteralPath $artifactsFull -Recurse -Force
        }
        New-Item -ItemType Directory -Path (Join-Path $artifactsFull "source-ci") -Force | Out-Null
        Write-Output "[PASS] Repertoire d'artefacts CD initialise : $artifactsFull"
        exit 0
    }

    "resolve-remote-main" {
        $expectedSha = Get-ReqEnv "CD_EXPECTED_GIT_SHA"
        if ($expectedSha -notmatch '^[0-9a-f]{40}$') {
            throw "REFUS SHA : CD_EXPECTED_GIT_SHA invalide : '$expectedSha'"
        }
        $remoteRef = Get-OptEnv "CD_REMOTE_GIT_SOURCE" "origin"
        $outJson = Join-Path $artifactsFull "remote-main-head.json"

        $prev = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            Push-Location -LiteralPath $wsRoot
            $lsOut = & git ls-remote --heads $remoteRef refs/heads/main 2>&1
            $lsCode = $LASTEXITCODE
            $localHead = (& git rev-parse HEAD 2>&1)
            $headCode = $LASTEXITCODE
        } finally {
            Pop-Location
            $ErrorActionPreference = $prev
        }
        if ($lsCode -ne 0) {
            throw "REFUS HEAD DISTANT : Impossible d'interroger la tete distante de main via git ls-remote ($remoteRef) : $(($lsOut | ForEach-Object { "$_" }) -join ' ')"
        }
        $lsLine = (($lsOut | ForEach-Object { "$_" }) -join "`n").Trim()
        if ($lsLine -notmatch '^([0-9a-f]{40})\s+refs/heads/main$') {
            throw "REFUS HEAD DISTANT : Reponse git ls-remote inattendue pour refs/heads/main : '$lsLine'"
        }
        $remoteMainSha = $Matches[1]
        $localSha = if ($headCode -eq 0) { (($localHead | ForEach-Object { "$_" }) -join "").Trim() } else { "" }

        if ($remoteMainSha -ne $expectedSha) {
            throw "REFUS DERIVE MAIN : La tete distante de main ('$remoteMainSha') differe du SHA attendu ('$expectedSha'). Livraison bloquee sans ecriture."
        }
        $obj = [ordered]@{
            checkedAtUtc  = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
            remoteSource  = $remoteRef
            remoteMainSha = $remoteMainSha
            localHeadSha  = $localSha
            expectedSha   = $expectedSha
            matchesRemote = ($remoteMainSha -eq $expectedSha)
        }
        $obj | ConvertTo-Json -Depth 4 | Set-Content -Path $outJson -Encoding UTF8
        Write-Output "[PASS] Tete distante refs/heads/main confirmee ($remoteMainSha) et concordante avec EXPECTED_GIT_SHA."
        exit 0
    }

    "check-registry-policy" {
        $mode = Get-OptEnv "CD_DELIVERY_MODE" "local-docker-desktop"
        $allowPath = Get-OptEnv "CD_REGISTRY_ALLOWLIST_PATH" (Join-Path $wsRoot "infra\cd\contracts\registry-allowlist.json")
        if ($mode -ne "registry") {
            Write-Output "[PASS] Mode local-docker-desktop selectionne (aucun registre prive requis)."
            exit 0
        }
        if (-not (Test-Path -LiteralPath $allowPath -PathType Leaf)) {
            throw "REFUS POLITIQUE REGISTRE : Liste positive introuvable : $allowPath"
        }
        $cfg = Get-Content -LiteralPath $allowPath -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($cfg.registryModeEnabled -ne $true -or @($cfg.allowedPrivateRegistries).Count -eq 0) {
            throw "REFUS POLITIQUE REGISTRE : Aucun registre prive autorise dans '$allowPath' (registryModeEnabled=$($cfg.registryModeEnabled)). Mode 'registry' bloque AVANT toute demande de credentials."
        }
        Write-Output "[PASS] Politique registre prive autorisee dans $allowPath."
        exit 0
    }

    "fetch-ci" {
        $p = @{
            JenkinsBaseUrl     = (Get-ReqEnv "CD_JENKINS_BASE_URL")
            SourceJobName      = (Get-ReqEnv "CD_SOURCE_CI_JOB")
            SourceBuildNumber  = (Get-ReqEnv "CD_SOURCE_CI_BUILD_NUMBER")
            OutputArtifactsDir = (Join-Path $artifactsFull "source-ci")
            MetadataOutJson    = (Join-Path $artifactsFull "jenkins-source-meta.json")
        }
        Invoke-ScriptChecked -ScriptFile "cd-fetch-jenkins-ci-build.ps1" -NamedParams $p
        exit 0
    }

    "verify-provenance" {
        $metaPath = Join-Path $artifactsFull "jenkins-source-meta.json"
        $remotePath = Join-Path $artifactsFull "remote-main-head.json"
        if (-not (Test-Path -LiteralPath $metaPath -PathType Leaf)) { throw "Metadonnees Jenkins introuvables : $metaPath" }
        if (-not (Test-Path -LiteralPath $remotePath -PathType Leaf)) { throw "Preuve de tete distante main introuvable : $remotePath" }
        $meta = Get-Content -LiteralPath $metaPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $remote = Get-Content -LiteralPath $remotePath -Raw -Encoding UTF8 | ConvertFrom-Json
        $p = @{
            ArtifactsDir             = (Join-Path $artifactsFull "source-ci")
            ExpectedGitSha           = (Get-ReqEnv "CD_EXPECTED_GIT_SHA")
            LatestMainSha            = [string]$remote.remoteMainSha
            SourceJobName            = [string]$meta.sourceJobName
            SourceBuildNumber        = [string]$meta.sourceBuildNumber
            LatestSuccessBuildNumber = [string]$meta.latestSuccessBuildNumber
            ExpectedRepoSlug         = (Get-OptEnv "CD_TRUSTED_REPO_SLUG" "VisualVibe-oss/smartCampus")
            JenkinsBuildResult       = [string]$meta.jenkinsBuildResult
            JenkinsBuildIsBuilding   = ($meta.jenkinsBuildIsBuilding -eq $true)
            JenkinsSourceBranch      = [string]$meta.jenkinsSourceBranch
            JenkinsSourceRepoUrl     = [string]$meta.jenkinsSourceRepoUrl
            BaselineFile             = (Join-Path $wsRoot "backend\scripts\junit-baseline.json")
            OutputJson               = (Join-Path $artifactsFull "provenance-summary.json")
        }
        Invoke-ScriptChecked -ScriptFile "cd-verify-ci-provenance.ps1" -NamedParams $p
        exit 0
    }

    "acquire-lock" {
        $contractPath = Resolve-ApprovedContractPath
        $c = Get-Content -LiteralPath $contractPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $p = @{
            Action            = "Acquire"
            KubernetesContext = [string]$c.kubernetes_context
            Namespace         = [string]$c.namespace_name
            OwnerId           = (Get-ReqEnv "CD_LOCK_OWNER")
        }
        $lockDir = Get-OptEnv "CD_LOCK_DIR"
        if ($lockDir) { $p['LockDir'] = $lockDir }
        Invoke-ScriptChecked -ScriptFile "cd-target-lock.ps1" -NamedParams $p
        exit 0
    }

    "release-lock" {
        $contractPath = Resolve-ApprovedContractPath
        $c = Get-Content -LiteralPath $contractPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $p = @{
            Action            = "Release"
            KubernetesContext = [string]$c.kubernetes_context
            Namespace         = [string]$c.namespace_name
            OwnerId           = (Get-ReqEnv "CD_LOCK_OWNER")
        }
        $lockDir = Get-OptEnv "CD_LOCK_DIR"
        if ($lockDir) { $p['LockDir'] = $lockDir }
        Invoke-ScriptChecked -ScriptFile "cd-target-lock.ps1" -NamedParams $p
        exit 0
    }

    "verify-image-only" {
        $contractPath = Resolve-ApprovedContractPath
        $c = Get-Content -LiteralPath $contractPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $mode = Get-OptEnv "CD_DELIVERY_MODE" "local-docker-desktop"
        $p = @{
            DockerImageSummaryPath     = (Join-Path $artifactsFull "source-ci\docker-image-summary.json")
            FrontendImageSummaryPath   = (Join-Path $artifactsFull "source-ci\frontend-image-summary.json")
            ExpectedGitSha             = (Get-ReqEnv "CD_EXPECTED_GIT_SHA")
            KubernetesContext          = [string]$c.kubernetes_context
            DeliveryMode               = $mode
            RegistryAllowlistPath      = (Get-OptEnv "CD_REGISTRY_ALLOWLIST_PATH" (Join-Path $wsRoot "infra\cd\contracts\registry-allowlist.json"))
            VerifyOnly                 = $true
            OutputJson                 = (Join-Path $artifactsFull "image-traceability-summary.json")
        }
        $kc = Get-OptEnv "CD_KUBECONFIG"
        if ($kc) { $p['KubeconfigPath'] = $kc }
        Invoke-ScriptChecked -ScriptFile "cd-verify-image.ps1" -NamedParams $p
        exit 0
    }

    "publish-image-approved" {
        $dryRun = Get-OptEnv "CD_DRY_RUN_ONLY" "true"
        if ($dryRun -eq "true") {
            throw "REFUS PUBLICATION : publish-image-approved interdit lorsque CD_DRY_RUN_ONLY=true."
        }
        $contractPath = Resolve-ApprovedContractPath
        $c = Get-Content -LiteralPath $contractPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $p = @{
            DockerImageSummaryPath = (Join-Path $artifactsFull "source-ci\docker-image-summary.json")
            ExpectedGitSha         = (Get-ReqEnv "CD_EXPECTED_GIT_SHA")
            KubernetesContext      = [string]$c.kubernetes_context
            DeliveryMode           = "registry"
            RegistryAllowlistPath  = (Get-OptEnv "CD_REGISTRY_ALLOWLIST_PATH" (Join-Path $wsRoot "infra\cd\contracts\registry-allowlist.json"))
            RegistryUsername       = (Get-ReqEnv "CD_REG_USER")
            RegistryPasswordEnvVar = "CD_REG_PASS"
            OutputJson             = (Join-Path $artifactsFull "image-traceability-summary.json")
        }
        Invoke-ScriptChecked -ScriptFile "cd-verify-image.ps1" -NamedParams $p
        exit 0
    }

    "prepare-terraform" {
        $contractPath = Resolve-ApprovedContractPath
        $c = Get-Content -LiteralPath $contractPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $p = @{
            WorkspaceRoot     = $wsRoot
            KubernetesContext = [string]$c.kubernetes_context
            Namespace         = [string]$c.namespace_name
            PostgresPvcName   = [string]$c.postgres_pvc_name
            OutputJson        = (Join-Path $artifactsFull "terraform-baseline-summary.json")
        }
        $kc = Get-OptEnv "CD_KUBECONFIG"
        if ($kc) { $p['KubeconfigPath'] = $kc }
        $stateDir = Get-OptEnv "CD_TERRAFORM_STATE_DIR"
        if ($stateDir) { $p['StateDir'] = $stateDir }
        if ((Get-OptEnv "CD_APPLY_TERRAFORM_BASELINE" "false") -eq "true") {
            if ((Get-OptEnv "CD_DRY_RUN_ONLY" "true") -eq "true") {
                throw "REFUS TERRAFORM : application du socle interdite lorsque CD_DRY_RUN_ONLY=true."
            }
            $p['ApplyBaseline'] = $true
        }
        Invoke-ScriptChecked -ScriptFile "cd-prepare-terraform.ps1" -NamedParams $p
        exit 0
    }

    "check-deployment-state" {
        $contractPath = Resolve-ApprovedContractPath
        $c = Get-Content -LiteralPath $contractPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $outPath = Join-Path $artifactsFull "deployment-state-summary.json"
        $namespaceArgs = @("--context", [string]$c.kubernetes_context, "get", "namespace", [string]$c.namespace_name, "-o", "name")
        if (-not [string]::IsNullOrWhiteSpace((Get-OptEnv "CD_KUBECONFIG"))) {
            $namespaceArgs = @("--kubeconfig", (Get-OptEnv "CD_KUBECONFIG")) + $namespaceArgs
        }
        $nsOut = & kubectl @namespaceArgs 2>&1
        $nsCode = $LASTEXITCODE
        $nsText = (($nsOut | ForEach-Object { "$_" }) -join "`n")
        $bootstrapRequired = $false
        if ($nsCode -ne 0) {
            if ($nsText -match '(?i)not found') { $bootstrapRequired = $true }
            else { throw "REFUS ETAT CLUSTER : lecture du namespace cible impossible (contexte explicite, aucun objet modifie). $nsText" }
        } else {
            $depArgs = @("--context", [string]$c.kubernetes_context, "-n", [string]$c.namespace_name, "get", "deployment", "smartcampus", "-o", "name")
            if (-not [string]::IsNullOrWhiteSpace((Get-OptEnv "CD_KUBECONFIG"))) {
                $depArgs = @("--kubeconfig", (Get-OptEnv "CD_KUBECONFIG")) + $depArgs
            }
            $depOut = & kubectl @depArgs 2>&1
            $depCode = $LASTEXITCODE
            $depText = (($depOut | ForEach-Object { "$_" }) -join "`n")
            if ($depCode -ne 0) {
                if ($depText -match '(?i)not found') { $bootstrapRequired = $true }
                else { throw "REFUS ETAT CLUSTER : lecture du Deployment smartcampus impossible (aucun objet modifie). $depText" }
            }
        }
        $summary = [ordered]@{
            generatedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
            passed = $true
            kubernetesContext = [string]$c.kubernetes_context
            namespace = [string]$c.namespace_name
            bootstrapRequired = $bootstrapRequired
            clusterWriteExecuted = $false
        }
        $summary | ConvertTo-Json -Depth 4 | Set-Content -Path $outPath -Encoding UTF8
        Write-Output "[PASS] Etat de deploiement lu : bootstrapRequired=$bootstrapRequired (aucune ecriture)."
        exit 0
    }

    "render-kustomize" {
        $contractPath = Resolve-ApprovedContractPath
        $c = Get-Content -LiteralPath $contractPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $imgTrace = Get-Content -LiteralPath (Join-Path $artifactsFull "image-traceability-summary.json") -Raw -Encoding UTF8 | ConvertFrom-Json
        $p = @{
            ImageRef = [string]$imgTrace.deployImageRef
            FrontendImageRef = [string]$imgTrace.frontendDeployImageRef
            WorkspaceRoot = $wsRoot
            Namespace = [string]$c.namespace_name
            PostgresPvcName = [string]$c.postgres_pvc_name
            KubernetesContext = [string]$c.kubernetes_context
            RenderOnly = $true
            OutputYamlPath = (Join-Path $artifactsFull "rendered-kustomize.yaml")
        }
        $kustomizeScript = Join-Path $wsRoot "infra/k8s/scripts/deploy-terraform-lab.ps1"
        Invoke-ScriptChecked -ScriptFile $kustomizeScript -NamedParams $p
        $plan = [ordered]@{
            generatedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
            mode = "BOOTSTRAP_RENDER_ONLY"
            passed = $true
            clusterWriteExecuted = $false
            kubernetesContext = [string]$c.kubernetes_context
            namespace = [string]$c.namespace_name
            previousRevision = ""
            previousResourceVersion = ""
            previousImageRef = "initialisation"
        }
        $plan | ConvertTo-Json -Depth 4 | Set-Content -Path (Join-Path $artifactsFull "deploy-plan-summary.json") -Encoding UTF8
        exit 0
    }

    "apply-kustomize-bootstrap" {
        $contractPath = Resolve-ApprovedContractPath
        $c = Get-Content -LiteralPath $contractPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $imgTrace = Get-Content -LiteralPath (Join-Path $artifactsFull "image-traceability-summary.json") -Raw -Encoding UTF8 | ConvertFrom-Json
        $receiptPath = Join-Path $artifactsFull "mutation-receipt.json"
        $receipt = [ordered]@{
            generatedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
            operationId = (Get-ReqEnv "CD_OPERATION_ID")
            mutationState = "APPLY_UNCERTAIN"
            clusterWriteConfirmed = $false
            note = "Bootstrap Kustomize commence apres Terraform; aucun rollback automatique de l'infrastructure ou de PostgreSQL."
        }
        $receipt | ConvertTo-Json -Depth 4 | Set-Content -Path $receiptPath -Encoding UTF8
        $p = @{
            ImageRef = [string]$imgTrace.deployImageRef
            FrontendImageRef = [string]$imgTrace.frontendDeployImageRef
            WorkspaceRoot = $wsRoot
            Namespace = [string]$c.namespace_name
            PostgresPvcName = [string]$c.postgres_pvc_name
            KubernetesContext = [string]$c.kubernetes_context
            OutputYamlPath = (Join-Path $artifactsFull "rendered-kustomize.yaml")
        }
        $kc = Get-OptEnv "CD_KUBECONFIG"
        if ($kc) { $p['KubeconfigPath'] = $kc }
        $kustomizeScript = Join-Path $wsRoot "infra/k8s/scripts/deploy-terraform-lab.ps1"
        $savedKubeconfig = $env:KUBECONFIG
        if ($kc) { $env:KUBECONFIG = $kc }
        try {
            Invoke-ScriptChecked -ScriptFile $kustomizeScript -NamedParams $p
        } finally {
            $env:KUBECONFIG = $savedKubeconfig
        }
        exit 0
    }

    "plan-deploy" {
        $contractPath = Resolve-ApprovedContractPath
        $imgTrace = Get-Content -LiteralPath (Join-Path $artifactsFull "image-traceability-summary.json") -Raw -Encoding UTF8 | ConvertFrom-Json
        $p = @{
            ContractPath             = $contractPath
            DeployImageRef           = [string]$imgTrace.deployImageRef
            ExpectedPodDigest        = [string]$imgTrace.expectedPodDigest
            FrontendDeployImageRef   = [string]$imgTrace.frontendDeployImageRef
            FrontendExpectedPodDigest = [string]$imgTrace.frontendExpectedPodDigest
            GitCommitSha             = (Get-ReqEnv "CD_EXPECTED_GIT_SHA")
            SourceCiBuildNumber      = (Get-ReqEnv "CD_SOURCE_CI_BUILD_NUMBER")
            OperationId              = (Get-ReqEnv "CD_OPERATION_ID")
            WorkspaceRoot            = $wsRoot
            PreviousReleasePath      = (Join-Path $artifactsFull "previous-release.json")
            OutputJson               = (Join-Path $artifactsFull "deploy-plan-summary.json")
            PlanOnly                 = $true
        }
        $kc = Get-OptEnv "CD_KUBECONFIG"
        if ($kc) { $p['KubeconfigPath'] = $kc }
        if ((Get-OptEnv "CD_ALLOW_IDEMPOTENT_REDEPLOY" "false") -eq "true") { $p['AllowIdempotentRedeploy'] = $true }
        Invoke-ScriptChecked -ScriptFile "cd-deploy-backend.ps1" -NamedParams $p
        exit 0
    }

    "apply-deploy" {
        $dryRun = Get-OptEnv "CD_DRY_RUN_ONLY" "true"
        if ($dryRun -eq "true") {
            throw "REFUS DEPLOIEMENT : apply-deploy interdit lorsque CD_DRY_RUN_ONLY=true."
        }
        $contractPath = Resolve-ApprovedContractPath
        $imgTrace = Get-Content -LiteralPath (Join-Path $artifactsFull "image-traceability-summary.json") -Raw -Encoding UTF8 | ConvertFrom-Json
        $planSummary = Get-Content -LiteralPath (Join-Path $artifactsFull "deploy-plan-summary.json") -Raw -Encoding UTF8 | ConvertFrom-Json
        $p = @{
            ContractPath                = $contractPath
            DeployImageRef              = [string]$imgTrace.deployImageRef
            ExpectedPodDigest           = [string]$imgTrace.expectedPodDigest
            FrontendDeployImageRef      = [string]$imgTrace.frontendDeployImageRef
            FrontendExpectedPodDigest   = [string]$imgTrace.frontendExpectedPodDigest
            GitCommitSha                = (Get-ReqEnv "CD_EXPECTED_GIT_SHA")
            SourceCiBuildNumber         = (Get-ReqEnv "CD_SOURCE_CI_BUILD_NUMBER")
            OperationId                 = (Get-ReqEnv "CD_OPERATION_ID")
            ExpectedLiveRevision        = [string]$planSummary.previousRevision
            ExpectedLiveResourceVersion = [string]$planSummary.previousResourceVersion
            ExpectedLiveImageRef        = [string]$planSummary.previousImageRef
            WorkspaceRoot               = $wsRoot
            PreviousReleasePath         = (Join-Path $artifactsFull "previous-release.json")
            MutationReceiptPath         = (Join-Path $artifactsFull "mutation-receipt.json")
            OutputJson                  = (Join-Path $artifactsFull "deploy-result-summary.json")
        }
        $kc = Get-OptEnv "CD_KUBECONFIG"
        if ($kc) { $p['KubeconfigPath'] = $kc }
        if ((Get-OptEnv "CD_ALLOW_IDEMPOTENT_REDEPLOY" "false") -eq "true") { $p['AllowIdempotentRedeploy'] = $true }
        Invoke-ScriptChecked -ScriptFile "cd-deploy-backend.ps1" -NamedParams $p
        exit 0
    }

    "rollback" {
        $dryRun = Get-OptEnv "CD_DRY_RUN_ONLY" "true"
        if ($dryRun -eq "true") {
            throw "REFUS ROLLBACK : rollback interdit lorsque CD_DRY_RUN_ONLY=true."
        }
        $p = @{
            PreviousReleasePath = (Join-Path $artifactsFull "previous-release.json")
            MutationReceiptPath = (Join-Path $artifactsFull "mutation-receipt.json")
            FailureReason       = (Get-OptEnv "CD_FAILURE_REASON" "Rollout failure")
            OutputJson          = (Join-Path $artifactsFull "rollback-summary.json")
        }
        $kc = Get-OptEnv "CD_KUBECONFIG"
        if ($kc) { $p['KubeconfigPath'] = $kc }
        Invoke-ScriptChecked -ScriptFile "cd-rollback-backend.ps1" -NamedParams $p
        exit 0
    }

    "smoke" {
        $contractPath = Resolve-ApprovedContractPath
        $c = Get-Content -LiteralPath $contractPath -Raw -Encoding UTF8 | ConvertFrom-Json
        $p = @{
            KubernetesContext      = [string]$c.kubernetes_context
            Namespace              = [string]$c.namespace_name
            TestUserEmailEnvVar    = "CD_SMOKE_EMAIL"
            TestUserPasswordEnvVar = "CD_SMOKE_PASSWORD"
            ExpectedRoomCode       = "TF-2901"
            OutputJson             = (Join-Path $artifactsFull "http-smoke-summary.json")
        }
        $kc = Get-OptEnv "CD_KUBECONFIG"
        if ($kc) { $p['KubeconfigPath'] = $kc }
        Invoke-ScriptChecked -ScriptFile "cd-smoke-and-persistence.ps1" -NamedParams $p
        exit 0
    }
}
