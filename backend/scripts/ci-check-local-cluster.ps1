<#
.SYNOPSIS
    Controle explicite du prerequis local : images Docker consumees par le cluster
    Kubernetes Docker Desktop sans registre distant.
.DESCRIPTION
    Verifie en lecture seule, avec le compte de service courant de l'agent :
      - daemon Docker accessible (docker version) + plugin Compose,
      - CLI kubectl present,
      - contexte 'docker-desktop' present et accessible (kubectl --context ... get nodes),
      - le namespace cible reste gere par Terraform pendant la CD et n'est pas
        requis au bootstrap ni pendant la CI.
    Ne modifie jamais le contexte global de kubectl, ne cree aucun objet
    Kubernetes, ne lit ni n'affiche de kubeconfig ou secret.
    Limite honnete : la presence simultanee du daemon Docker et des noeuds
    docker-desktop ne prouve pas cryptographiquement qu'ils partagent le meme
    moteur ; la CD verifie en plus la presence locale des deux images du SHA
    et le rendu Kustomize utilise imagePullPolicy: IfNotPresent.
#>
param(
    [string]$KubernetesContext = "docker-desktop",
    [string]$Namespace = "smartcampus-test",
    [string]$OutputJson = ""
)

$ErrorActionPreference = 'Stop'
$failures = New-Object System.Collections.Generic.List[string]
$checks = [ordered]@{}

function Invoke-NativeCapture {
    param([string]$FilePath, [string[]]$Arguments)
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
        ExitCode  = $code
        Output    = $text
        FirstLine = if ($text) { ($text -split "`r?`n")[0].Trim() } else { "" }
    }
}

function Add-CheckResult {
    param([string]$Key, [bool]$Ok, [string]$Detail)
    $status = if ($Ok) { "PASS" } else { "FAIL" }
    Write-Output "[$status] $Key : $Detail"
    $checks[$Key] = [ordered]@{ status = $status; detail = $Detail }
    if (-not $Ok) { $failures.Add("$Key ($Detail)") }
}

if ($KubernetesContext -ne 'docker-desktop') {
    throw "SECURITE : Contexte non autorise '$KubernetesContext'. Seul 'docker-desktop' est cible."
}
if ($Namespace -in @('default', 'kube-system') -or -not $Namespace.StartsWith('smartcampus-')) {
    throw "SECURITE : Namespace non autorise '$Namespace'."
}

Write-Output "=== Controle du prerequis local (sans registre distant) ==="

$dockerVer = Invoke-NativeCapture -FilePath "docker" -Arguments @("version", "--format", "{{.Server.Version}}")
Add-CheckResult -Key "docker_daemon" ($dockerVer.ExitCode -eq 0 -and $dockerVer.FirstLine -match '^\d+\.') `
    $(if ($dockerVer.ExitCode -eq 0) { "server=$($dockerVer.FirstLine)" } else { "daemon inaccessible : $($dockerVer.FirstLine)" })

$composeVer = Invoke-NativeCapture -FilePath "docker" -Arguments @("compose", "version")
Add-CheckResult -Key "docker_compose" ($composeVer.ExitCode -eq 0) $composeVer.FirstLine

$dockerCtx = Invoke-NativeCapture -FilePath "docker" -Arguments @("context", "show")
Add-CheckResult -Key "docker_context" ($dockerCtx.ExitCode -eq 0) "context=$($dockerCtx.FirstLine) (informatif)"

$kubectlVer = Invoke-NativeCapture -FilePath "kubectl" -Arguments @("version", "--client")
Add-CheckResult -Key "kubectl_client" ($kubectlVer.ExitCode -eq 0) $kubectlVer.FirstLine

$contexts = Invoke-NativeCapture -FilePath "kubectl" -Arguments @("config", "get-contexts", "-o", "name")
$hasContext = ($contexts.ExitCode -eq 0) -and ($contexts.Output -split "`r?`n" | Where-Object { $_.Trim() -eq $KubernetesContext })
Add-CheckResult -Key "kubectl_context_declared" ([bool]$hasContext) "contexte '$KubernetesContext' $(if ($hasContext) { 'present' } else { 'ABSENT' }) (contexte global inchange)"

$nodes = Invoke-NativeCapture -FilePath "kubectl" -Arguments @("--context", $KubernetesContext, "get", "nodes", "-o", "name")
$nodeCount = if ($nodes.ExitCode -eq 0) { (@($nodes.Output -split "`r?`n" | Where-Object { $_.Trim() })).Count } else { 0 }
Add-CheckResult -Key "docker_desktop_kubernetes_nodes" ($nodes.ExitCode -eq 0 -and $nodeCount -gt 0) "noeuds=$nodeCount"

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $outDir = Split-Path -Parent $OutputJson
    if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
        New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    }
    $summary = [ordered]@{
        generatedAtUtc              = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        kubernetesContext           = $KubernetesContext
        namespace                   = $Namespace
        namespaceManagedByTerraform = $true
        remoteRegistryRequired      = $false
        localImagesWithoutRegistry  = ($failures.Count -eq 0)
        passed                      = ($failures.Count -eq 0)
        checks                      = $checks
    }
    $summary | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "=== Bilan prerequis local : $($failures.Count) echec(s) ==="
if ($failures.Count -gt 0) {
    foreach ($f in $failures) {
        Write-Output "  - $f"
    }
    Write-Output "ACTION : demarrer Docker Desktop, activer Kubernetes, attendre 'kubectl --context docker-desktop get nodes', et verifier l'appartenance de l'agent au groupe docker + la copie locale du kubeconfig."
    exit 1
}
exit 0
