$ErrorActionPreference = 'Stop'
$stateDir = Join-Path $env:USERPROFILE '.smartcampus-state/terraform/smartcampus-k8s'
$state = (Join-Path $stateDir 'terraform.tfstate').Replace([char]92,[char]47)
$config = (Join-Path $env:USERPROFILE '.kube/config').Replace([char]92,[char]47)
foreach ($f in @($state,$config)) {
    if (!(Test-Path -LiteralPath $f -PathType Leaf) -or (Get-Item -LiteralPath $f).Length -eq 0) {
        throw "Fichier absent ou vide : $f. Verifier le compte Windows de Jenkins. Ne pas initialiser un nouvel etat."
    }
}
$context = 'docker-desktop'
$ns = 'smartcampus-test'
$claim = 'postgres-data'
function Get-TestIdentity {
    $common = @('--kubeconfig',$config,'--context',$context,'--request-timeout=20s')
    $data = kubectl @common get namespace $ns -o json
    if ($LASTEXITCODE -ne 0) { throw 'Namespace de test inaccessible.' }
    $n = $data | Out-String | ConvertFrom-Json
    $data = kubectl @common -n $ns get pvc $claim -o json
    if ($LASTEXITCODE -ne 0) { throw 'PVC de test inaccessible.' }
    $v = $data | Out-String | ConvertFrom-Json
    if ($n.metadata.name -cne $ns -or !$n.metadata.uid -or $n.status.phase -cne 'Active' -or
        $v.metadata.namespace -cne $ns -or $v.metadata.name -cne $claim -or !$v.metadata.uid -or
        $v.status.phase -cne 'Bound' -or !$v.spec.volumeName -or $v.spec.storageClassName -cne 'hostpath' -or
        $n.metadata.deletionTimestamp -or $v.metadata.deletionTimestamp) { throw 'Namespace ou PVC de test inattendu ou indisponible.' }
    return [pscustomobject]@{nsUid=$n.metadata.uid; pvcUid=$v.metadata.uid; volume=$v.spec.volumeName}
}
function Assert-Identity {
    $current = Get-TestIdentity
    foreach ($key in 'nsUid','pvcUid','volume') {
        if ($before.$key -cne $current.$key) { throw "Identite modifiee : $key" }
    }
}
$before = Get-TestIdentity
Write-Host '[OK] Namespace de test actif et PVC postgres-data Bound.'
# Refuser les arguments implicites et les substitutions de variables du poste.
Get-ChildItem Env: | Where-Object { $_.Name -match '^TF_(CLI_ARGS|VAR_|LOG)' } | ForEach-Object {
    Remove-Item -LiteralPath ('Env:' + $_.Name)
}
$env:TF_IN_AUTOMATION = '1'
$env:TF_WORKSPACE = 'default'
$env:TF_INPUT = '0'
$work = Join-Path $stateDir ('probe-' + [guid]::NewGuid().ToString('N'))
$env:TF_DATA_DIR = Join-Path $work 'tfdata'
$plan = Join-Path $work 'checked.tfplan'
$module = 'infra/terraform/environments/smartcampus-k8s'
$revision = $env:REVISION
if ($revision -cnotmatch '^[a-f0-9]{40}$') { throw 'Revision Git Jenkins absente ou invalide.' }
$null = New-Item -ItemType Directory -Path $work
try {
    # Extraire le module du commit construit. Aucun fichier local ni ancien .terraform.
    $archive = Join-Path $work 'module.tar'
    git archive --format=tar "--output=$archive" $revision -- $module
    if ($LASTEXITCODE -ne 0) { throw 'Echec de git archive.' }
    tar -xf $archive -C $work
    if ($LASTEXITCODE -ne 0) { throw 'Echec extraction du module.' }
    Push-Location (Join-Path $work $module)
    try {
        terraform init -no-color -input=false -lockfile=readonly "-backend-config=path=$state"
        if ($LASTEXITCODE -ne 0) { throw 'Echec terraform init.' }
        terraform validate -no-color
        if ($LASTEXITCODE -ne 0) { throw 'Echec terraform validate.' }
        terraform plan -no-color -input=false -lock-timeout=60s -detailed-exitcode "-out=$plan" "-var=kubeconfig_path=$config" '-var=kubernetes_context=docker-desktop' '-var=namespace_name=smartcampus-test'
        $code = $LASTEXITCODE
        if ($code -notin 0,2) { throw "Echec terraform plan ($code)." }
        $json = terraform show -json $plan
        if ($LASTEXITCODE -ne 0) { throw 'Echec lecture du plan.' }
        $p = $json | Out-String | ConvertFrom-Json
        $names = @($p.resource_changes | Where-Object { $_.address -ceq 'kubernetes_namespace_v1.smartcampus' })
        $claims = @($p.resource_changes | Where-Object { $_.address -ceq 'kubernetes_persistent_volume_claim_v1.postgres_data' })
        if ($p.errored -or $p.complete -eq $false -or @($p.resource_changes).Count -ne 2 -or
            $names.Count -ne 1 -or $claims.Count -ne 1) { throw 'Plan incomplet ou ressources inattendues.' }
        $v = $claims[0].change
        if (($v.actions -join ',') -cne 'no-op' -or $v.before.id -cne "$ns/$claim" -or $v.after.id -cne "$ns/$claim") {
            throw 'Changement du PVC interdit.'
        }
        $n = $names[0].change
        $action = $n.actions -join ','
        if ($action -cnotin 'no-op','update' -or $n.before.id -cne $ns -or $n.after.metadata[0].name -cne $ns) {
            throw 'Seule une mise a jour sur place de smartcampus-test est autorisee.'
        }
        if ($code -eq 2 -and $action -cne 'update') { throw 'Difference ne correspondant pas a une mise a jour du namespace.' }
        Assert-Identity
        Write-Host "[OK] Plan controle : namespace $ns ($action), PVC sans changement."
        terraform apply -no-color -input=false -lock-timeout=60s $plan
        if ($LASTEXITCODE -ne 0) { throw 'Echec terraform apply.' }
    } finally { Pop-Location }
} finally { Remove-Item -LiteralPath $work -Recurse -Force }
Assert-Identity
Write-Host '[OK] UID du namespace et du PVC inchanges. Meme volume lie et PVC Bound.'
