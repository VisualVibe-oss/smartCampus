<#
.SYNOPSIS
    Rend et deploie les manifestes applicatifs SmartCampus sur l'infrastructure Kubernetes provisionnee par Terraform.
.DESCRIPTION
    Assure une separation stricte des responsabilites :
      - Terraform gere le Namespace (smartcampus-test) et le PersistentVolumeClaim (postgres-data).
      - Ce script lit les outputs Terraform (ou utilise les parametres fournis en mode -RenderOnly),
        compose l'overlay Kustomize (infra/k8s/terraform-lab) sans recréer le PVC,
        injecte les references d'images Docker reelles du meme SHA (backend et frontend,
        refuse sha-replace-me et latest),
        verifie les invariants de securite et de deploiement (3 replicas backend,
        2 replicas frontend, sondes, ressources, securityContext),
        verifie le Secret Kubernetes postgres sans jamais l'afficher,
        puis deploie PostgreSQL, Spring Boot et Next.js avec attentes bornees sur le
        contexte docker-desktop uniquement. -DryRun effectue un --dry-run=server sans ecriture.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ImageRef,

    [string]$FrontendImageRef = "",

    [string]$WorkspaceRoot = "",
    [string]$TerraformDir = "",
    [string]$Namespace = "",
    [string]$PostgresPvcName = "",
    [string]$KubernetesContext = "",
    [switch]$RenderOnly,
    [switch]$DryRun,
    [switch]$AllowInitialSecretCreation,
    [string]$OutputYamlPath = "",
    [int]$PostgresRolloutTimeoutSeconds = 180,
    [int]$BackendRolloutTimeoutSeconds = 240,
    [int]$FrontendRolloutTimeoutSeconds = 180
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

function Invoke-NativeCapture {
    param(
        [string]$FilePath,
        [string[]]$Arguments
    )
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $FilePath @Arguments 2>&1
        $code = $LASTEXITCODE
    } catch {
        $out = @($_.Exception.Message)
        $code = 127
    } finally {
        $ErrorActionPreference = $prev
    }
    $text = (($out | ForEach-Object { "$_" }) -join "`n").Trim()
    return [PSCustomObject]@{
        ExitCode = $code
        Output   = $text
    }
}

function Get-KubectlErrorCategory {
    param(
        [string]$OutputText,
        [string]$ExpectedResourcePattern = ""
    )
    if ([string]::IsNullOrWhiteSpace($OutputText)) {
        return "OtherError"
    }
    # Evaluer d'abord les erreurs reseau, timeout et RBAC afin qu'aucun message ambigu
    # (ex. 'host not found', 'command not found', 'namespaces ... not found') ne soit
    # jamais assimile a une absence confirmee de la ressource cible.
    if ($OutputText -match '(?i)Error from server \(Forbidden\)|is forbidden|Error from server \(Unauthorized\)|cannot get resource') {
        return "Forbidden"
    }
    if ($OutputText -match '(?i)timed out|timeout|context deadline exceeded|i/o timeout') {
        return "Timeout"
    }
    if ($OutputText -match '(?i)connection refused|was refused|Unable to connect to the server|no such host|host not found|dial tcp|x509:|TLS handshake|EOF') {
        return "ClusterUnreachable"
    }
    if (-not [string]::IsNullOrWhiteSpace($ExpectedResourcePattern)) {
        if ($OutputText -match "(?i)Error from server \(NotFound\):\s+$ExpectedResourcePattern\s+not found") {
            return "NotFound"
        }
        if ($OutputText -match "(?i)Error from server \(AlreadyExists\):\s+$ExpectedResourcePattern\s+already exists") {
            return "AlreadyExists"
        }
    }
    return "OtherError"
}

