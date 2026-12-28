<#
.SYNOPSIS
    Suite de tests automatises strictement isoles pour les scripts CD SmartCampus (Missions 30 & 30B / SC-47 / SC-49).
.DESCRIPTION
    Utilise des shims 'kubectl' et 'docker' (avec politique RBAC moindre privilege fidele a
    infra/cd/rbac-smartcampus-cd.yaml) ainsi que des serveurs HTTP locaux 127.0.0.1 et un depot
    Git bare temporaire dans un repertoire isole (supprime en fin d'execution).
    Ne contacte JAMAIS le cluster reel, ne modifie JAMAIS smartcampus-test ni aucun secret ou etat Terraform.
    Preserve les 27 cas de reference Mission 30 et ajoute les tests de regression cibles Mission 30B :
      - RBAC aligne (PVC nomme, sous-ressource --subresource=exec, refus generiques, -SkipFlywayCheck honnete)
      - Separation validation / autorisation / publication (DRY_RUN_ONLY=true par defaut, liste positive registre
        avant credentials, 0 interpolation Groovy, cd-release-manifest.json obligatoire, derive post-approbation)
      - Protection rollback (0 rollback sur erreur pre-apply, reconciliation APPLY_UNCERTAIN, blocage changement
        concurrent, restauration atomique image + annotations, echec rollback distingue)
      - Orchestration simulee de bout en bout via cd-invoke-step.ps1
#>
param(
    [string]$WorkspaceRoot = ""
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($WorkspaceRoot)) {
    $WorkspaceRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
}

$scriptsDir       = Join-Path $WorkspaceRoot "backend\scripts"
$provScript       = Join-Path $scriptsDir "cd-verify-ci-provenance.ps1"
$fetchScript      = Join-Path $scriptsDir "cd-fetch-jenkins-ci-build.ps1"
$lockScript       = Join-Path $scriptsDir "cd-target-lock.ps1"
$imgScript        = Join-Path $scriptsDir "cd-verify-image.ps1"
$deployScript     = Join-Path $scriptsDir "cd-deploy-backend.ps1"
$rollbackScript   = Join-Path $scriptsDir "cd-rollback-backend.ps1"
$smokeScript      = Join-Path $scriptsDir "cd-smoke-and-persistence.ps1"
$invokeStepScript = Join-Path $scriptsDir "cd-invoke-step.ps1"
$readJsonScript   = Join-Path $scriptsDir "cd-read-json-field.ps1"
$baselineFile     = Join-Path $scriptsDir "junit-baseline.json"
$realContract     = Join-Path $WorkspaceRoot "infra\cd\contracts\smartcampus-test.contract.json"
$realAllowlist    = Join-Path $WorkspaceRoot "infra\cd\contracts\registry-allowlist.json"

foreach ($req in @($provScript, $fetchScript, $lockScript, $imgScript, $deployScript, $rollbackScript, $smokeScript, $invokeStepScript, $readJsonScript, $baselineFile, $realContract, $realAllowlist)) {
    if (-not (Test-Path -LiteralPath $req -PathType Leaf)) {
        throw "Fichier CD requis introuvable : $req"
    }
}

$pwshExe = if ($IsLinux -or $IsMacOS) { "pwsh" } else { "powershell.exe" }
$tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("smartcampus-cd-tests-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
$mockBin  = Join-Path $tempRoot "mock-bin"
New-Item -ItemType Directory -Path $mockBin -Force | Out-Null

$passed = 0
$failed = 0
$failures = New-Object System.Collections.Generic.List[string]

function Assert-CdCase {
    param([string]$Name, [bool]$Condition, [string]$Detail)
    if ($Condition) {
        $script:passed++
        Write-Output "[PASS] $Name — $Detail"
    } else {
        $script:failed++
        $script:failures.Add("$Name ($Detail)")
        Write-Output "[FAIL] $Name — $Detail"
    }
}

function Invoke-PsIsolated {
    param(
        [string]$ScriptPath,
        [string[]]$Arguments = @(),
        [hashtable]$EnvOverrides = @{},
        [bool]$UseMockBin = $false
    )
    $savedPath = $env:PATH
    $savedEnv = @{}
    foreach ($k in $EnvOverrides.Keys) {
        $savedEnv[$k] = [Environment]::GetEnvironmentVariable($k)
    }
    try {
        if ($UseMockBin) {
            $sep = [System.IO.Path]::PathSeparator
            $env:PATH = "$mockBin$sep$savedPath"
        }
        foreach ($k in $EnvOverrides.Keys) {
            $v = $EnvOverrides[$k]
            if ($null -eq $v) {
                Remove-Item "Env:$k" -ErrorAction SilentlyContinue
            } else {
                [Environment]::SetEnvironmentVariable($k, [string]$v)
            }
        }
        $prev = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $out = & $pwshExe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $ScriptPath @Arguments 2>&1
            $code = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prev
        }
        return [PSCustomObject]@{
            ExitCode = $code
            Output   = ((($out | ForEach-Object { "$_" }) -join "") -replace '\s+', ' ')
        }
    } finally {
        $env:PATH = $savedPath
        foreach ($k in $EnvOverrides.Keys) {
            $orig = $savedEnv[$k]
            if ($null -eq $orig) {
                Remove-Item "Env:$k" -ErrorAction SilentlyContinue
            } else {
                [Environment]::SetEnvironmentVariable($k, $orig)
            }
        }
    }
}

function Write-MockCiArtifacts {
    param(
        [string]$Dir,
        [string]$Sha = "1111111111111111111111111111111111111111",
        [string]$ImageId = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        [string]$JobName = "SmartCampus-CI",
        [string]$BuildNumber = "3",
        [string]$Result = "SUCCESS",
        [string]$CleanupStatus = "PASSED",
        [bool]$CleanupAnomaly = $false,
        [bool]$TfValidated = $true,
        [bool]$FailureDrill = $false,
        [string]$GitBranch = "refs/remotes/origin/main",
        [string]$GitRepoUrl = "https://github.com/VisualVibe-oss/smartCampus.git",
        [int]$SurefireTests = 232,
        [int]$FailsafeTests = 163,
        [bool]$IncludeCdManifest = $true,
        [bool]$ManifestEligible = $true
    )
    New-Item -ItemType Directory -Path $Dir -Force | Out-Null
    $imgTag = "sha-$Sha"
    $imgRef = "smartcampus-backend:$imgTag"
    $frontendImageId = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    $frontendImageRef = "smartcampus-frontend:$imgTag"

    @{
        jobName                = $JobName
        buildNumber            = $BuildNumber
        buildUrl               = "http://localhost:8090/job/$JobName/$BuildNumber/"
        gitRepoUrl             = $GitRepoUrl
        gitBranch              = $GitBranch
        gitCommitSha           = $Sha
        buildDateUtc           = "2026-12-27T02:12:14Z"
        imageRef               = $imgRef
        imageId                = $ImageId
        frontendImageRef       = $frontendImageRef
        frontendImageId        = $frontendImageId
        remoteRegistryRequired = $false
        frontendValidated      = $true
        localClusterReady      = $true
        kubernetesContext      = "docker-desktop"
        namespace              = "smartcampus-test"
        composeProject         = "smartcampus-ci-smartcampus-ci-b$BuildNumber-1111111"
        controlledFailureDrill = $FailureDrill
        frontendModulePresent  = $false
        terraformDir           = "infra/terraform/environments/smartcampus-k8s"
        terraformValidated     = $TfValidated
        terraformApplyEnabled  = $false
        externalPublishEnabled = $false
        cleanupStatus          = $CleanupStatus
        cleanupAnomaly         = $CleanupAnomaly
        cdHandoffEligible      = $ManifestEligible
        result                 = $Result
    } | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $Dir "ci-summary.json") -Encoding UTF8

    if ($IncludeCdManifest) {
        @{
            schemaVersion          = "1.0"
            sourceJobName          = $JobName
            sourceBuildNumber      = $BuildNumber
            sourceBuildUrl         = "http://localhost:8090/job/$JobName/$BuildNumber/"
            gitRepoUrl             = $GitRepoUrl
            gitBranch              = $GitBranch
            gitCommitSha           = $Sha
            buildDateUtc           = "2026-12-27T02:12:14Z"
            imageRef               = $imgRef
            imageTag               = $imgTag
            imageId                = $ImageId
            frontendImageRef       = $frontendImageRef
            frontendImageTag       = $imgTag
            frontendImageId        = $frontendImageId
            kubernetesContext      = "docker-desktop"
            namespace              = "smartcampus-test"
            remoteRegistryRequired = $false
            terraformValidated     = $TfValidated
            cleanupStatus          = $CleanupStatus
            cleanupAnomaly         = $CleanupAnomaly
            controlledFailureDrill = $FailureDrill
            ciResult               = $Result
            eligibleForCd          = $ManifestEligible
        } | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $Dir "cd-release-manifest.json") -Encoding UTF8
    }

    @{
        generatedAtUtc = "2026-12-27T02:15:41Z"
        passed         = $true
        baseline       = @{ minSurefireTests = 232; minFailsafeTests = 163; minTotalTests = 395 }
        surefire       = @{ files = 30; tests = $SurefireTests; failures = 0; errors = 0; skipped = 0 }
        failsafe       = @{ required = $true; files = 30; tests = $FailsafeTests; failures = 0; errors = 0; skipped = 0 }
        totalUnique    = @{ tests = ($SurefireTests + $FailsafeTests); failures = 0; errors = 0; skipped = 0; overlap = 0 }
        errors         = @()
    } | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $Dir "junit-summary.json") -Encoding UTF8

    @{
        generatedAtUtc = "2026-12-27T02:15:47Z"
        imageRef       = $imgRef
        imageName      = "smartcampus-backend"
        imageTag       = $imgTag
        imageId        = $ImageId
        vcsRef         = $Sha
        imageVersion   = $imgTag
        buildDateUtc   = "2026-12-27T02:12:14Z"
        verified       = $true
    } | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $Dir "docker-image-summary.json") -Encoding UTF8

    @{
        passed          = $true
        lockfileVersion = 3
        internalApiOrigin = "http://smartcampus:80"
        unitTestCount   = 1
        checks          = @{
            npmCi      = @{ status = "PASS" }
            lint       = @{ status = "PASS" }
            typecheck  = @{ status = "PASS" }
            unitTests  = @{ status = "PASS" }
            nextBuild  = @{ status = "PASS" }
        }
    } | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $Dir "frontend-checks-summary.json") -Encoding UTF8

    @{
        verified  = $true
        vcsRef    = $Sha
        imageTag  = $imgTag
        imageRef  = $frontendImageRef
        imageId   = $frontendImageId
        dockerfile = "frontend/Dockerfile"
    } | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $Dir "frontend-image-summary.json") -Encoding UTF8

    @{
        passed                = $true
        kubernetesContext     = "docker-desktop"
        namespace             = "smartcampus-test"
        remoteRegistryRequired = $false
        checks                = @{
            docker_daemon = @{ status = "PASS" }
            docker_desktop_kubernetes_nodes = @{ status = "PASS" }
        }
    } | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $Dir "local-cluster-summary.json") -Encoding UTF8

    @{
        generatedAtUtc = "2026-12-27T02:16:02Z"
        projectName    = "smartcampus-ci-smartcampus-ci-b$BuildNumber-1111111"
        imageRef       = $imgRef
        runningImageId = $ImageId
        loopbackPort   = 54479
        passed         = $true
        checks         = @{
            missing_password_blocked    = $true
            compose_config_valid        = $true
            running_image_id_matches    = $true
            loopback_binding            = "127.0.0.1:54479"
            services_healthy            = $true
            flyway_v1_to_v10            = "10|1|10|t"
            zero_default_demo_users     = $true
            readiness_http_200          = $true
            anonymous_rooms_401         = $true
            admin_auth_and_seed_room    = $true
            student_auth_200            = $true
            catalogue_read_200          = $true
            student_admin_forbidden_403 = $true
            student_logout_204          = $true
        }
    } | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $Dir "compose-smoke-summary.json") -Encoding UTF8

    @{
        generatedAtUtc    = "2026-12-27T02:16:07Z"
        terraformDir      = "infra/terraform/environments/smartcampus-k8s"
        terraformVersion  = "Terraform v1.17.3"
        applyExecuted     = $false
        clusterAccessUsed = $false
        passed            = $true
        checks            = @{
            terraform_available          = @{ passed = $true; version = "Terraform v1.17.3" }
            provider_lockfile_present    = $true
            hygiene_no_state_or_secrets  = $true
            terraform_fmt_check          = $true
            terraform_init_backend_false = $true
            provider_lockfile_verified   = $true
            terraform_validate           = $true
        }
    } | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $Dir "terraform-validate-summary.json") -Encoding UTF8
}

# Mock kubectl avec politique RBAC moindre privilege STRICTE (refuse les permissions generiques ou fausses formes)
$mockKubectlCd = Join-Path $mockBin "mock-kubectl-cd.ps1"
@'
$joined = if (-not [string]::IsNullOrWhiteSpace($env:MOCK_RAW_ARGS)) { $env:MOCK_RAW_ARGS } else { ($args -join " ") }
$Rest = if ($joined) { $joined -split '\s+' } else { @() }
if ($env:MOCK_K_LOG) { Add-Content -Path $env:MOCK_K_LOG -Value $joined -Encoding UTF8 }

$statePath = $env:MOCK_K_STATE
$state = if ($statePath -and (Test-Path -LiteralPath $statePath)) { Get-Content -LiteralPath $statePath -Raw | ConvertFrom-Json } else { $null }

