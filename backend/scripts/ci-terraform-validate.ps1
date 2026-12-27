<#
.SYNOPSIS
    Valide statiquement l'infrastructure Terraform SmartCampus en CI (sans apply ni acces cluster).
.DESCRIPTION
    Execute de maniere isolee et sans jamais acceder a un etat reel ni a un kubeconfig :
      1. Verification de la disponibilite du binaire Terraform (avec rafraichissement PATH utilisateur Windows si necessaire).
      2. Verification de la presence de .terraform.lock.hcl (verrouillage des providers obligatoire en CI).
      3. Verification de l'absence de fichiers interdits (tfstate, tfplan, tfvars reels, backend.hcl).
      4. terraform fmt -check -recursive -diff.
      5. Copie propre dans un repertoire temporaire isole (sans .terraform/) puis :
         - terraform init -backend=false -input=false -lockfile=readonly
         - terraform validate -no-color
      6. Export d'un bilan JSON non sensible si -OutputJson est fourni.
#>
param(
    [string]$TerraformDir = "",
    [string]$WorkspaceRoot = (Get-Location).Path,
    [string]$OutputJson = ""
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($TerraformDir)) {
    $TerraformDir = Join-Path $WorkspaceRoot "infra\terraform\environments\smartcampus-k8s"
}

if (-not (Test-Path -LiteralPath $TerraformDir -PathType Container)) {
    throw "Repertoire Terraform introuvable : $TerraformDir"
}

function Resolve-TerraformExecutable {
    $cmd = Get-Command terraform -ErrorAction SilentlyContinue
    if ($cmd) {
        return [PSCustomObject]@{ Path = $cmd.Source; Source = "process-PATH" }
    }
    if (-not ($IsLinux -or $IsMacOS)) {
        $machinePath = [Environment]::GetEnvironmentVariable("Path", "Machine")
        $userPath    = [Environment]::GetEnvironmentVariable("Path", "User")
        $combined    = @($env:Path, $machinePath, $userPath) -join ";"
        $env:Path    = $combined
        $cmd = Get-Command terraform -ErrorAction SilentlyContinue
        if ($cmd) {
            return [PSCustomObject]@{ Path = $cmd.Source; Source = "windows-registry-PATH" }
        }
    }
    throw "Binaire 'terraform' introuvable dans le PATH de l'agent CI."
}

function Invoke-NativeCapture {
    param(
        [string]$FilePath,
        [string[]]$Arguments,
        [string]$WorkingDirectory = ""
    )
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $pushed = $false
    try {
        if (-not [string]::IsNullOrWhiteSpace($WorkingDirectory)) {
            Push-Location -LiteralPath $WorkingDirectory
            $pushed = $true
        }
        $out = & $FilePath @Arguments 2>&1
        $code = $LASTEXITCODE
    } catch {
        $out = @($_.Exception.Message)
        $code = 127
    } finally {
        if ($pushed) { Pop-Location }
        $ErrorActionPreference = $prev
    }
    $text = (($out | ForEach-Object { "$_" }) -join "`n").Trim()
    return [PSCustomObject]@{
        ExitCode  = $code
        Output    = $text
        FirstLine = if ($text) { ($text -split "`r?`n")[0].Trim() } else { "" }
    }
}

Write-Output "=== Validation statique Terraform SmartCampus (sans apply ni acces cluster) ==="
Write-Output "Repertoire cible : $TerraformDir"

$checks = [ordered]@{}

# 1. Disponibilite de Terraform
$tfInfo = Resolve-TerraformExecutable
$verRes = Invoke-NativeCapture -FilePath $tfInfo.Path -Arguments @("version")
if ($verRes.ExitCode -ne 0) {
    throw "Echec de terraform version : $($verRes.Output)"
}
Write-Output "[PASS] terraform_available : $($verRes.FirstLine) (source=$($tfInfo.Source))"
$checks['terraform_available'] = [ordered]@{ passed = $true; version = $verRes.FirstLine; pathSource = $tfInfo.Source }

# 2. Presence du fichier de verrouillage .terraform.lock.hcl
$lockFile = Join-Path $TerraformDir ".terraform.lock.hcl"
if (-not (Test-Path -LiteralPath $lockFile -PathType Leaf)) {
    throw "Fichier de verrouillage .terraform.lock.hcl introuvable dans $TerraformDir"
}
Write-Output "[PASS] provider_lockfile_present : .terraform.lock.hcl present"
$checks['provider_lockfile_present'] = $true

