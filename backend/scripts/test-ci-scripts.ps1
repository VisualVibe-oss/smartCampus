<#
.SYNOPSIS
    Suite de tests automatises pour les scripts CI SmartCampus (ci-verify-junit.ps1 et ci-compose-cleanup.ps1).
.DESCRIPTION
    Execute dans un repertoire temporaire isole (supprime en fin d'execution) :
      - 9 scenarios JUnit XML synthetiques contre junit-baseline.json (232 + 163 = 395) :
        1) Suite complete valide (232 + 163 = 395)
        2) Suite augmentee valide (240 + 170 = 410)
        3) Suite reduite a 1 + 1 (refusee)
        4) Rapport Failsafe manquant (refuse)
        5) Rapport vide / 0 test (refuse)
        6) XML invalide / corrompu (refuse)
        7) Test echoue failures=1 (refuse)
        8) Test ignore skipped=1 (refuse)
        9) Double comptage Surefire/Failsafe (refuse)
      - 5 scenarios de simulation de nettoyage Docker Compose via un shim 'docker.cmd' fictif
        (ne touche jamais aux ressources Docker reelles du poste).
#>
param(
    [string]$ScriptsDir = $PSScriptRoot
)

$ErrorActionPreference = 'Stop'

$verifyScript  = Join-Path $ScriptsDir "ci-verify-junit.ps1"
$cleanupScript = Join-Path $ScriptsDir "ci-compose-cleanup.ps1"
$tfValScript   = Join-Path $ScriptsDir "ci-terraform-validate.ps1"
$baselineFile  = Join-Path $ScriptsDir "junit-baseline.json"

foreach ($req in @($verifyScript, $cleanupScript, $tfValScript, $baselineFile)) {
    if (-not (Test-Path -LiteralPath $req)) {
        throw "Fichier requis introuvable : $req"
    }
}

$tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("smartcampus-ci-script-tests-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Path $tempRoot -Force | Out-Null

$passed = 0
$failed = 0
$failures = New-Object System.Collections.Generic.List[string]

function Assert-TestCase {
    param(
        [string]$Name,
        [bool]$Condition,
        [string]$Detail
    )
    if ($Condition) {
        $script:passed++
        Write-Output "[PASS] $Name — $Detail"
    } else {
        $script:failed++
        $script:failures.Add("$Name ($Detail)")
        Write-Output "[FAIL] $Name — $Detail"
    }
}

function Write-SyntheticXml {
    param(
        [string]$DirPath,
        [string]$ClassName,
        [int]$Tests,
        [int]$Failures = 0,
        [int]$Errors = 0,
        [int]$Skipped = 0
    )
    New-Item -ItemType Directory -Path $DirPath -Force | Out-Null
    $xml = @"
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="$ClassName" tests="$Tests" failures="$Failures" errors="$Errors" skipped="$Skipped" time="0.10">
</testsuite>
"@
    Set-Content -Path (Join-Path $DirPath "TEST-$ClassName.xml") -Value $xml -Encoding UTF8
}

function Invoke-VerifyJUnitIsolated {
    param(
        [string]$TargetDir,
        [switch]$RequireFailsafe
    )
    $pwshExe = if ($IsLinux -or $IsMacOS) { "pwsh" } else { "powershell.exe" }
    $argList = @("-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", $verifyScript, "-TargetDir", $TargetDir, "-BaselineFile", $baselineFile)
    if ($RequireFailsafe) { $argList += "-RequireFailsafe" }
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $pwshExe @argList 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    return [PSCustomObject]@{
        ExitCode = $code
        Output   = ((($out | ForEach-Object { "$_" }) -join " ") -replace '\s+', ' ')
    }
}

function Invoke-CleanupWithMockDocker {
    param(
        [string]$ProjectName,
        [string]$EnvFilePath,
        [string]$WorkspaceRoot,
        [string]$MockBinDir,
        [int]$DownExitCode = 0,
        [string]$LeftoverContainers = "",
        [string]$LeftoverVolumes = "",
        [string]$LeftoverNetworks = ""
    )
    $pwshExe = if ($IsLinux -or $IsMacOS) { "pwsh" } else { "powershell.exe" }
    $savedPath = $env:PATH
    $savedDown = $env:MOCK_DOCKER_DOWN_EXIT
    $savedC    = $env:MOCK_DOCKER_PS
    $savedV    = $env:MOCK_DOCKER_VOL
    $savedN    = $env:MOCK_DOCKER_NET

    try {
        $sep = [System.IO.Path]::PathSeparator
        $env:PATH = "$MockBinDir$sep$savedPath"
        $env:MOCK_DOCKER_DOWN_EXIT = "$DownExitCode"
        $env:MOCK_DOCKER_PS  = $LeftoverContainers
        $env:MOCK_DOCKER_VOL = $LeftoverVolumes
        $env:MOCK_DOCKER_NET = $LeftoverNetworks

        $prev = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $callArgs = @("-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", $cleanupScript, "-ProjectName", $ProjectName, "-WorkspaceRoot", $WorkspaceRoot)
            if (-not [string]::IsNullOrWhiteSpace($EnvFilePath)) {
                $callArgs += @("-EnvFilePath", $EnvFilePath)
            }
            $out = & $pwshExe @callArgs 2>&1
            $code = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prev
        }
        return [PSCustomObject]@{
            ExitCode = $code
            Output   = ((($out | ForEach-Object { "$_" }) -join " ") -replace '\s+', ' ')
        }
    } finally {
        $env:PATH = $savedPath
        if ($null -ne $savedDown) { $env:MOCK_DOCKER_DOWN_EXIT = $savedDown } else { Remove-Item Env:MOCK_DOCKER_DOWN_EXIT -ErrorAction SilentlyContinue }
        if ($null -ne $savedC) { $env:MOCK_DOCKER_PS = $savedC } else { Remove-Item Env:MOCK_DOCKER_PS -ErrorAction SilentlyContinue }
        if ($null -ne $savedV) { $env:MOCK_DOCKER_VOL = $savedV } else { Remove-Item Env:MOCK_DOCKER_VOL -ErrorAction SilentlyContinue }
        if ($null -ne $savedN) { $env:MOCK_DOCKER_NET = $savedN } else { Remove-Item Env:MOCK_DOCKER_NET -ErrorAction SilentlyContinue }
    }
}

