<#
.SYNOPSIS
    Verifie les prerequis reels de l'agent CI (Windows ou Linux) avant l'execution du pipeline SmartCampus.
.DESCRIPTION
    Controle la presence et l'accessibilite effective par le compte d'execution courant de :
    Git, JDK 21, Maven Wrapper, Node.js/npm (avec frontend/package-lock.json),
    Docker Engine (daemon), Docker Compose, PowerShell et Terraform.
    Audite egalement a titre informatif kubectl.
    N'exporte ni variables d'environnement brutes ni secrets.
#>
param(
    [string]$WorkspaceRoot = (Get-Location).Path,
    [string]$OutputJson = "",
    [switch]$SkipDockerChecks
)

$ErrorActionPreference = 'Stop'
$failures = New-Object System.Collections.Generic.List[string]
$checks = [ordered]@{}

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
        FirstLine = if ($text) { ($text -split "`r?`n")[0].Trim() } else { "" }
    }
}

function Add-CheckResult {
    param(
        [string]$Key,
        [bool]$Ok,
        [string]$Detail,
        [bool]$Required = $true
    )
    $status = if ($Ok) { "PASS" } elseif ($Required) { "FAIL" } else { "INFO" }
    Write-Output "[$status] $Key : $Detail"
    $checks[$Key] = [ordered]@{
        status   = $status
        required = $Required
        detail   = $Detail
    }
    if (-not $Ok -and $Required) {
        $failures.Add("$Key ($Detail)")
    }
}

Write-Output "=== Verification des prerequis de l'agent CI SmartCampus ==="

# Identite d'execution reelle (ne jamais supposer l'environnement interactif)
$whoami = Invoke-NativeCapture -FilePath "whoami" -Arguments @()
$osName = if ($IsLinux) { "Linux" } elseif ($IsMacOS) { "macOS" } else { "Windows" }
Add-CheckResult -Key "agent_identity" -Ok ($whoami.ExitCode -eq 0) -Detail "OS=$osName user=$($whoami.FirstLine)" -Required $true

# Runtime PowerShell : Windows PowerShell 5.1 suffit sur l'agent Windows CI.
# Sur Linux/macOS, les scripts communs exigent toujours PowerShell 7+.
$isWindowsAgent = -not ($IsLinux -or $IsMacOS)
$requiredPowerShellVersion = if ($isWindowsAgent) { [version]'5.1' } else { [version]'7.0' }
$powerShellOk = $PSVersionTable.PSVersion -ge $requiredPowerShellVersion
Add-CheckResult -Key "powershell_runtime" -Ok $powerShellOk `
    -Detail "Requis>=$requiredPowerShellVersion, trouve=$($PSVersionTable.PSVersion.ToString()) Edition=$($PSVersionTable.PSEdition)" `
    -Required $true

# Git
$gitRes = Invoke-NativeCapture -FilePath "git" -Arguments @("--version")
Add-CheckResult -Key "git" -Ok ($gitRes.ExitCode -eq 0) -Detail $gitRes.FirstLine -Required $true

