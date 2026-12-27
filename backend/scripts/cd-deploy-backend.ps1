<#
.SYNOPSIS
    Planifie ou deploie de maniere ciblee UNIQUEMENT le Deployment backend 'smartcampus' sur Kubernetes (SC-47).
.DESCRIPTION
    Protections integrees :
      - Lit un contrat cible filtre (5 sorties Terraform non sensibles uniquement) et refuse tout .tfstate.
      - Cible exclusivement --context docker-desktop (ne modifie jamais le contexte global minikube).
      - Cible smartcampus-test par defaut (ou un laboratoire jetable smartcampus-* si -AllowDisposableLab).
      - Controle les droits RBAC (kubectl auth can-i) sans jamais elargir les permissions automatiquement.
      - Verifie Namespace Active, PVC Bound + StorageClass, Secret smartcampus-db-secret present (sans jamais le creer,
        le modifier, le tourner ni l'afficher ; aucun -AllowInitialSecretCreation), ConfigMap present, PostgreSQL 1/1.
      - Empeche les doubles livraisons du meme build CI / SHA / imageId (sauf -AllowIdempotentRedeploy).
      - Sauvegarde un instantane verifie de la version precedente (previous-release.json) pour le rollback.
      - Rend Kustomize et extrait EXCLUSIVEMENT Deployment/smartcampus (refuse latest, sha-replace-me,
        PVC, Secret, ConfigMap, postgres ou toute ressource hors perimetre).
      - Execute une validation serveur (--dry-run=server) avant toute ecriture.
      - En mode -PlanOnly : s'arrete apres --dry-run=server sans aucune ecriture cluster (avant approbation humaine).
      - En mode deploiement : applique uniquement Deployment/smartcampus, attend 3/3 Ready (delai borne),
        controle PostgreSQL 1/1, Flyway V1-V10, Pod Security restricted, imageID de chaque pod (sensible au runtime)
        et Service smartcampus port 80 -> 8080.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ContractPath,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$DeployImageRef,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ExpectedPodDigest,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$GitCommitSha,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$SourceCiBuildNumber,

    [string]$WorkspaceRoot = "",
    [string]$KubeconfigPath = "",
    [string]$PreviousReleasePath = "",
    [string]$RenderedManifestOutPath = "",
    [string]$OutputJson = "",
    [switch]$PlanOnly,
    [switch]$AllowDisposableLab,
    [switch]$AllowIdempotentRedeploy,
    [switch]$SkipFlywayCheck,
    [int]$RolloutTimeoutSeconds = 240,
    [int]$RequestTimeoutSeconds = 15
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($WorkspaceRoot)) {
    $WorkspaceRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
}