function New-PrivateTempDirectory {
    $dirPath = Join-Path ([System.IO.Path]::GetTempPath()) ("sc-k8s-secret-" + [Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Path $dirPath -Force | Out-Null
    if ($IsLinux -or $IsMacOS) {
        Invoke-NativeOutputChecked -FilePath "chmod" -Arguments @("700", $dirPath) -Description "chmod 700" | Out-Null
    } else {
        $acl = Get-Acl -LiteralPath $dirPath
        $acl.SetAccessRuleProtection($true, $false)
        $currentUser = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
        $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
            $currentUser, "FullControl", "ContainerInherit,ObjectInherit", "None", "Allow"
        )
        $acl.SetAccessRule($rule)
        Set-Acl -LiteralPath $dirPath -AclObject $acl
    }
    return $dirPath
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

# 2. Valider strictement les references d'images Docker (refuser sha-replace-me et latest)
function Test-ImmutableImageRef {
    param([string]$Reference)
    if ($Reference -match 'sha-replace-me' -or $Reference -match ':latest$' -or $Reference -notmatch '^([a-z0-9._/-]+):([A-Za-z0-9._-]+)$') {
        return $false
    }
    return ($Matches[2] -ne 'sha-replace-me' -and $Matches[2] -ne 'latest')
}

$trimmedImage = $ImageRef.Trim()
if (-not (Test-ImmutableImageRef -Reference $trimmedImage)) {
    throw "SECURITE : Reference d'image Docker invalide ou interdite ('$ImageRef'). Utiliser un tag immuable (ex. smartcampus-backend:sha-<git-sha>) et jamais sha-replace-me ni latest."
}
if ($trimmedImage -notmatch '^([a-z0-9._/-]+):([A-Za-z0-9._-]+)$') {
    throw "SECURITE : Format de reference d'image invalide ('$ImageRef')."
}
$imageRepo = $Matches[1]
$imageTag  = $Matches[2]

$trimmedFrontendImage = $FrontendImageRef.Trim()
$frontendRepo = ""
$frontendTag  = ""
if (-not [string]::IsNullOrWhiteSpace($trimmedFrontendImage)) {
    if (-not (Test-ImmutableImageRef -Reference $trimmedFrontendImage)) {
        throw "SECURITE : Reference d'image Frontend invalide ou interdite ('$FrontendImageRef')."
    }
    if ($trimmedFrontendImage -notmatch '^([a-z0-9._/-]+):([A-Za-z0-9._-]+)$') {
        throw "SECURITE : Format de reference d'image Frontend invalide ('$FrontendImageRef')."
    }
    $frontendRepo = $Matches[1]
    $frontendTag  = $Matches[2]
    if ($imageTag -notmatch '^sha-([0-9a-f]{40})$' -or $frontendTag -ne $imageTag) {
        throw "SECURITE : Les images backend ('$imageTag') et frontend ('$frontendTag') doivent porter le meme tag SHA immuable."
    }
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
if (-not [string]::IsNullOrWhiteSpace($trimmedFrontendImage)) {
    Write-Output "Image Frontend: $trimmedFrontendImage"
}
Write-Output "Dry-run server: $($DryRun.IsPresent)"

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

    $frontendImageBlock = ""
    if (-not [string]::IsNullOrWhiteSpace($trimmedFrontendImage)) {
        $frontendImageBlock = @"
  - name: smartcampus-frontend
    newName: $frontendRepo
    newTag: $frontendTag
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
$frontendImageBlock$pvcPatchBlock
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

if (-not [string]::IsNullOrWhiteSpace($trimmedFrontendImage)) {
    $checks += @(
        @{ Name = "Image Frontend reelle injectee";      Ok = ($renderedYaml -match "(?m)^\s+image:\s*$([Regex]::Escape($trimmedFrontendImage))\s*$") },
        @{ Name = "Deployment/Service Frontend presents";Ok = ($renderedYaml -match '(?m)^\s+name:\s*smartcampus-frontend\s*$') },
        @{ Name = "2 replicas Frontend preserves";       Ok = ($renderedYaml -match '(?m)^\s+replicas:\s*2\s*$') },
        @{ Name = "Sonde HTTP Frontend preservee";       Ok = ($renderedYaml -match '(?m)^\s+path:\s*/\s*$') },
        @{ Name = "Aucune origine API publique injectee";Ok = ($renderedYaml -notmatch 'NEXT_PUBLIC_API_BASE_URL') }
    )
}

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
$imgId = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @("image", "inspect", "--format", "{{.Id}}", $trimmedImage) -Description "docker image inspect (backend)"
Write-Output "[PASS] Image locale trouvee : $trimmedImage ($imgId)"
if (-not [string]::IsNullOrWhiteSpace($trimmedFrontendImage)) {
    $frontendImgId = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @("image", "inspect", "--format", "{{.Id}}", $trimmedFrontendImage) -Description "docker image inspect (frontend)"
    Write-Output "[PASS] Image locale trouvee : $trimmedFrontendImage ($frontendImgId)"
}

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

# 9. Verification securisee du Secret PostgreSQL (jamais de creation aveugle sur erreur ou base existante)
$secretCheck = Invoke-NativeCapture -FilePath "kubectl" -Arguments @(
    "--context", $KubernetesContext, "-n", $Namespace,
    "get", "secret", "smartcampus-db-secret",
    "--request-timeout=15s", "-o", "name"
)

if ($secretCheck.ExitCode -eq 0) {
    Write-Output "[PASS] Secret 'smartcampus-db-secret' deja present dans '$Namespace' (conserve integralement sans modification ni affichage)."
} else {
    $secretErrCat = Get-KubectlErrorCategory -OutputText $secretCheck.Output -ExpectedResourcePattern 'secrets\s+"smartcampus-db-secret"'
    switch ($secretErrCat) {
        "Forbidden" {
            throw "ERREUR RBAC (Forbidden) : acces refuse lors de la lecture du Secret 'smartcampus-db-secret' dans '$Namespace' : $($secretCheck.Output)"
        }
        "Timeout" {
            throw "ERREUR TIMEOUT : delai depasse lors de la lecture du Secret 'smartcampus-db-secret' dans '$Namespace' : $($secretCheck.Output)"
        }
        "ClusterUnreachable" {
            throw "ERREUR CLUSTER INACCESSIBLE : impossible de joindre le cluster '$KubernetesContext' lors de la lecture du Secret 'smartcampus-db-secret' : $($secretCheck.Output)"
        }
        "NotFound" {
            # Absence reellement confirmee par l'API Kubernetes : verifier si l'infrastructure est deja initialisee
            $pgDeployCheck = Invoke-NativeCapture -FilePath "kubectl" -Arguments @(
                "--context", $KubernetesContext, "-n", $Namespace,
                "get", "deployment", "postgres",
                "--request-timeout=15s", "-o", "name"
            )
            $pgDeployExists = $false
            if ($pgDeployCheck.ExitCode -eq 0) {
                $pgDeployExists = $true
            } else {
                $depCat = Get-KubectlErrorCategory -OutputText $pgDeployCheck.Output -ExpectedResourcePattern 'deployments\.apps\s+"postgres"'
                if ($depCat -ne "NotFound") {
                    throw "ERREUR VERIFICATION INFRASTRUCTURE ($depCat) : impossible de verifier si deployment/postgres existe dans '$Namespace' : $($pgDeployCheck.Output)"
                }
            }

            $pgPodsCheck = Invoke-NativeCapture -FilePath "kubectl" -Arguments @(
                "--context", $KubernetesContext, "-n", $Namespace,
                "get", "pods", "-l", "app=postgres",
                "--request-timeout=15s", "-o", "name"
            )
            if ($pgPodsCheck.ExitCode -ne 0) {
                $podCat = Get-KubectlErrorCategory -OutputText $pgPodsCheck.Output
                throw "ERREUR VERIFICATION INFRASTRUCTURE ($podCat) : impossible de verifier les pods postgres dans '$Namespace' : $($pgPodsCheck.Output)"
            }
            $pgPodsExist = -not [string]::IsNullOrWhiteSpace($pgPodsCheck.Output)

            if ($pgDeployExists -or $pgPodsExist) {
                throw "SECURITE : Secret 'smartcampus-db-secret' absent dans '$Namespace' alors qu'une infrastructure PostgreSQL existe deja (deployment/postgres ou pod(s) postgres detectes). Creation automatique REFUSEE pour eviter toute desynchronisation avec les donnees existantes sur le PVC '$PostgresPvcName'. Recuperez le Secret depuis votre coffre-fort/sauvegarde ou suivez la procedure de rotation dans docs/k8s/README.md."
            }

            if ($DryRun) {
                throw "SECURITE : Secret 'smartcampus-db-secret' absent dans '$Namespace'. Aucune creation de Secret n'est autorisee en mode -DryRun ; creer le Secret hors Git selon docs/k8s/README.md avant le deploiement."
            }
            if (-not $AllowInitialSecretCreation) {
                throw "SECURITE : Secret 'smartcampus-db-secret' absent dans '$Namespace'. Par defaut, la generation automatique d'un nouveau mot de passe est refusee afin de proteger une eventuelle base PostgreSQL deja initialisee sur le PVC '$PostgresPvcName'. Pour un nouveau laboratoire strictement vide, relancez explicitement avec -AllowInitialSecretCreation. Si le Secret d'une base existante est perdu, restaurez-le depuis votre coffre-fort (voir docs/k8s/README.md)."
            }

            # Mode explicite de premiere initialisation sur laboratoire vide : creation atomique sans ecrasement
            $tmpSecretDir = New-PrivateTempDirectory
            $tmpSecretFile = Join-Path $tmpSecretDir "secret.env"
            $generatedPw = $null
            try {
                $generatedPw = New-RandomPassword -ByteLength 24
                [System.IO.File]::WriteAllText($tmpSecretFile, "SPRING_DATASOURCE_PASSWORD=$generatedPw`n", (New-Object System.Text.UTF8Encoding($false)))
                Set-PrivateFileAcl -Path $tmpSecretFile

                $createRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments @(
                    "--context", $KubernetesContext, "-n", $Namespace,
                    "create", "secret", "generic", "smartcampus-db-secret",
                    "--from-env-file=$tmpSecretFile",
                    "--request-timeout=15s"
                )
                if ($createRes.ExitCode -eq 0) {
                    Write-Output "[PASS] Secret 'smartcampus-db-secret' cree de maniere atomique et securisee dans '$Namespace' (premiere initialisation, valeur non affichee)."
                } else {
                    $createCat = Get-KubectlErrorCategory -OutputText $createRes.Output -ExpectedResourcePattern 'secrets\s+"smartcampus-db-secret"'
                    if ($createCat -eq "AlreadyExists") {
                        Write-Output "[WARN] Creation concurrente detectee : le Secret 'smartcampus-db-secret' existe deja dans '$Namespace' et est conserve integralement sans ecrasement."
                    } else {
                        throw "ERREUR CREATION SECRET ($createCat) : echec de creation de 'smartcampus-db-secret' dans '$Namespace' (exit=$($createRes.ExitCode)) : $($createRes.Output)"
                    }
                }
            } finally {
                $generatedPw = $null
                if (Test-Path -LiteralPath $tmpSecretFile) {
                    try { [System.IO.File]::WriteAllText($tmpSecretFile, "", (New-Object System.Text.UTF8Encoding($false))) } catch {}
                    Remove-Item -LiteralPath $tmpSecretFile -Force -ErrorAction SilentlyContinue
                }
                if (Test-Path -LiteralPath $tmpSecretDir) {
                    Remove-Item -LiteralPath $tmpSecretDir -Recurse -Force -ErrorAction SilentlyContinue
                }
            }
        }
        default {
            throw "ERREUR KUBECTL ($secretErrCat) : echec inattendu lors de la lecture du Secret 'smartcampus-db-secret' dans '$Namespace' (exit=$($secretCheck.ExitCode)) : $($secretCheck.Output)"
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

$applyArgs = @("apply")
if ($DryRun) {
    $applyArgs += "--dry-run=server"
}

$stage1Yaml | & kubectl --context $KubernetesContext @applyArgs -f -
if ($LASTEXITCODE -ne 0) { throw "Echec kubectl @apply (ConfigMap + PostgreSQL)" }

if (-not $DryRun) {
    Invoke-NativeOutputChecked -FilePath "kubectl" -Arguments @(
        "--context", $KubernetesContext, "-n", $Namespace,
        "rollout", "status", "deployment/postgres", "--timeout=${PostgresRolloutTimeoutSeconds}s"
    ) -Description "rollout deployment/postgres" | Write-Output
}

$stage2Yaml | & kubectl --context $KubernetesContext @applyArgs -f -
if ($LASTEXITCODE -ne 0) { throw "Echec kubectl @apply (Backend et Frontend SmartCampus)" }

if ($DryRun) {
    Write-Output "=== Dry-run server termine avec succes dans '$Namespace' (aucune ecriture) ==="
    exit 0
}

Invoke-NativeOutputChecked -FilePath "kubectl" -Arguments @(
    "--context", $KubernetesContext, "-n", $Namespace,
    "rollout", "status", "deployment/smartcampus", "--timeout=${BackendRolloutTimeoutSeconds}s"
) -Description "rollout deployment/smartcampus" | Write-Output

if (-not [string]::IsNullOrWhiteSpace($trimmedFrontendImage)) {
    Invoke-NativeOutputChecked -FilePath "kubectl" -Arguments @(
        "--context", $KubernetesContext, "-n", $Namespace,
        "rollout", "status", "deployment/smartcampus-frontend", "--timeout=${FrontendRolloutTimeoutSeconds}s"
    ) -Description "rollout deployment/smartcampus-frontend" | Write-Output
}

Write-Output "=== Deploiement SmartCampus termine avec succes dans '$Namespace' ==="
exit 0