# 3. Controle d'hygiene : aucun etat, plan, tfvars reel ni backend local ne doit etre present dans le workspace CI
$forbiddenFiles = Get-ChildItem -LiteralPath $TerraformDir -Recurse -File -Force -ErrorAction SilentlyContinue | Where-Object {
    $_.FullName -notmatch '[\\/]\.terraform([\\/]|$)' -and (
        $_.Name -like "*.tfstate" -or
        $_.Name -like "*.tfstate.*" -or
        $_.Name -eq "tfplan" -or
        $_.Name -like "*.tfplan" -or
        $_.Name -eq "backend.hcl" -or
        $_.Name -like "*.tfbackend" -or
        ($_.Name -like "*.tfvars" -and $_.Name -notlike "*.tfvars.example") -or
        ($_.Name -like "*.tfvars.json" -and $_.Name -notlike "*.tfvars.json.example")
    )
}
if ($forbiddenFiles) {
    $names = ($forbiddenFiles | ForEach-Object { $_.Name }) -join ", "
    throw "SECURITE : Fichier(s) Terraform sensibles ou locaux interdits detectes dans $TerraformDir : $names"
}
Write-Output "[PASS] hygiene_no_state_or_secrets : aucun .tfstate, .tfplan, .tfvars reel ni backend.hcl"
$checks['hygiene_no_state_or_secrets'] = $true

# 4. terraform fmt -check -recursive -diff
$fmtRes = Invoke-NativeCapture -FilePath $tfInfo.Path -Arguments @("fmt", "-check", "-recursive", "-diff", "-no-color") -WorkingDirectory $TerraformDir
if ($fmtRes.ExitCode -ne 0) {
    throw "Echec terraform fmt -check -recursive (exit=$($fmtRes.ExitCode)) :`n$($fmtRes.Output)"
}
Write-Output "[PASS] terraform_fmt_check : formatage HCL conforme"
$checks['terraform_fmt_check'] = $true

# 5. Copie propre dans un repertoire temporaire isole (evite d'alterer un .terraform local)
$tempTfDir = Join-Path ([System.IO.Path]::GetTempPath()) ("smartcampus-tf-validate-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Path $tempTfDir -Force | Out-Null

try {
    Get-ChildItem -LiteralPath $TerraformDir -Force | Where-Object {
        $_.Name -ne ".terraform" -and $_.Name -notlike "*.tfstate*" -and $_.Name -notlike "*.tfplan" -and $_.Name -ne "tfplan"
    } | ForEach-Object {
        Copy-Item -LiteralPath $_.FullName -Destination (Join-Path $tempTfDir $_.Name) -Recurse -Force
    }

    # 6. terraform init -backend=false -input=false -lockfile=readonly
    $initRes = Invoke-NativeCapture -FilePath $tfInfo.Path -Arguments @("init", "-backend=false", "-input=false", "-lockfile=readonly", "-no-color") -WorkingDirectory $tempTfDir
    if ($initRes.ExitCode -ne 0) {
        throw "Echec terraform init -backend=false -lockfile=readonly (exit=$($initRes.ExitCode)) :`n$($initRes.Output)"
    }
    Write-Output "[PASS] terraform_init_backend_false : init sans backend avec -lockfile=readonly reussi"
    $checks['terraform_init_backend_false'] = $true
    $checks['provider_lockfile_verified']   = $true

    # 7. terraform validate -no-color
    $valRes = Invoke-NativeCapture -FilePath $tfInfo.Path -Arguments @("validate", "-no-color") -WorkingDirectory $tempTfDir
    if ($valRes.ExitCode -ne 0) {
        throw "Echec terraform validate (exit=$($valRes.ExitCode)) :`n$($valRes.Output)"
    }
    Write-Output "[PASS] terraform_validate : $($valRes.FirstLine)"
    $checks['terraform_validate'] = $true
} finally {
    if (Test-Path -LiteralPath $tempTfDir) {
        Remove-Item -LiteralPath $tempTfDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $outDir = Split-Path -Parent $OutputJson
    if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
        New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    }
    $summary = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        terraformDir        = "infra/terraform/environments/smartcampus-k8s"
        terraformVersion    = $verRes.FirstLine
        applyExecuted       = $false
        clusterAccessUsed   = $false
        passed              = $true
        checks              = $checks
    }
    $summary | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "[PASS] Validation statique Terraform terminee avec succes (aucun apply execute)."
exit 0
