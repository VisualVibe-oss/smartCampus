<#
.SYNOPSIS
    Valide strictement les rapports JUnit XML Surefire (H2) et Failsafe (PostgreSQL 17)
    contre la reference minimale versionnee (junit-baseline.json), sans double comptage.
.DESCRIPTION
    Refuse :
      - la reference minimale manquante ou invalide,
      - les repertoires ou fichiers XML manquants,
      - une suite vide (0 test) ou un fichier XML invalide / corrompu,
      - toute baisse sous les seuils de reference (232 Surefire, 163 Failsafe, 395 total),
      - tout echec, erreur ou test ignore (skipped > 0),
      - tout double comptage entre Surefire et Failsafe.
    Accepte toute augmentation du nombre de tests au-dessus des seuils de reference.
    Exporte un bilan JSON non sensible pour archivage Jenkins.
#>
param(
    [string]$TargetDir = "backend\demo\target",
    [switch]$RequireFailsafe,
    [string]$BaselineFile = (Join-Path $PSScriptRoot "junit-baseline.json"),
    [int]$MinSurefireTests = -1,
    [int]$MinFailsafeTests = -1,
    [int]$MinTotalTests = -1,
    [string]$OutputJson = ""
)

$ErrorActionPreference = 'Stop'

# 1. Charger la reference minimale centralisee (unique source de verite Windows/Linux)
if (-not (Test-Path -LiteralPath $BaselineFile)) {
    Write-Error "Fichier de reference JUnit introuvable : $BaselineFile"
    exit 1
}

try {
    $baseline = Get-Content -LiteralPath $BaselineFile -Raw | ConvertFrom-Json
} catch {
    Write-Error "Fichier de reference JUnit JSON invalide ($BaselineFile) : $($_.Exception.Message)"
    exit 1
}

if ($null -eq $baseline.minSurefireTests -or $null -eq $baseline.minFailsafeTests -or $null -eq $baseline.minTotalTests) {
    Write-Error "Reference JUnit incomplete dans $BaselineFile (minSurefireTests, minFailsafeTests et minTotalTests requis)."
    exit 1
}

$effectiveMinSurefire = if ($MinSurefireTests -ge 0) { $MinSurefireTests } else { [int]$baseline.minSurefireTests }
$effectiveMinFailsafe = if ($MinFailsafeTests -ge 0) { $MinFailsafeTests } else { [int]$baseline.minFailsafeTests }
$effectiveMinTotal    = if ($MinTotalTests -ge 0) { $MinTotalTests } else { [int]$baseline.minTotalTests }

if ($effectiveMinSurefire -lt 1 -or ($RequireFailsafe -and ($effectiveMinFailsafe -lt 1 -or $effectiveMinTotal -lt 1))) {
    Write-Error "Seuils minimaux JUnit invalides (surefire=$effectiveMinSurefire, failsafe=$effectiveMinFailsafe, total=$effectiveMinTotal)."
    exit 1
}

