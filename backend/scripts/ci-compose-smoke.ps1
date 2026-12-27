<#
.SYNOPSIS
    Execute le test de fumee Docker Compose isole pour un build CI SmartCampus.
.DESCRIPTION
    - Utilise un nom de projet Compose unique par build (jamais 'smartcampus').
    - Selectionne un port libre lie a la boucle locale 127.0.0.1.
    - Verifie que compose.yaml refuse de demarrer si POSTGRES_PASSWORD est absent/vide.
    - Genere un mot de passe PostgreSQL aleatoire cryptographique dans un fichier .env temporaire prive.
    - Demarre avec SMARTCAMPUS_IMAGE_NAME / SMARTCAMPUS_IMAGE_TAG, compose config --quiet puis up -d --no-build.
    - Controle que l'ID de l'image demarree correspond exactement a l'image construite.
    - Attend les services healthy avec un delai borne.
    - Verifie Flyway V1 a V10, readiness 200, /api/rooms anonyme 401, authentification,
      lecture du catalogue et interdiction admin (403) pour un compte etudiant isole.
    - N'affiche ni ne journalise jamais aucun secret ou mot de passe.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ProjectName,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ImageName,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ImageTag,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$ExpectedImageId,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$EnvFilePath,

    [string]$WorkspaceRoot = (Get-Location).Path,
    [int]$HealthTimeoutSeconds = 150,
    [string]$OutputJson = ""
)

$ErrorActionPreference = 'Stop'
# Garantir UTF-8 sans BOM lors des pipes stdin vers psql sous Jenkins/PowerShell Windows
$OutputEncoding = New-Object System.Text.UTF8Encoding($false)

if ($ProjectName -eq 'smartcampus' -or $ProjectName -notmatch '^smartcampus-ci-') {
    throw "SECURITE : Le projet Compose de test CI doit utiliser le prefixe 'smartcampus-ci-' (recu: '$ProjectName')."
}

function Invoke-NativeChecked {
    param(
        [string]$FilePath,
        [string[]]$Arguments,
        [string]$Description
    )
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $FilePath @Arguments
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    if ($code -ne 0) {
        throw "Echec de $Description (exit=$code)"
    }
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
    if ($code -ne 0) {
        throw "Echec de $Description (exit=$code) : $(($out | ForEach-Object { "$_" }) -join ' ')"
    }
    return (($out | ForEach-Object { "$_" }) -join "`n").Trim()
}

