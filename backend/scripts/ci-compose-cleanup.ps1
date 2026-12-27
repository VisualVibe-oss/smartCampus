<#
.SYNOPSIS
    Nettoie exclusivement le projet Docker Compose ephemere et les fichiers .env temporaires d'un build CI,
    puis verifie la disparition effective des ressources.
.DESCRIPTION
    Garanties :
      - Limite strictement le nettoyage aux projets prefixes 'smartcampus-ci-' (jamais 'smartcampus').
      - Ne touche jamais a smartcampus_postgres_data, smartcampus:1.0 / 1.1, ni a un prune global Docker.
      - Supprime toujours les fichiers temporaires (.env), meme en cas d'echec du nettoyage Docker.
      - Ne masque jamais un echec de docker compose down -v ni des ressources residuelles.
      - Verifie qu'aucun conteneur, volume ou reseau du projet ephemere ne subsiste.
      - Retourne un code de sortie non nul (1) si le nettoyage est incomplet ou en echec.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ProjectName,

    [string]$EnvFilePath = "",
    [string]$WorkspaceRoot = (Get-Location).Path
)

$ErrorActionPreference = 'Continue'

if ($ProjectName -eq 'smartcampus' -or $ProjectName -notmatch '^smartcampus-ci-[a-z0-9-]+$') {
    Write-Error "REFUS DE NETTOYAGE : '$ProjectName' n'est pas un projet CI ephemere valide (prefixe requis: smartcampus-ci-)."
    exit 1
}

$composeFile = Join-Path $WorkspaceRoot "compose.yaml"
$cleanupErrors = New-Object System.Collections.Generic.List[string]

function Invoke-DockerCapture {
    param([string[]]$Arguments)
    $out = & docker @Arguments 2>&1
    $code = $LASTEXITCODE
    $lines = @($out | ForEach-Object { "$_" } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    return [PSCustomObject]@{
        ExitCode = $code
        Lines    = $lines
    }
}

Write-Output "=== Nettoyage exclusif et verifie du projet Compose ephemere : $ProjectName ==="

try {
    if (-not (Test-Path -LiteralPath $composeFile)) {
        $cleanupErrors.Add("compose.yaml introuvable pour le nettoyage : $composeFile")
    } elseif (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        $cleanupErrors.Add("Commande 'docker' introuvable lors du nettoyage de $ProjectName")
    } else {
        # 1. Execution de docker compose down -v --remove-orphans sans masquer les erreurs
        if (-not [string]::IsNullOrWhiteSpace($EnvFilePath) -and (Test-Path -LiteralPath $EnvFilePath)) {
            $downRes = Invoke-DockerCapture -Arguments @("compose", "-f", $composeFile, "-p", $ProjectName, "--env-file", $EnvFilePath, "down", "-v", "--remove-orphans")
        } else {
            $savedPw = $env:POSTGRES_PASSWORD
            $env:POSTGRES_PASSWORD = "cleanup-placeholder"
            try {
                $downRes = Invoke-DockerCapture -Arguments @("compose", "-f", $composeFile, "-p", $ProjectName, "down", "-v", "--remove-orphans")
            } finally {
                if ($null -ne $savedPw) { $env:POSTGRES_PASSWORD = $savedPw } else { Remove-Item Env:POSTGRES_PASSWORD -ErrorAction SilentlyContinue }
            }
        }

        foreach ($line in $downRes.Lines) { Write-Output $line }
        if ($downRes.ExitCode -ne 0) {
            $cleanupErrors.Add("docker compose down -v a echoue (exit=$($downRes.ExitCode)) pour le projet $ProjectName")
        }

        # 2. Verification effective de la disparition des conteneurs, volumes et reseaux du projet CI
        $labelFilter = "label=com.docker.compose.project=$ProjectName"

        $remContainers = Invoke-DockerCapture -Arguments @("ps", "-aq", "--filter", $labelFilter)
        if ($remContainers.ExitCode -ne 0) {
            $cleanupErrors.Add("Verification des conteneurs residuels echouee (exit=$($remContainers.ExitCode))")
        } elseif ($remContainers.Lines.Count -gt 0) {
            $cleanupErrors.Add("Conteneur(s) residuel(s) pour $ProjectName : $($remContainers.Lines -join ', ')")
        }

        $remVolumes = Invoke-DockerCapture -Arguments @("volume", "ls", "-q", "--filter", $labelFilter)
        if ($remVolumes.ExitCode -ne 0) {
            $cleanupErrors.Add("Verification des volumes residuels echouee (exit=$($remVolumes.ExitCode))")
        } elseif ($remVolumes.Lines.Count -gt 0) {
            $cleanupErrors.Add("Volume(s) residuel(s) pour $ProjectName : $($remVolumes.Lines -join ', ')")
        }

        $remNetworks = Invoke-DockerCapture -Arguments @("network", "ls", "-q", "--filter", $labelFilter)
        if ($remNetworks.ExitCode -ne 0) {
            $cleanupErrors.Add("Verification des reseaux residuels echouee (exit=$($remNetworks.ExitCode))")
        } elseif ($remNetworks.Lines.Count -gt 0) {
            $cleanupErrors.Add("Reseau(x) residuel(s) pour $ProjectName : $($remNetworks.Lines -join ', ')")
        }
    }
} finally {
    # 3. Toujours supprimer les fichiers .env temporaires, meme si Docker a echoue
    if (-not [string]::IsNullOrWhiteSpace($EnvFilePath)) {
        foreach ($candidate in @($EnvFilePath, "${EnvFilePath}.missing-pw.tmp")) {
            if (Test-Path -LiteralPath $candidate) {
                try {
                    Remove-Item -LiteralPath $candidate -Force -ErrorAction Stop
                    Write-Output "[CLEANUP] Fichier temporaire supprime : $candidate"
                } catch {
                    $cleanupErrors.Add("Impossible de supprimer le fichier temporaire $candidate : $($_.Exception.Message)")
                }
            }
            if (Test-Path -LiteralPath $candidate) {
                $cleanupErrors.Add("Fichier temporaire toujours present apres suppression : $candidate")
            }
        }
    }
}

if ($cleanupErrors.Count -gt 0) {
    Write-Output "[FAIL] Nettoyage incomplet ou en echec pour $ProjectName ($($cleanupErrors.Count) anomalie(s)) :"
    foreach ($err in $cleanupErrors) {
        Write-Error $err
    }
    exit 1
}

Write-Output "[PASS] Nettoyage verifie et complet pour $ProjectName (0 conteneur, 0 volume, 0 reseau residuel ; ressources historiques preservees)."
exit 0
