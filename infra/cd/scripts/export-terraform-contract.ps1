<#
.SYNOPSIS
    Exporte un contrat cible filtre non sensible depuis les sorties Terraform smartcampus-k8s.
.DESCRIPTION
    Lit exclusivement les 5 sorties Terraform autorisees (namespace_name, postgres_pvc_name,
    storage_class_name, environment, kubernetes_context) et ecrit un fichier JSON minimal
    pour la phase CD. Ne copie ni n'expose jamais terraform.tfstate ni aucune valeur sensible.
#>
param(
    [string]$TerraformDir = "",
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$OutputContractPath
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($TerraformDir)) {
    $repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..\..")).Path
    $TerraformDir = Join-Path $repoRoot "infra\terraform\environments\smartcampus-k8s"
}

if (-not (Test-Path -LiteralPath $TerraformDir -PathType Container)) {
    throw "Repertoire Terraform introuvable : $TerraformDir"
}

function Resolve-TerraformBinary {
    $cmd = Get-Command terraform -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    if (-not ($IsLinux -or $IsMacOS)) {
        $machinePath = [Environment]::GetEnvironmentVariable("Path", "Machine")
        $userPath    = [Environment]::GetEnvironmentVariable("Path", "User")
        $env:Path    = "$machinePath;$userPath"
        $cmd = Get-Command terraform -ErrorAction SilentlyContinue
        if ($cmd) { return $cmd.Source }
    }
    throw "Binaire 'terraform' introuvable dans le PATH."
}

$tfExe = Resolve-TerraformBinary
$prev = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    $raw = & $tfExe "-chdir=$TerraformDir" output -json 2>&1
    $code = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $prev
}
if ($code -ne 0) {
    throw "Echec terraform output -json (exit=$code) : $(($raw | ForEach-Object { "$_" }) -join ' ')"
}

$parsed = (($raw | ForEach-Object { "$_" }) -join "`n") | ConvertFrom-Json
$requiredKeys = @(
    "namespace_name",
    "postgres_pvc_name",
    "storage_class_name",
    "environment",
    "kubernetes_context"
)

$contract = [ordered]@{
    schemaVersion  = "1.0"
    contractSource = "terraform-outputs-filtered"
}

foreach ($k in $requiredKeys) {
    $entry = $parsed.$k
    if ($null -eq $entry) {
        throw "Sortie Terraform requise absente : '$k'"
    }
    if ($entry.sensitive -eq $true) {
        throw "SECURITE : La sortie Terraform '$k' est marquee sensitive et ne peut pas figurer dans le contrat CD."
    }
    $val = [string]$entry.value
    if ([string]::IsNullOrWhiteSpace($val)) {
        throw "Sortie Terraform '$k' vide."
    }
    $contract[$k] = $val.Trim()
}

if ($contract['kubernetes_context'] -ne 'docker-desktop') {
    throw "SECURITE : Contexte Terraform non autorise ('$($contract['kubernetes_context'])'). Seul 'docker-desktop' est autorise."
}
if (-not $contract['namespace_name'].StartsWith('smartcampus-') -or $contract['namespace_name'] -in @('default', 'kube-system', 'kube-public', 'kube-node-lease')) {
    throw "SECURITE : Namespace Terraform non autorise ('$($contract['namespace_name'])')."
}

$outDir = Split-Path -Parent $OutputContractPath
if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
    New-Item -ItemType Directory -Path $outDir -Force | Out-Null
}
$contract | ConvertTo-Json -Depth 4 | Set-Content -Path $OutputContractPath -Encoding UTF8
Write-Output "[PASS] Contrat cible filtre genere sans etat Terraform : $OutputContractPath"
exit 0