function Invoke-NativeCapture {
    param(
        [string]$FilePath,
        [string[]]$Arguments,
        [string]$StdInText = $null
    )
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        if ($null -ne $StdInText) {
            $out = $StdInText | & $FilePath @Arguments 2>&1
        } else {
            $out = & $FilePath @Arguments 2>&1
        }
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

function Get-KubectlBaseArgs {
    param([string]$Context, [string]$Namespace = "")
    $a = @("--context", $Context)
    if (-not [string]::IsNullOrWhiteSpace($KubeconfigPath)) {
        $a += @("--kubeconfig", $KubeconfigPath)
    }
    if (-not [string]::IsNullOrWhiteSpace($Namespace)) {
        $a += @("-n", $Namespace)
    }
    return $a
}

function Get-KubectlErrorCategory {
    param(
        [string]$OutputText,
        [string]$ExpectedResourcePattern = ""
    )
    if ([string]::IsNullOrWhiteSpace($OutputText)) { return "OtherError" }
    if ($OutputText -match '(?i)Error from server \(Forbidden\)|is forbidden|Error from server \(Unauthorized\)|cannot get resource') { return "Forbidden" }
    if ($OutputText -match '(?i)timed out|timeout|context deadline exceeded|i/o timeout') { return "Timeout" }
    if ($OutputText -match '(?i)connection refused|was refused|Unable to connect to the server|no such host|host not found|dial tcp|x509:|TLS handshake|EOF') { return "ClusterUnreachable" }
    if (-not [string]::IsNullOrWhiteSpace($ExpectedResourcePattern)) {
        if ($OutputText -match "(?i)Error from server \(NotFound\):\s+$ExpectedResourcePattern\s+not found") { return "NotFound" }
    }
    return "OtherError"
}

function Extract-ImageSha256 {
    param([string]$RuntimeImageId)
    if ([string]::IsNullOrWhiteSpace($RuntimeImageId)) { return "" }
    $m = [Regex]::Match($RuntimeImageId.Trim().ToLower(), '(sha256:[0-9a-f]{64})')
    if ($m.Success) { return $m.Groups[1].Value }
    return ""
}

function Test-FilteredTerraformContract {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "REFUS CONTRAT : Fichier de contrat Terraform introuvable : $Path"
    }
    if ($Path -match '\.tfstate(\.|$)') {
        throw "REFUS SECURITE : La CD ne doit jamais recevoir un fichier d'etat Terraform (.tfstate) : $Path"
    }
    $raw = Get-Content -LiteralPath $Path -Raw -Encoding UTF8
    $obj = $raw | ConvertFrom-Json

    # Rejeter tout contenu ressemblant a un terraform.tfstate ou contenant des champs sensibles
    $propNames = @($obj.PSObject.Properties | ForEach-Object { $_.Name })
    $forbiddenStateKeys = @("terraform_version", "serial", "lineage", "resources", "check_results", "outputs")
    foreach ($fk in $forbiddenStateKeys) {
        if ($fk -in $propNames) {
            throw "REFUS SECURITE : Le fichier '$Path' contient la cle d'etat Terraform '$fk'. Fournir uniquement un contrat filtre issu des 5 sorties autorisees."
        }
    }

    $allowedKeys = @("schemaVersion", "contractSource", "namespace_name", "postgres_pvc_name", "storage_class_name", "environment", "kubernetes_context")
    foreach ($p in $propNames) {
        if ($p -notin $allowedKeys) {
            throw "REFUS SECURITE : Cle non autorisee '$p' dans le contrat cible '$Path'."
        }
    }

    $requiredKeys = @("namespace_name", "postgres_pvc_name", "storage_class_name", "environment", "kubernetes_context")
    foreach ($rk in $requiredKeys) {
        if ($rk -notin $propNames -or [string]::IsNullOrWhiteSpace([string]$obj.$rk)) {
            throw "REFUS CONTRAT : Champ obligatoire manquant ou vide dans le contrat : '$rk'."
        }
    }

    $ctx = ([string]$obj.kubernetes_context).Trim()
    $ns  = ([string]$obj.namespace_name).Trim()
    $pvc = ([string]$obj.postgres_pvc_name).Trim()
    $sc  = ([string]$obj.storage_class_name).Trim()
    $envName = ([string]$obj.environment).Trim()

    if ($ctx -ne 'docker-desktop') {
        throw "REFUS SECURITE : Contexte Kubernetes non autorise ('$ctx'). Seul 'docker-desktop' est autorise (minikube interdit)."
    }
    if ($ns -in @('default', 'kube-system', 'kube-public', 'kube-node-lease') -or -not $ns.StartsWith('smartcampus-')) {
        throw "REFUS SECURITE : Namespace non autorise ('$ns'). Prefixe 'smartcampus-' obligatoire."
    }
    if (-not $AllowDisposableLab -and $ns -ne 'smartcampus-test') {
        throw "REFUS SECURITE : Cible '$ns' refusee sans -AllowDisposableLab (seul 'smartcampus-test' est autorise par defaut)."
    }
    if ($envName -in @('prod', 'production')) {
        throw "REFUS SECURITE : Deploiement en production strictement interdit ('$envName')."
    }

    return [PSCustomObject]@{
        KubernetesContext = $ctx
        Namespace         = $ns
        PostgresPvcName   = $pvc
        StorageClassName  = $sc
        Environment       = $envName
    }
}

function Test-CdRbacPermissions {
    param(
        [string]$Context,
        [string]$Namespace,
        [bool]$RequireFlywayExec
    )
    $requiredPerms = @(
        @{ Verb = "get";    Resource = "deployments.apps/smartcampus"; Scoped = $true;  Label = "get deployment/smartcampus" },
        @{ Verb = "patch";  Resource = "deployments.apps/smartcampus"; Scoped = $true;  Label = "patch deployment/smartcampus" },
        @{ Verb = "update"; Resource = "deployments.apps/smartcampus"; Scoped = $true;  Label = "update deployment/smartcampus" },
        @{ Verb = "get";    Resource = "deployments.apps/postgres";    Scoped = $true;  Label = "get deployment/postgres" },
        @{ Verb = "list";   Resource = "pods";                         Scoped = $true;  Label = "list pods" },
        @{ Verb = "get";    Resource = "services/smartcampus";         Scoped = $true;  Label = "get service/smartcampus" },
        @{ Verb = "get";    Resource = "configmaps/smartcampus-config";Scoped = $true;  Label = "get configmap/smartcampus-config" },
        @{ Verb = "get";    Resource = "secrets/smartcampus-db-secret";Scoped = $true;  Label = "get secret/smartcampus-db-secret" },
        @{ Verb = "get";    Resource = "persistentvolumeclaims";       Scoped = $true;  Label = "get persistentvolumeclaims" }
    )
    if ($RequireFlywayExec) {
        $requiredPerms += @{ Verb = "create"; Resource = "pods/exec"; Scoped = $true; Label = "create pods/exec (controle Flyway)" }
    }

    $missing = New-Object System.Collections.Generic.List[string]
    foreach ($perm in $requiredPerms) {
        $args = (Get-KubectlBaseArgs -Context $Context -Namespace $Namespace) + @("auth", "can-i", $perm.Verb, $perm.Resource, "--request-timeout=${RequestTimeoutSeconds}s")
        $res = Invoke-NativeCapture -FilePath "kubectl" -Arguments $args
        $ans = ($res.Output -split "`r?`n")[0].Trim().ToLower()
        if ($res.ExitCode -ne 0 -or $ans -ne "yes") {
            $cat = Get-KubectlErrorCategory -OutputText $res.Output
            if ($cat -in @("ClusterUnreachable", "Timeout")) {
                throw "REFUS CLUSTER ($cat) : impossible de verifier les droits RBAC sur '$Context/$Namespace' : $($res.Output)"
            }
            $missing.Add("$($perm.Label) (verb=$($perm.Verb), resource=$($perm.Resource), namespace=$Namespace)")
        }
    }
    if ($missing.Count -gt 0) {
        $joined = ($missing -join "; ")
        throw "REFUS RBAC : Droits Kubernetes manquants pour le compte de deploiement dans '$Namespace' (aucun elargissement automatique effectue ; appliquez infra/cd/rbac-smartcampus-cd.yaml) : $joined"
    }
    Write-Output "[PASS] Prerequis RBAC moindre privilege verifies dans '$Namespace'."
}