try {
    Write-Output "=== A. Tests synthetiques JUnit (ci-verify-junit.ps1 + junit-baseline.json) ==="

    # 1. Suite complete valide (232 + 163 = 395)
    $d1 = Join-Path $tempRoot "junit-valid-395"
    Write-SyntheticXml -DirPath (Join-Path $d1 "surefire-reports") -ClassName "com.example.demo.H2SuiteTests" -Tests 232
    Write-SyntheticXml -DirPath (Join-Path $d1 "failsafe-reports") -ClassName "com.example.demo.postgres.PgSuitePostgresIT" -Tests 163
    $r1 = Invoke-VerifyJUnitIsolated -TargetDir $d1 -RequireFailsafe
    Assert-TestCase "JUnit-1 Suite complete valide (232+163=395)" ($r1.ExitCode -eq 0) "exit=$($r1.ExitCode)"

    # 2. Suite augmentee valide (240 + 170 = 410)
    $d2 = Join-Path $tempRoot "junit-increased-410"
    Write-SyntheticXml -DirPath (Join-Path $d2 "surefire-reports") -ClassName "com.example.demo.H2SuiteTests" -Tests 240
    Write-SyntheticXml -DirPath (Join-Path $d2 "failsafe-reports") -ClassName "com.example.demo.postgres.PgSuitePostgresIT" -Tests 170
    $r2 = Invoke-VerifyJUnitIsolated -TargetDir $d2 -RequireFailsafe
    Assert-TestCase "JUnit-2 Augmentation acceptee (240+170=410)" ($r2.ExitCode -eq 0) "exit=$($r2.ExitCode)"

    # 3. Suite reduite a 1 + 1 (doit etre refusee sous la reference)
    $d3 = Join-Path $tempRoot "junit-reduced-1-1"
    Write-SyntheticXml -DirPath (Join-Path $d3 "surefire-reports") -ClassName "com.example.demo.MinimalTest" -Tests 1
    Write-SyntheticXml -DirPath (Join-Path $d3 "failsafe-reports") -ClassName "com.example.demo.postgres.MinimalPostgresIT" -Tests 1
    $r3 = Invoke-VerifyJUnitIsolated -TargetDir $d3 -RequireFailsafe
    Assert-TestCase "JUnit-3 Suite reduite 1+1 refusee" ($r3.ExitCode -ne 0 -and $r3.Output -match 'Regression') "exit=$($r3.ExitCode)"

    # 4. Rapport manquant (failsafe-reports absent)
    $d4 = Join-Path $tempRoot "junit-missing-failsafe"
    Write-SyntheticXml -DirPath (Join-Path $d4 "surefire-reports") -ClassName "com.example.demo.H2SuiteTests" -Tests 232
    $r4 = Invoke-VerifyJUnitIsolated -TargetDir $d4 -RequireFailsafe
    Assert-TestCase "JUnit-4 Rapport Failsafe manquant refuse" ($r4.ExitCode -ne 0 -and $r4.Output -match 'manquants') "exit=$($r4.ExitCode)"

    # 5. Rapport vide (0 test)
    $d5 = Join-Path $tempRoot "junit-empty-0"
    Write-SyntheticXml -DirPath (Join-Path $d5 "surefire-reports") -ClassName "com.example.demo.EmptyTests" -Tests 0
    Write-SyntheticXml -DirPath (Join-Path $d5 "failsafe-reports") -ClassName "com.example.demo.postgres.PgSuitePostgresIT" -Tests 163
    $r5 = Invoke-VerifyJUnitIsolated -TargetDir $d5 -RequireFailsafe
    Assert-TestCase "JUnit-5 Rapport vide (0 test) refuse" ($r5.ExitCode -ne 0 -and $r5.Output -match 'vide') "exit=$($r5.ExitCode)"

    # 6. XML invalide / corrompu
    $d6 = Join-Path $tempRoot "junit-invalid-xml"
    New-Item -ItemType Directory -Path (Join-Path $d6 "surefire-reports") -Force | Out-Null
    Set-Content -Path (Join-Path $d6 "surefire-reports\TEST-Broken.xml") -Value "<testsuite><unclosed" -Encoding UTF8
    Write-SyntheticXml -DirPath (Join-Path $d6 "failsafe-reports") -ClassName "com.example.demo.postgres.PgSuitePostgresIT" -Tests 163
    $r6 = Invoke-VerifyJUnitIsolated -TargetDir $d6 -RequireFailsafe
    Assert-TestCase "JUnit-6 XML invalide refuse" ($r6.ExitCode -ne 0 -and $r6.Output -match 'XML invalide') "exit=$($r6.ExitCode)"

    # 7. Test echoue (failures=1)
    $d7 = Join-Path $tempRoot "junit-failed-test"
    Write-SyntheticXml -DirPath (Join-Path $d7 "surefire-reports") -ClassName "com.example.demo.H2SuiteTests" -Tests 232 -Failures 1
    Write-SyntheticXml -DirPath (Join-Path $d7 "failsafe-reports") -ClassName "com.example.demo.postgres.PgSuitePostgresIT" -Tests 163
    $r7 = Invoke-VerifyJUnitIsolated -TargetDir $d7 -RequireFailsafe
    Assert-TestCase "JUnit-7 Test echoue refuse" ($r7.ExitCode -ne 0 -and $r7.Output -match 'Suite rouge') "exit=$($r7.ExitCode)"

    # 8. Test ignore (skipped=1)
    $d8 = Join-Path $tempRoot "junit-skipped-test"
    Write-SyntheticXml -DirPath (Join-Path $d8 "surefire-reports") -ClassName "com.example.demo.H2SuiteTests" -Tests 232 -Skipped 1
    Write-SyntheticXml -DirPath (Join-Path $d8 "failsafe-reports") -ClassName "com.example.demo.postgres.PgSuitePostgresIT" -Tests 163
    $r8 = Invoke-VerifyJUnitIsolated -TargetDir $d8 -RequireFailsafe
    Assert-TestCase "JUnit-8 Test ignore refuse" ($r8.ExitCode -ne 0 -and $r8.Output -match 'ignore') "exit=$($r8.ExitCode)"

    # 9. Double comptage entre Surefire et Failsafe
    $d9 = Join-Path $tempRoot "junit-double-count"
    Write-SyntheticXml -DirPath (Join-Path $d9 "surefire-reports") -ClassName "com.example.demo.DuplicateSuiteTests" -Tests 232
    Write-SyntheticXml -DirPath (Join-Path $d9 "failsafe-reports") -ClassName "com.example.demo.DuplicateSuiteTests" -Tests 163
    $r9 = Invoke-VerifyJUnitIsolated -TargetDir $d9 -RequireFailsafe
    Assert-TestCase "JUnit-9 Double comptage refuse" ($r9.ExitCode -ne 0 -and $r9.Output -match 'Double comptage') "exit=$($r9.ExitCode)"

    Write-Output "=== B. Simulations de pannes de nettoyage Compose (ci-compose-cleanup.ps1 avec shim Docker isole) ==="

    $mockBin = Join-Path $tempRoot "mock-bin"
    $mockWs  = Join-Path $tempRoot "mock-ws"
    New-Item -ItemType Directory -Path $mockBin -Force | Out-Null
    New-Item -ItemType Directory -Path $mockWs -Force | Out-Null
    Set-Content -Path (Join-Path $mockWs "compose.yaml") -Value "services: {}" -Encoding ASCII

    if ($IsLinux -or $IsMacOS) {
        $mockDockerPath = Join-Path $mockBin "docker"
        $mockScript = @'
#!/usr/bin/env sh
case "$1" in
  compose) exit "${MOCK_DOCKER_DOWN_EXIT:-0}" ;;
  ps)      [ -n "${MOCK_DOCKER_PS:-}" ] && echo "${MOCK_DOCKER_PS}"; exit 0 ;;
  volume)  [ -n "${MOCK_DOCKER_VOL:-}" ] && echo "${MOCK_DOCKER_VOL}"; exit 0 ;;
  network) [ -n "${MOCK_DOCKER_NET:-}" ] && echo "${MOCK_DOCKER_NET}"; exit 0 ;;
