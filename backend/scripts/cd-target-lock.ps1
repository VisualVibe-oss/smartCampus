<#
.SYNOPSIS
    Gere un verrou exclusif atomique par cible Kubernetes (contexte + namespace) pour la CD SmartCampus.
.DESCRIPTION
    Empeche deux livraisons ou rollbacks concurrents sur la meme cible (ex. docker-desktop__smartcampus-test).
    Utilise FileMode.CreateNew (operation atomique OS) et n'ecrase jamais un verrou actif.
    Un verrou expire (au-dela de StaleMinutes) peut etre reclame uniquement si -ForceReclaimStale est passe.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("Acquire", "Release", "Status")]
    [string]$Action,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$KubernetesContext,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$Namespace,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$OwnerId,

    [string]$LockDir = "",
    [int]$StaleMinutes = 45,
    [switch]$ForceReclaimStale
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($LockDir)) {
    $LockDir = Join-Path ([System.IO.Path]::GetTempPath()) "smartcampus-cd-locks"
}
if (-not (Test-Path -LiteralPath $LockDir)) {
    New-Item -ItemType Directory -Path $LockDir -Force | Out-Null
}

$safeCtx = ($KubernetesContext.ToLower() -replace '[^a-z0-9._-]', '_')
$safeNs  = ($Namespace.ToLower() -replace '[^a-z0-9._-]', '_')
$lockFile = Join-Path $LockDir "${safeCtx}__${safeNs}.lock.json"

function Read-LockInfo {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        return $null
    }
    try {
        return (Get-Content -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json)
    } catch {
        return [PSCustomObject]@{ ownerId = "unknown"; acquiredAtUtc = ""; rawUnreadable = $true }
    }
}

switch ($Action) {
    "Status" {
        $info = Read-LockInfo -Path $lockFile
        if ($null -eq $info) {
            Write-Output "LOCK_FREE ($lockFile)"
            exit 0
        }
        Write-Output "LOCK_HELD owner=$($info.ownerId) acquiredAtUtc=$($info.acquiredAtUtc) path=$lockFile"
        exit 0
    }

    "Acquire" {
        if (Test-Path -LiteralPath $lockFile -PathType Leaf) {
            $existing = Read-LockInfo -Path $lockFile
            if ($ForceReclaimStale -and $existing -and -not [string]::IsNullOrWhiteSpace([string]$existing.acquiredAtUtc)) {
                $parsedTime = [DateTime]::MinValue
                if ([DateTime]::TryParse([string]$existing.acquiredAtUtc, [ref]$parsedTime)) {
                    $ageMinutes = ((Get-Date).ToUniversalTime() - $parsedTime.ToUniversalTime()).TotalMinutes
                    if ($ageMinutes -gt $StaleMinutes) {
                        Write-Output "[WARN] Verrou expire detecte (age=$([Math]::Round($ageMinutes,1)) min > $StaleMinutes min, owner=$($existing.ownerId)) -> reclamation."
                        Remove-Item -LiteralPath $lockFile -Force -ErrorAction SilentlyContinue
                    }
                }
            }
        }

        $payload = [ordered]@{
            targetKey     = "${KubernetesContext}/${Namespace}"
            ownerId       = $OwnerId
            pid           = $PID
            acquiredAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        } | ConvertTo-Json -Compress

        try {
            $fs = [System.IO.File]::Open($lockFile, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
            try {
                $bytes = [System.Text.Encoding]::UTF8.GetBytes($payload)
                $fs.Write($bytes, 0, $bytes.Length)
            } finally {
                $fs.Dispose()
            }
            Write-Output "[PASS] Verrou CD acquis pour '${KubernetesContext}/${Namespace}' (owner=$OwnerId)."
            exit 0
        } catch [System.IO.IOException] {
            $holder = Read-LockInfo -Path $lockFile
            $holderOwner = if ($holder) { $holder.ownerId } else { "inconnu" }
            $holderTime  = if ($holder) { $holder.acquiredAtUtc } else { "inconnu" }
            throw "REFUS CONCURRENCE : Un deploiement CD est deja en cours sur '${KubernetesContext}/${Namespace}' (verrou detenu par '$holderOwner' depuis '$holderTime'). Aucune ecriture cluster effectuee."
        }
    }

    "Release" {
        if (-not (Test-Path -LiteralPath $lockFile -PathType Leaf)) {
            Write-Output "[INFO] Aucun verrou CD a liberer pour '${KubernetesContext}/${Namespace}'."
            exit 0
        }
        $holder = Read-LockInfo -Path $lockFile
        if ($holder -and $holder.ownerId -ne $OwnerId) {
            throw "REFUS LIBERATION VERROU : Le verrou de '${KubernetesContext}/${Namespace}' appartient a '$($holder.ownerId)' et non a '$OwnerId'."
        }
        Remove-Item -LiteralPath $lockFile -Force
        Write-Output "[PASS] Verrou CD libere pour '${KubernetesContext}/${Namespace}' (owner=$OwnerId)."
        exit 0
    }
}
