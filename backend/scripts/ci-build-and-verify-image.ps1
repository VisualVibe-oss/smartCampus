<#
.SYNOPSIS
    Construit une unique image Docker backend depuis la racine et verifie sa conformite SHA/labels/ID/securite.
.DESCRIPTION
    1. Construit l'image avec backend/Dockerfile en passant VCS_REF=<full-git-sha>,
       IMAGE_VERSION=sha-<full-git-sha> et BUILD_DATE en UTC.
    2. Verifie la correspondance exacte entre Git HEAD, labels OCI et Image ID.
    3. Execute backend/scripts/verify-docker-image.ps1 -Image <reference>.
    4. Exporte un bilan JSON non sensible (reference, ID, SHA, labels) et le fichier image-id.txt.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ImageName,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$VcsRef,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$BuildDateUtc,

    [string]$ImageTag = "",
    [string]$WorkspaceRoot = (Get-Location).Path,
    [string]$OutputJson = "",
    [string]$ImageIdFile = ""
)

$ErrorActionPreference = 'Stop'

function Invoke-NativeChecked {
    param(
        [string]$FilePath,
        [string[]]$Arguments,
        [string]$Description
    )
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $FilePath @Arguments
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    if ($code -ne 0) {
        throw "Echec de $Description (exit=$code)"
    }
}

function Invoke-NativeOutputChecked {
    param(
        [string]$FilePath,
        [string[]]$Arguments,
        [string]$Description
    )
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $FilePath @Arguments 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    if ($code -ne 0) {
        throw "Echec de $Description (exit=$code) : $(($out | ForEach-Object { "$_" }) -join ' ')"
    }
    return ($out | ForEach-Object { "$_" }) -join "`n"
}

if ([string]::IsNullOrWhiteSpace($ImageTag)) {
    $ImageTag = "sha-$VcsRef"
}

$imageRef = "${ImageName}:${ImageTag}"
$dockerfile = Join-Path $WorkspaceRoot "backend\Dockerfile"
$verifyScript = Join-Path $WorkspaceRoot "backend\scripts\verify-docker-image.ps1"

if (-not (Test-Path -LiteralPath $dockerfile)) {
    throw "Dockerfile introuvable : $dockerfile"
}
if (-not (Test-Path -LiteralPath $verifyScript)) {
    throw "Script de verification introuvable : $verifyScript"
}

Write-Output "=== Construction Docker unique : $imageRef ==="
Write-Output "VCS_REF       : $VcsRef"
Write-Output "IMAGE_VERSION : $ImageTag"
Write-Output "BUILD_DATE    : $BuildDateUtc"

$env:DOCKER_BUILDKIT = '1'
Push-Location $WorkspaceRoot
try {
    Invoke-NativeChecked -FilePath "docker" -Arguments @(
        "build",
        "-f", "backend/Dockerfile",
        "--build-arg", "VCS_REF=$VcsRef",
        "--build-arg", "IMAGE_VERSION=$ImageTag",
        "--build-arg", "BUILD_DATE=$BuildDateUtc",
        "-t", $imageRef,
        "."
    ) -Description "docker build"
} finally {
    Pop-Location
}

Write-Output "=== Controle SHA, labels OCI et Image ID ==="
$inspectJson = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @("image", "inspect", $imageRef) -Description "docker image inspect"
$img = ($inspectJson | ConvertFrom-Json)[0]
$imageId = $img.Id
$lblRevision = $img.Config.Labels.'org.opencontainers.image.revision'
$lblVersion  = $img.Config.Labels.'org.opencontainers.image.version'
$lblCreated  = $img.Config.Labels.'org.opencontainers.image.created'

if ([string]::IsNullOrWhiteSpace($imageId)) {
    throw "Image ID introuvable pour $imageRef"
}
if ($lblRevision -ne $VcsRef) {
    throw "Incoherence label revision : attendu '$VcsRef', obtenu '$lblRevision'"
}
if ($lblVersion -ne $ImageTag) {
    throw "Incoherence label version : attendu '$ImageTag', obtenu '$lblVersion'"
}
if ($lblCreated -ne $BuildDateUtc) {
    throw "Incoherence label created : attendu '$BuildDateUtc', obtenu '$lblCreated'"
}

Write-Output "[PASS] Correspondance SHA / labels / ID confirmee : $imageId"

Write-Output "=== Execution de backend/scripts/verify-docker-image.ps1 ==="
$prevPref = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    & $verifyScript -Image $imageRef
    $verifyCode = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $prevPref
}
if ($verifyCode -ne 0) {
    throw "Echec de verify-docker-image.ps1 (exit=$verifyCode)"
}

if (-not [string]::IsNullOrWhiteSpace($ImageIdFile)) {
    $idDir = Split-Path -Parent $ImageIdFile
    if ($idDir -and -not (Test-Path -LiteralPath $idDir)) {
        New-Item -ItemType Directory -Path $idDir -Force | Out-Null
    }
    Set-Content -Path $ImageIdFile -Value $imageId -NoNewline -Encoding ASCII
}

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $outDir = Split-Path -Parent $OutputJson
    if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
        New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    }
    $summary = [ordered]@{
        generatedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        imageRef       = $imageRef
        imageName      = $ImageName
        imageTag       = $ImageTag
        imageId        = $imageId
        vcsRef         = $lblRevision
        imageVersion   = $lblVersion
        buildDateUtc   = $lblCreated
        verified       = $true
    }
    $summary | ConvertTo-Json -Depth 5 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "[PASS] Image Docker construite et verifiee : $imageRef ($imageId)"
exit 0
