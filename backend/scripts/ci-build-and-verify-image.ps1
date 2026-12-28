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
    [string]$ImageIdFile = "",
    [string]$Dockerfile = "backend/Dockerfile",
    [string]$BuildContext = ".",
    [string]$VerifyScript = "",
    [string]$InternalApiOrigin = "",
    [hashtable]$ExtraBuildArgs = @{}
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

if ($VcsRef -notmatch '^[0-9a-f]{40}$') {
    throw "SECURITE : VCS_REF doit etre un SHA Git complet (40 hex), recu '$VcsRef'."
}
if ([string]::IsNullOrWhiteSpace($ImageTag)) {
    $ImageTag = "sha-$VcsRef"
}
if ($ImageTag -ne "sha-$VcsRef") {
    throw "SECURITE : Le tag d'image doit etre exactement 'sha-$VcsRef' (recu '$ImageTag')."
}

$imageRef = "${ImageName}:${ImageTag}"
$dockerfile = Join-Path $WorkspaceRoot ($Dockerfile -replace '/', [System.IO.Path]::DirectorySeparatorChar)
if ([string]::IsNullOrWhiteSpace($VerifyScript)) {
    $VerifyScript = "backend/scripts/verify-docker-image.ps1"
}
$verifyScript = Join-Path $WorkspaceRoot ($VerifyScript -replace '/', [System.IO.Path]::DirectorySeparatorChar)

if (-not (Test-Path -LiteralPath $dockerfile)) {
    throw "Dockerfile introuvable : $dockerfile"
}
if (-not (Test-Path -LiteralPath $verifyScript)) {
    throw "Script de verification introuvable : $verifyScript"
}

Write-Output "=== Construction Docker unique : $imageRef ==="
Write-Output "Dockerfile    : $Dockerfile"
Write-Output "Build context : $BuildContext"
Write-Output "VCS_REF       : $VcsRef"
Write-Output "IMAGE_VERSION : $ImageTag"
Write-Output "BUILD_DATE    : $BuildDateUtc"

$buildArgs = @(
    "build",
    "-f", $Dockerfile,
    "--build-arg", "VCS_REF=$VcsRef",
    "--build-arg", "IMAGE_VERSION=$ImageTag",
    "--build-arg", "BUILD_DATE=$BuildDateUtc"
)
if (-not [string]::IsNullOrWhiteSpace($InternalApiOrigin)) {
    try { $parsed = [Uri]$InternalApiOrigin } catch { throw "InternalApiOrigin invalide : '$InternalApiOrigin'" }
    if ($parsed.Scheme -notin @('http', 'https') -or $parsed.AbsolutePath -ne '/' -or $parsed.Query -or $parsed.Fragment) {
        throw "SECURITE : InternalApiOrigin doit etre une origine http(s) sans chemin (recu: '$InternalApiOrigin')."
    }
    $ExtraBuildArgs['SMARTCAMPUS_API_INTERNAL_URL'] = $InternalApiOrigin
}
foreach ($key in $ExtraBuildArgs.Keys) {
    $buildArgs += @("--build-arg", "$key=$($ExtraBuildArgs[$key])")
}
$buildArgs += @("-t", $imageRef, $BuildContext)

$env:DOCKER_BUILDKIT = '1'
Push-Location $WorkspaceRoot
try {
    Invoke-NativeChecked -FilePath "docker" -Arguments $buildArgs -Description "docker build"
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
        dockerfile     = $Dockerfile
        verified       = $true
    }
    $summary | ConvertTo-Json -Depth 5 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "[PASS] Image Docker construite et verifiee : $imageRef ($imageId)"
exit 0