function New-RandomSecret {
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

function Get-FreeLoopbackPort {
    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    $listener.Start()
    try {
        return $listener.LocalEndpoint.Port
    } finally {
        $listener.Stop()
    }
}

function Set-PrivateFilePermissions {
    param([string]$Path)
    if ($IsLinux -or $IsMacOS) {
        Invoke-NativeChecked -FilePath "chmod" -Arguments @("600", $Path) -Description "chmod 600"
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

function Invoke-HttpCheck {
    param(
        [string]$Method,
        [string]$Url,
        [hashtable]$Headers = @{},
        [string]$Body = $null
    )
    try {
        $params = @{
            Method          = $Method
            Uri             = $Url
            Headers         = $Headers
            TimeoutSec      = 15
            UseBasicParsing = $true
            ErrorAction     = 'Stop'
        }
        if (-not [string]::IsNullOrEmpty($Body)) {
            $params['ContentType'] = 'application/json'
            $params['Body'] = $Body
        }
        $resp = Invoke-WebRequest @params
        $rawContent = if ($resp.Content -is [byte[]]) {
            [System.Text.Encoding]::UTF8.GetString($resp.Content)
        } else {
            [string]$resp.Content
        }
        return [PSCustomObject]@{
            StatusCode = [int]$resp.StatusCode
            Content    = $rawContent
        }
    } catch {
        $webResp = $_.Exception.Response
        if ($null -ne $webResp) {
            $code = [int]$webResp.StatusCode
            $content = ""
            try {
                $stream = $webResp.GetResponseStream()
                if ($null -ne $stream) {
                    $reader = New-Object System.IO.StreamReader($stream)
                    $content = $reader.ReadToEnd()
                    $reader.Close()
                }
            } catch {
                $content = ""
            }
            return [PSCustomObject]@{
                StatusCode = $code
                Content    = $content
            }
        }
        throw
    }
}

$composeFile = Join-Path $WorkspaceRoot "compose.yaml"
if (-not (Test-Path -LiteralPath $composeFile)) {
    throw "compose.yaml introuvable : $composeFile"
}

$checks = [ordered]@{}

# 1. Controle negatif : POSTGRES_PASSWORD absent doit empecher le demarrage
Write-Output "=== 1. Verification du blocage si POSTGRES_PASSWORD est absent ==="
$emptyEnvPath = "${EnvFilePath}.missing-pw.tmp"
$envDir = Split-Path -Parent $EnvFilePath
if ($envDir -and -not (Test-Path -LiteralPath $envDir)) {
    New-Item -ItemType Directory -Path $envDir -Force | Out-Null
}
@(
    "POSTGRES_DB=smartcampus"
    "POSTGRES_USER=smartcampus"
    "POSTGRES_PASSWORD="
    "HOST_BIND_ADDRESS=127.0.0.1"
    "HOST_PORT=18999"
    "SMARTCAMPUS_IMAGE_NAME=$ImageName"
    "SMARTCAMPUS_IMAGE_TAG=$ImageTag"
    "SPRING_PROFILES_ACTIVE=postgres"
) | Set-Content -Path $emptyEnvPath -Encoding ASCII
Set-PrivateFilePermissions -Path $emptyEnvPath

$savedPw = $env:POSTGRES_PASSWORD
try {
    Remove-Item Env:POSTGRES_PASSWORD -ErrorAction SilentlyContinue
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $null = & docker compose -f $composeFile -p $ProjectName --env-file $emptyEnvPath config --quiet 2>&1
    $negCode = $LASTEXITCODE
    $ErrorActionPreference = $prevPref
    if ($negCode -eq 0) {
        throw "ERREUR SECURITE : docker compose config a reussi alors que POSTGRES_PASSWORD etait vide !"
    }
    Write-Output "[PASS] Demarrage correctement bloque sans POSTGRES_PASSWORD (exit=$negCode)"
    $checks['missing_password_blocked'] = $true
} finally {
    if ($null -ne $savedPw) { $env:POSTGRES_PASSWORD = $savedPw }
    Remove-Item -LiteralPath $emptyEnvPath -Force -ErrorAction SilentlyContinue
}

# 2. Preparation de l'environnement isole prive (port libre 127.0.0.1 + mot de passe aleatoire)
$hostPort = Get-FreeLoopbackPort
$pgPassword = "Pg" + (New-RandomSecret -ByteLength 24)
Write-Output "=== 2. Preparation du projet Compose isole : $ProjectName sur 127.0.0.1:$hostPort ==="

@(
    "POSTGRES_DB=smartcampus"
    "POSTGRES_USER=smartcampus"
    "POSTGRES_PASSWORD=$pgPassword"
    "HOST_BIND_ADDRESS=127.0.0.1"
    "HOST_PORT=$hostPort"
    "SMARTCAMPUS_IMAGE_NAME=$ImageName"
    "SMARTCAMPUS_IMAGE_TAG=$ImageTag"
    "SPRING_PROFILES_ACTIVE=postgres"
) | Set-Content -Path $EnvFilePath -Encoding ASCII
Set-PrivateFilePermissions -Path $EnvFilePath

# 3. Validation compose config --quiet puis up -d --no-build
Write-Output "=== 3. Validation docker compose config --quiet et up -d --no-build ==="
Invoke-NativeChecked -FilePath "docker" -Arguments @(
    "compose", "-f", $composeFile, "-p", $ProjectName, "--env-file", $EnvFilePath, "config", "--quiet"
) -Description "docker compose config --quiet"
$checks['compose_config_valid'] = $true

Invoke-NativeChecked -FilePath "docker" -Arguments @(
    "compose", "-f", $composeFile, "-p", $ProjectName, "--env-file", $EnvFilePath, "up", "-d", "--no-build"
) -Description "docker compose up -d --no-build"

# 4. Controle exact de l'ID de l'image demarree
Write-Output "=== 4. Verification de l'ID de l'image demarree ==="
$apiContainerId = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @(
    "compose", "-f", $composeFile, "-p", $ProjectName, "--env-file", $EnvFilePath, "ps", "-q", "api"
) -Description "docker compose ps -q api"
$pgContainerId = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @(
    "compose", "-f", $composeFile, "-p", $ProjectName, "--env-file", $EnvFilePath, "ps", "-q", "postgres"
) -Description "docker compose ps -q postgres"

if ([string]::IsNullOrWhiteSpace($apiContainerId) -or [string]::IsNullOrWhiteSpace($pgContainerId)) {
    throw "Conteneurs api ou postgres introuvables pour le projet $ProjectName"
}

$runningImageId = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @(
    "inspect", "--format", "{{.Image}}", $apiContainerId
) -Description "docker inspect api image"

if ($runningImageId -ne $ExpectedImageId) {
    throw "Incoherence d'image demarree : attendu '$ExpectedImageId', en cours '$runningImageId'"
}
Write-Output "[PASS] Conteneur api execute exactement l'image construite ($runningImageId)"
$checks['running_image_id_matches'] = $true

# Verification binding loopback 127.0.0.1
$portBinding = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @(
    "port", $apiContainerId, "8080/tcp"
) -Description "docker port api"
if ($portBinding -notmatch '^127\.0\.0\.1:') {
    throw "Port non lie a la boucle locale 127.0.0.1 : $portBinding"
}
Write-Output "[PASS] Port publie uniquement sur la boucle locale : $portBinding"
$checks['loopback_binding'] = $portBinding

# 5. Attente bornee de l'etat healthy de postgres et api
Write-Output "=== 5. Attente bornee des services healthy (max ${HealthTimeoutSeconds}s) ==="
$deadline = (Get-Date).AddSeconds($HealthTimeoutSeconds)
$pgHealthy = $false
$apiHealthy = $false

while ((Get-Date) -lt $deadline) {
    $pgStatus = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @(
        "inspect", "--format", "{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}", $pgContainerId
    ) -Description "docker inspect postgres health"
    $apiStatus = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @(
        "inspect", "--format", "{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}", $apiContainerId
    ) -Description "docker inspect api health"

    if ($pgStatus -eq 'healthy') { $pgHealthy = $true }
    if ($apiStatus -eq 'healthy') { $apiHealthy = $true }
    if ($pgHealthy -and $apiHealthy) {
        break
    }
    if ($apiStatus -eq 'exited' -or $apiStatus -eq 'dead') {
        Write-Output "--- Logs API (derniers 80 lignes) ---"
        $prev = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
        & docker logs --tail 80 $apiContainerId
        $ErrorActionPreference = $prev
        throw "Le conteneur api s'est arrete prematurement ($apiStatus)"
    }
    Start-Sleep -Seconds 3
}

if (-not ($pgHealthy -and $apiHealthy)) {
    Write-Output "--- Logs API (derniers 80 lignes) ---"
    $prev = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    & docker logs --tail 80 $apiContainerId
    $ErrorActionPreference = $prev
    throw "Delai depasse (${HealthTimeoutSeconds}s) : postgresHealthy=$pgHealthy apiHealthy=$apiHealthy"
}
Write-Output "[PASS] Services postgres et api healthy dans le delai borne"
$checks['services_healthy'] = $true

# 6. Verification Flyway V1 a V10 + 0 compte demo par defaut
Write-Output "=== 6. Verification Flyway V1 a V10 et absence de seed demo par defaut ==="
$flywaySql = "SELECT COUNT(*), MIN(version::int), MAX(version::int), BOOL_AND(success) FROM flyway_schema_history WHERE version IS NOT NULL;"
$flywayOut = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @(
    "exec", $pgContainerId, "psql", "-U", "smartcampus", "-d", "smartcampus", "-t", "-A", "-c", $flywaySql
) -Description "psql flyway check"

if ($flywayOut -ne "10|1|10|t") {
    throw "Migrations Flyway inattendues : attendu '10|1|10|t', obtenu '$flywayOut'"
}
Write-Output "[PASS] Flyway V1 a V10 valide ($flywayOut)"
$checks['flyway_v1_to_v10'] = $flywayOut

$userCountRaw = Invoke-NativeOutputChecked -FilePath "docker" -Arguments @(
    "exec", $pgContainerId, "psql", "-U", "smartcampus", "-d", "smartcampus", "-t", "-A", "-c", "SELECT COUNT(*) FROM users;"
) -Description "psql users count check"
if ($userCountRaw -ne "0") {
    throw "Des comptes ont ete crees par defaut sous le profil postgres : count=$userCountRaw"
}
Write-Output "[PASS] Aucun compte demo cree par defaut (users=0)"
$checks['zero_default_demo_users'] = $true

# 7. Readiness HTTP 200 et /api/rooms anonyme HTTP 401
$baseUrl = "http://127.0.0.1:$hostPort"
Write-Output "=== 7. Verifications HTTP sur $baseUrl ==="

$readyResp = Invoke-HttpCheck -Method "GET" -Url "$baseUrl/actuator/health/readiness"
if ($readyResp.StatusCode -ne 200 -or $readyResp.Content -notmatch '"status"\s*:\s*"UP"') {
    throw "Readiness invalide : HTTP $($readyResp.StatusCode) body=$($readyResp.Content)"
}
Write-Output "[PASS] GET /actuator/health/readiness -> 200 UP"
$checks['readiness_http_200'] = $true

$anonResp = Invoke-HttpCheck -Method "GET" -Url "$baseUrl/api/rooms"
if ($anonResp.StatusCode -ne 401) {
    throw "Acces anonyme /api/rooms attendu 401, obtenu $($anonResp.StatusCode)"
}
Write-Output "[PASS] GET /api/rooms (anonyme) -> 401 Unauthorized"
$checks['anonymous_rooms_401'] = $true

# 8. Creation de comptes de test strictement isoles dans cette base ephemere (mots de passe aleatoires)
Write-Output "=== 8. Test authentification, catalogue et RBAC avec comptes isoles ==="
$runTag = (New-RandomSecret -ByteLength 6).ToLower()
$adminEmail   = "ci.admin.$runTag@smartcampus.invalid"
$studentEmail = "ci.student.$runTag@smartcampus.invalid"
$adminPass    = "Adm!" + (New-RandomSecret -ByteLength 16)
$studentPass  = "Stu!" + (New-RandomSecret -ByteLength 16)

$seedSql = @"
CREATE EXTENSION IF NOT EXISTS pgcrypto;
INSERT INTO users (id, email, password_hash, full_name, role, is_active, created_at)
VALUES
  (gen_random_uuid(), '$adminEmail', crypt('$adminPass', gen_salt('bf', 10)), 'CI Admin Ephemere', 'ADMIN', true, now()),
  (gen_random_uuid(), '$studentEmail', crypt('$studentPass', gen_salt('bf', 10)), 'CI Student Ephemere', 'STUDENT', true, now());
"@
$prevPref = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    $seedSql | & docker exec -i $pgContainerId psql -v ON_ERROR_STOP=1 -U smartcampus -d smartcampus | Out-Null
    $seedCode = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $prevPref
}
if ($seedCode -ne 0) {
    throw "Echec creation des comptes de test isoles dans la base ephemere (exit=$seedCode)"
}

# Authentification ADMIN + creation d'une salle de test
$adminLoginBody = @{ email = $adminEmail; password = $adminPass } | ConvertTo-Json -Compress
$adminLogin = Invoke-HttpCheck -Method "POST" -Url "$baseUrl/api/auth/login" -Body $adminLoginBody
if ($adminLogin.StatusCode -ne 200) {
    throw "Login ADMIN isole echoue : HTTP $($adminLogin.StatusCode)"
}
$adminToken = ($adminLogin.Content | ConvertFrom-Json).token
if ([string]::IsNullOrWhiteSpace($adminToken)) {
    throw "Jeton Bearer ADMIN vide"
}

$roomBody = @{
    code         = "CI-101"
    name         = "Salle Validation CI"
    building     = "Batiment CI"
    capacity     = 30
    equipmentIds = @()
} | ConvertTo-Json -Compress
$createRoom = Invoke-HttpCheck -Method "POST" -Url "$baseUrl/api/admin/rooms" -Headers @{ Authorization = "Bearer $adminToken" } -Body $roomBody
if ($createRoom.StatusCode -ne 201) {
    throw "Creation salle par ADMIN echouee : HTTP $($createRoom.StatusCode)"
}
Write-Output "[PASS] Login ADMIN (200) et creation de salle de test (201)"
$checks['admin_auth_and_seed_room'] = $true

# Authentification STUDENT + lecture du catalogue + interdiction admin 403
$studentLoginBody = @{ email = $studentEmail; password = $studentPass } | ConvertTo-Json -Compress
$studentLogin = Invoke-HttpCheck -Method "POST" -Url "$baseUrl/api/auth/login" -Body $studentLoginBody
if ($studentLogin.StatusCode -ne 200) {
    throw "Login STUDENT isole echoue : HTTP $($studentLogin.StatusCode)"
}
$studentToken = ($studentLogin.Content | ConvertFrom-Json).token
if ([string]::IsNullOrWhiteSpace($studentToken)) {
    throw "Jeton Bearer STUDENT vide"
}
$checks['student_auth_200'] = $true

$catalogueResp = Invoke-HttpCheck -Method "GET" -Url "$baseUrl/api/rooms" -Headers @{ Authorization = "Bearer $studentToken" }
if ($catalogueResp.StatusCode -ne 200) {
    throw "Lecture du catalogue par STUDENT echouee : HTTP $($catalogueResp.StatusCode)"
}
$rooms = @($catalogueResp.Content | ConvertFrom-Json)
if ($rooms.Count -lt 1 -or -not ($rooms | Where-Object { $_.code -eq 'CI-101' })) {
    throw "La salle de test CI-101 est absente du catalogue retourne"
}
Write-Output "[PASS] Login STUDENT (200) et lecture du catalogue GET /api/rooms (200, $($rooms.Count) salle)"
$checks['catalogue_read_200'] = $true

$adminUsersResp = Invoke-HttpCheck -Method "GET" -Url "$baseUrl/api/admin/users" -Headers @{ Authorization = "Bearer $studentToken" }
if ($adminUsersResp.StatusCode -ne 403) {
    throw "STUDENT sur /api/admin/users attendu 403, obtenu $($adminUsersResp.StatusCode)"
}
$adminRoomsResp = Invoke-HttpCheck -Method "GET" -Url "$baseUrl/api/admin/rooms" -Headers @{ Authorization = "Bearer $studentToken" }
if ($adminRoomsResp.StatusCode -ne 403) {
    throw "STUDENT sur /api/admin/rooms attendu 403, obtenu $($adminRoomsResp.StatusCode)"
}
Write-Output "[PASS] Interdiction admin pour STUDENT confirmee : /api/admin/users -> 403, /api/admin/rooms -> 403"
$checks['student_admin_forbidden_403'] = $true

# Deconnexion propre des comptes de test
$logoutResp = Invoke-HttpCheck -Method "POST" -Url "$baseUrl/api/auth/logout" -Headers @{ Authorization = "Bearer $studentToken" }
if ($logoutResp.StatusCode -ne 204) {
    throw "Logout STUDENT attendu 204, obtenu $($logoutResp.StatusCode)"
}
$checks['student_logout_204'] = $true

if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
    $outDir = Split-Path -Parent $OutputJson
    if ($outDir -and -not (Test-Path -LiteralPath $outDir)) {
        New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    }
    $summary = [ordered]@{
        generatedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        projectName    = $ProjectName
        imageRef       = "${ImageName}:${ImageTag}"
        runningImageId = $runningImageId
        loopbackPort   = $hostPort
        passed         = $true
        checks         = $checks
    }
    $summary | ConvertTo-Json -Depth 6 | Set-Content -Path $OutputJson -Encoding UTF8
}

Write-Output "[PASS] Test de fumee Docker Compose valide integralement pour $ProjectName"
exit 0
