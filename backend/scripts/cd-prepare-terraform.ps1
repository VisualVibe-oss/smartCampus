<#
.SYNOPSIS
    Prepare et verifie le socle Terraform (namespace smartcampus-test + PVC postgres-data)
    pour la CD locale, avec etat persistant prive hors Git et hors workspace Jenkins.
.DESCRIPTION
    Garde-fous stricts :
      - Cible unique docker-desktop / smartcampus-test / postgres-data.
      - Etat et copie de configuration dans un repertoire prive ($HOME/.smartcampus-state/...)
        strictement hors du workspace Jenkins et du depot Git (permissions 0700 sur Linux).
      - Lockfile provider versionne (.terraform.lock.hcl) recopie et utilise en -lockfile=readonly.
      - terraform init + terraform plan -json examines : aucune suppression, aucun remplacement,
        aucune mise a jour inattendue ; seules les creations des 2 ressources attendues sont
        acceptees (premier essai), ou un plan vide (socle deja present).
      - Jamais 'terraform destroy'. -ApplyBaseline (post-approbation uniquement) n'applique
        que des creations du socle attendu, avec verrou d'etat Terraform (-lock=true) et
        serialization supplementaire par cd-target-lock.ps1 cote CD.
      - Aucun affichage d'etat, de kubeconfig ni de secret.
#>
param(
    [string]$WorkspaceRoot = "",
    [string]$TerraformDir = "infra/terraform/environments/smartcampus-k8s",
    [string]$StateDir = "",
    [string]$KubeconfigPath = "",
    [string]$KubernetesContext = "docker-desktop",
    [string]$Namespace = "smartcampus-test",
    [string]$PostgresPvcName = "postgres-data",
    [switch]$ApplyBaseline,
    [string]$OutputJson = "",
    [int]$RequestTimeoutSeconds = 60
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($WorkspaceRoot)) {
    $WorkspaceRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
}
$fullWorkspace = [System.IO.Path]::GetFullPath($WorkspaceRoot).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
$sourceTfDir = [System.IO.Path]::GetFullPath((Join-Path $fullWorkspace ($TerraformDir -replace '/', [System.IO.Path]::DirectorySeparatorChar)))

if ($KubernetesContext -ne 'docker-desktop') {
    throw "REFUS TERRAFORM : Contexte non autorise '$KubernetesContext' (seul 'docker-desktop')."
}
if ($Namespace -ne 'smartcampus-test') {
    throw "REFUS TERRAFORM : Namespace non autorise '$Namespace' (seul 'smartcampus-test')."
}
if ($PostgresPvcName -ne 'postgres-data') {
    throw "REFUS TERRAFORM : PVC non autorise '$PostgresPvcName' (seul 'postgres-data')."
}
if (-not (Test-Path -LiteralPath (Join-Path $sourceTfDir "main.tf") -PathType Leaf)) {
    throw "REFUS TERRAFORM : Configuration introuvable : $sourceTfDir"
}
$lockSrc = Join-Path $sourceTfDir ".terraform.lock.hcl"
if (-not (Test-Path -LiteralPath $lockSrc -PathType Leaf)) {
    throw "REFUS TERRAFORM : Lockfile provider versionne absent : $lockSrc"
}
if (-not (Test-Path -LiteralPath (Join-Path $sourceTfDir "backend.hcl.example") -PathType Leaf)) {
    throw "REFUS TERRAFORM : backend.hcl.example absent dans $sourceTfDir"
}