function Read-JUnitSuiteDirectory {
    param(
        [string]$DirectoryPath,
        [string]$Label,
        [System.Collections.Generic.List[string]]$ParseErrors
    )
    if (-not (Test-Path -LiteralPath $DirectoryPath)) {
        return [PSCustomObject]@{
            Label    = $Label
            Present  = $false
            Files    = 0
            Tests    = 0
            Failures = 0
            Errors   = 0
            Skipped  = 0
            Classes  = @()
        }
    }

    $xmlFiles = @(Get-ChildItem -LiteralPath $DirectoryPath -Filter "TEST-*.xml" -File | Sort-Object Name)
    $tests = 0
    $failures = 0
    $errors = 0
    $skipped = 0
    $classes = New-Object System.Collections.Generic.List[string]

    foreach ($file in $xmlFiles) {
        try {
            $raw = Get-Content -LiteralPath $file.FullName -Raw
            if ([string]::IsNullOrWhiteSpace($raw)) {
                $ParseErrors.Add("Fichier JUnit XML vide : $($file.Name)")
                continue
            }
            [xml]$doc = $raw
        } catch {
            $ParseErrors.Add("Fichier JUnit XML invalide ($($file.Name)) : $($_.Exception.Message)")
            continue
        }

        $suite = $doc.testsuite
        if ($null -eq $suite) {
            $ParseErrors.Add("Balise racine <testsuite> absente dans $($file.Name)")
            continue
        }

        $t = 0; $f = 0; $e = 0; $s = 0
        if (-not [int]::TryParse("$($suite.tests)", [ref]$t) -or $t -lt 0) {
            $ParseErrors.Add("Attribut 'tests' invalide dans $($file.Name) : '$($suite.tests)'")
            continue
        }
        if (-not [int]::TryParse("$($suite.failures)", [ref]$f) -or $f -lt 0) {
            $ParseErrors.Add("Attribut 'failures' invalide dans $($file.Name) : '$($suite.failures)'")
            continue
        }
        if (-not [int]::TryParse("$($suite.errors)", [ref]$e) -or $e -lt 0) {
            $ParseErrors.Add("Attribut 'errors' invalide dans $($file.Name) : '$($suite.errors)'")
            continue
        }
        if (-not [int]::TryParse("$($suite.skipped)", [ref]$s) -or $s -lt 0) {
            $ParseErrors.Add("Attribut 'skipped' invalide dans $($file.Name) : '$($suite.skipped)'")
            continue
        }

        $tests += $t
        $failures += $f
        $errors += $e
        $skipped += $s

        $suiteName = "$($suite.name)".Trim()
        if ([string]::IsNullOrWhiteSpace($suiteName)) {
            $suiteName = $file.BaseName
        }
        $classes.Add($suiteName)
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

$errorsList = New-Object System.Collections.Generic.List[string]
$surefireDir = Join-Path $TargetDir "surefire-reports"
$failsafeDir = Join-Path $TargetDir "failsafe-reports"

$surefire = Read-JUnitSuiteDirectory -DirectoryPath $surefireDir -Label "Surefire (H2)" -ParseErrors $errorsList
$failsafe = Read-JUnitSuiteDirectory -DirectoryPath $failsafeDir -Label "Failsafe (PostgreSQL 17)" -ParseErrors $errorsList

# Verification de non-chevauchement entre Surefire et Failsafe (pas de double comptage H2)
$overlap = @($surefire.Classes | Where-Object { $failsafe.Classes -contains $_ })
# Verification egalement des doublons internes a un meme repertoire
$dupSurefire = @($surefire.Classes | Group-Object | Where-Object { $_.Count -gt 1 } | Select-Object -ExpandProperty Name)
$dupFailsafe = @($failsafe.Classes | Group-Object | Where-Object { $_.Count -gt 1 } | Select-Object -ExpandProperty Name)

$totalTests    = $surefire.Tests + $failsafe.Tests
$totalFailures = $surefire.Failures + $failsafe.Failures
$totalErrors   = $surefire.Errors + $failsafe.Errors
$totalSkipped  = $surefire.Skipped + $failsafe.Skipped

Write-Output "=== Verification stricte des rapports JUnit XML ==="
Write-Output ("Reference minimale       : Surefire>={0}, Failsafe>={1}, Total>={2} (source: {3})" -f $effectiveMinSurefire, $effectiveMinFailsafe, $effectiveMinTotal, $BaselineFile)
Write-Output ("Surefire (H2)            : fichiers={0}, tests={1}, failures={2}, errors={3}, skipped={4}" -f $surefire.Files, $surefire.Tests, $surefire.Failures, $surefire.Errors, $surefire.Skipped)
Write-Output ("Failsafe (PostgreSQL 17) : fichiers={0}, tests={1}, failures={2}, errors={3}, skipped={4}" -f $failsafe.Files, $failsafe.Tests, $failsafe.Failures, $failsafe.Errors, $failsafe.Skipped)
Write-Output ("Total unique             : tests={0}, failures={1}, errors={2}, skipped={3}, overlap={4}" -f $totalTests, $totalFailures, $totalErrors, $totalSkipped, $overlap.Count)

if (-not $surefire.Present -or $surefire.Files -eq 0) {
    $errorsList.Add("Rapports Surefire manquants dans $surefireDir")
} elseif ($surefire.Tests -eq 0) {
    $errorsList.Add("Suite Surefire vide (0 test execute)")
} elseif ($surefire.Tests -lt $effectiveMinSurefire) {
    $errorsList.Add("Regression du nombre de tests Surefire sous la reference : $($surefire.Tests) < $effectiveMinSurefire")
}

if ($RequireFailsafe) {
    if (-not $failsafe.Present -or $failsafe.Files -eq 0) {
        $errorsList.Add("Rapports Failsafe manquants dans $failsafeDir (suite PostgreSQL 17 requise)")
    } elseif ($failsafe.Tests -eq 0) {
        $errorsList.Add("Suite Failsafe vide (0 test execute)")
    } elseif ($failsafe.Tests -lt $effectiveMinFailsafe) {
        $errorsList.Add("Regression du nombre de tests Failsafe sous la reference : $($failsafe.Tests) < $effectiveMinFailsafe")
    }
    if ($totalTests -lt $effectiveMinTotal) {
        $errorsList.Add("Regression du total de tests sous la reference : $totalTests < $effectiveMinTotal")
    }
}

if ($overlap.Count -gt 0) {
    $errorsList.Add("Double comptage detecte entre Surefire et Failsafe : $($overlap -join ', ')")
}
if ($dupSurefire.Count -gt 0) {
    $errorsList.Add("Double comptage detecte dans Surefire : $($dupSurefire -join ', ')")
}
if ($dupFailsafe.Count -gt 0) {
    $errorsList.Add("Double comptage detecte dans Failsafe : $($dupFailsafe -join ', ')")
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
        baseline       = [ordered]@{
            minSurefireTests = $effectiveMinSurefire
            minFailsafeTests = $effectiveMinFailsafe
            minTotalTests    = $effectiveMinTotal
        }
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

Write-Output "[PASS] Rapports JUnit XML conformes a la reference minimale, sans doublon et 100 % verts ($totalTests tests)."
exit 0
