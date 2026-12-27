<#
.SYNOPSIS
    Nettoie exclusivement le projet Docker Compose ephemere et le fichier .env temporaire d'un build CI.
.DESCRIPTION
    Ne touche jamais au projet 'smartcampus', au volume 'smartcampus_postgres_data',
    aux images smartcampus:1.0 / 1.1, ni a un prune global Docker.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ProjectName,

    [string]$EnvFilePath = "",
    [string]$WorkspaceRoot = (Get-Location).Path
)

$ErrorActionPreference = 'Continue'

if ($ProjectName -eq 'smartcampus' -or $ProjectName -notmatch '^smartcampus-ci-') {
    Write-Error "REFUS DE NETTOYAGE : '$ProjectName' n'est pas un projet CI ephemere (prefixe requis: smartcampus-ci-)."
    exit 1
}

$composeFile = Join-Path $WorkspaceRoot "compose.yaml"
Write-Output "=== Nettoyage exclusif du projet Compose ephemere : $ProjectName ==="

if ((Test-Path -LiteralPath $composeFile) -and (Get-Command docker -ErrorAction SilentlyContinue)) {
    if (-not [string]::IsNullOrWhiteSpace($EnvFilePath) -and (Test-Path -LiteralPath $EnvFilePath)) {
        $cleanupOut = & docker compose -f $composeFile -p $ProjectName --env-file $EnvFilePath down -v --remove-orphans 2>&1
    } else {
        # Fournit une valeur factice uniquement pour satisfaire l'interpolation lors du down -v
        $env:POSTGRES_PASSWORD = "cleanup-placeholder"
        try {
            $cleanupOut = & docker compose -f $composeFile -p $ProjectName down -v --remove-orphans 2>&1
        } finally {
            Remove-Item Env:POSTGRES_PASSWORD -ErrorAction SilentlyContinue
        }
    }
    $cleanupCode = $LASTEXITCODE
    foreach ($line in $cleanupOut) { Write-Output "$line" }
    if ($cleanupCode -ne 0) {
        Write-Warning "docker compose down -v a retourne le code $cleanupCode pour $ProjectName"
    }
}

if (-not [string]::IsNullOrWhiteSpace($EnvFilePath)) {
    foreach ($candidate in @($EnvFilePath, "${EnvFilePath}.missing-pw.tmp")) {
        if (Test-Path -LiteralPath $candidate) {
            Remove-Item -LiteralPath $candidate -Force -ErrorAction SilentlyContinue
            Write-Output "[CLEANUP] Fichier temporaire supprime : $candidate"
        }
    }
}

Write-Output "[CLEANUP] Nettoyage termine pour $ProjectName (ressources historiques preservees)."
exit 0
