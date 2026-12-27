<#
.SYNOPSIS
    Rend et deploie les manifestes applicatifs SmartCampus sur l'infrastructure Kubernetes provisionnee par Terraform.
.DESCRIPTION
    Assure une separation stricte des responsabilites :
      - Terraform gere le Namespace (smartcampus-test) et le PersistentVolumeClaim (postgres-data).
      - Ce script lit les outputs Terraform (ou utilise les parametres fournis en mode -RenderOnly),
        compose l'overlay Kustomize (infra/k8s/terraform-lab) sans recréer le PVC,
        injecte une reference d'image Docker reelle (refuse sha-replace-me et latest),
        verifie les invariants de securite et de deploiement (3 replicas, sondes, ressources, securityContext),
        genere un Secret Kubernetes postgres isole s'il n'existe pas (sans jamais l'afficher),
        puis deploie PostgreSQL puis Spring Boot avec attentes bornees sur le contexte docker-desktop uniquement.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ImageRef,

    [string]$WorkspaceRoot = "",
    [string]$TerraformDir = "",
    [string]$Namespace = "",
    [string]$PostgresPvcName = "",
    [string]$KubernetesContext = "",
    [switch]$RenderOnly,
    [string]$OutputYamlPath = "",
    [int]$PostgresRolloutTimeoutSeconds = 180,
    [int]$BackendRolloutTimeoutSeconds = 240
)

$ErrorActionPreference = 'Stop'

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
    $text = (($out | ForEach-Object { "$_" }) -join "`n").Trim()
    if ($code -ne 0) {
        throw "Echec de $Description (exit=$code) : $text"
    }
    return $text
}

function New-RandomPassword {
    param([int]$ByteLength = 24)
    $bytes = New-Object byte[] $ByteLength
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
    } finally {
        $rng.Dispose()
    }
    return ([Convert]::ToBase64String($bytes) -replace '[^a-zA-Z0-9]', '')
}

function Set-PrivateFileAcl {
    param([string]$Path)
    if ($IsLinux -or $IsMacOS) {
        Invoke-NativeOutputChecked -FilePath "chmod" -Arguments @("600", $Path) -Description "chmod 600" | Out-Null
    } else {
        $acl = Get-Acl -LiteralPath $Path
        $acl.SetAccessRuleProtection($true, $false)
        $currentUser = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
        $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
            $currentUser, "FullControl", "Allow"
        )
        $acl.SetAccessRule($rule)
        Set-Acl -LiteralPath $Path -AclObject $acl
    }
}

# 1. Resoudre les chemins racine
if ([string]::IsNullOrWhiteSpace($WorkspaceRoot)) {
    $WorkspaceRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..\..")).Path
}
if ([string]::IsNullOrWhiteSpace($TerraformDir)) {
    $TerraformDir = Join-Path $WorkspaceRoot "infra\terraform\environments\smartcampus-k8s"
}
$overlayDir = Join-Path $WorkspaceRoot "infra\k8s\terraform-lab"
if (-not (Test-Path -LiteralPath (Join-Path $overlayDir "kustomization.yaml"))) {
    throw "Overlay Kustomize introuvable : $overlayDir\kustomization.yaml"
}

# 2. Valider strictement la reference d'image Docker (refuser sha-replace-me et latest)
$trimmedImage = $ImageRef.Trim()
if ($trimmedImage -match 'sha-replace-me' -or $trimmedImage -match ':latest$' -or $trimmedImage -notmatch '^([a-z0-9._/-]+):([A-Za-z0-9._-]+)$') {
    throw "SECURITE : Reference d'image Docker invalide ou interdite ('$ImageRef'). Utiliser un tag immuable (ex. smartcampus-backend:sha-<git-sha>) et jamais sha-replace-me ni latest."
}
$imageRepo = $Matches[1]
$imageTag  = $Matches[2]
if ($imageTag -eq 'sha-replace-me' -or $imageTag -eq 'latest') {
    throw "SECURITE : Tag d'image interdit ('$imageTag')."
}

# 3. Lire les outputs Terraform si non surcharges explicitement
if ([string]::IsNullOrWhiteSpace($Namespace) -or [string]::IsNullOrWhiteSpace($PostgresPvcName) -or [string]::IsNullOrWhiteSpace($KubernetesContext)) {
    $tfExe = Resolve-TerraformBinary
    $tfOutRaw = Invoke-NativeOutputChecked -FilePath $tfExe -Arguments @("-chdir=$TerraformDir", "output", "-json") -Description "terraform output -json"
    $tfOut = $tfOutRaw | ConvertFrom-Json
    if ([string]::IsNullOrWhiteSpace($Namespace))         { $Namespace         = [string]$tfOut.namespace_name.value }
    if ([string]::IsNullOrWhiteSpace($PostgresPvcName))   { $PostgresPvcName   = [string]$tfOut.postgres_pvc_name.value }
    if ([string]::IsNullOrWhiteSpace($KubernetesContext)) { $KubernetesContext = [string]$tfOut.kubernetes_context.value }
}

