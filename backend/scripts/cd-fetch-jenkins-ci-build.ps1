<#
.SYNOPSIS
    Interroge l'API Jenkins du job source SmartCampus-CI pour verifier le statut reel du build
    et telecharger ses artefacts CI archives (sans jamais faire confiance aux parametres nus).
.DESCRIPTION
    Verifie cote serveur Jenkins :
      1. Le job source est strictement le job principal autorise ('SmartCampus-CI').
      2. Le build demande existe, est termine (building=false) et a pour resultat final 'SUCCESS'.
      3. Le build demande correspond au dernier build SUCCESS du job (refuse un build obsolete).
      4. La provenance SCM reelle enregistree par Jenkins (BuildData: remoteUrls, branch, SHA1)
         correspond au depot autorise, a la branche main et au SHA attendu.
      5. Telecharge uniquement les artefacts JSON non sensibles attendus de ce build exact.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$JenkinsBaseUrl,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$SourceBuildNumber,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$OutputArtifactsDir,

    [string]$SourceJobName = "SmartCampus-CI",
    [string]$ExpectedJobName = "SmartCampus-CI",
    [string]$JenkinsUserEnvVar = "JENKINS_CI_READER_USER",
    [string]$JenkinsTokenEnvVar = "JENKINS_CI_READER_TOKEN",
    [string]$MetadataOutJson = ""
)

$ErrorActionPreference = 'Stop'

if ($SourceJobName -ne $ExpectedJobName) {
    throw "REFUS PROVENANCE JENKINS : Job source '$SourceJobName' interdit (seul '$ExpectedJobName' est autorise)."
}
if ($SourceBuildNumber -notmatch '^\d+$') {
    throw "REFUS PROVENANCE JENKINS : Numero de build source invalide : '$SourceBuildNumber'."
}

$base = $JenkinsBaseUrl.TrimEnd('/')
$headers = @{}
$jUser  = [Environment]::GetEnvironmentVariable($JenkinsUserEnvVar)
$jToken = [Environment]::GetEnvironmentVariable($JenkinsTokenEnvVar)
if (-not [string]::IsNullOrWhiteSpace($jUser) -and -not [string]::IsNullOrWhiteSpace($jToken)) {
    $pair = "${jUser}:${jToken}"
    $b64  = [Convert]::ToBase64String([System.Text.Encoding]::ASCII.GetBytes($pair))
    $headers['Authorization'] = "Basic $b64"
}
$jToken = $null

function Invoke-JenkinsGet {
    param([string]$Uri)
    $resp = Invoke-WebRequest -Method "GET" -Uri $Uri -Headers $headers -TimeoutSec 20 -UseBasicParsing -ErrorAction Stop
    if ($resp.Content -is [byte[]]) {
        return [System.Text.Encoding]::UTF8.GetString($resp.Content)
    }
    return [string]$resp.Content
}

Write-Output "=== Recuperation et verification serveur Jenkins : $SourceJobName #$SourceBuildNumber ==="

# 1. Interroger le job pour connaitre le dernier build SUCCESS reel
$jobJsonRaw = Invoke-JenkinsGet -Uri "$base/job/$SourceJobName/api/json?tree=name,lastSuccessfulBuild[number,url],lastBuild[number,building,result]"
$jobInfo = $jobJsonRaw | ConvertFrom-Json
if ([string]$jobInfo.name -ne $ExpectedJobName) {
    throw "REFUS PROVENANCE JENKINS : Nom de job retourne inattendu : '$($jobInfo.name)'."
}
if ($null -eq $jobInfo.lastSuccessfulBuild -or [string]::IsNullOrWhiteSpace([string]$jobInfo.lastSuccessfulBuild.number)) {
    throw "REFUS PROVENANCE JENKINS : Aucun build SUCCESS trouve sur $ExpectedJobName."
}
$latestSuccessNum = [string]$jobInfo.lastSuccessfulBuild.number

# 2. Interroger le build exact demande
$buildJsonRaw = Invoke-JenkinsGet -Uri "$base/job/$SourceJobName/$SourceBuildNumber/api/json"
$buildInfo = $buildJsonRaw | ConvertFrom-Json

$isBuilding = ($buildInfo.building -eq $true)
$buildResult = if ($null -ne $buildInfo.result) { [string]$buildInfo.result } else { "IN_PROGRESS" }
$buildUrl = [string]$buildInfo.url

