<#
.SYNOPSIS
    Planifie ou deploie de maniere ciblee UNIQUEMENT le Deployment backend 'smartcampus' sur Kubernetes (SC-47 / Mission 30B).
.DESCRIPTION
    Protections integrees :
      - Lit un contrat cible filtre (5 sorties Terraform non sensibles uniquement) et refuse tout .tfstate.
      - Cible exclusivement --context docker-desktop (ne modifie jamais le contexte global minikube).
      - Controle les droits RBAC strictement alignes sur infra/cd/rbac-smartcampus-cd.yaml :
          * PVC nomme du contrat : persistentvolumeclaims/<postgres_pvc_name> (jamais la categorie generique)
          * Sous-ressource Flyway : kubectl auth can-i create pods --subresource=exec (uniquement si Flyway actif ; jamais create pods)
          * Droits exacts de lecture/ecriture sur Deployment/smartcampus, lecture postgres, pods, service, configmap, secret nomme, namespace, nodes.
      - Ne masque jamais un controle Flyway ignore (-SkipFlywayCheck -> flywayVerified=false, UNVERIFIED_SKIPPED).
      - Empeche les doubles livraisons et verifie apres approbation humaine que le Deployment n'a pas derive
        (ExpectedLiveRevision / ExpectedLiveResourceVersion / ExpectedLiveImageRef).
      - Separe strictement l'instantane de plan (previous-release.json) de la preuve de mutation attribuable
        a ce build (mutation-receipt.json : NOT_APPLIED -> APPLY_UNCERTAIN -> APPLIED_CONFIRMED -> ROLLOUT_FAILED / DEPLOY_SUCCEEDED).
      - En cas de resultat d'application incertain, effectue une reconciliation en lecture seule avant toute conclusion.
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
    [string]$FrontendDeployImageRef,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$FrontendExpectedPodDigest,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$GitCommitSha,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$SourceCiBuildNumber,

    [string]$WorkspaceRoot = "",
    [string]$KubeconfigPath = "",
    [string]$OperationId = "",
    [string]$ExpectedLiveRevision = "",
    [string]$ExpectedLiveResourceVersion = "",
    [string]$ExpectedLiveImageRef = "",
    [string]$PreviousReleasePath = "",
    [string]$MutationReceiptPath = "",
    [string]$RenderedManifestOutPath = "",
    [string]$OutputJson = "",
    [switch]$PlanOnly,
    [switch]$AllowDisposableLab,
    [switch]$AllowIdempotentRedeploy,
    [switch]$SkipFlywayCheck,
    [int]$RolloutTimeoutSeconds = 240,
    [int]$FrontendRolloutTimeoutSeconds = 180,
    [int]$RequestTimeoutSeconds = 15
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($WorkspaceRoot)) {
    $WorkspaceRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
}
if ([string]::IsNullOrWhiteSpace($OperationId)) {
    $OperationId = "cd-op-" + (Get-Date).ToUniversalTime().ToString("yyyyMMddTHHmmssZ") + "-" + [Guid]::NewGuid().ToString("N").Substring(0, 8)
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

function Write-MutationReceipt {
    param([System.Collections.IDictionary]$Receipt)
    if (-not [string]::IsNullOrWhiteSpace($MutationReceiptPath)) {
        $rDir = Split-Path -Parent $MutationReceiptPath
        if ($rDir -and -not (Test-Path -LiteralPath $rDir)) { New-Item -ItemType Directory -Path $rDir -Force | Out-Null }
        $Receipt | ConvertTo-Json -Depth 5 | Set-Content -Path $MutationReceiptPath -Encoding UTF8
    }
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
    if ($pvc -notmatch '^[a-z0-9]([-a-z0-9]*[a-z0-9])?$') {
        throw "REFUS CONTRAT : Nom de PVC invalide ('$pvc')."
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
        [string]$PostgresPvcName,
        [bool]$RequireFlywayExec
    )
    # Controles strictement alignes sur infra/cd/rbac-smartcampus-cd.yaml et les commandes reellement emises
    $requiredPerms = @(
        @{ Verb = "get";    Resource = "namespaces/$Namespace";                    Subresource = "";     Namespaced = $false; Label = "get namespace/$Namespace" },
        @{ Verb = "get";    Resource = "deployments.apps/smartcampus";             Subresource = "";     Namespaced = $true;  Label = "get deployment/smartcampus" },
        @{ Verb = "patch";  Resource = "deployments.apps/smartcampus";             Subresource = "";     Namespaced = $true;  Label = "patch deployment/smartcampus" },
        @{ Verb = "update"; Resource = "deployments.apps/smartcampus";             Subresource = "";     Namespaced = $true;  Label = "update deployment/smartcampus" },
        @{ Verb = "get";    Resource = "deployments.apps/smartcampus-frontend";    Subresource = "";     Namespaced = $true;  Label = "get deployment/smartcampus-frontend" },
        @{ Verb = "patch";  Resource = "deployments.apps/smartcampus-frontend";    Subresource = "";     Namespaced = $true;  Label = "patch deployment/smartcampus-frontend" },
        @{ Verb = "update"; Resource = "deployments.apps/smartcampus-frontend";    Subresource = "";     Namespaced = $true;  Label = "update deployment/smartcampus-frontend" },
        @{ Verb = "create"; Resource = "deployments.apps";                         Subresource = "";     Namespaced = $true;  Label = "create deployments (premiere installation)" },
        @{ Verb = "list";   Resource = "deployments.apps";                         Subresource = "";     Namespaced = $true;  Label = "list deployments (rollout status)" },
        @{ Verb = "watch";  Resource = "deployments.apps";                         Subresource = "";     Namespaced = $true;  Label = "watch deployments (rollout status)" },
        @{ Verb = "get";    Resource = "deployments.apps/postgres";                Subresource = "";     Namespaced = $true;  Label = "get deployment/postgres" },
        @{ Verb = "list";   Resource = "replicasets.apps";                         Subresource = "";     Namespaced = $true;  Label = "list replicasets" },
        @{ Verb = "list";   Resource = "pods";                                     Subresource = "";     Namespaced = $true;  Label = "list pods" },
        @{ Verb = "get";    Resource = "services/smartcampus";                     Subresource = "";     Namespaced = $true;  Label = "get service/smartcampus" },
        @{ Verb = "get";    Resource = "services/smartcampus-frontend";            Subresource = "";     Namespaced = $true;  Label = "get service/smartcampus-frontend" },
        @{ Verb = "create"; Resource = "services";                                 Subresource = "";     Namespaced = $true;  Label = "create services (premiere installation)" },
        @{ Verb = "get";    Resource = "configmaps/smartcampus-config";            Subresource = "";     Namespaced = $true;  Label = "get configmap/smartcampus-config" },
        @{ Verb = "get";    Resource = "secrets/smartcampus-db-secret";            Subresource = "";     Namespaced = $true;  Label = "get secret/smartcampus-db-secret" },
        @{ Verb = "get";    Resource = "persistentvolumeclaims/$PostgresPvcName";  Subresource = "";     Namespaced = $true;  Label = "get pvc/$PostgresPvcName" }
    )
    if ($RequireFlywayExec) {
        # Forme Kubernetes exacte de controle de sous-ressource (ne demande jamais 'create pods')
        $requiredPerms += @{ Verb = "create"; Resource = "pods"; Subresource = "exec"; Namespaced = $true; Label = "create pods --subresource=exec (controle Flyway)" }
    }

    $missing = New-Object System.Collections.Generic.List[string]
    foreach ($perm in $requiredPerms) {
        $baseArgs = if ($perm.Namespaced) {
            Get-KubectlBaseArgs -Context $Context -Namespace $Namespace
        } else {
            Get-KubectlBaseArgs -Context $Context
        }
        $cmdArgs = $baseArgs + @("auth", "can-i", $perm.Verb, $perm.Resource)
        if (-not [string]::IsNullOrWhiteSpace($perm.Subresource)) {
            $cmdArgs += "--subresource=$($perm.Subresource)"
        }
        $cmdArgs += "--request-timeout=${RequestTimeoutSeconds}s"

        $res = Invoke-NativeCapture -FilePath "kubectl" -Arguments $cmdArgs
        $ans = ($res.Output -split "`r?`n")[0].Trim().ToLower()
        if ($res.ExitCode -ne 0 -or $ans -ne "yes") {
            $cat = Get-KubectlErrorCategory -OutputText $res.Output
            if ($cat -in @("ClusterUnreachable", "Timeout")) {
                throw "REFUS CLUSTER ($cat) : impossible de verifier les droits RBAC sur '$Context/$Namespace' : $($res.Output)"
            }
            $subTxt = if ($perm.Subresource) { " --subresource=$($perm.Subresource)" } else { "" }
            $scopeTxt = if ($perm.Namespaced) { "namespace=$Namespace" } else { "cluster-scoped" }
            $missing.Add("$($perm.Label) (verb=$($perm.Verb), resource=$($perm.Resource)$subTxt, $scopeTxt)")
        }
    }
    if ($missing.Count -gt 0) {
        $joined = ($missing -join "; ")
        throw "REFUS RBAC : Droits Kubernetes manquants pour le compte de deploiement dans '$Namespace' (aucun elargissement automatique effectue ; appliquez infra/cd/rbac-smartcampus-cd.yaml) : $joined"
    }
    Write-Output "[PASS] Prerequis RBAC moindre privilege verifies dans '$Namespace' (PVC nomme '$PostgresPvcName', sous-ressource exec=$($RequireFlywayExec))."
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

Write-Output "=== Phase CD Backend SmartCampus ($(if ($PlanOnly) { 'PLAN / DRY-RUN SERVEUR' } else { 'DEPLOIEMENT CIBLE' }), op=$OperationId) ==="

# Initialiser la preuve de mutation a NOT_APPLIED en mode deploiement (jamais de rollback sur erreur pre-apply)
$receipt = [ordered]@{
    schemaVersion          = "1.0"
    operationId            = $OperationId
    mode                   = if ($PlanOnly) { "PLAN_ONLY" } else { "DEPLOY" }
    mutationState          = if ($PlanOnly) { "PLAN_ONLY" } else { "NOT_APPLIED" }
    clusterWriteAttempted  = $false
    clusterWriteConfirmed  = $false
    updatedAtUtc           = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    kubernetesContext      = ""
    namespace              = ""
    deploymentName         = "smartcampus"
    targetImageRef         = $DeployImageRef.Trim()
    targetPodDigest        = $ExpectedPodDigest
    gitCommitSha           = $GitCommitSha
    sourceCiBuildNumber    = $SourceCiBuildNumber
    preApplyRevision       = ""
    preApplyResourceVersion = ""
    appliedRevision        = ""
    appliedResourceVersion = ""
    reconciliationNote     = ""
}
if (-not $PlanOnly) {
    Write-MutationReceipt -Receipt $receipt
}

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

$trimmedFeImg = $FrontendDeployImageRef.Trim()
if ($FrontendExpectedPodDigest -notmatch '^sha256:[0-9a-f]{64}$') {
    throw "REFUS IMAGE : FrontendExpectedPodDigest invalide : '$FrontendExpectedPodDigest'"
}
if ($trimmedFeImg -match '(?i)(:latest$|sha-replace-me)') {
    throw "REFUS IMAGE : Tag frontend interdit ('$trimmedFeImg')."
}
if ($trimmedFeImg -notmatch '^([a-z0-9._/-]+):(sha-[0-9a-f]{40})$') {
    throw "REFUS IMAGE : Reference frontend CD non conforme ('$trimmedFeImg'). Attendu '<repo>:sha-<40-hex>' du meme SHA que le backend."
}
$feRepoPart = $Matches[1]
$feTagPart  = $Matches[2]
if ($feTagPart -ne "sha-$GitCommitSha") {
    throw "REFUS IMAGE : Le tag frontend '$feTagPart' ne correspond pas au GitCommitSha '$GitCommitSha' du backend."
}

# 2. Valider le contrat filtre Terraform
$contract = Test-FilteredTerraformContract -Path $ContractPath
$receipt['kubernetesContext'] = $contract.KubernetesContext
$receipt['namespace']         = $contract.Namespace
if (-not $PlanOnly) { Write-MutationReceipt -Receipt $receipt }
Write-Output "[PASS] Contrat cible valide : context=$($contract.KubernetesContext), namespace=$($contract.Namespace), pvc=$($contract.PostgresPvcName), sc=$($contract.StorageClassName), env=$($contract.Environment)"

# 3. Controle RBAC preflight (avant toute ecriture)
Test-CdRbacPermissions -Context $contract.KubernetesContext -Namespace $contract.Namespace -PostgresPvcName $contract.PostgresPvcName -RequireFlywayExec (-not $SkipFlywayCheck)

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

# 7. Controle Flyway pre-deploiement (ne jamais masquer un controle ignore par un succes)
$flywayBefore = $null
$flywayVerified = $false
if (-not $SkipFlywayCheck) {
    $flywayBefore = Get-FlywayState -Context $contract.KubernetesContext -Namespace $contract.Namespace
    if (-not $flywayBefore.AllSuccess -or $flywayBefore.MinVersion -ne 1 -or $flywayBefore.MaxVersion -lt 10 -or $flywayBefore.Count -lt 10) {
        throw "REFUS FLYWAY : Etat Flyway pre-deploiement inattendu ($($flywayBefore.Raw))."
    }
    $flywayVerified = $true
    Write-Output "[PASS] Etat Flyway pre-deploiement valide : $($flywayBefore.Raw)"
} else {
    Write-Output "[WARN] Controle Flyway explicitement ignore (-SkipFlywayCheck) : statut marque UNVERIFIED_SKIPPED (le rollback automatique sera bloque)."
}

# 8. Capturer la version precedente verifiee + controle de derive post-approbation + anti-double-livraison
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
$prevResourceVersion = if ($liveDep.metadata.PSObject.Properties['resourceVersion']) { [string]$liveDep.metadata.resourceVersion } else { "" }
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
$prevDeployedAtAnn = if ($liveDep.metadata.annotations -and $liveDep.metadata.annotations.PSObject.Properties['smartcampus.io/deployed-at-utc']) {
    [string]$liveDep.metadata.annotations.'smartcampus.io/deployed-at-utc'
} else { "" }

$prevFeImageRef = ""
$prevFeDigest = ""
$prevFeSha = ""
$prevFeBuild = ""
$prevFeAtUtc = ""
$liveFeRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "deployment", "smartcampus-frontend", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($liveFeRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($liveFeRes.Output)) {
    $liveFe = $liveFeRes.Output | ConvertFrom-Json
    $prevFeImageRef = [string]$liveFe.spec.template.spec.containers[0].image
    if ($liveFe.metadata.annotations) {
        $prevFeDigest = [string]$liveFe.metadata.annotations.'smartcampus.io/deployed-image-id'
        $prevFeSha    = [string]$liveFe.metadata.annotations.'smartcampus.io/deployed-git-sha'
        $prevFeBuild  = [string]$liveFe.metadata.annotations.'smartcampus.io/deployed-ci-build'
        $prevFeAtUtc  = [string]$liveFe.metadata.annotations.'smartcampus.io/deployed-at-utc'
    }
}

# Verification anti-derive post-approbation (changement concurrent entre plan et application)
if (-not [string]::IsNullOrWhiteSpace($ExpectedLiveRevision) -and $prevRevision -ne $ExpectedLiveRevision) {
    throw "REFUS CHANGEMENT CONCURRENT : La revision live de deployment/smartcampus ('$prevRevision') a change depuis le plan approuve ('$ExpectedLiveRevision'). Aucune ecriture effectuee ; generer un nouveau plan."
}
if (-not [string]::IsNullOrWhiteSpace($ExpectedLiveResourceVersion) -and $prevResourceVersion -ne $ExpectedLiveResourceVersion) {
    throw "REFUS CHANGEMENT CONCURRENT : Le resourceVersion live de deployment/smartcampus ('$prevResourceVersion') a change depuis le plan approuve ('$ExpectedLiveResourceVersion'). Aucune ecriture effectuee ; generer un nouveau plan."
}
if (-not [string]::IsNullOrWhiteSpace($ExpectedLiveImageRef) -and $prevImageRef -ne $ExpectedLiveImageRef) {
    throw "REFUS CHANGEMENT CONCURRENT : L'image live de deployment/smartcampus ('$prevImageRef') a change depuis le plan approuve ('$ExpectedLiveImageRef'). Aucune ecriture effectuee ; generer un nouveau plan."
}

$receipt['preApplyRevision']        = $prevRevision
$receipt['preApplyResourceVersion'] = $prevResourceVersion
if (-not $PlanOnly) { Write-MutationReceipt -Receipt $receipt }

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
    capturedAtUtc           = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    snapshotType            = if ($PlanOnly) { "PLAN_SNAPSHOT_ONLY" } else { "PRE_APPLY_SNAPSHOT" }
    kubernetesContext       = $contract.KubernetesContext
    namespace               = $contract.Namespace
    deploymentName          = "smartcampus"
    previousRevision        = $prevRevision
    previousResourceVersion = $prevResourceVersion
    previousImageRef        = $prevImageRef
    previousImageDigest     = $prevVerifiedDigest
    previousGitSha          = $prevShaAnn
    previousCiBuild         = $prevBuildAnn
    previousDeployedAtUtc   = $prevDeployedAtAnn
    previousFrontendImageRef      = $prevFeImageRef
    previousFrontendImageDigest   = $prevFeDigest
    previousFrontendGitSha        = $prevFeSha
    previousFrontendCiBuild       = $prevFeBuild
    previousFrontendDeployedAtUtc = $prevFeAtUtc
    flywayVerified          = $flywayVerified
    flywayBefore            = if ($flywayBefore) {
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
    Write-Output "[PASS] Instantane de reference precedente sauvegarde ($($previousSnapshot.snapshotType)) : rev=$prevRevision rv=$prevResourceVersion image=$prevImageRef digest=$prevVerifiedDigest"
}

# 9. Rendre l'overlay Kustomize et extraire EXCLUSIVEMENT Deployment/smartcampus
$overlayDir = Join-Path $WorkspaceRoot "infra\k8s\terraform-lab"
if (-not (Test-Path -LiteralPath (Join-Path $overlayDir "kustomization.yaml"))) {
    throw "Overlay Kustomize introuvable : $overlayDir\kustomization.yaml"
}

$tempOverlayDir = Join-Path (Split-Path -Parent $overlayDir) (".tmp-cd-render-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Path $tempOverlayDir -Force | Out-Null

$targetDeploymentYaml = ""
$targetBackendYaml = ""
$targetFrontendYaml = ""
try {
    $imageOverrideBlock = if ($isDigestRef) {
@"
images:
  - name: smartcampus-backend
    newName: $imgRepoPart
    digest: $imgQualifier
  - name: smartcampus-frontend
    newName: $feRepoPart
    newTag: $feTagPart
"@
    } else {
@"
images:
  - name: smartcampus-backend
    newName: $imgRepoPart
    newTag: $imgQualifier
  - name: smartcampus-frontend
    newName: $feRepoPart
    newTag: $feTagPart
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
          smartcampus.io/cd-operation-id: "$OperationId"
  - target:
      kind: Deployment
      name: smartcampus-frontend
    patch: |-
      apiVersion: apps/v1
      kind: Deployment
      metadata:
        name: smartcampus-frontend
        annotations:
          smartcampus.io/deployed-git-sha: "$GitCommitSha"
          smartcampus.io/deployed-ci-build: "$SourceCiBuildNumber"
          smartcampus.io/deployed-image-id: "$FrontendExpectedPodDigest"
          smartcampus.io/deployed-at-utc: "$deployedAtUtc"
          smartcampus.io/cd-operation-id: "$OperationId"
"@
    Set-Content -Path (Join-Path $tempOverlayDir "kustomization.yaml") -Value $ephemeralKust -Encoding UTF8
    $kustRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments @("kustomize", $tempOverlayDir)
    if ($kustRes.ExitCode -ne 0) {
        throw "Echec kubectl kustomize : $($kustRes.Output)"
    }
    $allDocs = @($kustRes.Output -split '(?m)^---\s*$' | ForEach-Object { $_.Trim() } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })

    function Get-SingleDeploymentDoc {
        param([string]$Name, [string[]]$Docs)
        $matched = @($Docs | Where-Object {
            $_ -match '(?m)^kind:\s*Deployment\s*$' -and
            $_ -match "(?m)^metadata:\r?\n(?:[ \t]+.+\r?\n)*?[ \t]+name:\s*$([Regex]::Escape($Name))\s*$"
        })
        if ($matched.Count -ne 1) {
            throw "REFUS PERIMETRE : Le rendu Kustomize doit produire exactement 1 Deployment '$Name' (trouve: $($matched.Count))."
        }
        return $matched[0]
    }
    $targetBackendYaml  = Get-SingleDeploymentDoc -Name "smartcampus" -Docs $allDocs
    $targetFrontendYaml = Get-SingleDeploymentDoc -Name "smartcampus-frontend" -Docs $allDocs
    $targetDeploymentYaml = @($targetBackendYaml, $targetFrontendYaml) -join "`n---`n"
} finally {
    if (Test-Path -LiteralPath $tempOverlayDir) {
        Remove-Item -LiteralPath $tempOverlayDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# 10. Verifier strictement le perimetre et les invariants de securite du manifeste cible
$manifestChecks = @(
    @{ Name = "Exactement 2 Deployments cibles (backend + frontend)"; Ok = ((@($targetBackendYaml, $targetFrontendYaml) | Where-Object { $_ -match '(?m)^kind:\s*Deployment\s*$' }).Count -eq 2 -and $targetBackendYaml -notmatch '(?m)^---\s*$' -and $targetFrontendYaml -notmatch '(?m)^---\s*$') },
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
    @{ Name = "References ConfigMap & Secret";       Ok = ($targetDeploymentYaml -match 'name:\s*smartcampus-config' -and $targetDeploymentYaml -match 'name:\s*smartcampus-db-secret') },
    @{ Name = "Image Frontend exacte injectee";      Ok = ($targetFrontendYaml -match "(?m)^\s+image:\s*$([Regex]::Escape($trimmedFeImg))\s*$") },
    @{ Name = "2 replicas Frontend preserves";       Ok = ($targetFrontendYaml -match '(?m)^\s+replicas:\s*2\s*$') },
    @{ Name = "Profil securite Frontend preserve";   Ok = ($targetFrontendYaml -match 'runAsNonRoot:\s*true' -and $targetFrontendYaml -match 'allowPrivilegeEscalation:\s*false' -and $targetFrontendYaml -match 'RuntimeDefault') },
    @{ Name = "Sonde HTTP Frontend preservee";       Ok = ($targetFrontendYaml -match '(?m)^\s+path:\s*/\s*$') },
    @{ Name = "Aucune origine API publique injectee";Ok = ($targetDeploymentYaml -notmatch 'NEXT_PUBLIC_API_BASE_URL') },
    @{ Name = "Annotations SHA Frontend injectees";  Ok = ($targetFrontendYaml -match [Regex]::Escape("smartcampus.io/deployed-git-sha: `"$GitCommitSha`"")) }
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
            generatedAtUtc          = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
            mode                    = "PLAN_ONLY"
            operationId             = $OperationId
            clusterWriteExecuted    = $false
            passed                  = $true
            kubernetesContext       = $contract.KubernetesContext
            namespace               = $contract.Namespace
            postgresPvcName         = $contract.PostgresPvcName
            storageClassName        = $contract.StorageClassName
            podSecurityEnforce      = $psaEnforce
            previousRevision        = $prevRevision
            previousResourceVersion = $prevResourceVersion
            previousImageRef        = $prevImageRef
            previousImageDigest     = $prevVerifiedDigest
            targetImageRef          = $trimmedImg
            targetPodDigest         = $ExpectedPodDigest
            targetFrontendImageRef  = $trimmedFeImg
            targetFrontendPodDigest = $FrontendExpectedPodDigest
            gitCommitSha            = $GitCommitSha
            sourceCiBuildNumber     = $SourceCiBuildNumber
            flywayVerified          = $flywayVerified
            flywayBefore            = if ($flywayBefore) { $flywayBefore.Raw } else { "UNVERIFIED_SKIPPED" }
        }
        if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
            $oDir = Split-Path -Parent $OutputJson
            if ($oDir -and -not (Test-Path -LiteralPath $oDir)) { New-Item -ItemType Directory -Path $oDir -Force | Out-Null }
            $planReport | ConvertTo-Json -Depth 5 | Set-Content -Path $OutputJson -Encoding UTF8
        }
        Write-Output "=== Mode -PlanOnly termine avec succes (aucune ecriture sur le cluster) ==="
        exit 0
    }

    # 12. Application ciblee de UNIQUEMENT Deployment/smartcampus + preuve de mutation attribuable a ce build
    Write-Output "=== Application ciblee des Deployments smartcampus + smartcampus-frontend dans '$($contract.Namespace)' (op=$OperationId) ==="
    $receipt['mutationState']         = "APPLY_UNCERTAIN"
    $receipt['clusterWriteAttempted'] = $true
    $receipt['updatedAtUtc']          = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    Write-MutationReceipt -Receipt $receipt

    $applyRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
        "apply", "-f", $tmpManifestFile, "--request-timeout=${RequestTimeoutSeconds}s"
    ))
    if ($applyRes.ExitCode -ne 0) {
        # Reconciliation en lecture seule pour distinguer echec avant ecriture vs etat incertain
        $recRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
            "get", "deployment", "smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
        ))
        if ($recRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($recRes.Output)) {
            $recDep = $recRes.Output | ConvertFrom-Json
            $recOp  = if ($recDep.metadata.annotations -and $recDep.metadata.annotations.PSObject.Properties['smartcampus.io/cd-operation-id']) { [string]$recDep.metadata.annotations.'smartcampus.io/cd-operation-id' } else { "" }
            $recRv  = if ($recDep.metadata.PSObject.Properties['resourceVersion']) { [string]$recDep.metadata.resourceVersion } else { "" }
            $recRev = if ($recDep.metadata.annotations -and $recDep.metadata.annotations.PSObject.Properties['deployment.kubernetes.io/revision']) { [string]$recDep.metadata.annotations.'deployment.kubernetes.io/revision' } else { "" }
            if ($recOp -eq $OperationId) {
                $receipt['mutationState']          = "APPLIED_CONFIRMED"
                $receipt['clusterWriteConfirmed']  = $true
                $receipt['appliedRevision']        = $recRev
                $receipt['appliedResourceVersion'] = $recRv
                $receipt['reconciliationNote']     = "Reconciliation lecture seule : operation '$OperationId' bien appliquee malgre erreur kubectl apply."
            } elseif ($recRv -eq $prevResourceVersion -and $recRev -eq $prevRevision) {
                $receipt['mutationState']          = "NOT_APPLIED"
                $receipt['clusterWriteConfirmed']  = $false
                $receipt['reconciliationNote']     = "Reconciliation lecture seule : aucune modification cluster (resourceVersion=$recRv et revision=$recRev inchanges)."
            } else {
                $receipt['mutationState']          = "APPLY_UNCERTAIN"
                $receipt['clusterWriteConfirmed']  = $false
                $receipt['reconciliationNote']     = "Reconciliation lecture seule : etat ambigu (liveOp='$recOp', liveRv='$recRv', preRv='$prevResourceVersion'). Reprise manuelle requise."
            }
        } else {
            $receipt['mutationState']          = "APPLY_UNCERTAIN"
            $receipt['clusterWriteConfirmed']  = $false
            $receipt['reconciliationNote']     = "Reconciliation lecture seule impossible (cluster inaccessible ou timeout). Reprise manuelle requise."
        }
        $receipt['updatedAtUtc'] = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        Write-MutationReceipt -Receipt $receipt
        throw "ECHEC DEPLOIEMENT (mutationState=$($receipt['mutationState'])) : kubectl apply sur les Deployments backend/frontend a echoue : $($applyRes.Output)"
    }
    Write-Output "[PASS] kubectl apply Deployments backend + frontend : $($applyRes.Output)"
} finally {
    Remove-Item -LiteralPath $tmpManifestFile -Force -ErrorAction SilentlyContinue
}

# Confirmer la mutation attribuable a ce build en relisant le Deployment
$confirmRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
    "get", "deployment", "smartcampus", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
))
if ($confirmRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($confirmRes.Output)) {
    $cDep = $confirmRes.Output | ConvertFrom-Json
    $receipt['appliedRevision']        = if ($cDep.metadata.annotations -and $cDep.metadata.annotations.PSObject.Properties['deployment.kubernetes.io/revision']) { [string]$cDep.metadata.annotations.'deployment.kubernetes.io/revision' } else { "" }
    $receipt['appliedResourceVersion'] = if ($cDep.metadata.PSObject.Properties['resourceVersion']) { [string]$cDep.metadata.resourceVersion } else { "" }
}
$receipt['mutationState']         = "APPLIED_CONFIRMED"
$receipt['clusterWriteConfirmed'] = $true
$receipt['updatedAtUtc']          = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
Write-MutationReceipt -Receipt $receipt

# 13. Attente bornee du rollout 3/3 + verifications post-deploiement strictes
try {
    $rolloutRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
        "rollout", "status", "deployment/smartcampus", "--timeout=${RolloutTimeoutSeconds}s"
    ))
    if ($rolloutRes.ExitCode -ne 0) {
        throw "ECHEC ROLLOUT : Le rollout de deployment/smartcampus n'a pas converge dans ${RolloutTimeoutSeconds}s : $($rolloutRes.Output)"
    }
    Write-Output "[PASS] Rollout termine : $($rolloutRes.Output)"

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

    # 13b. Rollout et verifications du frontend Next.js (2/2 Ready, digest du meme SHA, Service 80->3000)
    $feRolloutRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
        "rollout", "status", "deployment/smartcampus-frontend", "--timeout=${FrontendRolloutTimeoutSeconds}s"
    ))
    if ($feRolloutRes.ExitCode -ne 0) {
        throw "ECHEC ROLLOUT FRONTEND : deployment/smartcampus-frontend n'a pas converge dans ${FrontendRolloutTimeoutSeconds}s : $($feRolloutRes.Output)"
    }
    $feDepRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
        "get", "deployment", "smartcampus-frontend", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
    ))
    if ($feDepRes.ExitCode -ne 0) {
        throw "ECHEC VERIFICATION FRONTEND : Impossible de relire deployment/smartcampus-frontend : $($feDepRes.Output)"
    }
    $feDep = $feDepRes.Output | ConvertFrom-Json
    $feReadyReplicas = [int]$feDep.status.readyReplicas
    $feUpdReplicas   = [int]$feDep.status.updatedReplicas
    $feAvailReplicas = [int]$feDep.status.availableReplicas
    if ($feReadyReplicas -ne 2 -or $feUpdReplicas -ne 2 -or $feAvailReplicas -ne 2) {
        throw "ECHEC VERIFICATION FRONTEND : Deployment smartcampus-frontend non conforme 2/2 (ready=$feReadyReplicas, updated=$feUpdReplicas, available=$feAvailReplicas)."
    }
    $fePodsRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
        "get", "pods", "-l", "app=smartcampus-frontend", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
    ))
    if ($fePodsRes.ExitCode -ne 0) {
        throw "ECHEC VERIFICATION FRONTEND : Impossible de lire les pods smartcampus-frontend : $($fePodsRes.Output)"
    }
    $fePods = @((($fePodsRes.Output | ConvertFrom-Json).items) | Where-Object { $_.status.phase -eq 'Running' -and -not $_.metadata.deletionTimestamp })
    if ($fePods.Count -ne 2) {
        throw "ECHEC VERIFICATION FRONTEND : Attendu 2 pods smartcampus-frontend en cours d'execution, trouve $($fePods.Count)."
    }
    $fePodEvidences = @()
    foreach ($fePod in $fePods) {
        $feCs = $fePod.status.containerStatuses | Where-Object { $_.name -eq 'smartcampus-frontend' } | Select-Object -First 1
        if ($null -eq $feCs -or $feCs.ready -ne $true) {
            throw "ECHEC VERIFICATION FRONTEND : Le pod '$($fePod.metadata.name)' n'est pas Ready."
        }
        $feDigest = Extract-ImageSha256 -RuntimeImageId ([string]$feCs.imageID)
        if ($feDigest -ne $FrontendExpectedPodDigest) {
            throw "ECHEC IDENTITE IMAGE FRONTEND : Pod '$($fePod.metadata.name)' execute '$($feCs.imageID)' (digest='$feDigest'), attendu '$FrontendExpectedPodDigest'."
        }
        $fePodSec = $fePod.spec.securityContext
        $feCSpec  = $fePod.spec.containers | Where-Object { $_.name -eq 'smartcampus-frontend' } | Select-Object -First 1
        $feCSec   = $feCSpec.securityContext
        if (-not ($fePodSec.runAsNonRoot -eq $true -and [string]$fePodSec.seccompProfile.type -eq 'RuntimeDefault' -and $feCSec.allowPrivilegeEscalation -eq $false -and (@($feCSec.capabilities.drop) -contains 'ALL'))) {
            throw "ECHEC POD SECURITY FRONTEND : Le pod '$($fePod.metadata.name)' ne respecte pas le profil restreint."
        }
        $fePodEvidences += [ordered]@{
            name    = [string]$fePod.metadata.name
            image   = [string]$feCs.image
            imageID = [string]$feCs.imageID
            digest  = $feDigest
            ready   = $true
        }
    }
    $feSvcRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlBaseArgs -Context $contract.KubernetesContext -Namespace $contract.Namespace) + @(
        "get", "service", "smartcampus-frontend", "-o", "json", "--request-timeout=${RequestTimeoutSeconds}s"
    ))
    if ($feSvcRes.ExitCode -ne 0) {
        throw "ECHEC VERIFICATION FRONTEND : Service 'smartcampus-frontend' introuvable : $($feSvcRes.Output)"
    }
    $feSvcObj = $feSvcRes.Output | ConvertFrom-Json
    $feSvcPort = $feSvcObj.spec.ports | Where-Object { [int]$_.port -eq 80 } | Select-Object -First 1
    if ($null -eq $feSvcPort -or ([string]$feSvcPort.targetPort -notin @("3000", "http"))) {
        throw "ECHEC VERIFICATION FRONTEND : Service 'smartcampus-frontend' ne route pas le port 80 vers 3000."
    }
    Write-Output "[PASS] Frontend 2/2 Ready (digests verifies), Service smartcampus-frontend : 80 -> $($feSvcPort.targetPort)"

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

    $receipt['mutationState']   = "DEPLOY_SUCCEEDED"
    $receipt['appliedRevision'] = $newRevision
    $receipt['updatedAtUtc']    = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    Write-MutationReceipt -Receipt $receipt
} catch {
    $receipt['mutationState'] = "ROLLOUT_FAILED"
    $receipt['updatedAtUtc']  = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    Write-MutationReceipt -Receipt $receipt
    throw
}

$deployReport = [ordered]@{
    generatedAtUtc        = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    mode                  = "DEPLOY"
    operationId           = $OperationId
    outcome               = "DEPLOY_SUCCEEDED"
    deploymentSucceeded   = $true
    clusterWriteExecuted  = $true
    kubernetesContext     = $contract.KubernetesContext
    namespace             = $contract.Namespace
    postgresPvcName       = $contract.PostgresPvcName
    storageClassName      = $contract.StorageClassName
    podSecurityEnforce    = $psaEnforce
    gitCommitSha          = $GitCommitSha
    sourceCiBuildNumber   = $SourceCiBuildNumber
    previousRevision      = $prevRevision
    previousImageRef      = $prevImageRef
    newRevision           = $newRevision
    deployedImageRef      = $trimmedImg
    expectedPodDigest     = $ExpectedPodDigest
    frontendImageRef      = $trimmedFeImg
    frontendPodDigest     = $FrontendExpectedPodDigest
    backendReadyReplicas  = $readyReplicas
    frontendReadyReplicas = $feReadyReplicas
    postgresReadyReplicas = 1
    servicePortMapping    = "80->$($svcPort.targetPort)"
    frontendServicePortMapping = "80->$($feSvcPort.targetPort)"
    flywayVerified        = $flywayVerified
    flywayBefore          = if ($flywayBefore) { $flywayBefore.Raw } else { "UNVERIFIED_SKIPPED" }
    flywayAfter           = if ($flywayAfter) { $flywayAfter.Raw } else { "UNVERIFIED_SKIPPED" }
    pods                  = $podEvidences
    frontendPods          = $fePodEvidences
}

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $oDir = Split-Path -Parent $OutputJson
    if ($oDir -and -not (Test-Path -LiteralPath $oDir)) { New-Item -ItemType Directory -Path $oDir -Force | Out-Null }
    $deployReport | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "=== Deploiement cible SmartCampus reussi (backend 3/3, frontend 2/2, postgres 1/1, images du SHA verifiees) ==="
exit 0