# 4. Garde-fous stricts sur le contexte et le namespace
if ($KubernetesContext -ne 'docker-desktop') {
    throw "SECURITE : Contexte Kubernetes non autorise ('$KubernetesContext'). Seul 'docker-desktop' est autorise (minikube interdit)."
}
if ($Namespace -in @('default', 'kube-system', 'kube-public', 'kube-node-lease') -or -not $Namespace.StartsWith('smartcampus-')) {
    throw "SECURITE : Namespace non autorise ('$Namespace'). Prefixe 'smartcampus-' obligatoire."
}
if ([string]::IsNullOrWhiteSpace($PostgresPvcName)) {
    throw "Nom de PVC PostgreSQL vide."
}

Write-Output "=== Rendu Kustomize SmartCampus (mode Terraform) ==="
Write-Output "Contexte K8s  : $KubernetesContext (explicit --context, contexte global inchange)"
Write-Output "Namespace     : $Namespace"
Write-Output "PVC Terraform : $PostgresPvcName"
Write-Output "Image Backend : $trimmedImage"

# 5. Composer un overlay ephemere frere de terraform-lab pour eviter tout cycle Kustomize
$tempOverlayDir = Join-Path (Split-Path -Parent $overlayDir) (".tmp-render-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Path $tempOverlayDir -Force | Out-Null

$renderedYaml = ""
try {
    $pvcPatchBlock = ""
    if ($PostgresPvcName -ne "postgres-data") {
        $pvcPatchBlock = @"
patches:
  - target:
      kind: Deployment
      name: postgres
    patch: |-
      - op: replace
        path: /spec/template/spec/volumes/0/persistentVolumeClaim/claimName
        value: $PostgresPvcName
"@
    }

    $ephemeralKustomization = @"
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
namespace: $Namespace
resources:
  - ../terraform-lab
images:
  - name: smartcampus-backend
    newName: $imageRepo
    newTag: $imageTag
$pvcPatchBlock
"@
    Set-Content -Path (Join-Path $tempOverlayDir "kustomization.yaml") -Value $ephemeralKustomization -Encoding UTF8
    $renderedYaml = Invoke-NativeOutputChecked -FilePath "kubectl" -Arguments @("kustomize", $tempOverlayDir) -Description "kubectl kustomize"
} finally {
    if (Test-Path -LiteralPath $tempOverlayDir) {
        Remove-Item -LiteralPath $tempOverlayDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# 6. Verifications strictes sur le rendu final
$checks = @(
    @{ Name = "Aucun PVC recree par kubectl";      Ok = ($renderedYaml -notmatch '(?m)^kind:\s*PersistentVolumeClaim\s*$') },
    @{ Name = "Absence totale de sha-replace-me";  Ok = ($renderedYaml -notmatch 'sha-replace-me') },
    @{ Name = "Namespace cible applique";          Ok = ($renderedYaml -match "(?m)^\s+namespace:\s*$([Regex]::Escape($Namespace))\s*$") },
    @{ Name = "Reutilisation du PVC Terraform";    Ok = ($renderedYaml -match "(?m)^\s+claimName:\s*$([Regex]::Escape($PostgresPvcName))\s*$") },
    @{ Name = "Image Docker reelle injectee";      Ok = ($renderedYaml -match "(?m)^\s+image:\s*$([Regex]::Escape($trimmedImage))\s*$") },
    @{ Name = "3 replicas Spring Boot preserves";  Ok = ($renderedYaml -match '(?m)^\s+replicas:\s*3\s*$') },
    @{ Name = "Probe readiness Actuator preservee";Ok = ($renderedYaml -match '/actuator/health/readiness') },
    @{ Name = "Probe liveness Actuator preservee"; Ok = ($renderedYaml -match '/actuator/health/liveness') },
    @{ Name = "SecurityContext non-root preserve"; Ok = ($renderedYaml -match 'runAsNonRoot:\s*true' -and $renderedYaml -match 'readOnlyRootFilesystem:\s*true') },
    @{ Name = "Ressources CPU/Memoire preservees"; Ok = ($renderedYaml -match 'memory:\s*384Mi' -and $renderedYaml -match 'memory:\s*768Mi') }
)

foreach ($chk in $checks) {
    if (-not $chk.Ok) {
        throw "Echec controle de rendu Kustomize : $($chk.Name)"
    }
    Write-Output "[PASS] $($chk.Name)"
}

if (-not [string]::IsNullOrWhiteSpace($OutputYamlPath)) {
    Set-Content -Path $OutputYamlPath -Value $renderedYaml -Encoding UTF8
    Write-Output "Rendu ecrit dans : $OutputYamlPath"
}

if ($RenderOnly) {
    Write-Output "=== Mode -RenderOnly termine avec succes (aucune modification cluster) ==="
    exit 0
}

# 7. Verifier la presence de l'image Docker localement
Write-Output "=== Verification de l'image Docker et des ressources Terraform sur le cluster ==="
$imgId = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @("image", "inspect", "--format", "{{.Id}}", $trimmedImage) -Description "docker image inspect"
Write-Output "[PASS] Image locale trouvee : $trimmedImage ($imgId)"

# 8. Verifier que le namespace et le PVC Terraform existent et que le PVC est Bound
$nsPhase = Invoke-NativeOutputChecked -FilePath "kubectl" -Arguments @("--context", $KubernetesContext, "get", "namespace", $Namespace, "-o", "jsonpath={.status.phase}") -Description "kubectl get namespace"
if ($nsPhase -ne "Active") {
    throw "Le namespace Terraform '$Namespace' n'est pas Active (etat: '$nsPhase'). Executer terraform apply d'abord."
}
$pvcPhase = Invoke-NativeOutputChecked -FilePath "kubectl" -Arguments @("--context", $KubernetesContext, "-n", $Namespace, "get", "pvc", $PostgresPvcName, "-o", "jsonpath={.status.phase}") -Description "kubectl get pvc"
if ($pvcPhase -ne "Bound") {
    throw "Le PVC Terraform '$PostgresPvcName' dans '$Namespace' n'est pas Bound (etat: '$pvcPhase')."
}
Write-Output "[PASS] Infrastructure Terraform prete : namespace=$Namespace (Active), pvc=$PostgresPvcName (Bound)"

# 9. Creer le Secret PostgreSQL propre au laboratoire s'il n'existe pas (sans jamais l'afficher)
$prevPref = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
& kubectl --context $KubernetesContext -n $Namespace get secret smartcampus-db-secret *> $null
$secretExists = ($LASTEXITCODE -eq 0)
$ErrorActionPreference = $prevPref

if ($secretExists) {
    Write-Output "[PASS] Secret 'smartcampus-db-secret' deja present dans '$Namespace' (conserve sans rotation destructive)."
} else {
    $tmpSecretFile = Join-Path ([System.IO.Path]::GetTempPath()) ("sc-k8s-secret-" + [Guid]::NewGuid().ToString("N") + ".env")
    try {
        $generatedPw = New-RandomPassword -ByteLength 24
        # Ecrire le fichier temporaire sans BOM, ACL restreintes, puis supprimer dans finally
        [System.IO.File]::WriteAllText($tmpSecretFile, "SPRING_DATASOURCE_PASSWORD=$generatedPw`n", (New-Object System.Text.UTF8Encoding($false)))
        Set-PrivateFileAcl -Path $tmpSecretFile
        $secretYaml = Invoke-NativeOutputChecked -FilePath "kubectl" -Arguments @(
            "--context", $KubernetesContext, "-n", $Namespace,
            "create", "secret", "generic", "smartcampus-db-secret",
            "--from-env-file=$tmpSecretFile",
            "--dry-run=client", "-o", "yaml"
        ) -Description "kubectl create secret dry-run"
        $secretYaml | & kubectl --context $KubernetesContext -n $Namespace apply -f - | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Echec de creation du secret Kubernetes smartcampus-db-secret (exit=$LASTEXITCODE)"
        }
        Write-Output "[PASS] Secret 'smartcampus-db-secret' cree de maniere securisee dans '$Namespace' (valeur non affichee)."
    } finally {
        $generatedPw = $null
        if (Test-Path -LiteralPath $tmpSecretFile) {
            Remove-Item -LiteralPath $tmpSecretFile -Force -ErrorAction SilentlyContinue
        }
    }
}

# 10. Appliquer les manifestes en ordre maitrise : ConfigMap + PostgreSQL d'abord, puis Backend Spring Boot
Write-Output "=== Deploiement ordonne dans '$Namespace' ==="
$docs = $renderedYaml -split '(?m)^---\s*$' | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }
$stage1Docs = @()
$stage2Docs = @()
foreach ($doc in $docs) {
    if ($doc -match '(?m)^kind:\s*ConfigMap\s*$' -or $doc -match '(?m)^\s+name:\s*postgres\s*$') {
        $stage1Docs += $doc.Trim()
    } else {
        $stage2Docs += $doc.Trim()
    }
}

$stage1Yaml = $stage1Docs -join "`n---`n"
$stage2Yaml = $stage2Docs -join "`n---`n"

$stage1Yaml | & kubectl --context $KubernetesContext apply -f -
if ($LASTEXITCODE -ne 0) { throw "Echec kubectl apply (ConfigMap + PostgreSQL)" }

Invoke-NativeOutputChecked -FilePath "kubectl" -Arguments @(
    "--context", $KubernetesContext, "-n", $Namespace,
    "rollout", "status", "deployment/postgres", "--timeout=${PostgresRolloutTimeoutSeconds}s"
) -Description "rollout deployment/postgres" | Write-Output

$stage2Yaml | & kubectl --context $KubernetesContext apply -f -
if ($LASTEXITCODE -ne 0) { throw "Echec kubectl apply (Backend SmartCampus)" }

Invoke-NativeOutputChecked -FilePath "kubectl" -Arguments @(
    "--context", $KubernetesContext, "-n", $Namespace,
    "rollout", "status", "deployment/smartcampus", "--timeout=${BackendRolloutTimeoutSeconds}s"
) -Description "rollout deployment/smartcampus" | Write-Output

Write-Output "=== Deploiement SmartCampus termine avec succes dans '$Namespace' ==="
exit 0