function Get-FlywayState {
    param([string]$Context, [string]$Namespace)
    $pgPodRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $Context -Namespace $Namespace) + @(
        "get", "pods", "-l", "app=postgres", "-o", "jsonpath={.items[0].metadata.name}", "--request-timeout=${RequestTimeoutSeconds}s"
    ))
    if ($pgPodRes.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($pgPodRes.Output)) {
        throw "REFUS FLYWAY : Pod PostgreSQL introuvable dans '$Namespace' : $($pgPodRes.Output)"
    }
    $pgPod = $pgPodRes.Output.Trim()
    $sql = "SELECT COUNT(*), MIN(version::int), MAX(version::int), BOOL_AND(success) FROM flyway_schema_history WHERE version IS NOT NULL;"
    $execRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $Context -Namespace $Namespace) + @(
        "exec", $pgPod, "--request-timeout=${RequestTimeoutSeconds}s", "--",
        "psql", "-U", "smartcampus", "-d", "smartcampus", "-t", "-A", "-c", $sql
    ))
    if ($execRes.ExitCode -ne 0) {
        throw "REFUS FLYWAY : Echec lecture flyway_schema_history sur $pgPod : $($execRes.Output)"
    }
    $val = $execRes.Output.Trim()
    if ($val -notmatch '^(\d+)\|(\d+)\|(\d+)\|(t|f)$') {
        throw "REFUS FLYWAY : Format inattendu de flyway_schema_history : '$val'"
    }
    return [PSCustomObject]@{
        Raw        = $val
        Count      = [int]$Matches[1]
        MinVersion = [int]$Matches[2]
        MaxVersion = [int]$Matches[3]
        AllSuccess = ($Matches[4] -eq 't')
        PodName    = $pgPod
    }
}

Write-Output "=== Phase CD Backend SmartCampus ($(if ($PlanOnly) { 'PLAN / DRY-RUN SERVEUR' } else { 'DEPLOIEMENT CIBLE' })) ==="

# 1. Valider les parametres d'image et SHA
if ($GitCommitSha -notmatch '^[0-9a-f]{40}$') {
    throw "REFUS SHA : GitCommitSha invalide : '$GitCommitSha'"
}
if ($ExpectedPodDigest -notmatch '^sha256:[0-9a-f]{64}$') {
    throw "REFUS IMAGE : ExpectedPodDigest invalide : '$ExpectedPodDigest'"
}
$trimmedImg = $DeployImageRef.Trim()
if ($trimmedImg -match '(?i)(:latest$|sha-replace-me)') {
    throw "REFUS IMAGE : Tag d'image interdit ('$trimmedImg')."
}
$isDigestRef = ($trimmedImg -match '^([a-z0-9._/-]+)@(sha256:[0-9a-f]{64})$')
$isShaTagRef = ($trimmedImg -match '^([a-z0-9._/-]+):(sha-[0-9a-f]{40})$')
if (-not $isDigestRef -and -not $isShaTagRef) {
    throw "REFUS IMAGE : Reference d'image CD non conforme ('$trimmedImg'). Attendu '<repo>:sha-<40-hex>' ou '<registry>/<repo>@sha256:<64-hex>'."
}
$imgRepoPart = $Matches[1]
$imgQualifier = $Matches[2]
if ($isShaTagRef -and $imgQualifier -ne "sha-$GitCommitSha") {
    throw "REFUS IMAGE : Le tag '$imgQualifier' ne correspond pas au GitCommitSha '$GitCommitSha'."
}
if ($isDigestRef -and $imgQualifier -ne $ExpectedPodDigest) {
    throw "REFUS IMAGE : Le digest '$imgQualifier' ne correspond pas a ExpectedPodDigest '$ExpectedPodDigest'."
}

# 2. Valider le contrat filtre Terraform
$contract = Test-FilteredTerraformContract -Path $ContractPath
Write-Output "[PASS] Contrat cible valide : context=$($contract.KubernetesContext), namespace=$($contract.Namespace), pvc=$($contract.PostgresPvcName), sc=$($contract.StorageClassName), env=$($contract.Environment)"

# 3. Controle RBAC preflight (avant toute ecriture)
Test-CdRbacPermissions -Context $contract.KubernetesContext -Namespace $contract.Namespace -RequireFlywayExec (-not $SkipFlywayCheck)