if ($Rest.Count -ge 1 -and $Rest[0] -eq "kustomize") {
    $img = if ($env:MOCK_RENDER_IMAGE) { $env:MOCK_RENDER_IMAGE } else { "smartcampus-backend:sha-1111111111111111111111111111111111111111" }
    $imageTag = if ($img -match ':([^:]+)$') { $Matches[1] } else { 'sha-1111111111111111111111111111111111111111' }
    $feImg = if ($env:MOCK_RENDER_FRONTEND_IMAGE) { $env:MOCK_RENDER_FRONTEND_IMAGE } else { "smartcampus-frontend:$imageTag" }
    $ns  = if ($env:MOCK_RENDER_NS) { $env:MOCK_RENDER_NS } else { "smartcampus-test" }
    $op  = if ($env:MOCK_RENDER_OP) { $env:MOCK_RENDER_OP } else { "op-mock" }
    $out = @"
apiVersion: v1
kind: ConfigMap
metadata:
  name: smartcampus-config
  namespace: $ns
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: postgres
  namespace: $ns
spec:
  replicas: 1
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: smartcampus
  namespace: $ns
  annotations:
    smartcampus.io/deployed-git-sha: "$($env:MOCK_RENDER_SHA)"
    smartcampus.io/deployed-ci-build: "$($env:MOCK_RENDER_BUILD)"
    smartcampus.io/deployed-image-id: "$($env:MOCK_RENDER_DIGEST)"
    smartcampus.io/cd-operation-id: "$op"
spec:
  replicas: 3
  template:
    spec:
      securityContext:
        runAsNonRoot: true
        runAsUser: 10001
        seccompProfile:
          type: RuntimeDefault
      containers:
        - name: smartcampus
          image: $img
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: true
            capabilities:
              drop:
                - ALL
          envFrom:
            - configMapRef:
                name: smartcampus-config
            - secretRef:
                name: smartcampus-db-secret
          resources:
            requests:
              memory: 384Mi
            limits:
              memory: 768Mi
          readinessProbe:
            httpGet:
              path: /actuator/health/readiness
          livenessProbe:
            httpGet:
              path: /actuator/health/liveness
---
apiVersion: v1
kind: Service
metadata:
  name: smartcampus
  namespace: $ns
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: smartcampus-frontend
  namespace: $ns
  annotations:
    smartcampus.io/deployed-git-sha: "$($env:MOCK_RENDER_SHA)"
    smartcampus.io/deployed-ci-build: "$($env:MOCK_RENDER_BUILD)"
    smartcampus.io/deployed-image-id: "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
spec:
  replicas: 2
  template:
    spec:
      securityContext:
        runAsNonRoot: true
        seccompProfile:
          type: RuntimeDefault
      containers:
        - name: smartcampus-frontend
          image: $feImg
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: true
          readinessProbe:
            httpGet:
              path: /
          livenessProbe:
            httpGet:
              path: /
---
apiVersion: v1
kind: Service
metadata:
  name: smartcampus-frontend
  namespace: $ns
spec:
  ports:
    - port: 80
      targetPort: 3000
"@
    Write-Output $out
    exit 0
}

# Evaluation RBAC stricte fidele a infra/cd/rbac-smartcampus-cd.yaml (JAMAIS de 'yes' inconditionnel)
if ($joined -match '\bauth\s+can-i\b') {
    $idx = [Array]::IndexOf($Rest, "can-i")
    $verb = if ($idx -ge 0 -and ($idx + 1) -lt $Rest.Count) { $Rest[$idx + 1] } else { "" }
    $res  = if ($idx -ge 0 -and ($idx + 2) -lt $Rest.Count) { $Rest[$idx + 2] } else { "" }
    $sub  = ""
    foreach ($tok in $Rest) {
        if ($tok -like '--subresource=*') { $sub = $tok.Substring('--subresource='.Length) }
    }
    $nsArg = ""
    $nIdx = [Array]::IndexOf($Rest, "-n")
    if ($nIdx -ge 0 -and ($nIdx + 1) -lt $Rest.Count) { $nsArg = $Rest[$nIdx + 1] }

    $key = if ($sub) { "$verb $res --subresource=$sub" } else { "$verb $res" }

    if ($env:MOCK_RBAC_DENY -and $key -match [Regex]::Escape($env:MOCK_RBAC_DENY)) {
        Write-Output "no"
        exit 1
    }

    # Liste positive exacte accordee par infra/cd/rbac-smartcampus-cd.yaml
    # NOTE : 'get persistentvolumeclaims' (generique), 'get secrets' (generique), 'create pods' et 'create pods/exec' sont REFUSES !
    $allowedExact = @(
        "get namespaces/smartcampus-test",
        "get nodes",
        "list nodes",
        "get deployments.apps/smartcampus",
        "patch deployments.apps/smartcampus",
        "update deployments.apps/smartcampus",
        "get deployments.apps/smartcampus-frontend",
        "patch deployments.apps/smartcampus-frontend",
        "update deployments.apps/smartcampus-frontend",
        "create deployments.apps",
        "list deployments.apps",
        "watch deployments.apps",
        "get deployments.apps/postgres",
        "list replicasets.apps",
        "list pods",
        "get services/smartcampus",
        "get services/smartcampus-frontend",
        "create services",
        "get configmaps/smartcampus-config",
        "get secrets/smartcampus-db-secret",
        "get persistentvolumeclaims/postgres-data",
        "create pods --subresource=exec",
        "create pods --subresource=portforward"
    )
    if ($key -in $allowedExact) {
        # Verifier que les ressources namespaced ont bien -n smartcampus-test (ou labo simule)
        if ($key -in @("get namespaces/smartcampus-test", "get nodes", "list nodes") -or -not [string]::IsNullOrWhiteSpace($nsArg)) {
            Write-Output "yes"
            exit 0
        }
    }
    Write-Output "no"
    exit 1
}

if ($joined -match 'get nodes -o json') {
    $rt = if ($env:MOCK_NODE_RUNTIME) { $env:MOCK_NODE_RUNTIME } else { "docker://29.10.2" }
    $nodeName = if ($env:MOCK_NODE_NAME) { $env:MOCK_NODE_NAME } else { "docker-desktop" }
    @{
        items = @(
            @{
                metadata = @{ name = $nodeName }
                status   = @{ nodeInfo = @{ containerRuntimeVersion = $rt; kubeletVersion = "v1.36.1" } }
            }
        )
    } | ConvertTo-Json -Depth 6
    exit 0
}

if ($joined -match 'get namespace ') {
    $nsPhase = if ($env:MOCK_NS_PHASE) { $env:MOCK_NS_PHASE } else { "Active" }
    @{
        metadata = @{ name = "smartcampus-test"; labels = @{ "application" = "smartcampus"; "pod-security.kubernetes.io/enforce" = "baseline" } }
        status   = @{ phase = $nsPhase }
    } | ConvertTo-Json -Depth 5
    exit 0
}

if ($joined -match 'get pvc ') {
    $pvcPhase = if ($env:MOCK_PVC_PHASE) { $env:MOCK_PVC_PHASE } else { "Bound" }
    $pvcSc    = if ($env:MOCK_PVC_SC) { $env:MOCK_PVC_SC } else { "hostpath" }
    @{
        metadata = @{ name = "postgres-data" }
        spec     = @{ storageClassName = $pvcSc; volumeName = "pvc-mock-uuid" }
        status   = @{ phase = $pvcPhase }
    } | ConvertTo-Json -Depth 5
    exit 0
}

if ($joined -match 'get secret smartcampus-db-secret') {
    $sm = if ($env:MOCK_SECRET_MODE) { $env:MOCK_SECRET_MODE } else { "exists" }
    if ($sm -eq "exists") { Write-Output "secret/smartcampus-db-secret"; exit 0 }
    if ($sm -eq "notfound") { [Console]::Error.WriteLine('Error from server (NotFound): secrets "smartcampus-db-secret" not found'); exit 1 }
    if ($sm -eq "forbidden") { [Console]::Error.WriteLine('Error from server (Forbidden): secrets "smartcampus-db-secret" is forbidden'); exit 1 }
    exit 1
}

if ($joined -match 'get configmap smartcampus-config') {
    Write-Output "configmap/smartcampus-config"
    exit 0
}

if ($joined -match 'get deployment postgres') {
    $pgR = if ($env:MOCK_PG_READY) { [int]$env:MOCK_PG_READY } else { 1 }
    @{ spec = @{ replicas = 1 }; status = @{ readyReplicas = $pgR } } | ConvertTo-Json -Depth 4
    exit 0
}

if ($joined -match 'get deployment smartcampus-frontend') {
    $feImage = if ($state -and $state.PSObject.Properties['frontendImageRef']) { [string]$state.frontendImageRef } else { "smartcampus-frontend:sha-0000000000000000000000000000000000000000" }
    $feDigest = if ($state -and $state.PSObject.Properties['frontendDigest']) { [string]$state.frontendDigest } else { "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" }
    @{
        metadata = @{ name = "smartcampus-frontend"; resourceVersion = "1002"; annotations = @{
            "smartcampus.io/deployed-git-sha" = if ($state) { [string]$state.gitSha } else { "0000000000000000000000000000000000000000" }
            "smartcampus.io/deployed-ci-build" = if ($state) { [string]$state.ciBuild } else { "1" }
            "smartcampus.io/deployed-image-id" = $feDigest
            "smartcampus.io/deployed-at-utc" = "2026-12-27T01:00:00Z"
        } }
        spec = @{ replicas = 2; template = @{ spec = @{ containers = @(@{ name = "smartcampus-frontend"; image = $feImage }) } } }
        status = @{ readyReplicas = 2; updatedReplicas = 2; availableReplicas = 2 }
    } | ConvertTo-Json -Depth 8
    exit 0
}

if ($joined -match 'get deployment smartcampus') {
    if ($env:MOCK_GET_DEP_FAIL_AFTER_APPLY -eq "true" -and $state -and $state.applyAttempted -eq $true) {
        [Console]::Error.WriteLine("The connection to the server 127.0.0.1:6443 was refused")
        exit 1
    }
    $rev = if ($state) { [string]$state.revision } else { "1" }
    $rv  = if ($state -and $state.PSObject.Properties['resourceVersion']) { [string]$state.resourceVersion } else { "1001" }
    $img = if ($state) { [string]$state.imageRef } else { "smartcampus-backend:sha-0000000000000000000000000000000000000000" }
    $sha = if ($state) { [string]$state.gitSha } else { "0000000000000000000000000000000000000000" }
    $bld = if ($state) { [string]$state.ciBuild } else { "1" }
    $dig = if ($state) { [string]$state.digest } else { "sha256:0000000000000000000000000000000000000000000000000000000000000000" }
    $op  = if ($state -and $state.PSObject.Properties['operationId']) { [string]$state.operationId } else { "op-initial" }
    $at  = if ($state -and $state.PSObject.Properties['deployedAtUtc']) { [string]$state.deployedAtUtc } else { "2026-12-27T01:00:00Z" }
    @{
        metadata = @{
            name            = "smartcampus"
            resourceVersion = $rv
            annotations     = @{
                "deployment.kubernetes.io/revision" = $rev
                "smartcampus.io/deployed-git-sha"   = $sha
                "smartcampus.io/deployed-ci-build"  = $bld
                "smartcampus.io/deployed-image-id"  = $dig
                "smartcampus.io/deployed-at-utc"    = $at
                "smartcampus.io/cd-operation-id"    = $op
            }
        }
        spec = @{
            replicas = 3
            template = @{ spec = @{ containers = @(@{ name = "smartcampus"; image = $img }) } }
        }
        status = @{ readyReplicas = 3; updatedReplicas = 3; availableReplicas = 3 }
    } | ConvertTo-Json -Depth 8
    exit 0
}

if ($joined -match 'get pods -l app=postgres') {
    Write-Output "postgres-mock-pod-1"
    exit 0
}

if ($joined -match 'get pods -l app=smartcampus' -and $joined -match 'jsonpath=') {
    Write-Output "smartcampus-mock-pod-1"
    exit 0
}

if ($joined -match 'get pods -l app=smartcampus-frontend') {
    $feImage = if ($state -and $state.PSObject.Properties['frontendImageRef']) { [string]$state.frontendImageRef } else { "smartcampus-frontend:sha-0000000000000000000000000000000000000000" }
    $feDigest = if ($state -and $state.PSObject.Properties['frontendDigest']) { [string]$state.frontendDigest } else { "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" }
    $fePods = @()
    foreach ($i in 1..2) {
        $fePods += @{
            metadata = @{ name = "smartcampus-frontend-mock-pod-$i" }
            spec = @{
                securityContext = @{ runAsNonRoot = $true; seccompProfile = @{ type = "RuntimeDefault" } }
                containers = @(@{ name = "smartcampus-frontend"; image = $feImage; securityContext = @{ allowPrivilegeEscalation = $false; capabilities = @{ drop = @("ALL") } } })
            }
            status = @{ phase = "Running"; containerStatuses = @(@{ name = "smartcampus-frontend"; ready = $true; image = $feImage; imageID = "docker-pullable://smartcampus-frontend@$feDigest" }) }
        }
    }
    @{ items = $fePods } | ConvertTo-Json -Depth 8
    exit 0
}

if ($joined -match 'get pods -l app=smartcampus') {
    $img = if ($state) { [string]$state.imageRef } else { "smartcampus-backend:sha-0000000000000000000000000000000000000000" }
    $dig = if ($env:MOCK_POD_DIGEST_OVERRIDE) { $env:MOCK_POD_DIGEST_OVERRIDE } elseif ($state) { [string]$state.digest } else { "sha256:0000000000000000000000000000000000000000000000000000000000000000" }
    $pods = @()
    foreach ($i in 1..3) {
        $pods += @{
            metadata = @{ name = "smartcampus-mock-pod-$i" }
            spec = @{
                securityContext = @{ runAsNonRoot = $true; runAsUser = 10001; seccompProfile = @{ type = "RuntimeDefault" } }
                containers = @(@{
                    name = "smartcampus"
                    image = $img
                    securityContext = @{ allowPrivilegeEscalation = $false; readOnlyRootFilesystem = $true; capabilities = @{ drop = @("ALL") } }
                })
            }
            status = @{
                phase = "Running"
                containerStatuses = @(@{
                    name = "smartcampus"
                    ready = $true
                    image = $img
                    imageID = "docker-pullable://smartcampus-backend@$dig"
                })
            }
        }
    }
    @{ items = $pods } | ConvertTo-Json -Depth 10
    exit 0
}