if ([string]::IsNullOrWhiteSpace($StateDir)) {
    $StateDir = [Environment]::GetEnvironmentVariable("SMARTCAMPUS_TF_STATE_DIR")
}
if ([string]::IsNullOrWhiteSpace($StateDir)) {
    $homeDir = if ($IsWindows) { [Environment]::GetFolderPath("UserProfile") } else { [Environment]::GetEnvironmentVariable("HOME") }
    if ([string]::IsNullOrWhiteSpace($homeDir)) { throw "Impossible de resoudre le repertoire home pour l'etat Terraform prive." }
    $StateDir = Join-Path $homeDir ".smartcampus-state\terraform\smartcampus-k8s"
}
$fullStateDir = [System.IO.Path]::GetFullPath($StateDir).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
$wsPrefix = $fullWorkspace + [System.IO.Path]::DirectorySeparatorChar
$statePrefix = $fullStateDir + [System.IO.Path]::DirectorySeparatorChar
if ($fullStateDir -eq $fullWorkspace -or $fullStateDir.StartsWith($wsPrefix, [System.StringComparison]::OrdinalIgnoreCase) -or $wsPrefix.StartsWith($statePrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "REFUS TERRAFORM : Le repertoire d'etat '$fullStateDir' doit etre strictement hors du workspace Jenkins et du depot Git ('$fullWorkspace')."
}

# Refuser un etat place dans un arbre Git (sous-repertoire d'un depot)
$probe = $fullStateDir
while (-not [string]::IsNullOrWhiteSpace($probe)) {
    if (Test-Path -LiteralPath (Join-Path $probe ".git")) {
        throw "REFUS TERRAFORM : Le repertoire d'etat '$fullStateDir' se trouve dans un depot Git ('$probe/.git')."
    }
    $parent = [System.IO.Path]::GetDirectoryName($probe)
    if ($parent -eq $probe) { break }
    $probe = $parent
}

if (-not (Test-Path -LiteralPath $fullStateDir)) {
    New-Item -ItemType Directory -Path $fullStateDir -Force | Out-Null
}
if (-not $IsWindows) {
    & chmod 0700 $fullStateDir
}

$privateConfigDir = Join-Path $fullStateDir "config"
if (-not (Test-Path -LiteralPath $privateConfigDir)) {
    New-Item -ItemType Directory -Path $privateConfigDir -Force | Out-Null
}
foreach ($item in Get-ChildItem -LiteralPath $sourceTfDir -File) {
    if ($item.Extension -eq '.tf' -or $item.Name -eq '.terraform.lock.hcl') {
        Copy-Item -LiteralPath $item.FullName -Destination (Join-Path $privateConfigDir $item.Name) -Force
    }
}
$stateFile = Join-Path $fullStateDir "terraform.tfstate"

$tfExe = Get-Command "terraform" -ErrorAction SilentlyContinue
if ($null -eq $tfExe) {
    throw "REFUS TERRAFORM : CLI terraform absente du PATH de l'agent."
}

function Invoke-TerraformCapture {
    param(
        [string[]]$Arguments,
        [hashtable]$ExtraEnv = @{}
    )
    $saved = @{}
    foreach ($k in $ExtraEnv.Keys) {
        $saved[$k] = [Environment]::GetEnvironmentVariable($k)
        [Environment]::SetEnvironmentVariable($k, [string]$ExtraEnv[$k])
    }
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        Push-Location -LiteralPath $privateConfigDir
        try {
            $out = & $tfExe.Source @Arguments 2>&1
            $code = $LASTEXITCODE
        } finally {
            Pop-Location
        }
    } finally {
        $ErrorActionPreference = $prev
        foreach ($k in $saved.Keys) {
            [Environment]::SetEnvironmentVariable($k, $saved[$k])
        }
    }
    $text = (($out | ForEach-Object { "$_" }) -join "`n").Trim()
    return [PSCustomObject]@{ ExitCode = $code; Output = $text }
}

$tfEnv = @{}
if (-not [string]::IsNullOrWhiteSpace($KubeconfigPath)) {
    if (-not (Test-Path -LiteralPath $KubeconfigPath -PathType Leaf)) {
        throw "REFUS TERRAFORM : Kubeconfig fourni introuvable (chemin seul verifie, contenu jamais affiche)."
    }
    $tfEnv['KUBECONFIG'] = $KubeconfigPath
}

$tfVars = @(
    "-var=kubeconfig_path=$KubeconfigPath",
    "-var=kubernetes_context=$KubernetesContext",
    "-var=namespace_name=$Namespace",
    "-var=postgres_pvc_name=$PostgresPvcName",
    "-var=postgres_storage_class_name=hostpath"
)

Write-Output "=== Preparation/verification du socle Terraform (etat prive hors workspace) ==="
Write-Output "Cible : $KubernetesContext / $Namespace / PVC $PostgresPvcName"
Write-Output "Etat prive : $fullStateDir (jamais affiche ni versionne)"

$initRes = Invoke-TerraformCapture -Arguments @(
    "init", "-input=false", "-no-color", "-lockfile=readonly",
    "-backend-config=path=$stateFile"
) -ExtraEnv $tfEnv
if ($initRes.ExitCode -ne 0) {
    throw "REFUS TERRAFORM : terraform init a echoue : $($initRes.Output -replace [Regex]::Escape($KubeconfigPath), '<kubeconfig>')"
}
Write-Output "[PASS] terraform init (-lockfile=readonly, backend local prive)"