# 4. Controle Namespace Active + labels + PVC Bound + StorageClass (sans jamais les recreer)
$nsRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext) + @(
    "get", "namespace", $contract.Namespace, "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($nsRes.ExitCode -ne 0) {
    $cat = Get-KubectlErrorCategory -OutputText $nsRes.Output -ExpectedResourcePattern "namespaces\s+`"$([Regex]::Escape($contract.Namespace))`""
    throw "REFUS INFRASTRUCTURE ($cat) : Impossible de lire le namespace '$($contract.Namespace)' sur '$($contract.KubernetesContext)' : $($nsRes.Output)"
}
$nsObj = $nsRes.Output | ConvertFrom-Json
if ([string]$nsObj.status.phase -ne "Active") {
    throw "REFUS INFRASTRUCTURE : Namespace '$($contract.Namespace)' non Active (etat='$($nsObj.status.phase)')."
}
$psaEnforce = if ($nsObj.metadata.labels -and $nsObj.metadata.labels.PSObject.Properties['pod-security.kubernetes.io/enforce']) {
    [string]$nsObj.metadata.labels.'pod-security.kubernetes.io/enforce'
} else { "not-labeled-at-namespace-level" }
Write-Output "[PASS] Namespace '$($contract.Namespace)' Active (Pod Security Admission enforce label: $psaEnforce)"

$pvcRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "pvc", $contract.PostgresPvcName, "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($pvcRes.ExitCode -ne 0) {
    $cat = Get-KubectlErrorCategory -OutputText $pvcRes.Output -ExpectedResourcePattern "persistentvolumeclaims\s+`"$([Regex]::Escape($contract.PostgresPvcName))`""
    throw "REFUS PVC ($cat) : PVC '$($contract.PostgresPvcName)' introuvable ou inaccessible dans '$($contract.Namespace)' : $($pvcRes.Output)"
}
$pvcObj = $pvcRes.Output | ConvertFrom-Json
$livePvcPhase = [string]$pvcObj.status.phase
$livePvcSc    = [string]$pvcObj.spec.storageClassName
$livePvcVol   = [string]$pvcObj.spec.volumeName
if ($livePvcPhase -ne "Bound") {
    throw "REFUS PVC : Le PVC '$($contract.PostgresPvcName)' dans '$($contract.Namespace)' n'est pas Bound (etat='$livePvcPhase'). Aucune recreation autorisee."
}
if ($livePvcSc -ne $contract.StorageClassName) {
    throw "REFUS PVC : StorageClass incoherente pour '$($contract.PostgresPvcName)' : cluster='$livePvcSc', contrat='$($contract.StorageClassName)'."
}
Write-Output "[PASS] PVC Terraform '$($contract.PostgresPvcName)' Bound (storageClass=$livePvcSc, volume=$livePvcVol) — preserve sans modification."

# 5. Verifier Secret smartcampus-db-secret (JAMAIS de creation/modification/rotation/affichage)
$secRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "secret", "smartcampus-db-secret", "-o", "name", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($secRes.ExitCode -ne 0) {
    $secCat = Get-KubectlErrorCategory -OutputText $secRes.Output -ExpectedResourcePattern 'secrets\s+"smartcampus-db-secret"'
    throw "REFUS SECRET ($secCat) : Secret 'smartcampus-db-secret' manquant ou inaccessible dans '$($contract.Namespace)'. La CD ne cree et ne tourne jamais ce Secret : $($secRes.Output)"
}
Write-Output "[PASS] Secret 'smartcampus-db-secret' present (preserve sans modification ni affichage)."

# 6. Verifier ConfigMap smartcampus-config et Deployment postgres 1/1
$cmRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "configmap", "smartcampus-config", "-o", "name", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($cmRes.ExitCode -ne 0) {
    throw "REFUS CONFIGMAP : ConfigMap 'smartcampus-config' absent dans '$($contract.Namespace)' : $($cmRes.Output)"
}
$pgDepRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "deployment", "postgres", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($pgDepRes.ExitCode -ne 0) {
    throw "REFUS POSTGRES : Deployment 'postgres' introuvable dans '$($contract.Namespace)' : $($pgDepRes.Output)"
}
$pgDep = $pgDepRes.Output | ConvertFrom-Json
$pgReady = if ($null -ne $pgDep.status.readyReplicas) { [int]$pgDep.status.readyReplicas } else { 0 }
$pgDesired = if ($null -ne $pgDep.spec.replicas) { [int]$pgDep.spec.replicas } else { 0 }
if ($pgDesired -ne 1 -or $pgReady -ne 1) {
    throw "REFUS POSTGRES : Deployment 'postgres' non pret ($pgReady/$pgDesired) dans '$($contract.Namespace)'."
}
Write-Output "[PASS] ConfigMap 'smartcampus-config' present et Deployment 'postgres' $pgReady/$pgDesired pret (non modifie par la CD)."

# 7. Controle Flyway pre-deploiement
$flywayBefore = $null
if (-not $SkipFlywayCheck) {
    $flywayBefore = Get-FlywayState -Context $contract.KubernetesContext -Namespace $contract.Namespace
    if (-not $flywayBefore.AllSuccess -or $flywayBefore.MinVersion -ne 1 -or $flywayBefore.MaxVersion -lt 10 -or $flywayBefore.Count -lt 10) {
        throw "REFUS FLYWAY : Etat Flyway pre-deploiement inattendu ($($flywayBefore.Raw))."
    }
    Write-Output "[PASS] Etat Flyway pre-deploiement valide : $($flywayBefore.Raw)"
}