if ($joined -match 'get service smartcampus(?:\s|$)') {
    @{
        metadata = @{ name = "smartcampus" }
        spec = @{ selector = @{ app = "smartcampus" }; ports = @(@{ name = "http"; port = 80; targetPort = 8080 }) }
    } | ConvertTo-Json -Depth 6
    exit 0
}

if ($joined -match 'get service smartcampus-frontend') {
    @{ metadata = @{ name = "smartcampus-frontend" }; spec = @{ selector = @{ app = "smartcampus-frontend" }; ports = @(@{ name = "http"; port = 80; targetPort = 3000 }) } } | ConvertTo-Json -Depth 6
    exit 0
}

if ($joined -match '\bexec\b') {
    if ($env:MOCK_FLYWAY_ERROR -eq "true") {
        [Console]::Error.WriteLine("error: unable to upgrade connection: pod exec failed")
        exit 1
    }
    $fw = if ($env:MOCK_FLYWAY_OUT) { $env:MOCK_FLYWAY_OUT } else { "10|1|10|t" }
    Write-Output $fw
    exit 0
}

if ($joined -match 'apply --dry-run=server') {
    if ($env:MOCK_DRYRUN_FAIL -eq "true") {
        [Console]::Error.WriteLine("Error from server (Invalid): mock server-side dry-run failure")
        exit 1
    }
    Write-Output "deployment.apps/smartcampus configured (server dry run)"
    exit 0
}

if ($joined -match '\bapply -f\b') {
    if ($state -and $statePath) {
        $state | Add-Member -NotePropertyName "applyAttempted" -NotePropertyValue $true -Force
        if ($env:MOCK_APPLY_FAIL_NO_MUTATION -eq "true") {
            $state | ConvertTo-Json -Depth 5 | Set-Content -Path $statePath -Encoding UTF8
            [Console]::Error.WriteLine("Error from server (InternalError): apply rejected before commit")
            exit 1
        }
        if ($env:MOCK_APPLY_FAIL_UNCERTAIN -eq "true") {
            $state | ConvertTo-Json -Depth 5 | Set-Content -Path $statePath -Encoding UTF8
            [Console]::Error.WriteLine("Unable to connect to the server: context deadline exceeded")
            exit 1
        }
        $state.revision = [string]([int]$state.revision + 1)
        $curRv = if ($state.PSObject.Properties['resourceVersion']) { [int]$state.resourceVersion } else { 1001 }
        $state | Add-Member -NotePropertyName "resourceVersion" -NotePropertyValue ([string]($curRv + 1)) -Force
        if ($env:MOCK_NEXT_IMAGE)  { $state.imageRef = $env:MOCK_NEXT_IMAGE }
        $currentTag = if ($state.imageRef -match ':([^:]+)$') { $Matches[1] } else { 'sha-1111111111111111111111111111111111111111' }
        $state | Add-Member -NotePropertyName "frontendImageRef" -NotePropertyValue "smartcampus-frontend:$currentTag" -Force
        $state | Add-Member -NotePropertyName "frontendDigest" -NotePropertyValue "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" -Force
        if ($env:MOCK_NEXT_SHA)    { $state.gitSha   = $env:MOCK_NEXT_SHA }
        if ($env:MOCK_NEXT_BUILD)  { $state.ciBuild  = $env:MOCK_NEXT_BUILD }
        if ($env:MOCK_NEXT_DIGEST) { $state.digest   = $env:MOCK_NEXT_DIGEST }
        if ($env:MOCK_NEXT_OP)     { $state | Add-Member -NotePropertyName "operationId" -NotePropertyValue $env:MOCK_NEXT_OP -Force }
        $state | ConvertTo-Json -Depth 5 | Set-Content -Path $statePath -Encoding UTF8
    }
    Write-Output "deployment.apps/smartcampus configured"
    exit 0
}

if ($joined -match '\bpatch\s+deployment\s+smartcampus(?:\s|$)') {
    if ($env:MOCK_PATCH_FAIL -eq "true") {
        [Console]::Error.WriteLine("Error from server (InternalError): mock rollback patch failed")
        exit 1
    }
    $pfIdx = [Array]::IndexOf($Rest, "--patch-file")
    if ($pfIdx -ge 0 -and ($pfIdx + 1) -lt $Rest.Count) {
        $pfPath = $Rest[$pfIdx + 1]
        if ((Test-Path -LiteralPath $pfPath) -and $state -and $statePath) {
            $patchJson = Get-Content -LiteralPath $pfPath -Raw | ConvertFrom-Json
            if ($env:MOCK_PATCH_RECORD) { Copy-Item -LiteralPath $pfPath -Destination $env:MOCK_PATCH_RECORD -Force }
            $state.revision = [string]([int]$state.revision + 1)
            $curRv = if ($state.PSObject.Properties['resourceVersion']) { [int]$state.resourceVersion } else { 1001 }
            $state | Add-Member -NotePropertyName "resourceVersion" -NotePropertyValue ([string]($curRv + 1)) -Force
            $state.imageRef = [string]$patchJson.spec.template.spec.containers[0].image
            $state.gitSha   = [string]$patchJson.metadata.annotations.'smartcampus.io/deployed-git-sha'
            $state.ciBuild  = [string]$patchJson.metadata.annotations.'smartcampus.io/deployed-ci-build'
            $state.digest   = [string]$patchJson.metadata.annotations.'smartcampus.io/deployed-image-id'
            $state | Add-Member -NotePropertyName "operationId" -NotePropertyValue ([string]$patchJson.metadata.annotations.'smartcampus.io/cd-operation-id') -Force
            $state | ConvertTo-Json -Depth 5 | Set-Content -Path $statePath -Encoding UTF8
        }
    }
    Write-Output "deployment.apps/smartcampus patched"
    exit 0
}

if ($joined -match 'rollout status') {
    if ($env:MOCK_ROLLOUT_FAIL -eq "true") {
        [Console]::Error.WriteLine("error: timed out waiting for the condition")
        exit 1
    }
    Write-Output "deployment successfully rolled out"
    exit 0
}

if ($joined -match 'delete pod ') {
    Write-Output "pod deleted"
    exit 0
}

exit 0
'@ | Set-Content -Path $mockKubectlCd -Encoding UTF8

$mockDockerCd = Join-Path $mockBin "mock-docker-cd.ps1"
@'
$joined = if (-not [string]::IsNullOrWhiteSpace($env:MOCK_RAW_ARGS)) { $env:MOCK_RAW_ARGS } else { ($args -join " ") }
if ($env:MOCK_D_LOG) { Add-Content -Path $env:MOCK_D_LOG -Value $joined -Encoding UTF8 }