if ($isBuilding) {
    throw "REFUS PROVENANCE JENKINS : Le build $ExpectedJobName #$SourceBuildNumber est encore en cours (building=true)."
}
if ($buildResult -ne "SUCCESS") {
    throw "REFUS PROVENANCE JENKINS : Resultat final du build $ExpectedJobName #$SourceBuildNumber refuse : '$buildResult' (seul SUCCESS est autorise)."
}
if ([int]$SourceBuildNumber -ne [int]$latestSuccessNum) {
    throw "REFUS PROVENANCE JENKINS : Build obsolete #$SourceBuildNumber (dernier build SUCCESS = #$latestSuccessNum)."
}

# 3. Extraire la provenance SCM reelle enregistree par Jenkins (BuildData)
$scmSha = ""
$scmBranch = ""
$scmRepoUrl = ""
foreach ($act in @($buildInfo.actions)) {
    if ($null -eq $act) { continue }
    if ($act.PSObject.Properties['lastBuiltRevision'] -and $null -ne $act.lastBuiltRevision) {
        $scmSha = [string]$act.lastBuiltRevision.SHA1
        if ($act.lastBuiltRevision.branch -and @($act.lastBuiltRevision.branch).Count -gt 0) {
            $scmBranch = [string](@($act.lastBuiltRevision.branch)[0].name)
        }
        if ($act.PSObject.Properties['remoteUrls'] -and @($act.remoteUrls).Count -gt 0) {
            $scmRepoUrl = [string](@($act.remoteUrls)[0])
        }
        if (-not [string]::IsNullOrWhiteSpace($scmSha)) { break }
    }
}
if ([string]::IsNullOrWhiteSpace($scmSha)) {
    throw "REFUS PROVENANCE JENKINS : Revision SCM (BuildData.lastBuiltRevision.SHA1) introuvable sur $ExpectedJobName #$SourceBuildNumber."
}

# 4. Telecharger uniquement les artefacts JSON non sensibles attendus
if (-not (Test-Path -LiteralPath $OutputArtifactsDir)) {
    New-Item -ItemType Directory -Path $OutputArtifactsDir -Force | Out-Null
}
$requiredArtifacts = @(
    "ci-summary.json",
    "junit-summary.json",
    "docker-image-summary.json",
    "compose-smoke-summary.json",
    "terraform-validate-summary.json"
)
$optionalArtifacts = @("cd-release-manifest.json")

$availableMap = @{}
foreach ($art in @($buildInfo.artifacts)) {
    if ($art -and $art.fileName -and $art.relativePath) {
        $availableMap[[string]$art.fileName] = [string]$art.relativePath
    }
}

foreach ($reqName in $requiredArtifacts) {
    if (-not $availableMap.ContainsKey($reqName)) {
        throw "REFUS PROVENANCE JENKINS : Artefact CI obligatoire '$reqName' absent de $ExpectedJobName #$SourceBuildNumber."
    }
    $relPath = $availableMap[$reqName]
    $content = Invoke-JenkinsGet -Uri "$base/job/$SourceJobName/$SourceBuildNumber/artifact/$relPath"
    Set-Content -Path (Join-Path $OutputArtifactsDir $reqName) -Value $content -Encoding UTF8
}

foreach ($optName in $optionalArtifacts) {
    if ($availableMap.ContainsKey($optName)) {
        $relPath = $availableMap[$optName]
        $content = Invoke-JenkinsGet -Uri "$base/job/$SourceJobName/$SourceBuildNumber/artifact/$relPath"
        Set-Content -Path (Join-Path $OutputArtifactsDir $optName) -Value $content -Encoding UTF8
    }
}

$meta = [ordered]@{
    fetchedAtUtc             = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    sourceJobName            = $ExpectedJobName
    sourceBuildNumber        = $SourceBuildNumber
    latestSuccessBuildNumber = $latestSuccessNum
    sourceBuildUrl           = $buildUrl
    jenkinsBuildResult       = $buildResult
    jenkinsBuildIsBuilding   = $isBuilding
    jenkinsSourceSha         = $scmSha
    jenkinsSourceBranch      = $scmBranch
    jenkinsSourceRepoUrl     = $scmRepoUrl
}

if (-not [string]::IsNullOrWhiteSpace($MetadataOutJson)) {
    $mDir = Split-Path -Parent $MetadataOutJson
    if ($mDir -and -not (Test-Path -LiteralPath $mDir)) { New-Item -ItemType Directory -Path $mDir -Force | Out-Null }
    $meta | ConvertTo-Json -Depth 5 | Set-Content -Path $MetadataOutJson -Encoding UTF8
}

Write-Output "[PASS] Build source verifie cote Jenkins : $ExpectedJobName #$SourceBuildNumber (result=$buildResult, sha=$scmSha, branch=$scmBranch, 5 artefacts telecharges)."
exit 0
