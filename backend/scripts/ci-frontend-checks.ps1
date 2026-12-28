<#
.SYNOPSIS
    Verifie reellement le module frontend Next.js : lockfile, npm ci, lint,
    typecheck, tests unitaires (rapport JUnit) et build de production.
.DESCRIPTION
    Aucun controle n'est declare reussi s'il n'a pas ete execute : chaque etape
    native est verifiee via son code de sortie, puis un bilan JSON non sensible
    est ecrit. Le build de production est effectue avec le rewrite same-origin
    SMARTCAMPUS_API_INTERNAL_URL=cible Kubernetes interne du backend.
    N'installe ni ne met a jour d'outils systeme, ne touche pas a Kubernetes.
#>
param(
    [string]$WorkspaceRoot = (Get-Location).Path,
    [string]$OutputJson = "",
    [string]$InternalApiOrigin = "http://smartcampus:80",
    [string]$JunitFile = ""
)

$ErrorActionPreference = 'Stop'
$frontendDir = Join-Path $WorkspaceRoot "frontend"
$lockFile    = Join-Path $frontendDir "package-lock.json"
$pkgFile     = Join-Path $frontendDir "package.json"
$dockerfile  = Join-Path $frontendDir "Dockerfile"

if (-not (Test-Path -LiteralPath $lockFile)) {
    throw "SECURITE CI : frontend/package-lock.json absent. npm ci exige un lockfile versionne reel (aucun npm install implicite)."
}
if (-not (Test-Path -LiteralPath $pkgFile)) {
    throw "frontend/package.json introuvable : $pkgFile"
}
if (-not (Test-Path -LiteralPath $dockerfile)) {
    throw "frontend/Dockerfile introuvable : $dockerfile"
}

# Validation stricte de l'origine API interne (http/https, origine seule, sans chemin)
try {
    $parsed = [Uri]$InternalApiOrigin
} catch {
    throw "SMARTCAMPUS_API_INTERNAL_URL invalide : '$InternalApiOrigin'"
}
if ($parsed.Scheme -notin @('http', 'https') -or $parsed.AbsolutePath -ne '/' -or $parsed.Query -or $parsed.Fragment) {
    throw "SECURITE : SMARTCAMPUS_API_INTERNAL_URL doit etre une origine http(s) sans chemin (recu: '$InternalApiOrigin')."
}

# Windows PowerShell 5.1 echoue sur ce package-lock avec ConvertFrom-Json.
# On lit le champ de version racine; npm ci valide ensuite le JSON complet.
$lockText = Get-Content -LiteralPath $lockFile -Raw
$lockText = $lockText.TrimStart([char]0xFEFF)
$lockVersionMatch = [regex]::Match($lockText, '(?m)^\s*"lockfileVersion"\s*:\s*(\d+)\s*,?\s*$')
if (-not $lockVersionMatch.Success) {
    throw "frontend/package-lock.json invalide : lockfileVersion absent ou illisible."
}
$lockfileVersion = $lockVersionMatch.Groups[1].Value

if ([string]::IsNullOrWhiteSpace($JunitFile)) {
    $JunitFile = Join-Path $frontendDir "test-results\junit.xml"
}

$checks = [ordered]@{}
function Invoke-FrontendStep {
    param(
        [string]$Key,
        [string[]]$Arguments,
        [string]$Description,
        [hashtable]$ExtraEnv = @{}
    )
    Write-Output "=== $Description ==="
    $savedEnv = @{}
    foreach ($k in $ExtraEnv.Keys) {
        $savedEnv[$k] = [Environment]::GetEnvironmentVariable($k)
        [Environment]::SetEnvironmentVariable($k, [string]$ExtraEnv[$k])
    }
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        Push-Location $frontendDir
        try {
            & npm @Arguments 2>&1
            $code = $LASTEXITCODE
        } finally {
            Pop-Location
        }
    } finally {
        $ErrorActionPreference = $prev
        foreach ($k in $savedEnv.Keys) {
            [Environment]::SetEnvironmentVariable($k, $savedEnv[$k])
        }
    }
    $checks[$Key] = [ordered]@{ status = $(if ($code -eq 0) { 'PASS' } else { 'FAIL' }); exitCode = $code }
    if ($code -ne 0) {
        throw "Echec de $Description (npm exit=$code)"
    }
}

Write-Output "=== Verification frontend SmartCampus (lockfileVersion=$lockfileVersion) ==="

Invoke-FrontendStep -Key "npmCi" -Arguments @("ci", "--no-audit", "--no-fund") -Description "npm ci (lockfile verrouille)"
Invoke-FrontendStep -Key "lint" -Arguments @("run", "lint") -Description "ESLint (--max-warnings 0)"
Invoke-FrontendStep -Key "typecheck" -Arguments @("run", "typecheck") -Description "TypeScript tsc --noEmit"

$junitDir = Split-Path -Parent $JunitFile
if (-not (Test-Path -LiteralPath $junitDir)) {
    New-Item -ItemType Directory -Path $junitDir -Force | Out-Null
}
if (Test-Path -LiteralPath $JunitFile) {
    Remove-Item -LiteralPath $JunitFile -Force
}

$reporterArgs = @("test", "--", "--reporter=default", "--reporter=junit", "--outputFile=$JunitFile")
Invoke-FrontendStep -Key "unitTests" -Arguments $reporterArgs -Description "Vitest tests unitaires + rapport JUnit"

if (-not (Test-Path -LiteralPath $JunitFile)) {
    throw "Rapport JUnit Vitest absent : $JunitFile (aucun succes fictif declare)."
}
[xml]$junitXml = Get-Content -LiteralPath $JunitFile -Raw
$totalTests = [int]$junitXml.testsuites.tests
$failCount  = [int]$junitXml.testsuites.failures + [int]$junitXml.testsuites.errors
if ($totalTests -le 0 -or $failCount -ne 0) {
    throw "Rapport JUnit Vitest invalide : tests=$totalTests failures=$failCount"
}
$checks['unitTests']['testCount'] = $totalTests
$checks['unitTests']['junitFile'] = "frontend/test-results/junit.xml"

Invoke-FrontendStep -Key "nextBuild" -Arguments @("run", "build") `
    -Description "Next.js build de production (rewrite /api -> $InternalApiOrigin)" `
    -ExtraEnv @{ SMARTCAMPUS_API_INTERNAL_URL = $InternalApiOrigin; NEXT_PUBLIC_API_BASE_URL = ""; NEXT_PUBLIC_AUTH_MODE = "opaque" }

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $outDir = Split-Path -Parent $OutputJson
    if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
        New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    }
    $summary = [ordered]@{
        generatedAtUtc     = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        lockfileVersion    = $lockfileVersion
        internalApiOrigin  = $InternalApiOrigin
        unitTestCount      = $totalTests
        checks             = $checks
        passed             = $true
    }
    $summary | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "=== Bilan frontend : PASS (lockfileVersion=$lockfileVersion, $totalTests tests unitaires, build Next.js) ==="
exit 0
