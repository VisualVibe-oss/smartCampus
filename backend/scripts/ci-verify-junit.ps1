<#
.SYNOPSIS
    Valide strictement les rapports JUnit XML Surefire (H2) et Failsafe (PostgreSQL 17) sans double comptage.
.DESCRIPTION
    Refuse :
      - les repertoires ou fichiers XML manquants,
      - une suite vide (0 test),
      - tout echec, erreur ou test ignore (skipped > 0),
      - les suites incompletes si -RequireFailsafe est active.
    Exporte un bilan JSON non sensible pour archivage Jenkins.
#>
param(
    [string]$TargetDir = "backend\demo\target",
    [switch]$RequireFailsafe,
    [int]$MinSurefireTests = 1,
    [int]$MinFailsafeTests = 1,
    [string]$OutputJson = ""
)

$ErrorActionPreference = 'Stop'

function Read-JUnitSuiteDirectory {
    param(
        [string]$DirectoryPath,
        [string]$Label
    )
    if (-not (Test-Path -LiteralPath $DirectoryPath)) {
        return [PSCustomObject]@{
            Label   = $Label
            Present = $false
            Files   = 0
            Tests   = 0
            Failures = 0
            Errors  = 0
            Skipped = 0
            Classes = @()
        }
    }

    $xmlFiles = @(Get-ChildItem -LiteralPath $DirectoryPath -Filter "TEST-*.xml" -File | Sort-Object Name)
    $tests = 0
    $failures = 0
    $errors = 0
    $skipped = 0
    $classes = New-Object System.Collections.Generic.List[string]

    foreach ($file in $xmlFiles) {
        [xml]$doc = Get-Content -LiteralPath $file.FullName -Raw
        $suite = $doc.testsuite
        if ($null -eq $suite) {
            throw "Fichier JUnit XML invalide (balise <testsuite> absente) : $($file.FullName)"
        }
        $t = [int]$suite.tests
        $f = [int]$suite.failures
        $e = [int]$suite.errors
        $s = [int]$suite.skipped
        $tests += $t
        $failures += $f
        $errors += $e
        $skipped += $s
        $classes.Add("$($suite.name)")
    }

    return [PSCustomObject]@{
        Label    = $Label
        Present  = $true
        Files    = $xmlFiles.Count
        Tests    = $tests
        Failures = $failures
        Errors   = $errors
        Skipped  = $skipped
        Classes  = @($classes)
    }
}

$surefireDir = Join-Path $TargetDir "surefire-reports"
$failsafeDir = Join-Path $TargetDir "failsafe-reports"

$surefire = Read-JUnitSuiteDirectory -DirectoryPath $surefireDir -Label "Surefire (H2)"
$failsafe = Read-JUnitSuiteDirectory -DirectoryPath $failsafeDir -Label "Failsafe (PostgreSQL 17)"

# Verification de non-chevauchement entre Surefire et Failsafe (pas de double comptage H2)
$overlap = @($surefire.Classes | Where-Object { $failsafe.Classes -contains $_ })

$totalTests    = $surefire.Tests + $failsafe.Tests
$totalFailures = $surefire.Failures + $failsafe.Failures
$totalErrors   = $surefire.Errors + $failsafe.Errors
$totalSkipped  = $surefire.Skipped + $failsafe.Skipped

Write-Output "=== Verification stricte des rapports JUnit XML ==="
Write-Output ("Surefire (H2)            : fichiers={0}, tests={1}, failures={2}, errors={3}, skipped={4}" -f $surefire.Files, $surefire.Tests, $surefire.Failures, $surefire.Errors, $surefire.Skipped)
Write-Output ("Failsafe (PostgreSQL 17) : fichiers={0}, tests={1}, failures={2}, errors={3}, skipped={4}" -f $failsafe.Files, $failsafe.Tests, $failsafe.Failures, $failsafe.Errors, $failsafe.Skipped)
Write-Output ("Total unique             : tests={0}, failures={1}, errors={2}, skipped={3}, overlap={4}" -f $totalTests, $totalFailures, $totalErrors, $totalSkipped, $overlap.Count)

$errorsList = New-Object System.Collections.Generic.List[string]

if (-not $surefire.Present -or $surefire.Files -eq 0) {
    $errorsList.Add("Rapports Surefire manquants dans $surefireDir")
}
if ($surefire.Tests -lt $MinSurefireTests) {
    $errorsList.Add("Nombre de tests Surefire insuffisant : $($surefire.Tests) < $MinSurefireTests")
}
if ($RequireFailsafe) {
    if (-not $failsafe.Present -or $failsafe.Files -eq 0) {
        $errorsList.Add("Rapports Failsafe manquants dans $failsafeDir (suite PostgreSQL 17 requise)")
    } elseif ($failsafe.Tests -lt $MinFailsafeTests) {
        $errorsList.Add("Nombre de tests Failsafe insuffisant : $($failsafe.Tests) < $MinFailsafeTests")
    }
}
if ($overlap.Count -gt 0) {
    $errorsList.Add("Double comptage detecte entre Surefire et Failsafe : $($overlap -join ', ')")
}
if ($totalFailures -gt 0) {
    $errorsList.Add("Suite rouge : $totalFailures echec(s) JUnit detecte(s)")
}
if ($totalErrors -gt 0) {
    $errorsList.Add("Suite rouge : $totalErrors erreur(s) JUnit detectee(s)")
}
if ($totalSkipped -gt 0) {
    $errorsList.Add("Suite incomplete : $totalSkipped test(s) ignore(s)/desactive(s) detecte(s)")
}

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $outDir = Split-Path -Parent $OutputJson
    if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
        New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    }
    $summary = [ordered]@{
        generatedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        passed         = ($errorsList.Count -eq 0)
        surefire       = [ordered]@{
            files    = $surefire.Files
            tests    = $surefire.Tests
            failures = $surefire.Failures
            errors   = $surefire.Errors
            skipped  = $surefire.Skipped
        }
        failsafe       = [ordered]@{
            required = [bool]$RequireFailsafe
            files    = $failsafe.Files
            tests    = $failsafe.Tests
            failures = $failsafe.Failures
            errors   = $failsafe.Errors
            skipped  = $failsafe.Skipped
        }
        totalUnique    = [ordered]@{
            tests    = $totalTests
            failures = $totalFailures
            errors   = $totalErrors
            skipped  = $totalSkipped
            overlap  = $overlap.Count
        }
        errors         = @($errorsList)
    }
    $summary | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
}

if ($errorsList.Count -gt 0) {
    foreach ($err in $errorsList) {
        Write-Error $err
    }
    exit 1
}

Write-Output "[PASS] Rapports JUnit XML complets, sans doublon et 100 % verts ($totalTests tests)."
exit 0