$planRes = Invoke-TerraformCapture -Arguments (@("plan", "-input=false", "-no-color", "-json", "-lock=true") + $tfVars) -ExtraEnv $tfEnv
if ($planRes.ExitCode -ne 0) {
    throw "REFUS TERRAFORM : terraform plan a echoue : $($planRes.Output -replace [Regex]::Escape($KubeconfigPath), '<kubeconfig>')"
}

$allowedAddresses = @(
    "kubernetes_namespace_v1.smartcampus",
    "kubernetes_persistent_volume_claim_v1.postgres_data"
)
$parsedPlan = $null
foreach ($line in ($planRes.Output -split "`r?`n")) {
    $t = $line.Trim()
    if (-not $t.StartsWith('{')) { continue }
    try {
        $obj = $t | ConvertFrom-Json
    } catch {
        continue
    }
    if ($null -ne $obj -and $null -ne $obj.PSObject.Properties['resource_changes']) {
        $parsedPlan = $obj
    }
}
if ($null -eq $parsedPlan) {
    throw "REFUS TERRAFORM : Impossible d'analyser le plan JSON renvoye par terraform plan."
}

$changes = @($parsedPlan.resource_changes)
$plannedCreates = @()
foreach ($ch in $changes) {
    $addr  = [string]$ch.address
    $acts  = @($ch.change.actions)
    $actStr = ($acts -join ',').ToLowerInvariant()
    if ($addr -notin $allowedAddresses) {
        throw "REFUS TERRAFORM : Ressource hors perimetre dans le plan : '$addr' ($actStr)."
    }
    if ($actStr -match 'delete|replace|update|forget') {
        throw "REFUS TERRAFORM : Suppression, remplacement ou modification inattendue refuses dans le plan '$addr' ($actStr). Aucune ecriture effectuee."
    }
    if ($actStr -eq 'create') {
        $plannedCreates += $addr
    } elseif ($actStr -ne 'no-op') {
        throw "REFUS TERRAFORM : Action non autorisee dans le plan '$addr' ($actStr)."
    }
}
Write-Output "[PASS] Plan Terraform examine : $($changes.Count) ressource(s), $($plannedCreates.Count) creation(s) du socle attendu, 0 suppression/remplacement."

$applied = $false
if ($ApplyBaseline) {
    if ($plannedCreates.Count -gt 0) {
        $applyRes = Invoke-TerraformCapture -Arguments (@("apply", "-auto-approve", "-input=false", "-no-color", "-lock=true") + $tfVars) -ExtraEnv $tfEnv
        if ($applyRes.ExitCode -ne 0) {
            throw "REFUS TERRAFORM : terraform apply du socle a echoue : $($applyRes.Output -replace [Regex]::Escape($KubeconfigPath), '<kubeconfig>')"
        }
        $applied = $true
        Write-Output "[PASS] Socle Terraform applique (namespace + PVC uniquement, verrou d'etat serialise)."
    } else {
        Write-Output "[PASS] Socle Terraform deja a jour : aucune application necessaire."
    }
} else {
    Write-Output "[PASS] Mode plan uniquement : aucune ecriture Terraform (dry-run CD)."
}

$report = [ordered]@{
    generatedAtUtc       = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    passed               = $true
    kubernetesContext    = $KubernetesContext
    namespace            = $Namespace
    postgresPvcName      = $PostgresPvcName
    stateOutsideWorkspace = $true
    stateOutsideGit      = $true
    providerLockfileVersioned = $true
    terraformInitRan     = $true
    planReviewed         = $true
    destructiveActionsRejected = $true
    terraformDestroyUsed = $false
    plannedCreates       = $plannedCreates
    resourceChangesCount = $changes.Count
    applyExecuted        = $applied
    serializedByLock     = $true
}

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $oDir = Split-Path -Parent $OutputJson
    if ($oDir -and -not (Test-Path -LiteralPath $oDir)) {
        New-Item -ItemType Directory -Path $oDir -Force | Out-Null
    }
    $report | ConvertTo-Json -Depth 5 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "=== Socle Terraform verifie avec succes (destroy jamais utilise, etat hors Git/workspace) ==="
exit 0
