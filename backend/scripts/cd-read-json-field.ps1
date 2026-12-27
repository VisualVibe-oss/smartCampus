<#
.SYNOPSIS
    Lit un champ scalaire d'un fichier JSON dans le workspace CD via variables d'environnement uniquement.
.DESCRIPTION
    Elimine toute interpolation Groovy dans sh/powershell : lit CD_JSON_PATH et CD_JSON_FIELD
    depuis l'environnement, valide le chemin (interdit '..' et chemins hors workspace) et le nom de champ.
#>
$ErrorActionPreference = 'Stop'

$jsonPath  = [Environment]::GetEnvironmentVariable("CD_JSON_PATH")
$fieldName = [Environment]::GetEnvironmentVariable("CD_JSON_FIELD")
$wsRoot    = [Environment]::GetEnvironmentVariable("CD_WORKSPACE_ROOT")

if ([string]::IsNullOrWhiteSpace($jsonPath) -or [string]::IsNullOrWhiteSpace($fieldName)) {
    throw "REFUS LECTURE JSON : CD_JSON_PATH et CD_JSON_FIELD sont obligatoires."
}
if ($fieldName -notmatch '^[A-Za-z0-9_.-]+$') {
    throw "REFUS LECTURE JSON : Nom de champ invalide : '$fieldName'."
}
if ($jsonPath -match '\.\.') {
    throw "REFUS SECURITE : Chemin relatif parent ('..') interdit dans CD_JSON_PATH : '$jsonPath'."
}

$resolvedPath = if ([System.IO.Path]::IsPathRooted($jsonPath)) {
    $jsonPath
} elseif (-not [string]::IsNullOrWhiteSpace($wsRoot)) {
    Join-Path $wsRoot $jsonPath
} else {
    Join-Path (Get-Location).Path $jsonPath
}

if (-not (Test-Path -LiteralPath $resolvedPath -PathType Leaf)) {
    throw "REFUS LECTURE JSON : Fichier introuvable : $resolvedPath"
}

$fullFile = [System.IO.Path]::GetFullPath($resolvedPath)
if (-not [string]::IsNullOrWhiteSpace($wsRoot)) {
    $fullWs = [System.IO.Path]::GetFullPath($wsRoot).TrimEnd('\', '/')
    if (-not $fullFile.StartsWith($fullWs, [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "REFUS SECURITE : Fichier hors workspace refuse : '$fullFile'"
    }
}

$obj = Get-Content -LiteralPath $fullFile -Raw -Encoding UTF8 | ConvertFrom-Json
$val = $obj
foreach ($segment in ($fieldName -split '\.')) {
    if ($null -eq $val -or -not $val.PSObject.Properties[$segment]) {
        Write-Output ""
        exit 0
    }
    $val = $val.$segment
}
if ($null -eq $val) {
    Write-Output ""
} elseif ($val -is [bool]) {
    Write-Output $val.ToString().ToLower()
} else {
    Write-Output ([string]$val)
}
exit 0