# JDK 21 minimum : un JDK plus recent peut compiler/executer la cible Java 21 du pom.xml.
$javaRes = Invoke-NativeCapture -FilePath "java" -Arguments @("-version")
$javaVersionMatch = [regex]::Match($javaRes.Output, '(?im)\bversion\s+"?(?<major>\d+)')
$javaMajor = if ($javaVersionMatch.Success) { [int]$javaVersionMatch.Groups['major'].Value } else { 0 }
$javaOk = ($javaRes.ExitCode -eq 0) -and ($javaMajor -ge 21)
Add-CheckResult -Key "java_21_or_newer" -Ok $javaOk `
    -Detail "$($javaRes.FirstLine) (version majeure=$javaMajor, minimum=21)" -Required $true

# Maven Wrapper
$mvnwDir = Join-Path $WorkspaceRoot "backend\demo"
if ($osName -eq "Windows") {
    $mvnwPath = Join-Path $mvnwDir "mvnw.cmd"
    $mvnwExists = Test-Path -LiteralPath $mvnwPath
    if ($mvnwExists) {
        Push-Location $mvnwDir
        try {
            $mvnwRes = Invoke-NativeCapture -FilePath "cmd.exe" -Arguments @("/c", "mvnw.cmd", "-version")
        } finally {
            Pop-Location
        }
        $mvnwOk = ($mvnwRes.ExitCode -eq 0) -and ($mvnwRes.Output -match 'Apache Maven')
        Add-CheckResult -Key "maven_wrapper" -Ok $mvnwOk -Detail $mvnwRes.FirstLine -Required $true
    } else {
        Add-CheckResult -Key "maven_wrapper" -Ok $false -Detail "Fichier introuvable: $mvnwPath" -Required $true
    }
} else {
    $mvnwPath = Join-Path $mvnwDir "mvnw"
    $mvnwExists = Test-Path -LiteralPath $mvnwPath
    if ($mvnwExists) {
        Push-Location $mvnwDir
        try {
            $mvnwRes = Invoke-NativeCapture -FilePath "sh" -Arguments @("./mvnw", "-version")
        } finally {
            Pop-Location
        }
        $mvnwOk = ($mvnwRes.ExitCode -eq 0) -and ($mvnwRes.Output -match 'Apache Maven')
        Add-CheckResult -Key "maven_wrapper" -Ok $mvnwOk -Detail $mvnwRes.FirstLine -Required $true
    } else {
        Add-CheckResult -Key "maven_wrapper" -Ok $false -Detail "Fichier introuvable: $mvnwPath" -Required $true
    }
}

# Docker Engine + droits effectifs du compte de service sur le daemon
if ($SkipDockerChecks) {
    Add-CheckResult -Key "docker_engine" -Ok $false -Detail "Ignore explicitement (mode PR non fiable sans acces Docker)" -Required $false
    Add-CheckResult -Key "docker_compose" -Ok $false -Detail "Ignore explicitement (mode PR non fiable sans acces Docker)" -Required $false
} else {
    $dockerVer = Invoke-NativeCapture -FilePath "docker" -Arguments @("version", "--format", "client={{.Client.Version}} server={{.Server.Version}}")
    $dockerInfo = Invoke-NativeCapture -FilePath "docker" -Arguments @("info", "--format", "os={{.OperatingSystem}} ostype={{.OSType}}")
    $dockerOk = ($dockerVer.ExitCode -eq 0) -and ($dockerInfo.ExitCode -eq 0) -and ($dockerVer.Output -match 'server=\S+')
    $dockerDetail = if ($dockerOk) { "$($dockerVer.FirstLine) ($($dockerInfo.FirstLine))" } else { "client/server inaccessible: $($dockerVer.FirstLine) $($dockerInfo.FirstLine)".Trim() }
    Add-CheckResult -Key "docker_engine" -Ok $dockerOk -Detail $dockerDetail -Required $true

    $composeVer = Invoke-NativeCapture -FilePath "docker" -Arguments @("compose", "version")
    Add-CheckResult -Key "docker_compose" -Ok ($composeVer.ExitCode -eq 0) -Detail $composeVer.FirstLine -Required $true
}

# Audit informatif des capacites supplementaires (non bloquant pour CI Mission 28)
$kubectlRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments @("version", "--client")
$kubectlDetail = if ($kubectlRes.ExitCode -eq 0) { $kubectlRes.FirstLine } else { "absent du PATH de l'agent Jenkins" }
Add-CheckResult -Key "kubectl_audit" -Ok ($kubectlRes.ExitCode -eq 0) -Detail $kubectlDetail -Required $false

$tfRes = Invoke-NativeCapture -FilePath "terraform" -Arguments @("version")
$tfSource = "process-PATH"
if ($tfRes.ExitCode -ne 0 -and -not ($IsLinux -or $IsMacOS)) {
    $machinePath = [Environment]::GetEnvironmentVariable("Path", "Machine")
    $userPath    = [Environment]::GetEnvironmentVariable("Path", "User")
    $env:Path    = @($env:Path, $machinePath, $userPath) -join ";"
    $tfRes = Invoke-NativeCapture -FilePath "terraform" -Arguments @("version")
    if ($tfRes.ExitCode -eq 0) { $tfSource = "windows-registry-PATH" }
}
$tfDetail = if ($tfRes.ExitCode -eq 0) { "$($tfRes.FirstLine) ($tfSource)" } else { "binaire natif absent du PATH de l'agent Jenkins" }
Add-CheckResult -Key "terraform_audit" -Ok ($tfRes.ExitCode -eq 0) -Detail $tfDetail -Required $true

# Node.js + npm et lockfile frontend reel (obligatoires pour npm ci)
$nodeRes = Invoke-NativeCapture -FilePath "node" -Arguments @("--version")
Add-CheckResult -Key "node_js" -Ok ($nodeRes.ExitCode -eq 0 -and $nodeRes.FirstLine -match '^v(2[4-9]|[3-9][0-9])\.') -Detail $nodeRes.FirstLine -Required $true

$npmRes = Invoke-NativeCapture -FilePath "npm" -Arguments @("--version")
Add-CheckResult -Key "npm" -Ok ($npmRes.ExitCode -eq 0) -Detail $npmRes.FirstLine -Required $true

$frontendLock = Join-Path $WorkspaceRoot "frontend\package-lock.json"
$frontendPkg  = Join-Path $WorkspaceRoot "frontend\package.json"
$frontendOk   = (Test-Path -LiteralPath $frontendLock) -and (Test-Path -LiteralPath $frontendPkg)
Add-CheckResult -Key "frontend_lockfile" -Ok $frontendOk `
    -Detail $(if ($frontendOk) { "frontend/package-lock.json present (npm ci)" } else { "frontend/package-lock.json ou package.json ABSENT — aucun succes fictif" }) `
    -Required $true

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $outDir = Split-Path -Parent $OutputJson
    if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
        New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    }
    $report = [ordered]@{
        generatedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        passed         = ($failures.Count -eq 0)
        failureCount   = $failures.Count
        checks         = $checks
    }
    $report | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "=== Bilan prerequis : $($failures.Count) echec(s) bloquant(s) ==="
if ($failures.Count -gt 0) {
    foreach ($f in $failures) { Write-Error "Prerequis manquant ou invalide : $f" }
    exit 1
}
exit 0