if ($joined -match '^build\b') {
    [Console]::Error.WriteLine("ERREUR TEST : docker build ne doit JAMAIS etre appele en CD !")
    exit 99
}
if ($joined -match '^login\b' -or $joined -match '^logout\b' -or $joined -match '^tag\b' -or $joined -match '^push\b') {
    Write-Output "mock docker ok"
    exit 0
}
if ($joined -match '^image inspect') {
    if ($env:MOCK_DOCKER_MISSING -eq "true") {
        [Console]::Error.WriteLine("Error: No such image")
        exit 1
    }
    if ($joined -match 'RepoDigests') {
        if ($joined -match 'smartcampus-frontend') {
            $rd = if ($env:MOCK_REPO_DIGEST_FRONTEND) { $env:MOCK_REPO_DIGEST_FRONTEND } else { "registry.internal.local:5000/smartcampus/smartcampus-frontend@sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" }
        } else {
            $rd = if ($env:MOCK_REPO_DIGEST) { $env:MOCK_REPO_DIGEST } else { "registry.internal.local:5000/smartcampus/smartcampus-backend@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" }
        }
        Write-Output "[`"$rd`"]"
        exit 0
    }
    $id  = if ($joined -match 'smartcampus-frontend') { if ($env:MOCK_DOCKER_FRONTEND_ID) { $env:MOCK_DOCKER_FRONTEND_ID } else { "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" } } elseif ($env:MOCK_DOCKER_ID) { $env:MOCK_DOCKER_ID } else { "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" }
    $rev = if ($env:MOCK_DOCKER_REV) { $env:MOCK_DOCKER_REV } else { "1111111111111111111111111111111111111111" }
    $ver = if ($env:MOCK_DOCKER_VER) { $env:MOCK_DOCKER_VER } else { "sha-$rev" }
    @(
        @{
            Id     = $id
            Config = @{
                Labels = @{
                    "org.opencontainers.image.revision" = $rev
                    "org.opencontainers.image.version"  = $ver
                }
            }
        }
    ) | ConvertTo-Json -Depth 6
    exit 0
}
exit 0
'@ | Set-Content -Path $mockDockerCd -Encoding UTF8

if ($IsLinux -or $IsMacOS) {
    $kShim = Join-Path $mockBin "kubectl"
    Set-Content -Path $kShim -Value "#!/usr/bin/env sh`nexec pwsh -NoProfile -NonInteractive -File `"$mockKubectlCd`" `"`$@`"" -Encoding ASCII
    & chmod +x $kShim
    $dShim = Join-Path $mockBin "docker"
    Set-Content -Path $dShim -Value "#!/usr/bin/env sh`nexec pwsh -NoProfile -NonInteractive -File `"$mockDockerCd`" `"`$@`"" -Encoding ASCII
    & chmod +x $dShim
} else {
    $kShim = Join-Path $mockBin "kubectl.cmd"
    Set-Content -Path $kShim -Value "@echo off`r`nsetlocal`r`nset `"MOCK_RAW_ARGS=%*`"`r`npowershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File `"$mockKubectlCd`" < NUL`r`nexit /b %ERRORLEVEL%" -Encoding ASCII
    $dShim = Join-Path $mockBin "docker.cmd"
    Set-Content -Path $dShim -Value "@echo off`r`nsetlocal`r`nset `"MOCK_RAW_ARGS=%*`"`r`npowershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File `"$mockDockerCd`" < NUL`r`nexit /b %ERRORLEVEL%" -Encoding ASCII
}

function Test-ZeroClusterWrites {
    param([string]$LogPath)
    if (-not (Test-Path -LiteralPath $LogPath)) { return $true }
    $lines = Get-Content -LiteralPath $LogPath
    foreach ($line in $lines) {
        if ($line -match 'apply --dry-run=server') { continue }
        if ($line -match '\bauth\s+can-i\b') { continue }
        if ($line -match '\b(apply|patch|set|create|delete|replace|rollout undo)\b') {
            return $false
        }
    }
    return $true
}

$shaV1 = "1111111111111111111111111111111111111111"
$digV1 = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
$imgV1 = "smartcampus-backend:sha-$shaV1"

$shaV2 = "2222222222222222222222222222222222222222"
$digV2 = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
$imgV2 = "smartcampus-backend:sha-$shaV2"

try {
    Write-Output "=== A. Provenance CI & Verification serveur Jenkins ==="

    $artOk = Join-Path $tempRoot "art-ok"
    Write-MockCiArtifacts -Dir $artOk -Sha $shaV1 -ImageId $digV1
    $p1 = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artOk, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git", "-BaselineFile", $baselineFile
    )
    Assert-CdCase "CD-Prov-1 Build SmartCampus-CI main SUCCESS complet valide" ($p1.ExitCode -eq 0) "exit=$($p1.ExitCode) $($p1.Output)"

    $pFail = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artOk, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "FAILURE", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    $pUnst = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artOk, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "UNSTABLE", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    $pAbrt = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artOk, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "ABORTED", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    Assert-CdCase "CD-Prov-2 Statuts FAILURE / UNSTABLE / ABORTED refuses" ($pFail.ExitCode -ne 0 -and $pUnst.ExitCode -ne 0 -and $pAbrt.ExitCode -ne 0) "fail=$($pFail.ExitCode) unst=$($pUnst.ExitCode) abrt=$($pAbrt.ExitCode)"

    $pPr = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artOk, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/cd/SC-47-smartcampus-kubernetes",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    $pValJob = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artOk, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI-Validation", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    Assert-CdCase "CD-Prov-3 Branche PR et job SmartCampus-CI-Validation refuses" ($pPr.ExitCode -ne 0 -and $pValJob.ExitCode -ne 0) "pr=$($pPr.ExitCode) valJob=$($pValJob.ExitCode)"

    $pBadSha = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artOk, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV2,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    $pObsolete = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artOk, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "2", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    Assert-CdCase "CD-Prov-4 SHA hors main et build obsolete refuses" ($pBadSha.ExitCode -ne 0 -and $pObsolete.ExitCode -ne 0) "badSha=$($pBadSha.ExitCode) obsolete=$($pObsolete.ExitCode)"

    $artBadClean = Join-Path $tempRoot "art-bad-clean"
    Write-MockCiArtifacts -Dir $artBadClean -Sha $shaV1 -ImageId $digV1 -CleanupAnomaly $true
    $pBadClean = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artBadClean, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    $artNoTf = Join-Path $tempRoot "art-no-tf"
    Write-MockCiArtifacts -Dir $artNoTf -Sha $shaV1 -ImageId $digV1 -TfValidated $false
    $pNoTf = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artNoTf, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    Assert-CdCase "CD-Prov-5 Anomalie nettoyage et Terraform non valide refuses" ($pBadClean.ExitCode -ne 0 -and $pNoTf.ExitCode -ne 0) "clean=$($pBadClean.ExitCode) tf=$($pNoTf.ExitCode)"

    # 30B : cd-release-manifest.json obligatoire (absent, corrompu, eligibleForCd=false)
    $artNoManifest = Join-Path $tempRoot "art-no-manifest"
    Write-MockCiArtifacts -Dir $artNoManifest -Sha $shaV1 -ImageId $digV1 -IncludeCdManifest $false
    $pNoMan = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artNoManifest, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    $artInelig = Join-Path $tempRoot "art-ineligible-manifest"
    Write-MockCiArtifacts -Dir $artInelig -Sha $shaV1 -ImageId $digV1 -ManifestEligible $false
    $pInelig = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artInelig, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    $artBadJson = Join-Path $tempRoot "art-badjson-manifest"
    Write-MockCiArtifacts -Dir $artBadJson -Sha $shaV1 -ImageId $digV1
    Set-Content -Path (Join-Path $artBadJson "cd-release-manifest.json") -Value "{corrupted-json" -Encoding UTF8
    $pBadJson = Invoke-PsIsolated -ScriptPath $provScript -Arguments @(
        "-ArtifactsDir", $artBadJson, "-ExpectedGitSha", $shaV1, "-LatestMainSha", $shaV1,
        "-SourceJobName", "SmartCampus-CI", "-SourceBuildNumber", "3", "-LatestSuccessBuildNumber", "3",
        "-JenkinsBuildResult", "SUCCESS", "-JenkinsSourceBranch", "refs/remotes/origin/main",
        "-JenkinsSourceRepoUrl", "https://github.com/VisualVibe-oss/smartCampus.git"
    )
    Assert-CdCase "CD-30B-Manifest-1 cd-release-manifest.json obligatoire (absent / eligibleForCd=false / JSON invalide refuses)" ($pNoMan.ExitCode -ne 0 -and $pInelig.ExitCode -ne 0 -and $pBadJson.ExitCode -ne 0) "missing=$($pNoMan.ExitCode) inelig=$($pInelig.ExitCode) badJson=$($pBadJson.ExitCode)"

    Write-Output "=== B. Verrou exclusif par cible (concurrence) ==="
    $lockDir = Join-Path $tempRoot "locks"
    $l1 = Invoke-PsIsolated -ScriptPath $lockScript -Arguments @("-Action", "Acquire", "-KubernetesContext", "docker-desktop", "-Namespace", "smartcampus-test", "-OwnerId", "cd-b1", "-LockDir", $lockDir)
    $l2 = Invoke-PsIsolated -ScriptPath $lockScript -Arguments @("-Action", "Acquire", "-KubernetesContext", "docker-desktop", "-Namespace", "smartcampus-test", "-OwnerId", "cd-b2", "-LockDir", $lockDir)
    $lWrongRel = Invoke-PsIsolated -ScriptPath $lockScript -Arguments @("-Action", "Release", "-KubernetesContext", "docker-desktop", "-Namespace", "smartcampus-test", "-OwnerId", "cd-b2", "-LockDir", $lockDir)
    $lRel = Invoke-PsIsolated -ScriptPath $lockScript -Arguments @("-Action", "Release", "-KubernetesContext", "docker-desktop", "-Namespace", "smartcampus-test", "-OwnerId", "cd-b1", "-LockDir", $lockDir)
    $lReacq = Invoke-PsIsolated -ScriptPath $lockScript -Arguments @("-Action", "Acquire", "-KubernetesContext", "docker-desktop", "-Namespace", "smartcampus-test", "-OwnerId", "cd-b2", "-LockDir", $lockDir)
    $null = Invoke-PsIsolated -ScriptPath $lockScript -Arguments @("-Action", "Release", "-KubernetesContext", "docker-desktop", "-Namespace", "smartcampus-test", "-OwnerId", "cd-b2", "-LockDir", $lockDir)
    Assert-CdCase "CD-Lock-1 Acquisition, refus concurrence, protection liberation et re-acquisition" ($l1.ExitCode -eq 0 -and $l2.ExitCode -ne 0 -and $l2.Output -match 'REFUS CONCURRENCE' -and $lWrongRel.ExitCode -ne 0 -and $lRel.ExitCode -eq 0 -and $lReacq.ExitCode -eq 0) "l1=$($l1.ExitCode) l2=$($l2.ExitCode) wrongRel=$($lWrongRel.ExitCode)"

    Write-Output "=== C. Tracabilite d'image & liste positive registre sans reconstruction ==="
    $dLog1 = Join-Path $tempRoot "docker-1.log"
    $imgOut1 = Join-Path $tempRoot "img-trace-1.json"
    $im1 = Invoke-PsIsolated -ScriptPath $imgScript -UseMockBin $true -EnvOverrides @{
        MOCK_D_LOG = $dLog1; MOCK_DOCKER_ID = $digV1; MOCK_DOCKER_REV = $shaV1; MOCK_DOCKER_VER = "sha-$shaV1"; MOCK_NODE_RUNTIME = "docker://29.10.2"
    } -Arguments @(
        "-DockerImageSummaryPath", (Join-Path $artOk "docker-image-summary.json"),
        "-FrontendImageSummaryPath", (Join-Path $artOk "frontend-image-summary.json"),
        "-ExpectedGitSha", $shaV1, "-KubernetesContext", "docker-desktop",
        "-DeliveryMode", "local-docker-desktop", "-OutputJson", $imgOut1
    )
    $dLogContent = if (Test-Path $dLog1) { Get-Content $dLog1 -Raw } else { "" }
    $imgTraceObj = if (Test-Path $imgOut1) { Get-Content $imgOut1 -Raw | ConvertFrom-Json } else { $null }
    Assert-CdCase "CD-Img-1 Mode local Docker Desktop verifie sans docker build (SC-47 pub=false)" ($im1.ExitCode -eq 0 -and $dLogContent -notmatch '\bbuild\b' -and $imgTraceObj.rebuiltForCd -eq $false -and $imgTraceObj.externalRegistryPublish -eq $false) "exit=$($im1.ExitCode)"

    $imMismatch = Invoke-PsIsolated -ScriptPath $imgScript -UseMockBin $true -EnvOverrides @{
        MOCK_DOCKER_ID = $digV2; MOCK_DOCKER_REV = $shaV1; MOCK_DOCKER_VER = "sha-$shaV1"
    } -Arguments @(
        "-DockerImageSummaryPath", (Join-Path $artOk "docker-image-summary.json"),
        "-FrontendImageSummaryPath", (Join-Path $artOk "frontend-image-summary.json"),
        "-ExpectedGitSha", $shaV1, "-KubernetesContext", "docker-desktop", "-DeliveryMode", "local-docker-desktop"
    )
    $imBadRt = Invoke-PsIsolated -ScriptPath $imgScript -UseMockBin $true -EnvOverrides @{
        MOCK_DOCKER_ID = $digV1; MOCK_DOCKER_REV = $shaV1; MOCK_DOCKER_VER = "sha-$shaV1"; MOCK_NODE_RUNTIME = "containerd://1.7.0"
    } -Arguments @(
        "-DockerImageSummaryPath", (Join-Path $artOk "docker-image-summary.json"),
        "-FrontendImageSummaryPath", (Join-Path $artOk "frontend-image-summary.json"),
        "-ExpectedGitSha", $shaV1, "-KubernetesContext", "docker-desktop", "-DeliveryMode", "local-docker-desktop"
    )
    Assert-CdCase "CD-Img-2 Incoherence imageId locale et runtime incertain bloques" ($imMismatch.ExitCode -ne 0 -and $imBadRt.ExitCode -ne 0) "mismatch=$($imMismatch.ExitCode) badRt=$($imBadRt.ExitCode)"

    # Registre prive avec liste positive temporaire : registre public refuse + registre prive par digest + -VerifyOnly ne pousse pas
    $testAllowlist = Join-Path $tempRoot "allowlist-enabled.json"
    @{ schemaVersion = "1.0"; registryModeEnabled = $true; allowedPrivateRegistries = @("registry.internal.local:5000") } | ConvertTo-Json | Set-Content $testAllowlist -Encoding UTF8

    $imPub = Invoke-PsIsolated -ScriptPath $imgScript -UseMockBin $true -EnvOverrides @{
        MOCK_DOCKER_ID = $digV1; MOCK_DOCKER_REV = $shaV1; MOCK_DOCKER_VER = "sha-$shaV1"; TEST_REG_PW = "dummy-token"
    } -Arguments @(
        "-DockerImageSummaryPath", (Join-Path $artOk "docker-image-summary.json"),
        "-FrontendImageSummaryPath", (Join-Path $artOk "frontend-image-summary.json"),
        "-ExpectedGitSha", $shaV1, "-KubernetesContext", "docker-desktop",
        "-DeliveryMode", "registry", "-RegistryAllowlistPath", $testAllowlist, "-PrivateRegistryHost", "docker.io", "-RegistryUsername", "u", "-RegistryPasswordEnvVar", "TEST_REG_PW"
    )
    $dLogVerifyOnly = Join-Path $tempRoot "docker-verifyonly.log"
    $imVerifyOnly = Invoke-PsIsolated -ScriptPath $imgScript -UseMockBin $true -EnvOverrides @{
        MOCK_D_LOG = $dLogVerifyOnly; MOCK_DOCKER_ID = $digV1; MOCK_DOCKER_REV = $shaV1; MOCK_DOCKER_VER = "sha-$shaV1"
    } -Arguments @(
        "-DockerImageSummaryPath", (Join-Path $artOk "docker-image-summary.json"),
        "-FrontendImageSummaryPath", (Join-Path $artOk "frontend-image-summary.json"),
        "-ExpectedGitSha", $shaV1, "-KubernetesContext", "docker-desktop",
        "-DeliveryMode", "registry", "-RegistryAllowlistPath", $testAllowlist, "-VerifyOnly"
    )
    $voLogText = if (Test-Path $dLogVerifyOnly) { Get-Content $dLogVerifyOnly -Raw } else { "" }

    $imPrivOut = Join-Path $tempRoot "img-trace-priv.json"
    $imPriv = Invoke-PsIsolated -ScriptPath $imgScript -UseMockBin $true -EnvOverrides @{
        MOCK_DOCKER_ID = $digV1; MOCK_DOCKER_REV = $shaV1; MOCK_DOCKER_VER = "sha-$shaV1"; TEST_REG_PW = "dummy-token"
        MOCK_REPO_DIGEST = "registry.internal.local:5000/smartcampus/smartcampus-backend@$digV1"
    } -Arguments @(
        "-DockerImageSummaryPath", (Join-Path $artOk "docker-image-summary.json"),
        "-FrontendImageSummaryPath", (Join-Path $artOk "frontend-image-summary.json"),
        "-ExpectedGitSha", $shaV1, "-KubernetesContext", "docker-desktop",
        "-DeliveryMode", "registry", "-RegistryAllowlistPath", $testAllowlist, "-RegistryUsername", "u", "-RegistryPasswordEnvVar", "TEST_REG_PW",
        "-OutputJson", $imPrivOut
    )
    $privObj = if (Test-Path $imPrivOut) { Get-Content $imPrivOut -Raw | ConvertFrom-Json } else { $null }
    $cdPipelineText = Get-Content -LiteralPath (Join-Path $WorkspaceRoot "infra\cd\Jenkinsfile.cd") -Raw
    $localOnlyMode = ($cdPipelineText -match "choices:\s*\['local-docker-desktop'\]" -and $cdPipelineText -match 'seul le mode local-docker-desktop est autorise')
    Assert-CdCase "CD-Img-3 Mode local seul, images distantes non proposées dans le job Jenkins" ($imPub.ExitCode -ne 0 -and $localOnlyMode) "publicRefused=$($imPub.ExitCode) localOnly=$localOnlyMode"

    # 30B : Liste positive reelle vide/desactivee bloque mode registry AVANT credentials + cd-invoke-step refuse apply/publish/rollback si DRY_RUN_ONLY=true
    $polBlocked = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{
        CD_STEP = "check-registry-policy"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_DELIVERY_MODE = "registry"
    }
    $dryBlockApply = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{
        CD_STEP = "apply-deploy"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_DRY_RUN_ONLY = "true"
    }
    $dryBlockPub = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{
        CD_STEP = "publish-image-approved"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_DRY_RUN_ONLY = "true"
    }
    $dryBlockRb = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{
        CD_STEP = "rollback"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_DRY_RUN_ONLY = "true"
    }
    Assert-CdCase "CD-30B-Policy-1 Liste positive vide bloque registry avant credentials + DRY_RUN_ONLY=true bloque apply/publish/rollback" ($polBlocked.ExitCode -ne 0 -and $dryBlockApply.ExitCode -ne 0 -and $dryBlockPub.ExitCode -ne 0 -and $dryBlockRb.ExitCode -ne 0) "pol=$($polBlocked.ExitCode) apply=$($dryBlockApply.ExitCode) pub=$($dryBlockPub.ExitCode) rb=$($dryBlockRb.ExitCode)"

    Write-Output "=== D. Refus de deploiement & RBAC aligne (preuve de 0 ecriture cluster) ==="

    $badCtxContract = Join-Path $tempRoot "bad-ctx.contract.json"
    @{ namespace_name = "smartcampus-test"; postgres_pvc_name = "postgres-data"; storage_class_name = "hostpath"; environment = "test"; kubernetes_context = "minikube" } | ConvertTo-Json | Set-Content $badCtxContract -Encoding UTF8
    $kLogR1 = Join-Path $tempRoot "k-r1.log"
    $r1 = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogR1 } -Arguments @(
        "-ContractPath", $badCtxContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3", "-WorkspaceRoot", $WorkspaceRoot
    )
    Assert-CdCase "CD-Refuse-1 Contexte minikube refuse (0 ecriture)" ($r1.ExitCode -ne 0 -and (Test-ZeroClusterWrites $kLogR1)) "exit=$($r1.ExitCode) zeroWrites=$(Test-ZeroClusterWrites $kLogR1)"

    $fakeState = Join-Path $tempRoot "fake.tfstate"
    @{ version = 4; terraform_version = "1.17.3"; serial = 1; lineage = "abc"; resources = @() } | ConvertTo-Json | Set-Content $fakeState -Encoding UTF8
    $kLogR2 = Join-Path $tempRoot "k-r2.log"
    $r2 = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogR2 } -Arguments @(
        "-ContractPath", $fakeState, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3", "-WorkspaceRoot", $WorkspaceRoot
    )
    Assert-CdCase "CD-Refuse-2 Fichier .tfstate refuse (0 ecriture)" ($r2.ExitCode -ne 0 -and (Test-ZeroClusterWrites $kLogR2)) "exit=$($r2.ExitCode) zeroWrites=$(Test-ZeroClusterWrites $kLogR2)"

    $kLogR3 = Join-Path $tempRoot "k-r3.log"
    $r3 = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogR3; MOCK_PVC_PHASE = "Pending" } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3", "-WorkspaceRoot", $WorkspaceRoot
    )
    $kLogR3b = Join-Path $tempRoot "k-r3b.log"
    $r3b = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogR3b; MOCK_PVC_SC = "gp3" } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3", "-WorkspaceRoot", $WorkspaceRoot
    )
    Assert-CdCase "CD-Refuse-3 PVC Pending ou StorageClass incoherente refuses (0 ecriture)" ($r3.ExitCode -ne 0 -and $r3b.ExitCode -ne 0 -and (Test-ZeroClusterWrites $kLogR3) -and (Test-ZeroClusterWrites $kLogR3b)) "pending=$($r3.ExitCode) sc=$($r3b.ExitCode)"

    $kLogR4 = Join-Path $tempRoot "k-r4.log"
    $r4 = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogR4; MOCK_SECRET_MODE = "notfound" } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3", "-WorkspaceRoot", $WorkspaceRoot
    )
    Assert-CdCase "CD-Refuse-4 Secret smartcampus-db-secret manquant refuse sans creation (0 ecriture)" ($r4.ExitCode -ne 0 -and $r4.Output -match 'REFUS SECRET' -and (Test-ZeroClusterWrites $kLogR4)) "exit=$($r4.ExitCode) zeroWrites=$(Test-ZeroClusterWrites $kLogR4)"

    $kLogR5 = Join-Path $tempRoot "k-r5.log"
    $r5 = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogR5; MOCK_RBAC_DENY = "patch deployments.apps/smartcampus" } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3", "-WorkspaceRoot", $WorkspaceRoot
    )
    Assert-CdCase "CD-Refuse-5 Droit RBAC manquant signale sans escalade (0 ecriture)" ($r5.ExitCode -ne 0 -and $r5.Output -match 'REFUS RBAC' -and (Test-ZeroClusterWrites $kLogR5)) "exit=$($r5.ExitCode) zeroWrites=$(Test-ZeroClusterWrites $kLogR5)"

    $kLogR6 = Join-Path $tempRoot "k-r6.log"
    $r6a = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogR6 } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", "smartcampus-backend:latest", "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3", "-WorkspaceRoot", $WorkspaceRoot
    )
    $r6b = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogR6 } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", "smartcampus-backend:sha-replace-me", "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3", "-WorkspaceRoot", $WorkspaceRoot
    )
    Assert-CdCase "CD-Refuse-6 Images latest et sha-replace-me refusees (0 ecriture)" ($r6a.ExitCode -ne 0 -and $r6b.ExitCode -ne 0 -and (Test-ZeroClusterWrites $kLogR6)) "latest=$($r6a.ExitCode) placeholder=$($r6b.ExitCode)"

    Write-Output "=== E. Deux livraisons compatibles distinctes, RBAC exact, PlanOnly & Derive concurrente ==="
    $clusterStateFile = Join-Path $tempRoot "mock-cluster-state.json"
    @{
        revision        = "1"
        resourceVersion = "1001"
        imageRef        = "smartcampus-backend:sha-0000000000000000000000000000000000000000"
        gitSha          = "0000000000000000000000000000000000000000"
        ciBuild         = "1"
        digest          = "sha256:0000000000000000000000000000000000000000000000000000000000000000"
        operationId     = "op-initial"
        deployedAtUtc   = "2026-12-27T01:00:00Z"
    } | ConvertTo-Json | Set-Content $clusterStateFile -Encoding UTF8

    $kLogPlan = Join-Path $tempRoot "k-plan.log"
    $prevRel1 = Join-Path $tempRoot "prev-rel-1.json"
    $planOut  = Join-Path $tempRoot "plan-1.json"
    $dPlan = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_LOG = $kLogPlan; MOCK_K_STATE = $clusterStateFile
        MOCK_RENDER_IMAGE = $imgV1; MOCK_RENDER_NS = "smartcampus-test"; MOCK_RENDER_SHA = $shaV1; MOCK_RENDER_BUILD = "3"; MOCK_RENDER_DIGEST = $digV1; MOCK_RENDER_OP = "op-v1"
    } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3",
        "-OperationId", "op-v1", "-WorkspaceRoot", $WorkspaceRoot, "-PreviousReleasePath", $prevRel1, "-OutputJson", $planOut, "-PlanOnly"
    )
    $planLogTxt = if (Test-Path $kLogPlan) { Get-Content $kLogPlan -Raw } else { "" }
    Assert-CdCase "CD-Deploy-1 Mode -PlanOnly (--dry-run=server PASS, 0 ecriture)" ($dPlan.ExitCode -eq 0 -and (Test-ZeroClusterWrites $kLogPlan) -and $planLogTxt -match 'apply --dry-run=server') "exit=$($dPlan.ExitCode)"

    # 30B RBAC-1 : Verifier les commandes can-i REELLEMENT emises (PVC nomme, --subresource=exec, 0 generique/fausse forme)
    $hasNamedPvcCanI   = ($planLogTxt -match 'auth can-i get persistentvolumeclaims/postgres-data')
    $hasGenericPvcCanI = ($planLogTxt -match 'auth can-i get persistentvolumeclaims(\s+--|\s*$)')
    $hasSubresExecCanI = ($planLogTxt -match 'auth can-i create pods --subresource=exec')
    $hasWrongExecCanI  = ($planLogTxt -match 'auth can-i create pods/exec')
    $hasCreatePods     = ($planLogTxt -match 'auth can-i create pods\s+--request-timeout')
    Assert-CdCase "CD-30B-RBAC-1 Commandes can-i exactes (pvc/postgres-data, pods --subresource=exec, 0 generique, 0 create pods)" ($hasNamedPvcCanI -and (-not $hasGenericPvcCanI) -and $hasSubresExecCanI -and (-not $hasWrongExecCanI) -and (-not $hasCreatePods)) "namedPvc=$hasNamedPvcCanI subExec=$hasSubresExecCanI wrongExec=$hasWrongExecCanI"

    # 30B RBAC-2 : -SkipFlywayCheck ne demande pas pods/exec, marque UNVERIFIED_SKIPPED (jamais masque en succes)
    $kLogSkipFw = Join-Path $tempRoot "k-skipfw.log"
    $planSkipFw = Join-Path $tempRoot "plan-skipfw.json"
    $prevSkipFw = Join-Path $tempRoot "prev-skipfw.json"
    $dSkipFw = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_LOG = $kLogSkipFw; MOCK_K_STATE = $clusterStateFile; MOCK_RBAC_DENY = "create pods --subresource=exec"
        MOCK_RENDER_IMAGE = $imgV1; MOCK_RENDER_NS = "smartcampus-test"; MOCK_RENDER_SHA = $shaV1; MOCK_RENDER_BUILD = "3"; MOCK_RENDER_DIGEST = $digV1
    } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3",
        "-WorkspaceRoot", $WorkspaceRoot, "-PreviousReleasePath", $prevSkipFw, "-OutputJson", $planSkipFw, "-PlanOnly", "-SkipFlywayCheck"
    )
    $skipPlanObj = if (Test-Path $planSkipFw) { Get-Content $planSkipFw -Raw | ConvertFrom-Json } else { $null }
    Assert-CdCase "CD-30B-RBAC-2 -SkipFlywayCheck n exige pas pods/exec et marque flywayVerified=false / UNVERIFIED_SKIPPED" ($dSkipFw.ExitCode -eq 0 -and $skipPlanObj.flywayVerified -eq $false -and $skipPlanObj.flywayBefore -eq "UNVERIFIED_SKIPPED") "exit=$($dSkipFw.ExitCode) fw=$($skipPlanObj.flywayBefore)"

    # 30B Drift-1 : Derive concurrente post-approbation (revision/resourceVersion changee entre plan et apply) -> 0 ecriture + NOT_APPLIED
    $kLogDrift = Join-Path $tempRoot "k-drift.log"
    $mutDrift  = Join-Path $tempRoot "mut-drift.json"
    $dDrift = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_LOG = $kLogDrift; MOCK_K_STATE = $clusterStateFile
        MOCK_RENDER_IMAGE = $imgV1; MOCK_RENDER_NS = "smartcampus-test"; MOCK_RENDER_SHA = $shaV1; MOCK_RENDER_BUILD = "3"; MOCK_RENDER_DIGEST = $digV1
    } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3",
        "-OperationId", "op-drift", "-ExpectedLiveRevision", "1", "-ExpectedLiveResourceVersion", "9999",
        "-WorkspaceRoot", $WorkspaceRoot, "-MutationReceiptPath", $mutDrift
    )
    $mutDriftObj = if (Test-Path $mutDrift) { Get-Content $mutDrift -Raw | ConvertFrom-Json } else { $null }
    Assert-CdCase "CD-30B-Drift-1 Derive concurrente post-approbation bloquee (0 ecriture, mutationState=NOT_APPLIED)" ($dDrift.ExitCode -ne 0 -and $dDrift.Output -match 'REFUS CHANGEMENT CONCURRENT' -and (Test-ZeroClusterWrites $kLogDrift) -and $mutDriftObj.mutationState -eq "NOT_APPLIED") "exit=$($dDrift.ExitCode) mut=$($mutDriftObj.mutationState)"

    # Livraison V1 (rev 1 -> rev 2)
    $kLogV1 = Join-Path $tempRoot "k-v1.log"
    $depOut1 = Join-Path $tempRoot "deploy-v1.json"
    $mutV1   = Join-Path $tempRoot "mut-v1.json"
    $dV1 = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_LOG = $kLogV1; MOCK_K_STATE = $clusterStateFile
        MOCK_RENDER_IMAGE = $imgV1; MOCK_RENDER_NS = "smartcampus-test"; MOCK_RENDER_SHA = $shaV1; MOCK_RENDER_BUILD = "3"; MOCK_RENDER_DIGEST = $digV1; MOCK_RENDER_OP = "op-v1"
        MOCK_NEXT_IMAGE = $imgV1; MOCK_NEXT_SHA = $shaV1; MOCK_NEXT_BUILD = "3"; MOCK_NEXT_DIGEST = $digV1; MOCK_NEXT_OP = "op-v1"
    } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3",
        "-OperationId", "op-v1", "-ExpectedLiveRevision", "1", "-ExpectedLiveResourceVersion", "1001",
        "-WorkspaceRoot", $WorkspaceRoot, "-PreviousReleasePath", $prevRel1, "-MutationReceiptPath", $mutV1, "-OutputJson", $depOut1
    )
    $depV1Obj = if (Test-Path $depOut1) { Get-Content $depOut1 -Raw | ConvertFrom-Json } else { $null }
    Assert-CdCase "CD-Deploy-2 Livraison V1 ciblee (dry-run + apply + 3/3 + imageID + Postgres 1/1 + Service 80->8080)" ($dV1.ExitCode -eq 0 -and $depV1Obj.outcome -eq "DEPLOY_SUCCEEDED" -and $depV1Obj.newRevision -eq "2") "exit=$($dV1.ExitCode) rev=$($depV1Obj.newRevision) detail=$($dV1.Output)"

    $kLogDup = Join-Path $tempRoot "k-dup.log"
    $dDup = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_LOG = $kLogDup; MOCK_K_STATE = $clusterStateFile
    } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV1, "-ExpectedPodDigest", $digV1, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV1", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV1, "-SourceCiBuildNumber", "3",
        "-WorkspaceRoot", $WorkspaceRoot
    )
    Assert-CdCase "CD-Refuse-7 Anti-double-livraison du meme build (0 ecriture)" ($dDup.ExitCode -ne 0 -and $dDup.Output -match 'REFUS DOUBLE LIVRAISON' -and (Test-ZeroClusterWrites $kLogDup)) "exit=$($dDup.ExitCode)"

    # Livraison V2 distincte (rev 2 -> rev 3), sauvegarde V1 dans prev-rel-2.json
    $kLogV2 = Join-Path $tempRoot "k-v2.log"
    $prevRel2 = Join-Path $tempRoot "prev-rel-2.json"
    $mutV2    = Join-Path $tempRoot "mut-v2.json"
    $depOut2  = Join-Path $tempRoot "deploy-v2.json"
    $dV2 = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_LOG = $kLogV2; MOCK_K_STATE = $clusterStateFile
        MOCK_RENDER_IMAGE = $imgV2; MOCK_RENDER_NS = "smartcampus-test"; MOCK_RENDER_SHA = $shaV2; MOCK_RENDER_BUILD = "4"; MOCK_RENDER_DIGEST = $digV2; MOCK_RENDER_OP = "op-v2"
        MOCK_NEXT_IMAGE = $imgV2; MOCK_NEXT_SHA = $shaV2; MOCK_NEXT_BUILD = "4"; MOCK_NEXT_DIGEST = $digV2; MOCK_NEXT_OP = "op-v2"
    } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV2, "-ExpectedPodDigest", $digV2, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV2", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV2, "-SourceCiBuildNumber", "4",
        "-OperationId", "op-v2", "-ExpectedLiveRevision", "2", "-ExpectedLiveResourceVersion", "1002",
        "-WorkspaceRoot", $WorkspaceRoot, "-PreviousReleasePath", $prevRel2, "-MutationReceiptPath", $mutV2, "-OutputJson", $depOut2
    )
    $depV2Obj = if (Test-Path $depOut2) { Get-Content $depOut2 -Raw | ConvertFrom-Json } else { $null }
    Assert-CdCase "CD-Deploy-3 Deuxieme livraison compatible distincte V1->V2 (rev 2->3)" ($dV2.ExitCode -eq 0 -and $depV2Obj.outcome -eq "DEPLOY_SUCCEEDED" -and $depV2Obj.newRevision -eq "3" -and $depV2Obj.previousImageRef -eq $imgV1) "exit=$($dV2.ExitCode) rev=$($depV2Obj.newRevision) detail=$($dV2.Output)"

    $dBadPod = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_STATE = $clusterStateFile; MOCK_POD_DIGEST_OVERRIDE = "sha256:ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
        MOCK_RENDER_IMAGE = $imgV2; MOCK_RENDER_NS = "smartcampus-test"; MOCK_RENDER_SHA = $shaV2; MOCK_RENDER_BUILD = "4"; MOCK_RENDER_DIGEST = $digV2; MOCK_RENDER_OP = "op-v2-badpod"
        MOCK_NEXT_IMAGE = $imgV2; MOCK_NEXT_SHA = $shaV2; MOCK_NEXT_BUILD = "4"; MOCK_NEXT_DIGEST = $digV2; MOCK_NEXT_OP = "op-v2-badpod"
    } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV2, "-ExpectedPodDigest", $digV2, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV2", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV2, "-SourceCiBuildNumber", "4",
        "-OperationId", "op-v2-badpod", "-WorkspaceRoot", $WorkspaceRoot, "-AllowIdempotentRedeploy"
    )
    Assert-CdCase "CD-Refuse-8 Incoherence imageID pod detectee post-rollout" ($dBadPod.ExitCode -ne 0 -and $dBadPod.Output -match 'ECHEC IDENTITE IMAGE POD') "exit=$($dBadPod.ExitCode)"

    Write-Output "=== F. Smoke HTTP, reservation 168h, chevauchement 409, persistance & serveur Jenkins mock ==="

    $smRefuse = Invoke-PsIsolated -ScriptPath $smokeScript -EnvOverrides @{ SM_EMAIL = "stu@test.local"; SM_PW = "pass" } -Arguments @(
        "-Namespace", "smartcampus-test", "-BaseUrl", "http://127.0.0.1:1", "-TestUserEmailEnvVar", "SM_EMAIL", "-TestUserPasswordEnvVar", "SM_PW", "-TestPodPersistence"
    )
    Assert-CdCase "CD-Smoke-1 Remplacement de pods refuse sur smartcampus-test" ($smRefuse.ExitCode -ne 0 -and $smRefuse.Output -match 'REFUS SECURITE') "exit=$($smRefuse.ExitCode)"

    $tcp = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    $tcp.Start(); $simPort = $tcp.LocalEndpoint.Port; $tcp.Stop()
    $simBase = "http://127.0.0.1:$simPort"

    $rs = [runspacefactory]::CreateRunspace()
    $rs.Open()
    $psSrv = [powershell]::Create()
    $psSrv.Runspace = $rs
    $null = $psSrv.AddScript({
        param($Port, $ArtDir, $Sha)
        $listener = New-Object System.Net.HttpListener
        $listener.Prefixes.Add("http://127.0.0.1:$Port/")
        $listener.Start()
        $roomId = "00000000-0000-0000-0000-000000002901"
        $userId = "00000000-0000-0000-0000-000000000007"
        $resId  = "00000000-0000-0000-0000-000000009999"
        $created = $false; $cancelled = $false; $savedStart = ""; $savedEnd = ""
        try {
            while ($listener.IsListening) {
                $ctx = $listener.GetContext()
                $req = $ctx.Request; $resp = $ctx.Response
                $path = $req.Url.AbsolutePath; $method = $req.HttpMethod; $auth = $req.Headers["Authorization"]
                $status = 200; $bodyOut = "{}"

                if ($path -eq "/__stop") {
                    $bodyOut = '{"stopped":true}'
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($bodyOut)
                    $resp.StatusCode = 200; $resp.OutputStream.Write($bytes, 0, $bytes.Length); $resp.Close()
                    break
                } elseif ($path -eq "/job/SmartCampus-CI/api/json") {
                    $bodyOut = '{"name":"SmartCampus-CI","lastSuccessfulBuild":{"number":3,"url":"http://127.0.0.1:' + $Port + '/job/SmartCampus-CI/3/"}}'
                } elseif ($path -eq "/job/SmartCampus-CI/3/api/json") {
                    $bodyOut = '{"number":3,"url":"http://127.0.0.1:' + $Port + '/job/SmartCampus-CI/3/","building":false,"result":"SUCCESS","actions":[{"lastBuiltRevision":{"SHA1":"' + $Sha + '","branch":[{"name":"refs/remotes/origin/main"}]},"remoteUrls":["https://github.com/VisualVibe-oss/smartCampus.git"]}],"artifacts":[{"fileName":"ci-summary.json","relativePath":"ci-artifacts/ci-summary.json"},{"fileName":"cd-release-manifest.json","relativePath":"ci-artifacts/cd-release-manifest.json"},{"fileName":"junit-summary.json","relativePath":"ci-artifacts/junit-summary.json"},{"fileName":"docker-image-summary.json","relativePath":"ci-artifacts/docker-image-summary.json"},{"fileName":"frontend-checks-summary.json","relativePath":"ci-artifacts/frontend-checks-summary.json"},{"fileName":"frontend-image-summary.json","relativePath":"ci-artifacts/frontend-image-summary.json"},{"fileName":"local-cluster-summary.json","relativePath":"ci-artifacts/local-cluster-summary.json"},{"fileName":"compose-smoke-summary.json","relativePath":"ci-artifacts/compose-smoke-summary.json"},{"fileName":"terraform-validate-summary.json","relativePath":"ci-artifacts/terraform-validate-summary.json"}]}'
                } elseif ($path -eq "/job/SmartCampus-CI/2/api/json") {
                    $bodyOut = '{"number":2,"url":"http://127.0.0.1:' + $Port + '/job/SmartCampus-CI/2/","building":false,"result":"SUCCESS","actions":[],"artifacts":[]}'
                } elseif ($path -like "/job/SmartCampus-CI/3/artifact/ci-artifacts/*") {
                    $fName = Split-Path -Leaf $path
                    $bodyOut = Get-Content -LiteralPath (Join-Path $ArtDir $fName) -Raw -Encoding UTF8
                } elseif ($path -eq "/actuator/health/readiness" -or $path -eq "/actuator/health/liveness") {
                    $bodyOut = '{"status":"UP"}'
                } elseif ($path -eq "/api/auth/login" -and $method -eq "POST") {
                    $bodyOut = '{"token":"mock-student-jwt"}'
                } elseif ($path -eq "/api/auth/me") {
                    if ($auth -ne "Bearer mock-student-jwt") { $status = 401; $bodyOut = '{"error":"unauthorized"}' }
                    else { $bodyOut = '{"id":"' + $userId + '","email":"stu@test.local","role":"STUDENT"}' }
                } elseif ($path -eq "/api/auth/logout" -and $method -eq "POST") {
                    $status = 204; $bodyOut = ""
                } elseif ($path -eq "/api/rooms") {
                    if ($auth -ne "Bearer mock-student-jwt") { $status = 401; $bodyOut = '{"error":"unauthorized"}' }
                    else { $bodyOut = '[{"id":"' + $roomId + '","code":"TF-2901","name":"Salle Persistance Terraform","building":"Batiment Lab","capacity":42}]' }
                } elseif ($path -like "/api/admin/*") {
                    $status = 403; $bodyOut = '{"error":"forbidden"}'
                } elseif ($path -eq "/api/reservations" -and $method -eq "POST") {
                    $reader = New-Object System.IO.StreamReader($req.InputStream)
                    $inJson = $reader.ReadToEnd() | ConvertFrom-Json
                    if ($created -and -not $cancelled) { $status = 409; $bodyOut = '{"error":"conflict"}' }
                    else {
                        $created = $true; $cancelled = $false
                        $dtS = [DateTimeOffset]::Parse([string]$inJson.startAt)
                        $savedStart = $dtS.ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
                        $savedEnd   = $dtS.AddHours(168).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
                        $status = 201
                        $bodyOut = '{"id":"' + $resId + '","roomId":"' + $roomId + '","userId":"' + $userId + '","startAt":"' + $savedStart + '","endAt":"' + $savedEnd + '","status":"CONFIRMED"}'
                    }
                } elseif ($path -eq "/api/reservations/$resId" -and $method -eq "GET") {
                    $st = if ($cancelled) { "CANCELLED" } else { "CONFIRMED" }
                    $bodyOut = '{"id":"' + $resId + '","roomId":"' + $roomId + '","userId":"' + $userId + '","startAt":"' + $savedStart + '","endAt":"' + $savedEnd + '","status":"' + $st + '"}'
                } elseif ($path -eq "/api/reservations/$resId/cancel" -and $method -eq "PATCH") {
                    $cancelled = $true
                    $bodyOut = '{"id":"' + $resId + '","roomId":"' + $roomId + '","userId":"' + $userId + '","status":"CANCELLED"}'
                } else {
                    $status = 404; $bodyOut = '{"error":"not found"}'
                }

                $resp.StatusCode = $status; $resp.ContentType = "application/json"
                if ($bodyOut.Length -gt 0) {
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($bodyOut)
                    $resp.OutputStream.Write($bytes, 0, $bytes.Length)
                }
                $resp.Close()
            }
        } catch {} finally {
            try { $listener.Stop(); $listener.Close() } catch {}
        }
    }).AddArgument($simPort).AddArgument($artOk).AddArgument($shaV1)
    $srvHandle = $psSrv.BeginInvoke()
    Start-Sleep -Milliseconds 300

    try {
        $fetchDir = Join-Path $tempRoot "fetched-ci"
        $fetchMeta = Join-Path $tempRoot "fetched-meta.json"
        $fOk = Invoke-PsIsolated -ScriptPath $fetchScript -Arguments @(
            "-JenkinsBaseUrl", $simBase, "-SourceBuildNumber", "3", "-OutputArtifactsDir", $fetchDir, "-MetadataOutJson", $fetchMeta
        )
        $fObs = Invoke-PsIsolated -ScriptPath $fetchScript -Arguments @(
            "-JenkinsBaseUrl", $simBase, "-SourceBuildNumber", "2", "-OutputArtifactsDir", (Join-Path $tempRoot "fetched-obs")
        )
        Assert-CdCase "CD-Prov-6 Fetch serveur Jenkins API : #3 SUCCESS (+cd-release-manifest.json) valide + #2 obsolete refuse" ($fOk.ExitCode -eq 0 -and (Test-Path (Join-Path $fetchDir "cd-release-manifest.json")) -and $fObs.ExitCode -ne 0) "ok=$($fOk.ExitCode) obs=$($fObs.ExitCode)"

        $smOut = Join-Path $tempRoot "smoke-summary.json"
        $smOk = Invoke-PsIsolated -ScriptPath $smokeScript -UseMockBin $true -EnvOverrides @{
            SM_EMAIL = "stu@test.local"; SM_PW = "mock-pass"; MOCK_FLYWAY_OUT = "10|1|10|t"
        } -Arguments @(
            "-Namespace", "smartcampus-lab-sim", "-BaseUrl", $simBase,
            "-TestUserEmailEnvVar", "SM_EMAIL", "-TestUserPasswordEnvVar", "SM_PW",
            "-ExpectedRoomCode", "TF-2901", "-TestPodPersistence", "-OutputJson", $smOut
        )
        $smObj = if (Test-Path $smOut) { Get-Content $smOut -Raw | ConvertFrom-Json } else { $null }
        Assert-CdCase "CD-Smoke-2 Parcours complet (readiness/liveness/401/login/catalogue/403/168h/409/pods/Flyway/cancel)" ($smOk.ExitCode -eq 0 -and $smObj.passed -eq $true -and $smObj.checks.reservation_168h_created -eq $true -and $smObj.checks.reservation_overlap_409 -eq $true -and $smObj.checks.persistence_after_postgres_pod_replacement -eq $true -and $smObj.checks.synthetic_reservation_cleaned_via_api -eq $true) "exit=$($smOk.ExitCode)"

        # 30B Orchestration simulee de bout en bout via cd-invoke-step.ps1 (avec depot git bare reel isole)
        $bareRepo = Join-Path $tempRoot "bare-remote.git"
        $seedRepo = Join-Path $tempRoot "seed-repo"
        $orchArt  = Join-Path $tempRoot "orch-artifacts"
        $orchLock = Join-Path $tempRoot "orch-locks"
        $orchState = Join-Path $tempRoot "orch-state.json"
        $orchKLog  = Join-Path $tempRoot "orch-k.log"
        $prevGitPref = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            & git init --bare $bareRepo 2>&1 | Out-Null
            & git init $seedRepo 2>&1 | Out-Null
            Push-Location $seedRepo
            try {
                & git config user.email "cd-test@smartcampus.invalid" 2>&1 | Out-Null
                & git config user.name "CD Test" 2>&1 | Out-Null
                & git checkout -b main 2>&1 | Out-Null
                Set-Content -Path (Join-Path $seedRepo "README.md") -Value "seed" -Encoding UTF8
                & git add README.md 2>&1 | Out-Null
                & git commit -m "seed main" 2>&1 | Out-Null
                $realMainSha = (& git rev-parse HEAD 2>&1 | Select-Object -First 1).Trim()
                & git remote add origin $bareRepo 2>&1 | Out-Null
                & git push -u origin main 2>&1 | Out-Null
            } finally { Pop-Location }
        } finally {
            $ErrorActionPreference = $prevGitPref
        }

        # Reecrire les artefacts mock avec $realMainSha pour l'orchestration
        $artOrch = Join-Path $tempRoot "art-orch"
        Write-MockCiArtifacts -Dir $artOrch -Sha $realMainSha -ImageId $digV1
        @{
            revision = "1"; resourceVersion = "2001"; imageRef = "smartcampus-backend:sha-0000000000000000000000000000000000000000"
            gitSha = "0000000000000000000000000000000000000000"; ciBuild = "1"
            digest = "sha256:0000000000000000000000000000000000000000000000000000000000000000"
            operationId = "op-init"; deployedAtUtc = "2026-12-27T01:00:00Z"
        } | ConvertTo-Json | Set-Content $orchState -Encoding UTF8

        $o1 = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{ CD_STEP = "clean-artifacts"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_ARTIFACTS_DIR = $orchArt }
        $o2 = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{ CD_STEP = "check-registry-policy"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_DELIVERY_MODE = "local-docker-desktop" }
        $o3 = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{ CD_STEP = "resolve-remote-main"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_ARTIFACTS_DIR = $orchArt; CD_EXPECTED_GIT_SHA = $realMainSha; CD_REMOTE_GIT_SOURCE = $bareRepo }
        # Copier artefacts mock dans source-ci + meta pour tester verify-provenance -> lock -> verify-image-only -> plan -> apply (echec rollout) -> rollback -> release
        Copy-Item (Join-Path $artOrch "*.json") (Join-Path $orchArt "source-ci") -Force
        @{ sourceJobName = "SmartCampus-CI"; sourceBuildNumber = "3"; latestSuccessBuildNumber = "3"; sourceBuildUrl = "http://localhost:8090/job/SmartCampus-CI/3/"; jenkinsBuildResult = "SUCCESS"; jenkinsBuildIsBuilding = $false; jenkinsSourceSha = $realMainSha; jenkinsSourceBranch = "refs/remotes/origin/main"; jenkinsSourceRepoUrl = "https://github.com/VisualVibe-oss/smartCampus.git" } | ConvertTo-Json | Set-Content (Join-Path $orchArt "jenkins-source-meta.json") -Encoding UTF8

        $o4 = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{ CD_STEP = "verify-provenance"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_ARTIFACTS_DIR = $orchArt; CD_EXPECTED_GIT_SHA = $realMainSha }
        $o5 = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{ CD_STEP = "acquire-lock"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_TARGET_ENV = "smartcampus-test"; CD_LOCK_OWNER = "orch-1"; CD_LOCK_DIR = $orchLock }
        $o6 = Invoke-PsIsolated -ScriptPath $invokeStepScript -UseMockBin $true -EnvOverrides @{ CD_STEP = "verify-image-only"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_ARTIFACTS_DIR = $orchArt; CD_TARGET_ENV = "smartcampus-test"; CD_EXPECTED_GIT_SHA = $realMainSha; CD_DELIVERY_MODE = "local-docker-desktop"; MOCK_DOCKER_ID = $digV1; MOCK_DOCKER_REV = $realMainSha; MOCK_DOCKER_VER = "sha-$realMainSha" }
        $o7 = Invoke-PsIsolated -ScriptPath $invokeStepScript -UseMockBin $true -EnvOverrides @{ CD_STEP = "plan-deploy"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_ARTIFACTS_DIR = $orchArt; CD_TARGET_ENV = "smartcampus-test"; CD_EXPECTED_GIT_SHA = $realMainSha; CD_SOURCE_CI_BUILD_NUMBER = "3"; CD_OPERATION_ID = "op-orch-1"; MOCK_K_LOG = $orchKLog; MOCK_K_STATE = $orchState; MOCK_RENDER_IMAGE = "smartcampus-backend:sha-$realMainSha"; MOCK_RENDER_NS = "smartcampus-test"; MOCK_RENDER_SHA = $realMainSha; MOCK_RENDER_BUILD = "3"; MOCK_RENDER_DIGEST = $digV1; MOCK_RENDER_OP = "op-orch-1" }
        $o8 = Invoke-PsIsolated -ScriptPath $invokeStepScript -UseMockBin $true -EnvOverrides @{ CD_STEP = "apply-deploy"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_ARTIFACTS_DIR = $orchArt; CD_TARGET_ENV = "smartcampus-test"; CD_EXPECTED_GIT_SHA = $realMainSha; CD_SOURCE_CI_BUILD_NUMBER = "3"; CD_OPERATION_ID = "op-orch-1"; CD_DRY_RUN_ONLY = "false"; MOCK_K_LOG = $orchKLog; MOCK_K_STATE = $orchState; MOCK_RENDER_IMAGE = "smartcampus-backend:sha-$realMainSha"; MOCK_RENDER_NS = "smartcampus-test"; MOCK_RENDER_SHA = $realMainSha; MOCK_RENDER_BUILD = "3"; MOCK_RENDER_DIGEST = $digV1; MOCK_RENDER_OP = "op-orch-1"; MOCK_NEXT_IMAGE = "smartcampus-backend:sha-$realMainSha"; MOCK_NEXT_SHA = $realMainSha; MOCK_NEXT_BUILD = "3"; MOCK_NEXT_DIGEST = $digV1; MOCK_NEXT_OP = "op-orch-1"; MOCK_ROLLOUT_FAIL = "true" }
        $o9 = Invoke-PsIsolated -ScriptPath $invokeStepScript -UseMockBin $true -EnvOverrides @{ CD_STEP = "rollback"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_ARTIFACTS_DIR = $orchArt; CD_DRY_RUN_ONLY = "false"; MOCK_K_LOG = $orchKLog; MOCK_K_STATE = $orchState; MOCK_FLYWAY_OUT = "10|1|10|t" }
        $o10 = Invoke-PsIsolated -ScriptPath $invokeStepScript -EnvOverrides @{ CD_STEP = "release-lock"; CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_TARGET_ENV = "smartcampus-test"; CD_LOCK_OWNER = "orch-1"; CD_LOCK_DIR = $orchLock }

        $orchMutObj = Get-Content (Join-Path $orchArt "mutation-receipt.json") -Raw | ConvertFrom-Json
        $orchRbObj  = Get-Content (Join-Path $orchArt "rollback-summary.json") -Raw | ConvertFrom-Json
        Assert-CdCase "CD-30B-Orchestration-1 Orchestration complete cd-invoke-step (git ls-remote -> plan -> echec rollout -> rollback atomique -> unlock)" ($o1.ExitCode -eq 0 -and $o2.ExitCode -eq 0 -and $o3.ExitCode -eq 0 -and $o4.ExitCode -eq 0 -and $o5.ExitCode -eq 0 -and $o6.ExitCode -eq 0 -and $o7.ExitCode -eq 0 -and $o8.ExitCode -ne 0 -and $orchMutObj.mutationState -eq "ROLLOUT_FAILED" -and $o9.ExitCode -eq 0 -and $orchRbObj.outcome -eq "DEPLOY_FAILED_ROLLBACK_SUCCEEDED" -and $o10.ExitCode -eq 0) "apply=$($o8.ExitCode) mut=$($orchMutObj.mutationState) rb=$($orchRbObj.outcome)"
    } finally {
        try { Invoke-WebRequest -Uri "$simBase/__stop" -UseBasicParsing -TimeoutSec 3 | Out-Null } catch {}
        try { $psSrv.EndInvoke($srvHandle) } catch {}
        $psSrv.Dispose(); $rs.Close(); $rs.Dispose()
    }

    Write-Output "=== G. Simulation echec rollout, preuves de mutation, rollback securise & blocages (SC-49 / Mission 30B) ==="

    # Reinitialiser l'etat cluster sur V2 (rev 3, op-v2) avec prevRel2 pointant sur V1 (rev 2)
    @{
        revision = "3"; resourceVersion = "1003"; imageRef = $imgV2; gitSha = $shaV2; ciBuild = "4"; digest = $digV2
        operationId = "op-v2-fail"; deployedAtUtc = "2026-12-27T02:20:00Z"
    } | ConvertTo-Json | Set-Content $clusterStateFile -Encoding UTF8
    $mutRolloutFail = Join-Path $tempRoot "mut-rollout-fail.json"
    @{
        schemaVersion = "1.0"; operationId = "op-v2-fail"; mode = "DEPLOY"; mutationState = "ROLLOUT_FAILED"
        clusterWriteAttempted = $true; clusterWriteConfirmed = $true; appliedRevision = "3"; appliedResourceVersion = "1003"
        targetImageRef = $imgV2
    } | ConvertTo-Json | Set-Content $mutRolloutFail -Encoding UTF8

    # 30B NoMutRollback-1 : Erreur avant apply (avec previous-release.json present) -> NOT_APPLIED -> 0 ecriture de rollback
    $mutNotApplied = Join-Path $tempRoot "mut-not-applied.json"
    @{ schemaVersion = "1.0"; operationId = "op-pre-fail"; mode = "DEPLOY"; mutationState = "NOT_APPLIED"; clusterWriteAttempted = $false; clusterWriteConfirmed = $false } | ConvertTo-Json | Set-Content $mutNotApplied -Encoding UTF8
    $kLogNoMut = Join-Path $tempRoot "k-nomut.log"
    $rbNoMutOut = Join-Path $tempRoot "rb-nomut.json"
    $rbNoMut = Invoke-PsIsolated -ScriptPath $rollbackScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogNoMut; MOCK_K_STATE = $clusterStateFile } -Arguments @(
        "-PreviousReleasePath", $prevRel2, "-MutationReceiptPath", $mutNotApplied, "-OutputJson", $rbNoMutOut
    )
    $rbNoMutObj = Get-Content $rbNoMutOut -Raw | ConvertFrom-Json
    Assert-CdCase "CD-30B-NoMutRollback-1 Erreur avant apply avec previous-release.json -> ROLLBACK_SKIPPED_NO_MUTATION (0 ecriture)" ($rbNoMut.ExitCode -ne 0 -and $rbNoMutObj.outcome -eq "ROLLBACK_SKIPPED_NO_MUTATION" -and $rbNoMutObj.rollbackStatus -eq "SKIPPED_NO_MUTATION" -and (Test-ZeroClusterWrites $kLogNoMut)) "exit=$($rbNoMut.ExitCode) status=$($rbNoMutObj.rollbackStatus)"

    # 30B UncertainApply-1 : Echec kubectl apply incertain -> reconciliation lecture seule -> APPLY_UNCERTAIN bloque rollback
    $uncertState = Join-Path $tempRoot "uncert-state.json"
    @{ revision = "2"; resourceVersion = "1002"; imageRef = $imgV1; gitSha = $shaV1; ciBuild = "3"; digest = $digV1; operationId = "op-v1"; deployedAtUtc = "2026-12-27T02:00:00Z" } | ConvertTo-Json | Set-Content $uncertState -Encoding UTF8
    $mutUncert = Join-Path $tempRoot "mut-uncert.json"
    $dUnc = Invoke-PsIsolated -ScriptPath $deployScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_STATE = $uncertState; MOCK_APPLY_FAIL_UNCERTAIN = "true"; MOCK_GET_DEP_FAIL_AFTER_APPLY = "true"
        MOCK_RENDER_IMAGE = $imgV2; MOCK_RENDER_NS = "smartcampus-test"; MOCK_RENDER_SHA = $shaV2; MOCK_RENDER_BUILD = "4"; MOCK_RENDER_DIGEST = $digV2; MOCK_RENDER_OP = "op-unc"
    } -Arguments @(
        "-ContractPath", $realContract, "-DeployImageRef", $imgV2, "-ExpectedPodDigest", $digV2, "-FrontendDeployImageRef", "smartcampus-frontend:sha-$shaV2", "-FrontendExpectedPodDigest", "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "-GitCommitSha", $shaV2, "-SourceCiBuildNumber", "4",
        "-OperationId", "op-unc", "-WorkspaceRoot", $WorkspaceRoot, "-MutationReceiptPath", $mutUncert
    )
    $mutUncObj = Get-Content $mutUncert -Raw | ConvertFrom-Json
    $kLogUncRb = Join-Path $tempRoot "k-unc-rb.log"
    $rbUncOut  = Join-Path $tempRoot "rb-unc.json"
    $rbUnc = Invoke-PsIsolated -ScriptPath $rollbackScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogUncRb } -Arguments @(
        "-PreviousReleasePath", $prevRel2, "-MutationReceiptPath", $mutUncert, "-OutputJson", $rbUncOut
    )
    $rbUncObj = Get-Content $rbUncOut -Raw | ConvertFrom-Json
    Assert-CdCase "CD-30B-UncertainApply-1 Echec apply incertain -> APPLY_UNCERTAIN -> ROLLBACK_BLOCKED_UNCERTAIN_MUTATION (0 ecriture)" ($dUnc.ExitCode -ne 0 -and $mutUncObj.mutationState -eq "APPLY_UNCERTAIN" -and $rbUnc.ExitCode -ne 0 -and $rbUncObj.outcome -eq "ROLLBACK_BLOCKED_UNCERTAIN_MUTATION" -and (Test-ZeroClusterWrites $kLogUncRb)) "mut=$($mutUncObj.mutationState) rb=$($rbUncObj.outcome)"

    # 30B ConcurrentRollback-1 : Remplacement concurrent du Deployment avant rollback -> bloque avec 0 ecriture
    $concState = Join-Path $tempRoot "conc-rb-state.json"
    @{ revision = "4"; resourceVersion = "1004"; imageRef = $imgV2; gitSha = $shaV2; ciBuild = "5"; digest = $digV2; operationId = "op-other-delivery"; deployedAtUtc = "2026-12-27T02:25:00Z" } | ConvertTo-Json | Set-Content $concState -Encoding UTF8
    $kLogConcRb = Join-Path $tempRoot "k-conc-rb.log"
    $rbConcOut  = Join-Path $tempRoot "rb-conc.json"
    $rbConc = Invoke-PsIsolated -ScriptPath $rollbackScript -UseMockBin $true -EnvOverrides @{ MOCK_K_LOG = $kLogConcRb; MOCK_K_STATE = $concState } -Arguments @(
        "-PreviousReleasePath", $prevRel2, "-MutationReceiptPath", $mutRolloutFail, "-OutputJson", $rbConcOut
    )
    $rbConcObj = Get-Content $rbConcOut -Raw | ConvertFrom-Json
    Assert-CdCase "CD-30B-ConcurrentRollback-1 Changement concurrent avant rollback -> ROLLBACK_BLOCKED_CONCURRENT_CHANGE (0 ecriture)" ($rbConc.ExitCode -ne 0 -and $rbConcObj.outcome -eq "ROLLBACK_BLOCKED_CONCURRENT_CHANGE" -and (Test-ZeroClusterWrites $kLogConcRb)) "exit=$($rbConc.ExitCode) outcome=$($rbConcObj.outcome)"

    # Rollback nominal (schema Flyway inchange 10|1|10|t) -> restaure V1 ET annotations de provenance via kubectl patch
    $rbOut1 = Join-Path $tempRoot "rollback-ok.json"
    $kLogRb1 = Join-Path $tempRoot "k-rb1.log"
    $patchRec = Join-Path $tempRoot "rollback-patch-recorded.json"
    $rb1 = Invoke-PsIsolated -ScriptPath $rollbackScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_LOG = $kLogRb1; MOCK_K_STATE = $clusterStateFile; MOCK_FLYWAY_OUT = "10|1|10|t"; MOCK_PATCH_RECORD = $patchRec
    } -Arguments @(
        "-PreviousReleasePath", $prevRel2, "-MutationReceiptPath", $mutRolloutFail, "-FailureReason", "Simulated V2 rollout failure", "-OutputJson", $rbOut1
    )
    $rbObj1 = if (Test-Path $rbOut1) { Get-Content $rbOut1 -Raw | ConvertFrom-Json } else { $null }
    $patchRecObj = if (Test-Path $patchRec) { Get-Content $patchRec -Raw | ConvertFrom-Json } else { $null }
    $rbLog1Txt = Get-Content $kLogRb1 -Raw
    Assert-CdCase "CD-Rollback-1 Echec rollout + rollback vers V1 verifie (DEPLOY_FAILED_ROLLBACK_SUCCEEDED, 0 rollback DB)" ($rb1.ExitCode -eq 0 -and $rbObj1.outcome -eq "DEPLOY_FAILED_ROLLBACK_SUCCEEDED" -and $rbObj1.deploymentSucceeded -eq $false -and $rbObj1.databaseRollback -eq $false -and $rbObj1.restoredImageRef -eq $imgV1) "exit=$($rb1.ExitCode) outcome=$($rbObj1.outcome)"
    Assert-CdCase "CD-30B-RollbackAnnotations-1 Rollback restaure atomiquement image + annotations de provenance (kubectl patch)" ($rbLog1Txt -match 'patch deployment smartcampus --type=strategic' -and $null -ne $patchRecObj -and $patchRecObj.metadata.annotations.'smartcampus.io/deployed-git-sha' -eq $shaV1 -and $patchRecObj.metadata.annotations.'smartcampus.io/deployed-ci-build' -eq "3" -and $patchRecObj.metadata.annotations.'smartcampus.io/deployed-image-id' -eq $digV1) "sha=$($patchRecObj.metadata.annotations.'smartcampus.io/deployed-git-sha') build=$($patchRecObj.metadata.annotations.'smartcampus.io/deployed-ci-build') imageId=$($patchRecObj.metadata.annotations.'smartcampus.io/deployed-image-id') expected=$digV1"

    # Remettre clusterState sur op-v2-fail rev 3 pour tester les autres cas de rollback
    @{ revision = "3"; resourceVersion = "1003"; imageRef = $imgV2; gitSha = $shaV2; ciBuild = "4"; digest = $digV2; operationId = "op-v2-fail"; deployedAtUtc = "2026-12-27T02:20:00Z" } | ConvertTo-Json | Set-Content $clusterStateFile -Encoding UTF8

    # Rollback BLOQUE si migration Flyway avant detectee (11|1|11|t vs 10|1|10|t) -> 0 ecriture
    $rbOut2 = Join-Path $tempRoot "rollback-blocked-schema.json"
    $kLogRb2 = Join-Path $tempRoot "k-rb2.log"
    $rb2 = Invoke-PsIsolated -ScriptPath $rollbackScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_LOG = $kLogRb2; MOCK_K_STATE = $clusterStateFile; MOCK_FLYWAY_OUT = "11|1|11|t"
    } -Arguments @(
        "-PreviousReleasePath", $prevRel2, "-MutationReceiptPath", $mutRolloutFail, "-FailureReason", "Simulated V2 failure after V11 migration", "-OutputJson", $rbOut2
    )
    $rbObj2 = if (Test-Path $rbOut2) { Get-Content $rbOut2 -Raw | ConvertFrom-Json } else { $null }
    Assert-CdCase "CD-Rollback-2 Schema Flyway modifie (V11) -> rollback automatique BLOQUE (0 ecriture)" ($rb2.ExitCode -ne 0 -and $rbObj2.outcome -eq "ROLLBACK_BLOCKED_SCHEMA_INCOMPATIBLE" -and (Test-ZeroClusterWrites $kLogRb2)) "exit=$($rb2.ExitCode) outcome=$($rbObj2.outcome)"

    # Rollback BLOQUE si lecture Flyway echoue (compatibilite incertaine) -> 0 ecriture
    $rbOut3 = Join-Path $tempRoot "rollback-blocked-uncertain.json"
    $kLogRb3 = Join-Path $tempRoot "k-rb3.log"
    $rb3 = Invoke-PsIsolated -ScriptPath $rollbackScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_LOG = $kLogRb3; MOCK_K_STATE = $clusterStateFile; MOCK_FLYWAY_ERROR = "true"
    } -Arguments @(
        "-PreviousReleasePath", $prevRel2, "-MutationReceiptPath", $mutRolloutFail, "-FailureReason", "Simulated failure with unreadable Flyway", "-OutputJson", $rbOut3
    )
    $rbObj3 = if (Test-Path $rbOut3) { Get-Content $rbOut3 -Raw | ConvertFrom-Json } else { $null }
    Assert-CdCase "CD-Rollback-3 Compatibilite Flyway incertaine -> rollback automatique BLOQUE (0 ecriture)" ($rb3.ExitCode -ne 0 -and $rbObj3.outcome -eq "ROLLBACK_BLOCKED_SCHEMA_INCOMPATIBLE" -and (Test-ZeroClusterWrites $kLogRb3)) "exit=$($rb3.ExitCode) outcome=$($rbObj3.outcome)"

    # 30B RollbackFailure-1 : Echec du rollback lui-meme (rollout de rollback en timeout) -> DEPLOY_FAILED_ROLLBACK_FAILED
    $rbOut4 = Join-Path $tempRoot "rollback-failed.json"
    $rb4 = Invoke-PsIsolated -ScriptPath $rollbackScript -UseMockBin $true -EnvOverrides @{
        MOCK_K_STATE = $clusterStateFile; MOCK_FLYWAY_OUT = "10|1|10|t"; MOCK_ROLLOUT_FAIL = "true"
    } -Arguments @(
        "-PreviousReleasePath", $prevRel2, "-MutationReceiptPath", $mutRolloutFail, "-FailureReason", "Simulated rollback rollout timeout", "-OutputJson", $rbOut4
    )
    $rbObj4 = if (Test-Path $rbOut4) { Get-Content $rbOut4 -Raw | ConvertFrom-Json } else { $null }
    Assert-CdCase "CD-30B-RollbackFailure-1 Echec du rollback distingue (DEPLOY_FAILED_ROLLBACK_FAILED / EXECUTED_FAILED)" ($rb4.ExitCode -ne 0 -and $rbObj4.outcome -eq "DEPLOY_FAILED_ROLLBACK_FAILED" -and $rbObj4.rollbackStatus -eq "EXECUTED_FAILED" -and $rbObj4.rollbackSucceeded -eq $false) "exit=$($rb4.ExitCode) status=$($rbObj4.rollbackStatus)"

    Write-Output "=== H. Syntaxe PowerShell 5.1, Zero Interpolation Groovy & Hygiene CD ==="
    $cdPsFiles = @(
        $provScript, $fetchScript, $lockScript, $imgScript, $deployScript, $rollbackScript, $smokeScript,
        $invokeStepScript, $readJsonScript, (Join-Path $WorkspaceRoot "infra\cd\scripts\export-terraform-contract.ps1")
    )
    $syntaxErrors = @()
    foreach ($f in $cdPsFiles) {
        $errs = @(); $toks = $null
        $null = [System.Management.Automation.Language.Parser]::ParseFile($f, [ref]$toks, [ref]$errs)
        if ($errs.Count -gt 0) { $syntaxErrors += "$(Split-Path -Leaf $f):$($errs.Count)" }
    }
    $rbacActive = ((Get-Content -LiteralPath (Join-Path $WorkspaceRoot "infra\cd\rbac-smartcampus-cd.yaml")) | Where-Object { $_ -notmatch '^\s*#' }) -join "`n"
    $jfCdText   = Get-Content -LiteralPath (Join-Path $WorkspaceRoot "infra\cd\Jenkinsfile.cd") -Raw
    $jobXmlText = Get-Content -LiteralPath (Join-Path $WorkspaceRoot "infra\cd\smartcampus-cd-job-config.xml.example") -Raw
    $deployNoComments = [Regex]::Replace((Get-Content -LiteralPath $deployScript -Raw), '(?s)<#.*?#>', '')
    $deployActive = (($deployNoComments -split "`r?`n") | Where-Object { $_ -notmatch '^\s*#' }) -join "`n"
    $imgNoComments = [Regex]::Replace((Get-Content -LiteralPath $imgScript -Raw), '(?s)<#.*?#>', '')
    $imgActive = (($imgNoComments -split "`r?`n") | Where-Object { $_ -notmatch '^\s*#' }) -join "`n"

    $hygieneOk = ($syntaxErrors.Count -eq 0) -and
                 ($rbacActive -notmatch 'cluster-admin') -and
                 ($jfCdText -match 'input\(') -and
                 ($jfCdText -match 'timeout\(') -and
                 ($jfCdText -match "name:\s*'DRY_RUN_ONLY',\s*defaultValue:\s*true") -and
                 ($jobXmlText -match '<name>DRY_RUN_ONLY</name>\s*<defaultValue>true</defaultValue>') -and
                 ($deployActive -notmatch 'AllowInitialSecretCreation') -and
                 ($imgActive -notmatch '& docker build' -and $imgActive -notmatch '"build"')
    Assert-CdCase "CD-Hygiene-1 Syntaxe PS5.1 (10 scripts), DRY_RUN_ONLY=true defaut, 0 cluster-admin, input+timeout, 0 docker build" $hygieneOk "syntaxErrs=$($syntaxErrors.Count)"

    # 30B NoInterp-1 : Aucune interpolation Groovy dans sh/powershell de Jenkinsfile.cd + test cd-read-json-field.ps1
    $hasDoubleQuotedShell = ($jfCdText -match '(?m)\b(sh|powershell)\s*\(?\s*"' -or $jfCdText -match '(?m)\b(sh|powershell)\s*"""')
    $rjOk = Invoke-PsIsolated -ScriptPath $readJsonScript -EnvOverrides @{
        CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_JSON_PATH = "infra/cd/contracts/smartcampus-test.contract.json"; CD_JSON_FIELD = "namespace_name"
    }
    $rjTrav = Invoke-PsIsolated -ScriptPath $readJsonScript -EnvOverrides @{
        CD_WORKSPACE_ROOT = $WorkspaceRoot; CD_JSON_PATH = "../outside.json"; CD_JSON_FIELD = "namespace_name"
    }
    Assert-CdCase "CD-30B-NoInterp-1 Zero interpolation Groovy dans sh/powershell + cd-read-json-field valide et bloque '..'" ((-not $hasDoubleQuotedShell) -and $rjOk.ExitCode -eq 0 -and $rjOk.Output.Trim() -eq "smartcampus-test" -and $rjTrav.ExitCode -ne 0) "doubleQuotedShell=$hasDoubleQuotedShell rjOk=$($rjOk.Output.Trim()) rjTrav=$($rjTrav.ExitCode)"

    Write-Output "=== Bilan tests automatises CD : $passed PASS, $failed FAIL ==="
    if ($failed -gt 0) {
        foreach ($f in $failures) { Write-Error "Echec test CD : $f" }
        exit 1
    }
    exit 0
} finally {
    if (Test-Path -LiteralPath $tempRoot) {
        Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