esac
exit 0
'@
        Set-Content -Path $mockDockerPath -Value $mockScript -Encoding ASCII
        & chmod +x $mockDockerPath
    } else {
        $mockDockerPath = Join-Path $mockBin "docker.cmd"
        $mockScript = @'
@echo off
if "%1"=="compose" exit /b %MOCK_DOCKER_DOWN_EXIT%
if "%1"=="ps" (
  if not "%MOCK_DOCKER_PS%"=="" echo %MOCK_DOCKER_PS%
  exit /b 0
)
if "%1"=="volume" (
  if not "%MOCK_DOCKER_VOL%"=="" echo %MOCK_DOCKER_VOL%
  exit /b 0
)
if "%1"=="network" (
  if not "%MOCK_DOCKER_NET%"=="" echo %MOCK_DOCKER_NET%
  exit /b 0
)
exit /b 0
'@
        Set-Content -Path $mockDockerPath -Value $mockScript -Encoding ASCII
    }

    # Cleanup-1 : Refus du projet 'smartcampus'
    $c1 = Invoke-CleanupWithMockDocker -ProjectName "smartcampus" -EnvFilePath "" -WorkspaceRoot $mockWs -MockBinDir $mockBin
    Assert-TestCase "Cleanup-1 Projet non CI 'smartcampus' refuse" ($c1.ExitCode -ne 0 -and $c1.Output -match 'REFUS DE NETTOYAGE') "exit=$($c1.ExitCode)"

    # Cleanup-2 : Nettoyage nominal verifie (0 residu, .env supprime)
    $env2 = Join-Path $tempRoot "sim2.env"
    Set-Content -Path $env2 -Value "POSTGRES_PASSWORD=dummy" -Encoding ASCII
    $c2 = Invoke-CleanupWithMockDocker -ProjectName "smartcampus-ci-sim-b1-abc1234" -EnvFilePath $env2 -WorkspaceRoot $mockWs -MockBinDir $mockBin -DownExitCode 0
    Assert-TestCase "Cleanup-2 Nettoyage nominal verifie et .env supprime" ($c2.ExitCode -eq 0 -and -not (Test-Path $env2)) "exit=$($c2.ExitCode) envExists=$(Test-Path $env2)"

    # Cleanup-3 : Echec docker compose down -> .env quand meme supprime et exit != 0 (non masque)
    $env3 = Join-Path $tempRoot "sim3.env"
    Set-Content -Path $env3 -Value "POSTGRES_PASSWORD=dummy" -Encoding ASCII
    $c3 = Invoke-CleanupWithMockDocker -ProjectName "smartcampus-ci-sim-b2-abc1234" -EnvFilePath $env3 -WorkspaceRoot $mockWs -MockBinDir $mockBin -DownExitCode 1
    Assert-TestCase "Cleanup-3 Echec down non masque + .env supprime" ($c3.ExitCode -ne 0 -and -not (Test-Path $env3) -and $c3.Output -match 'down -v a echoue') "exit=$($c3.ExitCode) envExists=$(Test-Path $env3)"

    # Cleanup-4 : Ressource residuelle (conteneur + volume) detectee apres down exit 0 -> exit != 0
    $env4 = Join-Path $tempRoot "sim4.env"
    Set-Content -Path $env4 -Value "POSTGRES_PASSWORD=dummy" -Encoding ASCII
    $c4 = Invoke-CleanupWithMockDocker -ProjectName "smartcampus-ci-sim-b3-abc1234" -EnvFilePath $env4 -WorkspaceRoot $mockWs -MockBinDir $mockBin -DownExitCode 0 -LeftoverContainers "deadbeef1234" -LeftoverVolumes "smartcampus-ci-sim-b3-abc1234_postgres_data"
    Assert-TestCase "Cleanup-4 Ressources residuelles detectees et signalees" ($c4.ExitCode -ne 0 -and -not (Test-Path $env4) -and $c4.Output -match 'Conteneur\(s\) residuel' -and $c4.Output -match 'Volume\(s\) residuel') "exit=$($c4.ExitCode) envExists=$(Test-Path $env4)"

    # Cleanup-5 : compose.yaml manquant -> .env supprime et exit != 0
    $env5 = Join-Path $tempRoot "sim5.env"
    Set-Content -Path $env5 -Value "POSTGRES_PASSWORD=dummy" -Encoding ASCII
    $emptyWs = Join-Path $tempRoot "empty-ws"
    New-Item -ItemType Directory -Path $emptyWs -Force | Out-Null
    $c5 = Invoke-CleanupWithMockDocker -ProjectName "smartcampus-ci-sim-b4-abc1234" -EnvFilePath $env5 -WorkspaceRoot $emptyWs -MockBinDir $mockBin
    Assert-TestCase "Cleanup-5 compose.yaml absent signale + .env supprime" ($c5.ExitCode -ne 0 -and -not (Test-Path $env5)) "exit=$($c5.ExitCode) envExists=$(Test-Path $env5)"

    Write-Output "=== C. Tests controles Terraform Validation (ci-terraform-validate.ps1 en dossiers isoles) ==="
    $pwshExeTf = if ($IsLinux -or $IsMacOS) { "pwsh" } else { "powershell.exe" }
    $repoRoot = (Resolve-Path (Join-Path $ScriptsDir "..\..")).Path
    $realTfDir = Join-Path $repoRoot "infra\terraform\environments\smartcampus-k8s"

    function Invoke-TfValidateIsolated {
        param([string]$TargetTfDir)
        $prev = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $out = & $pwshExeTf -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $tfValScript -TerraformDir $TargetTfDir 2>&1
            $code = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prev
        }
        return [PSCustomObject]@{
            ExitCode = $code
            Output   = ((($out | ForEach-Object { "$_" }) -join " ") -replace '\s+', ' ')
        }
    }

    # TF-1 : Dossier smartcampus-k8s reel valide (fmt + lockfile + init -backend=false + validate)
    $t1 = Invoke-TfValidateIsolated -TargetTfDir $realTfDir
    Assert-TestCase "TF-1 Configuration smartcampus-k8s valide (fmt/lock/init/validate)" ($t1.ExitCode -eq 0) "exit=$($t1.ExitCode)"

    # TF-2 : Absence de .terraform.lock.hcl refusee
    $tfNoLock = Join-Path $tempRoot "tf-no-lock"
    New-Item -ItemType Directory -Path $tfNoLock -Force | Out-Null
    Copy-Item (Join-Path $realTfDir "*.tf") $tfNoLock -Force
    $t2 = Invoke-TfValidateIsolated -TargetTfDir $tfNoLock
    Assert-TestCase "TF-2 Lockfile manquant refuse" ($t2.ExitCode -ne 0 -and $t2.Output -match 'lock\.hcl') "exit=$($t2.ExitCode)"

    # TF-3 : Fichier .tf mal formate refuse
    $tfBadFmt = Join-Path $tempRoot "tf-bad-fmt"
    New-Item -ItemType Directory -Path $tfBadFmt -Force | Out-Null
    Copy-Item (Join-Path $realTfDir "*.tf") $tfBadFmt -Force
    Copy-Item (Join-Path $realTfDir ".terraform.lock.hcl") $tfBadFmt -Force
    Set-Content -Path (Join-Path $tfBadFmt "bad.tf") -Value 'locals {   a="b"   }' -Encoding UTF8
    $t3 = Invoke-TfValidateIsolated -TargetTfDir $tfBadFmt
    Assert-TestCase "TF-3 HCL mal formate refuse par fmt -check" ($t3.ExitCode -ne 0 -and $t3.Output -match 'fmt') "exit=$($t3.ExitCode)"

    # TF-4 : Presence d'un fichier terraform.tfstate interdite et refusee
    $tfWithState = Join-Path $tempRoot "tf-with-state"
    New-Item -ItemType Directory -Path $tfWithState -Force | Out-Null
    Copy-Item (Join-Path $realTfDir "*.tf") $tfWithState -Force
    Copy-Item (Join-Path $realTfDir ".terraform.lock.hcl") $tfWithState -Force
    Set-Content -Path (Join-Path $tfWithState "terraform.tfstate") -Value '{}' -Encoding UTF8
    $t4 = Invoke-TfValidateIsolated -TargetTfDir $tfWithState
    Assert-TestCase "TF-4 Presence de terraform.tfstate refusee" ($t4.ExitCode -ne 0 -and $t4.Output -match 'terraform\.tfstate') "exit=$($t4.ExitCode)"

    Write-Output "=== D. Tests securite Secret PostgreSQL et garde-fous Terraform destroy (test-deploy-terraform-lab.ps1) ==="
    $deployTestScript = Join-Path $ScriptsDir "test-deploy-terraform-lab.ps1"
    if (-not (Test-Path -LiteralPath $deployTestScript)) {
        Assert-TestCase "M29B Suite test-deploy-terraform-lab.ps1" $false "script introuvable: $deployTestScript"
    } else {
        $prevPref = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $m29bOut = & $pwshExeTf -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $deployTestScript -WorkspaceRoot $repoRoot 2>&1
            $m29bCode = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevPref
        }
        $m29bOut | ForEach-Object { Write-Output "$_" }
        Assert-TestCase "M29B/29C Suite complete gestion Secret + garde-fous destroy (14/14)" ($m29bCode -eq 0) "exit=$m29bCode"
    }

    Write-Output "=== E. Tests automatises livraison continue CD & rollback (test-cd-scripts.ps1) ==="
    $cdTestScript = Join-Path $ScriptsDir "test-cd-scripts.ps1"
    if (-not (Test-Path -LiteralPath $cdTestScript)) {
        Assert-TestCase "M30 Suite test-cd-scripts.ps1" $false "script introuvable: $cdTestScript"
    } else {
        $prevPrefCd = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $m30Out = & $pwshExeTf -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $cdTestScript -WorkspaceRoot $repoRoot 2>&1
            $m30Code = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevPrefCd
        }
        $m30Out | ForEach-Object { Write-Output "$_" }
        Assert-TestCase "M30 Suite complete CD provenance/verrou/image/refus/deploiement/smoke/rollback" ($m30Code -eq 0) "exit=$m30Code"
    }

    Write-Output "=== Bilan tests automatises CI : $passed PASS, $failed FAIL ==="
    if ($failed -gt 0) {
        foreach ($f in $failures) { Write-Error "Echec test CI : $f" }
        exit 1
    }
    exit 0
} finally {
    if (Test-Path -LiteralPath $tempRoot) {
        Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