# 8. Capturer la version precedente verifiee + controle anti-double-livraison
$liveDepRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "deployment", "smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($liveDepRes.ExitCode -ne 0) {
    throw "REFUS DEPLOYMENT : Deployment 'smartcampus' introuvable dans '$($contract.Namespace)' (initialisez d'abord le socle applicatif) : $($liveDepRes.Output)"
}
$liveDep = $liveDepRes.Output | ConvertFrom-Json
$prevRevision = if ($liveDep.metadata.annotations -and $liveDep.metadata.annotations.PSObject.Properties['deployment.kubernetes.io/revision']) {
    [string]$liveDep.metadata.annotations.'deployment.kubernetes.io/revision'
} else { "unknown" }
$prevImageRef = [string]$liveDep.spec.template.spec.containers[0].image
$prevBuildAnn = if ($liveDep.metadata.annotations -and $liveDep.metadata.annotations.PSObject.Properties['smartcampus.io/deployed-ci-build']) {
    [string]$liveDep.metadata.annotations.'smartcampus.io/deployed-ci-build'
} else { "" }
$prevShaAnn = if ($liveDep.metadata.annotations -and $liveDep.metadata.annotations.PSObject.Properties['smartcampus.io/deployed-git-sha']) {
    [string]$liveDep.metadata.annotations.'smartcampus.io/deployed-git-sha'
} else { "" }
$prevImgIdAnn = if ($liveDep.metadata.annotations -and $liveDep.metadata.annotations.PSObject.Properties['smartcampus.io/deployed-image-id']) {
    [string]$liveDep.metadata.annotations.'smartcampus.io/deployed-image-id'
} else { "" }

# Lire l'imageID reelle des pods courants pour verrouiller la reference de rollback
$prevPodsRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "pods", "-l", "app=smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
$prevVerifiedDigest = $prevImgIdAnn
if ($prevPodsRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($prevPodsRes.Output)) {
    $prevPodsObj = $prevPodsRes.Output | ConvertFrom-Json
    $digestsFound = @()
    foreach ($p in @($prevPodsObj.items)) {
        if ($p.status.containerStatuses -and $p.status.containerStatuses.Count -gt 0) {
            $d = Extract-ImageSha256 -RuntimeImageId ([string]$p.status.containerStatuses[0].imageID)
            if ($d) { $digestsFound += $d }
        }
    }
    $uniquePrevDigests = @($digestsFound | Select-Object -Unique)
    if ($uniquePrevDigests.Count -eq 1) {
        $prevVerifiedDigest = $uniquePrevDigests[0]
    }
}

# Anti-double-livraison du meme build / SHA / image
$sameImageAndSha = ($prevImageRef -eq $trimmedImg) -and (
    ($prevBuildAnn -eq $SourceCiBuildNumber -and $prevShaAnn -eq $GitCommitSha) -or
    ($prevVerifiedDigest -eq $ExpectedPodDigest)
)
if ($sameImageAndSha -and -not $AllowIdempotentRedeploy) {
    throw "REFUS DOUBLE LIVRAISON : Le build CI #$SourceCiBuildNumber (SHA=$GitCommitSha, image=$trimmedImg, digest=$ExpectedPodDigest) est deja actif sur '$($contract.Namespace)/smartcampus' (revision=$prevRevision). Aucune ecriture effectuee (utiliser -AllowIdempotentRedeploy uniquement si une re-application explicite est voulue)."
}

$previousSnapshot = [ordered]@{
    capturedAtUtc       = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    kubernetesContext   = $contract.KubernetesContext
    namespace           = $contract.Namespace
    deploymentName      = "smartcampus"
    previousRevision    = $prevRevision
    previousImageRef    = $prevImageRef
    previousImageDigest = $prevVerifiedDigest
    previousGitSha      = $prevShaAnn
    previousCiBuild     = $prevBuildAnn
    flywayBefore        = if ($flywayBefore) {
        [ordered]@{
            raw        = $flywayBefore.Raw
            count      = $flywayBefore.Count
            minVersion = $flywayBefore.MinVersion
            maxVersion = $flywayBefore.MaxVersion
            allSuccess = $flywayBefore.AllSuccess
        }
    } else { $null }
}

if (-not [string]::IsNullOrWhiteSpace($PreviousReleasePath)) {
    $pDir = Split-Path -Parent $PreviousReleasePath
    if ($pDir -and -not (Test-Path -LiteralPath $pDir)) { New-Item -ItemType Directory -Path $pDir -Force | Out-Null }
    $previousSnapshot | ConvertTo-Json -Depth 5 | Set-Content -Path $PreviousReleasePath -Encoding UTF8
    Write-Output "[PASS] Reference precedente verifiee sauvegardee : rev=$prevRevision image=$prevImageRef digest=$prevVerifiedDigest"
}

# 9. Rendre l'overlay Kustomize et extraire EXCLUSIVEMENT Deployment/smartcampus
$overlayDir = Join-Path $WorkspaceRoot "infra\k8s\terraform-lab"
if (-not (Test-Path -LiteralPath (Join-Path $overlayDir "kustomization.yaml"))) {
    throw "Overlay Kustomize introuvable : $overlayDir\kustomization.yaml"
}

