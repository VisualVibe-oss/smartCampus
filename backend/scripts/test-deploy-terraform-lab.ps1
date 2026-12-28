<#
.SYNOPSIS
    Tests automatises isoles pour la gestion securisee du Secret PostgreSQL dans deploy-terraform-lab.ps1
    et les garde-fous de documentation Terraform destroy/restauration (Mission 29B).
.DESCRIPTION
    Utilise des shims 'kubectl' et 'docker' strictement isoles dans un repertoire temporaire
    (ne contacte jamais le cluster Kubernetes reel, ne modifie aucun Secret ni etat Terraform).
    Couvre les 8 scenarios exiges + le controle non destructif de la documentation :
      1) Secret existant (conserve sans modification)
      2) Secret absent sur nouvelle installation autorisee (-AllowInitialSecretCreation)
      3) Secret absent sur infrastructure existante (refuse sans et avec -AllowInitialSecretCreation)
      4) Erreur Forbidden (RBAC)
      5) Erreur Timeout
      6) Cluster inaccessible
      7) Erreur de creation du Secret
      8) Creation concurrente du Secret (AlreadyExists -> aucun ecrasement)
      9) Garde-fous non destructifs de la procedure Terraform destroy/restauration (README)
#>
param(
    [string]$WorkspaceRoot = ""
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($WorkspaceRoot)) {
    $WorkspaceRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
}

$deployScript = Join-Path $WorkspaceRoot "infra\k8s\scripts\deploy-terraform-lab.ps1"
$tfReadme     = Join-Path $WorkspaceRoot "infra\terraform\environments\smartcampus-k8s\README.md"

foreach ($req in @($deployScript, $tfReadme)) {
    if (-not (Test-Path -LiteralPath $req)) {
        throw "Fichier requis introuvable : $req"
    }
}

$tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("smartcampus-secret-tests-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
$mockBin  = Join-Path $tempRoot "mock-bin"
New-Item -ItemType Directory -Path $mockBin -Force | Out-Null

$passed = 0
$failed = 0
$failures = New-Object System.Collections.Generic.List[string]

function Assert-Case {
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

# Creer un script PowerShell mock pour kubectl et docker, appele par shim .cmd (Windows) ou sh (Linux)
$mockKubectlPs1 = Join-Path $mockBin "mock-kubectl.ps1"
@'
$joined = if (-not [string]::IsNullOrWhiteSpace($env:MOCK_RAW_ARGS)) { $env:MOCK_RAW_ARGS } else { ($args -join " ") }
$Rest = if ($joined) { $joined -split '\s+' } else { @() }
if ($env:MOCK_KUBECTL_LOG) {
    Add-Content -Path $env:MOCK_KUBECTL_LOG -Value $joined -Encoding UTF8
}

if ($Rest.Count -ge 1 -and $Rest[0] -eq "kustomize") {
    $mockSha = if ($env:MOCK_IMAGE_SHA) { $env:MOCK_IMAGE_SHA } else { "4193e2a56360b763de40a39d60f18a1f1ba0e8bd" }
    @"
apiVersion: v1
kind: ConfigMap
metadata:
  name: smartcampus-config
  namespace: smartcampus-test
data:
  SPRING_PROFILES_ACTIVE: "postgres"
---
apiVersion: v1
kind: Service
metadata:
  name: postgres
  namespace: smartcampus-test
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: postgres
  namespace: smartcampus-test
spec:
  replicas: 1
  template:
    spec:
      volumes:
        - name: data
          persistentVolumeClaim:
            claimName: postgres-data
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: smartcampus
  namespace: smartcampus-test
spec:
  replicas: 3
  template:
    spec:
      securityContext:
        runAsNonRoot: true
      containers:
        - name: smartcampus
          image: smartcampus-backend:sha-$mockSha
          securityContext:
            readOnlyRootFilesystem: true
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
  namespace: smartcampus-test
"@
    if ($env:MOCK_INCLUDE_FRONTEND -eq "true") {
        @"
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: smartcampus-frontend
  namespace: smartcampus-test
spec:
  replicas: 2
  template:
    spec:
      securityContext:
        runAsNonRoot: true
      containers:
        - name: smartcampus-frontend
          image: smartcampus-frontend:sha-$mockSha
          readinessProbe:
            httpGet:
              path: /
---
apiVersion: v1
kind: Service
metadata:
  name: smartcampus-frontend
  namespace: smartcampus-test
"@
    }
    exit 0
}

if ($joined -match 'get namespace smartcampus-test') {
    Write-Output "Active"
    exit 0
}
if ($joined -match 'get pvc postgres-data') {
    Write-Output "Bound"
    exit 0
}
if ($joined -match 'get secret smartcampus-db-secret') {
    switch ($env:MOCK_GET_SECRET_MODE) {
        "exists" {
            Write-Output "secret/smartcampus-db-secret"
            exit 0
        }
        "notfound" {
            [Console]::Error.WriteLine('Error from server (NotFound): secrets "smartcampus-db-secret" not found')
            exit 1
        }
        "forbidden" {
            [Console]::Error.WriteLine('Error from server (Forbidden): secrets "smartcampus-db-secret" is forbidden: User "ci" cannot get resource "secrets" in API group "" in the namespace "smartcampus-test"')
            exit 1
        }
        "timeout" {
            [Console]::Error.WriteLine('Unable to connect to the server: net/http: request canceled (Client.Timeout exceeded while awaiting headers): context deadline exceeded')
            exit 1
        }
        "unreachable" {
            [Console]::Error.WriteLine('The connection to the server 127.0.0.1:6443 was refused - did you specify the right host or port?')
            exit 1
        }
        "ambiguous_ns_notfound" {
            [Console]::Error.WriteLine('Error from server (NotFound): namespaces "smartcampus-test" not found')
            exit 1
        }
        "ambiguous_host_notfound" {
            [Console]::Error.WriteLine('Unable to connect to the server: dial tcp: lookup k8s.local: host not found')
            exit 1
        }
        "ambiguous_exec_notfound" {
            [Console]::Error.WriteLine('exec plugin: executable auth-helper not found')
            exit 1
        }
        default {
            [Console]::Error.WriteLine('error: unexpected kubectl failure')
            exit 1
        }
    }
}
if ($joined -match 'get deployment postgres') {
    if ($env:MOCK_PG_DEPLOY_EXISTS -eq "true") {
        Write-Output "deployment.apps/postgres"
        exit 0
    } else {
        [Console]::Error.WriteLine('Error from server (NotFound): deployments.apps "postgres" not found')
        exit 1
    }
}
if ($joined -match 'get pods -l app=postgres') {
    if ($env:MOCK_PG_PODS_EXIST -eq "true") {
        Write-Output "pod/postgres-existing-123"
    }
    exit 0
}
if ($joined -match 'create secret generic smartcampus-db-secret') {
    # Enregistrer le chemin --from-env-file pour verifier ensuite sa suppression
    foreach ($arg in $Rest) {
        if ($arg -like '--from-env-file=*') {
            $envFile = $arg.Substring('--from-env-file='.Length)
            if ($env:MOCK_SECRET_FILE_RECORD) {
                Set-Content -Path $env:MOCK_SECRET_FILE_RECORD -Value $envFile -Encoding UTF8
            }
        }
    }
    switch ($env:MOCK_CREATE_SECRET_MODE) {
        "ok" {
            Write-Output "secret/smartcampus-db-secret created"
            exit 0
        }
        "alreadyexists" {
            [Console]::Error.WriteLine('Error from server (AlreadyExists): secrets "smartcampus-db-secret" already exists')
            exit 1
        }
        "error" {
            [Console]::Error.WriteLine('Error from server (InternalError): internal error creating secret')
            exit 1
        }
        default {
            exit 1
        }
    }
}
if ($joined -match '\bapply\b' -or $joined -match '\brollout status\b') {
    Write-Output "mock ok"
    exit 0
}
exit 0
'@ | Set-Content -Path $mockKubectlPs1 -Encoding UTF8

$pwshExe = if ($IsLinux -or $IsMacOS) { "pwsh" } else { "powershell.exe" }

if ($IsLinux -or $IsMacOS) {
    $kShim = Join-Path $mockBin "kubectl"
    Set-Content -Path $kShim -Value "#!/usr/bin/env sh`nexec pwsh -NoProfile -NonInteractive -File `"$mockKubectlPs1`" `"`$@`"" -Encoding ASCII
    & chmod +x $kShim
    $dShim = Join-Path $mockBin "docker"
    Set-Content -Path $dShim -Value "#!/usr/bin/env sh`necho 'sha256:mockimageid1234567890'`nexit 0" -Encoding ASCII
    & chmod +x $dShim
} else {
    $kShim = Join-Path $mockBin "kubectl.cmd"
    Set-Content -Path $kShim -Value "@echo off`r`nsetlocal`r`nset `"MOCK_RAW_ARGS=%*`"`r`npowershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File `"$mockKubectlPs1`" < NUL`r`nexit /b %ERRORLEVEL%" -Encoding ASCII
    $dShim = Join-Path $mockBin "docker.cmd"
    Set-Content -Path $dShim -Value "@echo off`r`necho sha256:mockimageid1234567890`r`nexit /b 0" -Encoding ASCII
}

function Invoke-DeployMocked {
    param(
        [string]$GetSecretMode,
        [string]$PgDeployExists = "false",
        [string]$PgPodsExist = "false",
        [string]$CreateSecretMode = "ok",
        [string]$FrontendImageRef = "",
        [string]$IncludeFrontend = "false",
        [switch]$AllowInitialSecretCreation,
        [switch]$DryRun
    )
    $caseId = [Guid]::NewGuid().ToString("N").Substring(0, 8)
    $logFile = Join-Path $tempRoot "kubectl-$caseId.log"
    $recFile = Join-Path $tempRoot "secret-path-$caseId.txt"

    $savedPath = $env:PATH
    $sep = [System.IO.Path]::PathSeparator
    try {
        $env:PATH = "$mockBin$sep$savedPath"
        $env:MOCK_KUBECTL_LOG = $logFile
        $env:MOCK_SECRET_FILE_RECORD = $recFile
        $env:MOCK_GET_SECRET_MODE = $GetSecretMode
        $env:MOCK_PG_DEPLOY_EXISTS = $PgDeployExists
        $env:MOCK_PG_PODS_EXIST = $PgPodsExist
        $env:MOCK_CREATE_SECRET_MODE = $CreateSecretMode
        $env:MOCK_INCLUDE_FRONTEND = $IncludeFrontend
        $env:MOCK_IMAGE_SHA = "4193e2a56360b763de40a39d60f18a1f1ba0e8bd"

        $argsList = @(
            "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
            "-File", $deployScript,
            "-ImageRef", "smartcampus-backend:sha-4193e2a56360b763de40a39d60f18a1f1ba0e8bd",
            "-WorkspaceRoot", $WorkspaceRoot,
            "-Namespace", "smartcampus-test",
            "-PostgresPvcName", "postgres-data",
            "-KubernetesContext", "docker-desktop"
        )
        if (-not [string]::IsNullOrWhiteSpace($FrontendImageRef)) {
            $argsList += @("-FrontendImageRef", $FrontendImageRef)
        }
        if ($DryRun) {
            $argsList += "-DryRun"
        }
        if ($AllowInitialSecretCreation) {
            $argsList += "-AllowInitialSecretCreation"
        }

        $prev = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $out = & $pwshExe @argsList 2>&1
            $code = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prev
        }

        $calls = if (Test-Path -LiteralPath $logFile) { Get-Content -LiteralPath $logFile -Raw } else { "" }
        $recordedSecretFile = if (Test-Path -LiteralPath $recFile) { (Get-Content -LiteralPath $recFile -Raw).Trim() } else { "" }
        $tempStillExists = if ($recordedSecretFile) { Test-Path -LiteralPath $recordedSecretFile } else { $false }
        $tempDirStillExists = if ($recordedSecretFile) { Test-Path -LiteralPath (Split-Path -Parent $recordedSecretFile) } else { $false }

        return [PSCustomObject]@{
            ExitCode           = $code
            Output             = ((($out | ForEach-Object { "$_" }) -join " ") -replace '\x1b\[[0-9;]*m', '' -replace '\s+', ' ')
            KubectlCalls       = $calls
            RecordedSecretFile = $recordedSecretFile
            TempFileCleaned    = (-not $tempStillExists) -and (-not $tempDirStillExists)
        }
    } finally {
        $env:PATH = $savedPath
        Remove-Item Env:MOCK_KUBECTL_LOG,Env:MOCK_SECRET_FILE_RECORD,Env:MOCK_GET_SECRET_MODE,Env:MOCK_PG_DEPLOY_EXISTS,Env:MOCK_PG_PODS_EXIST,Env:MOCK_CREATE_SECRET_MODE,Env:MOCK_INCLUDE_FRONTEND,Env:MOCK_IMAGE_SHA -ErrorAction SilentlyContinue
    }
}

try {
    Write-Output "=== Tests securises de gestion du Secret PostgreSQL (deploy-terraform-lab.ps1) ==="

    # 1. Secret existant
    $r1 = Invoke-DeployMocked -GetSecretMode "exists"
    Assert-Case "Secret-1 Existant conserve sans modification" ($r1.ExitCode -eq 0 -and $r1.KubectlCalls -notmatch 'create secret' -and $r1.Output -match 'conserve integralement') "exit=$($r1.ExitCode)"

    # 2. Secret absent sur nouvelle installation autorisee
    $r2 = Invoke-DeployMocked -GetSecretMode "notfound" -PgDeployExists "false" -PgPodsExist "false" -CreateSecretMode "ok" -AllowInitialSecretCreation
    Assert-Case "Secret-2 Absent sur nouvelle installation autorisee (creation atomique + nettoyage temp)" ($r2.ExitCode -eq 0 -and $r2.KubectlCalls -match 'create secret generic smartcampus-db-secret --from-env-file=' -and $r2.KubectlCalls -notmatch '--from-literal' -and $r2.Output -notmatch 'SPRING_DATASOURCE_PASSWORD=' -and $r2.TempFileCleaned) "exit=$($r2.ExitCode) tempCleaned=$($r2.TempFileCleaned)"

    # 3a. Secret absent par defaut (sans -AllowInitialSecretCreation) -> refuse
    $r3a = Invoke-DeployMocked -GetSecretMode "notfound" -PgDeployExists "false" -PgPodsExist "false"
    Assert-Case "Secret-3a Absent sans -AllowInitialSecretCreation refuse par defaut" ($r3a.ExitCode -ne 0 -and $r3a.KubectlCalls -notmatch 'create secret' -and $r3a.Output -match 'AllowInitialSecretCreation') "exit=$($r3a.ExitCode)"

    # 3b. Secret absent sur infrastructure existante (meme avec -AllowInitialSecretCreation) -> refuse
    $r3b = Invoke-DeployMocked -GetSecretMode "notfound" -PgDeployExists "true" -PgPodsExist "false" -AllowInitialSecretCreation
    Assert-Case "Secret-3b Absent sur infrastructure existante refuse meme avec flag" ($r3b.ExitCode -ne 0 -and $r3b.KubectlCalls -notmatch 'create secret' -and $r3b.Output -match 'infrastructure PostgreSQL existe deja') "exit=$($r3b.ExitCode)"

    # 4. Erreur Forbidden (RBAC)
    $r4 = Invoke-DeployMocked -GetSecretMode "forbidden" -AllowInitialSecretCreation
    Assert-Case "Secret-4 Erreur RBAC Forbidden refusee (jamais assimilee a absent)" ($r4.ExitCode -ne 0 -and $r4.KubectlCalls -notmatch 'create secret' -and $r4.Output -match 'ERREUR RBAC \(Forbidden\)') "exit=$($r4.ExitCode)"

    # 5. Timeout
    $r5 = Invoke-DeployMocked -GetSecretMode "timeout" -AllowInitialSecretCreation
    Assert-Case "Secret-5 Erreur Timeout refusee (jamais assimilee a absent)" ($r5.ExitCode -ne 0 -and $r5.KubectlCalls -notmatch 'create secret' -and $r5.Output -match 'ERREUR TIMEOUT') "exit=$($r5.ExitCode)"

    # 6. Cluster inaccessible
    $r6 = Invoke-DeployMocked -GetSecretMode "unreachable" -AllowInitialSecretCreation
    Assert-Case "Secret-6 Cluster inaccessible refuse (jamais assimile a absent)" ($r6.ExitCode -ne 0 -and $r6.KubectlCalls -notmatch 'create secret' -and $r6.Output -match 'ERREUR CLUSTER INACCESSIBLE') "exit=$($r6.ExitCode)"

    # 7. Erreur de creation
    $r7 = Invoke-DeployMocked -GetSecretMode "notfound" -PgDeployExists "false" -CreateSecretMode "error" -AllowInitialSecretCreation
    Assert-Case "Secret-7 Erreur de creation signalee + fichier temp nettoye" ($r7.ExitCode -ne 0 -and $r7.Output -match 'ERREUR CREATION SECRET' -and $r7.TempFileCleaned) "exit=$($r7.ExitCode) tempCleaned=$($r7.TempFileCleaned)"

    # 8. Creation concurrente du Secret (AlreadyExists -> conserve sans ecrasement)
    $r8 = Invoke-DeployMocked -GetSecretMode "notfound" -PgDeployExists "false" -CreateSecretMode "alreadyexists" -AllowInitialSecretCreation
    Assert-Case "Secret-8 Creation concurrente AlreadyExists conserve sans ecrasement" ($r8.ExitCode -eq 0 -and $r8.Output -match 'Creation concurrente detectee' -and $r8.Output -match 'sans ecrasement' -and $r8.TempFileCleaned) "exit=$($r8.ExitCode) tempCleaned=$($r8.TempFileCleaned)"

    # 9a-9c. Erreurs ambigues contenant 'not found' -> JAMAIS assimilees a une absence confirmee du Secret
    $r9a = Invoke-DeployMocked -GetSecretMode "ambiguous_ns_notfound" -AllowInitialSecretCreation
    Assert-Case "Secret-9a Erreur ambigue (namespace not found) jamais assimilee au Secret absent" ($r9a.ExitCode -ne 0 -and $r9a.KubectlCalls -notmatch 'create secret' -and $r9a.Output -match 'ERREUR KUBECTL \(OtherError\)') "exit=$($r9a.ExitCode)"

    $r9b = Invoke-DeployMocked -GetSecretMode "ambiguous_host_notfound" -AllowInitialSecretCreation
    Assert-Case "Secret-9b Erreur ambigue (host not found) classee ClusterUnreachable" ($r9b.ExitCode -ne 0 -and $r9b.KubectlCalls -notmatch 'create secret' -and $r9b.Output -match 'ERREUR CLUSTER INACCESSIBLE') "exit=$($r9b.ExitCode)"

    $r9c = Invoke-DeployMocked -GetSecretMode "ambiguous_exec_notfound" -AllowInitialSecretCreation
    Assert-Case "Secret-9c Erreur ambigue (plugin not found) jamais assimilee au Secret absent" ($r9c.ExitCode -ne 0 -and $r9c.KubectlCalls -notmatch 'create secret' -and $r9c.Output -match 'ERREUR KUBECTL \(OtherError\)') "exit=$($r9c.ExitCode)"

    # 9d. Frontend + meme SHA + dry-run server (aucune ecriture ni rollout)
    $sha = "4193e2a56360b763de40a39d60f18a1f1ba0e8bd"
    $r9d = Invoke-DeployMocked -GetSecretMode "exists" -IncludeFrontend "true" -FrontendImageRef "smartcampus-frontend:sha-$sha" -DryRun
    Assert-Case "Frontend-1 Dry-run server avec images du meme SHA (aucune ecriture)" ($r9d.ExitCode -eq 0 -and $r9d.KubectlCalls -match 'apply --dry-run=server' -and $r9d.KubectlCalls -notmatch 'rollout status' -and $r9d.Output -match 'Image Frontend reelle injectee' -and $r9d.Output -match 'Dry-run server termine') "exit=$($r9d.ExitCode)"

    $r9e = Invoke-DeployMocked -GetSecretMode "exists" -IncludeFrontend "true" -FrontendImageRef "smartcampus-frontend:sha-0000000000000000000000000000000000000000"
    Assert-Case "Frontend-2 Refus si SHA frontend different du backend" ($r9e.ExitCode -ne 0 -and $r9e.Output -match 'doivent porter le' -and $r9e.Output -match 'tag SHA immuable') "exit=$($r9e.ExitCode)"

    # 10. Controle non destructif + analyse syntaxique PowerShell 5.1 de la section 8 (README)
    $readmeText = Get-Content -LiteralPath $tfReadme -Raw
    $sec8Idx = $readmeText.IndexOf("## 8.")
    $sec8Text = if ($sec8Idx -ge 0) { $readmeText.Substring($sec8Idx) } else { "" }
    $psBlockMatch = [Regex]::Match($sec8Text, '(?s)```powershell\r?\n(.*?)\r?\n```')
    $psCodeOnly = if ($psBlockMatch.Success) {
        (($psBlockMatch.Groups[1].Value -split "`r?`n") | Where-Object { $_ -notmatch '^\s*#' }) -join "`n"
    } else { "" }
    $hasNoBareDestroy = ($readmeText -notmatch '(?m)^\s*terraform destroy\b')
    $hasNoDeleteAll   = ($psCodeOnly -notmatch '--all\b')
    $hasCheckedNative = ($sec8Text -match 'Invoke-Checked') -and ($sec8Text -match '\$LASTEXITCODE') -and ($sec8Text -match "ErrorActionPreference\s*=\s*'Stop'")
    $hasFreshTempDir  = ($sec8Text -match 'GetTempPath\(\)') -and ($sec8Text -match 'NewGuid\(\)')
    $hasPlanCheck     = ($sec8Text -match '\.Length -le 0') -and ($sec8Text -match 'IsNullOrWhiteSpace\(\$planSummary\)') -and ($sec8Text -match 'terraform state list')
    $hasExplicitDel   = ($sec8Text -match 'smartcampus-config') -and ($sec8Text -match 'smartcampus-db-secret') -and ($sec8Text -match 'Read-Host')
    $hasSafeRestore   = ($readmeText -match 'pre-restore-active-') -and ($readmeText -match 'RESTAURER')

    $parseErrors = @()
    $parseTokens = $null
    $syntaxOk = $false
    if ($psBlockMatch.Success) {
        $null = [System.Management.Automation.Language.Parser]::ParseInput($psBlockMatch.Groups[1].Value, [ref]$parseTokens, [ref]$parseErrors)
        $syntaxOk = ($parseErrors.Count -eq 0)
    }
    Assert-Case "Doc-1 Garde-fous destroy isole (0 --all, Invoke-Checked, temp neuf, syntaxe PS5.1)" ($hasNoBareDestroy -and $hasNoDeleteAll -and $hasCheckedNative -and $hasFreshTempDir -and $hasPlanCheck -and $hasExplicitDel -and $hasSafeRestore -and $syntaxOk) "noBareDestroy=$hasNoBareDestroy noAll=$hasNoDeleteAll checked=$hasCheckedNative freshTemp=$hasFreshTempDir planCheck=$hasPlanCheck psSyntax=$syntaxOk"

    # 11. Simulation non destructive : le bloc section 8 refuse immediatement smartcampus-test
    $simGuardOk = $false
    if ($psBlockMatch.Success) {
        $simScript = Join-Path $tempRoot "sim-destroy-guard.ps1"
        $mutated = $psBlockMatch.Groups[1].Value -replace '\$labName\s*=\s*"smartcampus-ephemeral"', '$labName = "smartcampus-test"'
        Set-Content -Path $simScript -Value $mutated -Encoding UTF8
        $prevPref = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $simOut = & $pwshExe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $simScript 2>&1
            $simCode = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevPref
        }
        $simText = ((($simOut | ForEach-Object { "$_" }) -join " ") -replace '\s+', ' ')
        $simGuardOk = ($simCode -ne 0) -and ($simText -match 'INTERDIT')
    }
    Assert-Case "Doc-2 Simulation non destructive : refus immediat sur smartcampus-test" $simGuardOk "guarded=$simGuardOk"

    Write-Output "=== Bilan tests Secret & Garde-fous M29B/29C : $passed PASS, $failed FAIL ==="
    if ($failed -gt 0) {
        foreach ($f in $failures) { Write-Error "Echec test M29B : $f" }
        exit 1
    }
    exit 0
} finally {
    if (Test-Path -LiteralPath $tempRoot) {
        Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