$tempOverlayDir = Join-Path (Split-Path -Parent $overlayDir) (".tmp-cd-render-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Path $tempOverlayDir -Force | Out-Null

$targetDeploymentYaml = ""
try {
    $imageOverrideBlock = if ($isDigestRef) {
@"
images:
  - name: smartcampus-backend
    newName: $imgRepoPart
    digest: $imgQualifier
"@
    } else {
@"
images:
  - name: smartcampus-backend
    newName: $imgRepoPart
    newTag: $imgQualifier
"@
    }

    $deployedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    $ephemeralKust = @"
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
namespace: $($contract.Namespace)
resources:
  - ../terraform-lab
$imageOverrideBlock
patches:
  - target:
      kind: Deployment
      name: smartcampus
    patch: |-
      apiVersion: apps/v1
      kind: Deployment
      metadata:
        name: smartcampus
        annotations:
          smartcampus.io/deployed-git-sha: "$GitCommitSha"
          smartcampus.io/deployed-ci-build: "$SourceCiBuildNumber"
          smartcampus.io/deployed-image-id: "$ExpectedPodDigest"
          smartcampus.io/deployed-at-utc: "$deployedAtUtc"
"@
    Set-Content -Path (Join-Path $tempOverlayDir "kustomization.yaml") -Value $ephemeralKust -Encoding UTF8
    $kustRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments @("kustomize", $tempOverlayDir)
    if ($kustRes.ExitCode -ne 0) {
        throw "Echec kubectl kustomize : $($kustRes.Output)"
    }
    $allDocs = @($kustRes.Output -split '(?m)^---\s*$' | ForEach-Object { $_.Trim() } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })

    # Extraire STRICTEMENT le document Deployment/smartcampus
    $matchedDocs = @()
    foreach ($d in $allDocs) {
        if ($d -match '(?m)^kind:\s*Deployment\s*$' -and $d -match '(?m)^metadata:\r?\n(?:[ \t]+.+\r?\n)*?[ \t]+name:\s*smartcampus\s*$') {
            $matchedDocs += $d
        }
    }
    if ($matchedDocs.Count -ne 1) {
        throw "REFUS PERIMETRE : Le rendu Kustomize doit produire exactement 1 Deployment 'smartcampus' (trouve: $($matchedDocs.Count))."
    }
    $targetDeploymentYaml = $matchedDocs[0]
} finally {
    if (Test-Path -LiteralPath $tempOverlayDir) {
        Remove-Item -LiteralPath $tempOverlayDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# 10. Verifier strictement le perimetre et les invariants de securite du manifeste cible
$manifestChecks = @(
    @{ Name = "Ressource unique Deployment";         Ok = (($targetDeploymentYaml -split '(?m)^---\s*$').Count -eq 1 -and $targetDeploymentYaml -match '(?m)^kind:\s*Deployment\s*$') },
    @{ Name = "Aucun PVC dans le manifeste CD";      Ok = ($targetDeploymentYaml -notmatch '(?m)^kind:\s*PersistentVolumeClaim\s*$') },
    @{ Name = "Aucun Secret dans le manifeste CD";   Ok = ($targetDeploymentYaml -notmatch '(?m)^kind:\s*Secret\s*$') },
    @{ Name = "Aucun ConfigMap dans le manifeste CD";Ok = ($targetDeploymentYaml -notmatch '(?m)^kind:\s*ConfigMap\s*$') },
    @{ Name = "Aucun workload postgres dans le CD";  Ok = ($targetDeploymentYaml -notmatch '(?m)^\s+name:\s*postgres\s*$') },
    @{ Name = "Namespace exact applique";            Ok = ($targetDeploymentYaml -match "(?m)^\s+namespace:\s*$([Regex]::Escape($contract.Namespace))\s*$") },
    @{ Name = "Image exacte injectee";               Ok = ($targetDeploymentYaml -match "(?m)^\s+image:\s*$([Regex]::Escape($trimmedImg))\s*$") },
    @{ Name = "Absence de latest / sha-replace-me";  Ok = ($targetDeploymentYaml -notmatch '(?i)(sha-replace-me|:latest\b)') },
    @{ Name = "3 replicas preserves";                Ok = ($targetDeploymentYaml -match '(?m)^\s+replicas:\s*3\s*$') },
    @{ Name = "Pod Security restricted preserve";    Ok = ($targetDeploymentYaml -match 'runAsNonRoot:\s*true' -and $targetDeploymentYaml -match 'allowPrivilegeEscalation:\s*false' -and $targetDeploymentYaml -match 'readOnlyRootFilesystem:\s*true' -and $targetDeploymentYaml -match 'RuntimeDefault') },
    @{ Name = "Sondes Actuator preservees";          Ok = ($targetDeploymentYaml -match '/actuator/health/readiness' -and $targetDeploymentYaml -match '/actuator/health/liveness') },
    @{ Name = "References ConfigMap & Secret";       Ok = ($targetDeploymentYaml -match 'name:\s*smartcampus-config' -and $targetDeploymentYaml -match 'name:\s*smartcampus-db-secret') }
)
foreach ($chk in $manifestChecks) {
    if (-not $chk.Ok) {
        throw "REFUS MANIFESTE CD : Echec controle '$($chk.Name)'."
    }
    Write-Output "[PASS] $($chk.Name)"
}

if (-not [string]::IsNullOrWhiteSpace($RenderedManifestOutPath)) {
    $mDir = Split-Path -Parent $RenderedManifestOutPath
    if ($mDir -and -not (Test-Path -LiteralPath $mDir)) { New-Item -ItemType Directory -Path $mDir -Force | Out-Null }
    Set-Content -Path $RenderedManifestOutPath -Value $targetDeploymentYaml -Encoding UTF8
}

# 11. Validation serveur obligatoire (--dry-run=server) avant toute ecriture
$tmpManifestFile = Join-Path ([System.IO.Path]::GetTempPath()) ("sc-cd-deploy-" + [Guid]::NewGuid().ToString("N").Substring(0, 8) + ".yaml")
Set-Content -Path $tmpManifestFile -Value $targetDeploymentYaml -Encoding UTF8

try {
    $dryRunRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
        "apply", "--dry-run=server", "-f", $tmpManifestFile, "--request-timeout=${RequestTimeoutSeconds}s"
    ))
    if ($dryRunRes.ExitCode -ne 0) {
        throw "REFUS VALIDATION SERVEUR (--dry-run=server) : $($dryRunRes.Output)"
    }
    Write-Output "[PASS] Validation serveur reussie (--dry-run=server) : $($dryRunRes.Output)"

    if ($PlanOnly) {
        $planReport = [ordered]@{
            generatedAtUtc       = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
            mode                 = "PLAN_ONLY"
            clusterWriteExecuted = $false
            passed               = $true
            kubernetesContext    = $contract.KubernetesContext
            namespace            = $contract.Namespace
            postgresPvcName      = $contract.PostgresPvcName
            storageClassName     = $contract.StorageClassName
            podSecurityEnforce   = $psaEnforce
            previousRevision     = $prevRevision
            previousImageRef     = $prevImageRef
            previousImageDigest  = $prevVerifiedDigest
            targetImageRef       = $trimmedImg
            targetPodDigest      = $ExpectedPodDigest
            gitCommitSha         = $GitCommitSha
            sourceCiBuildNumber  = $SourceCiBuildNumber
            flywayBefore         = if ($flywayBefore) { $flywayBefore.Raw } else { "skipped" }
        }
        if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
            $oDir = Split-Path -Parent $OutputJson
            if ($oDir -and -not (Test-Path -LiteralPath $oDir)) { New-Item -ItemType Directory -Path $oDir -Force | Out-Null }
            $planReport | ConvertTo-Json -Depth 5 | Set-Content -Path $OutputJson -Encoding UTF8
        }
        Write-Output "=== Mode -PlanOnly termine avec succes (aucune ecriture sur le cluster) ==="
        exit 0
    }

    # 12. Application ciblee de UNIQUEMENT Deployment/smartcampus
    Write-Output "=== Application ciblee de Deployment/smartcampus dans '$($contract.Namespace)' ==="
    $applyRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
        "apply", "-f", $tmpManifestFile, "--request-timeout=${RequestTimeoutSeconds}s"
    ))
    if ($applyRes.ExitCode -ne 0) {
        throw "ECHEC DEPLOIEMENT : kubectl apply sur Deployment/smartcampus a echoue : $($applyRes.Output)"
    }
    Write-Output "[PASS] kubectl apply Deployment/smartcampus : $($applyRes.Output)"
} finally {
    Remove-Item -LiteralPath $tmpManifestFile -Force -ErrorAction SilentlyContinue
}

# 13. Attente bornee du rollout 3/3
$rolloutRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "rollout", "status", "deployment/smartcampus", "--timeout=${RolloutTimeoutSeconds}s"
))
if ($rolloutRes.ExitCode -ne 0) {
    throw "ECHEC ROLLOUT : Le rollout de deployment/smartcampus n'a pas converge dans ${RolloutTimeoutSeconds}s : $($rolloutRes.Output)"
}
Write-Output "[PASS] Rollout termine : $($rolloutRes.Output)"

# 14. Verifications post-deploiement strictes (backend 3/3, imageID runtime, Pod Security, Postgres 1/1, Flyway, Service 80->8080)
$postDepRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "deployment", "smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($postDepRes.ExitCode -ne 0) {
    throw "ECHEC VERIFICATION : Impossible de relire deployment/smartcampus : $($postDepRes.Output)"
}
$postDep = $postDepRes.Output | ConvertFrom-Json
$newRevision   = [string]$postDep.metadata.annotations.'deployment.kubernetes.io/revision'
$readyReplicas = [int]$postDep.status.readyReplicas
$updReplicas   = [int]$postDep.status.updatedReplicas
$availReplicas = [int]$postDep.status.availableReplicas
if ($readyReplicas -ne 3 -or $updReplicas -ne 3 -or $availReplicas -ne 3) {
    throw "ECHEC VERIFICATION : Deployment smartcampus non conforme 3/3 (ready=$readyReplicas, updated=$updReplicas, available=$availReplicas)."
}
Write-Output "[PASS] Deployment smartcampus : 3/3 Ready (revision=$newRevision)"

# Verifier les pods actifs : 3 pods Ready, Pod Security restricted, imageID exacte
$postPodsRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "pods", "-l", "app=smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($postPodsRes.ExitCode -ne 0) {
    throw "ECHEC VERIFICATION : Impossible de lire les pods smartcampus : $($postPodsRes.Output)"
}
$postPods = @((($postPodsRes.Output | ConvertFrom-Json).items) | Where-Object { $_.status.phase -eq 'Running' -and -not $_.metadata.deletionTimestamp })
if ($postPods.Count -ne 3) {
    throw "ECHEC VERIFICATION : Attendu 3 pods smartcampus en cours d'execution, trouve $($postPods.Count)."
}

$podEvidences = @()
foreach ($pod in $postPods) {
    $pName = [string]$pod.metadata.name
    $cs = $pod.status.containerStatuses | Where-Object { $_.name -eq 'smartcampus' } | Select-Object -First 1
    if ($null -eq $cs -or $cs.ready -ne $true) {
        throw "ECHEC VERIFICATION : Le pod '$pName' n'est pas Ready."
    }
    $rawImgId = [string]$cs.imageID
    $extractedDigest = Extract-ImageSha256 -RuntimeImageId $rawImgId
    if ($extractedDigest -ne $ExpectedPodDigest) {
        throw "ECHEC IDENTITE IMAGE POD : Pod '$pName' execute imageID='$rawImgId' (digest='$extractedDigest'), attendu '$ExpectedPodDigest'."
    }
    # Controle Pod Security restricted sur la spec du pod
    $podSec = $pod.spec.securityContext
    $cSpec  = $pod.spec.containers | Where-Object { $_.name -eq 'smartcampus' } | Select-Object -First 1
    $cSec   = $cSpec.securityContext
    $secOk = ($podSec.runAsNonRoot -eq $true) -and
             ([string]$podSec.seccompProfile.type -eq 'RuntimeDefault') -and
             ($cSec.allowPrivilegeEscalation -eq $false) -and
             ($cSec.readOnlyRootFilesystem -eq $true) -and
             (@($cSec.capabilities.drop) -contains 'ALL')
    if (-not $secOk) {
        throw "ECHEC POD SECURITY : Le pod '$pName' ne respecte pas le profil Pod Security restricted."
    }
    $podEvidences += [ordered]@{
        name    = $pName
        image   = [string]$cs.image
        imageID = $rawImgId
        digest  = $extractedDigest
        ready   = $true
    }
}
Write-Output "[PASS] 3/3 pods verifies : imageID correspond exactement a $ExpectedPodDigest et Pod Security restricted conforme."

# Verifier Service smartcampus port 80 -> 8080
$svcRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "service", "smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($svcRes.ExitCode -ne 0) {
    throw "ECHEC VERIFICATION : Service 'smartcampus' introuvable : $($svcRes.Output)"
}
$svcObj = $svcRes.Output | ConvertFrom-Json
$svcPort = $svcObj.spec.ports | Where-Object { [int]$_.port -eq 80 } | Select-Object -First 1
if ($null -eq $svcPort -or ([string]$svcPort.targetPort -notin @("8080", "http"))) {
    throw "ECHEC VERIFICATION : Service 'smartcampus' ne route pas le port 80 vers 8080."
}
Write-Output "[PASS] Service 'smartcampus' verifie : port 80 -> targetPort $($svcPort.targetPort)"

# Verifier PostgreSQL 1/1 et Flyway apres deploiement
$pgPostRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "deployment", "postgres", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
$pgPost = $pgPostRes.Output | ConvertFrom-Json
if ([int]$pgPost.status.readyReplicas -ne 1 -or [int]$pgPost.spec.replicas -ne 1) {
    throw "ECHEC VERIFICATION : Deployment postgres n'est plus 1/1 apres deploiement."
}
$flywayAfter = $null
if (-not $SkipFlywayCheck) {
    $flywayAfter = Get-FlywayState -Context $contract.KubernetesContext -Namespace $contract.Namespace
    if (-not $flywayAfter.AllSuccess -or $flywayAfter.Count -lt 10) {
        throw "ECHEC FLYWAY POST-DEPLOIEMENT : Etat Flyway invalide ($($flywayAfter.Raw))."
    }
    Write-Output "[PASS] PostgreSQL 1/1 et Flyway post-deploiement valides ($($flywayAfter.Raw))."
}

$deployReport = [ordered]@{
    generatedAtUtc       = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    mode                 = "DEPLOY"
    outcome              = "DEPLOY_SUCCEEDED"
    deploymentSucceeded  = $true
    clusterWriteExecuted = $true
    kubernetesContext    = $contract.KubernetesContext
    namespace            = $contract.Namespace
    postgresPvcName      = $contract.PostgresPvcName
    storageClassName     = $contract.StorageClassName
    podSecurityEnforce   = $psaEnforce
    gitCommitSha         = $GitCommitSha
    sourceCiBuildNumber  = $SourceCiBuildNumber
    previousRevision     = $prevRevision
    previousImageRef     = $prevImageRef
    newRevision          = $newRevision
    deployedImageRef     = $trimmedImg
    expectedPodDigest    = $ExpectedPodDigest
    backendReadyReplicas = $readyReplicas
    postgresReadyReplicas= 1
    servicePortMapping   = "80->$($svcPort.targetPort)"
    flywayBefore         = if ($flywayBefore) { $flywayBefore.Raw } else { "skipped" }
    flywayAfter          = if ($flywayAfter) { $flywayAfter.Raw } else { "skipped" }
    pods                 = $podEvidences
}

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $oDir = Split-Path -Parent $OutputJson
    if ($oDir -and -not (Test-Path -LiteralPath $oDir)) { New-Item -ItemType Directory -Path $oDir -Force | Out-Null }
    $deployReport | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "=== Deploiement cible SmartCampus reussi (rev=$newRevision, 3/3 Ready, imageID verifie) ==="
exit 0
