<#
.SYNOPSIS
    Execute les verifications HTTP fonctionnelles, la reservation synthetique 168h, la persistance
    et le nettoyage API via le Service Kubernetes 'smartcampus' (port 80 -> 8080).
.DESCRIPTION
    Teste via le Service (port-forward local borne ou -BaseUrl en simulation) :
      1. GET /actuator/health/readiness -> 200 UP
      2. GET /actuator/health/liveness  -> 200 UP
      3. GET /api/rooms (anonyme)       -> 401
      4. POST /api/auth/login (compte de test autorise transmis par variables d'environnement) -> 200
      5. GET /api/auth/me               -> identite du titulaire
      6. GET /api/rooms                 -> 200 (catalogue non vide ; controle optionnel salle attendue)
      7. GET /api/admin/users & /api/admin/rooms (etudiant) -> 403
      8. POST /api/reservations (reservation synthetique future 168h) -> 201, controle titulaire + duree 168h
      9. GET /api/reservations/{id} et /api/reservations/me -> 200 (relecture)
     10. POST /api/reservations (chevauchement sur meme salle/creneau) -> 409 Conflict
     11. Optionnel (laboratoire jetable uniquement, -TestPodPersistence, refuse par defaut sur smartcampus-test) :
         remplacement controle d'un pod API puis d'un pod PostgreSQL, relecture de la reservation,
         controle sondes et comparaison Flyway avant/apres.
     12. Nettoyage EXCLUSIF de la reservation d'essai via PATCH /api/reservations/{id}/cancel + logout (dans finally).
    Ne journalise jamais aucun mot de passe ni jeton Bearer.
#>
param(
    [string]$KubernetesContext = "docker-desktop",
    [string]$Namespace = "",
    [string]$KubeconfigPath = "",
    [string]$BaseUrl = "",

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$TestUserEmailEnvVar,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$TestUserPasswordEnvVar,

    [string]$ExpectedRoomCode = "",
    [switch]$TestPodPersistence,
    [switch]$SkipFlywayCompare,
    [switch]$KeepReservationForRollbackCheck,
    [string]$ExistingReservationId = "",
    [string]$OutputJson = "",
    [int]$RolloutTimeoutSeconds = 180
)

$ErrorActionPreference = 'Stop'

function Invoke-HttpCall {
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
        return [PSCustomObject]@{ StatusCode = [int]$resp.StatusCode; Content = $rawContent }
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
            } catch { $content = "" }
            return [PSCustomObject]@{ StatusCode = $code; Content = $content }
        }
        throw
    }
}

function Get-FreeLoopbackPort {
    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    $listener.Start()
    try { return $listener.LocalEndpoint.Port } finally { $listener.Stop() }
}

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
    return [PSCustomObject]@{ ExitCode = $code; Output = (($out | ForEach-Object { "$_" }) -join "`n").Trim() }
}

function Get-KubectlArgs {
    $a = @("--context", $KubernetesContext, "-n", $Namespace)
    if (-not [string]::IsNullOrWhiteSpace($KubeconfigPath)) { $a += @("--kubeconfig", $KubeconfigPath) }
    return $a
}

function Get-FlywaySnapshot {
    $pgPodRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlArgs) + @("get", "pods", "-l", "app=postgres", "-o", "jsonpath={.items[0].metadata.name}"))
    if ($pgPodRes.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($pgPodRes.Output)) {
        throw "Impossible de localiser le pod postgres pour Flyway : $($pgPodRes.Output)"
    }
    $sql = "SELECT COUNT(*), MIN(version::int), MAX(version::int), BOOL_AND(success) FROM flyway_schema_history WHERE version IS NOT NULL;"
    $res = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlArgs) + @("exec", $pgPodRes.Output.Trim(), "--", "psql", "-U", "smartcampus", "-d", "smartcampus", "-t", "-A", "-c", $sql))
    if ($res.ExitCode -ne 0) { throw "Echec lecture Flyway : $($res.Output)" }
    return $res.Output.Trim()
}

# Garde-fou strict : jamais de redemarrage force sur smartcampus-test
if ($TestPodPersistence -and $Namespace -eq 'smartcampus-test') {
    throw "REFUS SECURITE : Le test destructif de remplacement de pods (-TestPodPersistence) est interdit sur 'smartcampus-test'. Executer uniquement dans un laboratoire jetable distinct."
}

$email = [Environment]::GetEnvironmentVariable($TestUserEmailEnvVar)
$password = [Environment]::GetEnvironmentVariable($TestUserPasswordEnvVar)
if ([string]::IsNullOrWhiteSpace($email) -or [string]::IsNullOrWhiteSpace($password)) {
    throw "REFUS SMOKE : Identifiants de compte de test autorise absents dans les variables '$TestUserEmailEnvVar' / '$TestUserPasswordEnvVar'."
}

$pfProcess = $null
$targetBaseUrl = $BaseUrl.Trim()
$checks = [ordered]@{}
$createdReservationId = $ExistingReservationId.Trim()
$token = $null

function Start-ServicePortForward {
    param([int]$LocalPort)
    # Controle RBAC explicite de la sous-ressource pods/portforward avant port-forward
    $canPf = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlArgs) + @("auth", "can-i", "create", "pods", "--subresource=portforward", "--request-timeout=15s"))
    if ($canPf.ExitCode -ne 0 -or (($canPf.Output -split "`r?`n")[0].Trim().ToLower() -ne "yes")) {
        throw "REFUS RBAC SMOKE : Droit 'create pods --subresource=portforward' manquant dans '$Namespace' (role optionnel smartcampus-cd-smoke-portforward-role requis)."
    }
    $kArgs = @("--context", $KubernetesContext, "-n", $Namespace)
    if (-not [string]::IsNullOrWhiteSpace($KubeconfigPath)) { $kArgs += @("--kubeconfig", $KubeconfigPath) }
    $kArgs += @("port-forward", "--address", "127.0.0.1", "svc/smartcampus", "${LocalPort}:80")
    $proc = Start-Process -FilePath "kubectl" -ArgumentList $kArgs -PassThru -NoNewWindow
    $deadline = (Get-Date).AddSeconds(20)
    $ready = $false
    while ((Get-Date) -lt $deadline) {
        if ($proc.HasExited) { throw "kubectl port-forward s'est arrete prematurement (exit=$($proc.ExitCode))." }
        try {
            $r = Invoke-HttpCall -Method "GET" -Url "http://127.0.0.1:$LocalPort/actuator/health/liveness"
            if ($r.StatusCode -eq 200) { $ready = $true; break }
        } catch {}
        Start-Sleep -Milliseconds 500
    }
    if (-not $ready) {
        try { Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue } catch {}
        throw "Delai depasse en attendant kubectl port-forward sur svc/smartcampus."
    }
    return $proc
}

try {
    if ([string]::IsNullOrWhiteSpace($targetBaseUrl)) {
        if ([string]::IsNullOrWhiteSpace($Namespace)) {
            throw "Namespace obligatoire lorsque -BaseUrl n'est pas fourni."
        }
        $localPort = Get-FreeLoopbackPort
        $pfProcess = Start-ServicePortForward -LocalPort $localPort
        $targetBaseUrl = "http://127.0.0.1:$localPort"
    }

    Write-Output "=== Verifications fonctionnelles HTTP via Service ($targetBaseUrl) ==="

    # 1-2. Readiness & Liveness
    $readyResp = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/actuator/health/readiness"
    if ($readyResp.StatusCode -ne 200 -or $readyResp.Content -notmatch '"status"\s*:\s*"UP"') {
        throw "Readiness invalide : HTTP $($readyResp.StatusCode)"
    }
    $checks['readiness_200'] = $true

    $liveResp = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/actuator/health/liveness"
    if ($liveResp.StatusCode -ne 200 -or $liveResp.Content -notmatch '"status"\s*:\s*"UP"') {
        throw "Liveness invalide : HTTP $($liveResp.StatusCode)"
    }
    $checks['liveness_200'] = $true
    Write-Output "[PASS] Sondes Actuator readiness=200 UP et liveness=200 UP"

    # 3. 401 Anonyme
    $anonResp = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/api/rooms"
    if ($anonResp.StatusCode -ne 401) {
        throw "Acces anonyme /api/rooms attendu 401, obtenu $($anonResp.StatusCode)"
    }
    $checks['anonymous_rooms_401'] = $true
    Write-Output "[PASS] GET /api/rooms anonyme -> 401"

    # 4. Login compte test autorise
    $loginBody = @{ email = $email; password = $password } | ConvertTo-Json -Compress
    $password = $null
    $loginResp = Invoke-HttpCall -Method "POST" -Url "$targetBaseUrl/api/auth/login" -Body $loginBody
    if ($loginResp.StatusCode -ne 200) {
        throw "Connexion compte test echouee : HTTP $($loginResp.StatusCode)"
    }
    $loginJson = $loginResp.Content | ConvertFrom-Json
    $token = [string]$loginJson.token
    if ([string]::IsNullOrWhiteSpace($token)) { throw "Jeton Bearer vide apres login." }
    $authHeaders = @{ Authorization = "Bearer $token" }
    $checks['login_200'] = $true

    $meResp = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/api/auth/me" -Headers $authHeaders
    if ($meResp.StatusCode -ne 200) { throw "GET /api/auth/me echoue : HTTP $($meResp.StatusCode)" }
    $meObj = $meResp.Content | ConvertFrom-Json
    $currentUserId = [string]$meObj.id
    if ([string]::IsNullOrWhiteSpace($currentUserId)) { throw "Identifiant titulaire absent de /api/auth/me." }
    Write-Output "[PASS] Authentification compte test autorise reussie (role=$($meObj.role))"

    # 5. Catalogue
    $catResp = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/api/rooms" -Headers $authHeaders
    if ($catResp.StatusCode -ne 200) { throw "Catalogue /api/rooms echoue : HTTP $($catResp.StatusCode)" }
    $rooms = @($catResp.Content | ConvertFrom-Json)
    if ($rooms.Count -lt 1) { throw "Catalogue de salles vide." }
    $selectedRoom = if (-not [string]::IsNullOrWhiteSpace($ExpectedRoomCode)) {
        $rooms | Where-Object { $_.code -eq $ExpectedRoomCode } | Select-Object -First 1
    } else {
        $rooms | Select-Object -First 1
    }
    if ($null -eq $selectedRoom) {
        throw "Salle attendue '$ExpectedRoomCode' introuvable dans le catalogue."
    }
    $checks['catalogue_200'] = $true
    Write-Output "[PASS] Catalogue lu (200, $($rooms.Count) salle(s), cible=$($selectedRoom.code))"

    # 6. 403 etudiant sur routes admin
    $adm1 = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/api/admin/users" -Headers $authHeaders
    $adm2 = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/api/admin/rooms" -Headers $authHeaders
    if ($adm1.StatusCode -ne 403 -or $adm2.StatusCode -ne 403) {
        throw "RBAC admin attendu 403/403 pour etudiant, obtenu $($adm1.StatusCode)/$($adm2.StatusCode)"
    }
    $checks['student_admin_403'] = $true
    Write-Output "[PASS] Interdiction admin confirmee pour etudiant : /api/admin/users -> 403, /api/admin/rooms -> 403"

    # 7-9. Reservation synthetique future 168h + verification titulaire + relecture + refus chevauchement
    if ([string]::IsNullOrWhiteSpace($createdReservationId)) {
        $futureStart = (Get-Date).ToUniversalTime().AddHours(48)
        $startAtIso = (New-Object DateTime($futureStart.Year, $futureStart.Month, $futureStart.Day, $futureStart.Hour, 0, 0, [DateTimeKind]::Utc)).ToString("yyyy-MM-ddTHH:mm:ssZ")
        $resBody = @{ roomId = [string]$selectedRoom.id; startAt = $startAtIso } | ConvertTo-Json -Compress

        $createRes = Invoke-HttpCall -Method "POST" -Url "$targetBaseUrl/api/reservations" -Headers $authHeaders -Body $resBody
        if ($createRes.StatusCode -ne 201) {
            throw "Creation reservation synthetique 168h echouee : HTTP $($createRes.StatusCode) body=$($createRes.Content)"
        }
        $created = $createRes.Content | ConvertFrom-Json
        $createdReservationId = [string]$created.id
        if ([string]$created.userId -ne $currentUserId) {
            throw "Titulaire incoherent sur la reservation creee : '$($created.userId)' != '$currentUserId'."
        }
        $dtStart = [DateTimeOffset]::Parse([string]$created.startAt)
        $dtEnd   = [DateTimeOffset]::Parse([string]$created.endAt)
        $durationHours = [Math]::Round(($dtEnd - $dtStart).TotalHours, 2)
        if ($durationHours -ne 168) {
            throw "Duree de reservation attendue 168h, obtenue ${durationHours}h."
        }
        $checks['reservation_168h_created'] = $true
        $checks['reservation_owner_verified'] = $true
        Write-Output "[PASS] Reservation synthetique 168h creee (id=$createdReservationId, titulaire verifie, duree=168h)"

        # Refus de chevauchement (409)
        $overlapRes = Invoke-HttpCall -Method "POST" -Url "$targetBaseUrl/api/reservations" -Headers $authHeaders -Body $resBody
        if ($overlapRes.StatusCode -ne 409) {
            throw "Refus de chevauchement attendu 409 Conflict, obtenu $($overlapRes.StatusCode)"
        }
        $checks['reservation_overlap_409'] = $true
        Write-Output "[PASS] Refus de chevauchement confirme (HTTP 409)"
    }

    # Relecture de la reservation
    $readRes = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/api/reservations/$createdReservationId" -Headers $authHeaders
    if ($readRes.StatusCode -ne 200) {
        throw "Relecture reservation '$createdReservationId' echouee : HTTP $($readRes.StatusCode)"
    }
    $readObj = $readRes.Content | ConvertFrom-Json
    if ([string]$readObj.id -ne $createdReservationId -or [string]$readObj.userId -ne $currentUserId) {
        throw "Relecture reservation incoherente."
    }
    $checks['reservation_reread_200'] = $true
    Write-Output "[PASS] Relecture reservation confirmee (HTTP 200)"

    # 10. Test de persistance par remplacement controle d'un pod API puis du pod PostgreSQL (labo jetable uniquement)
    $flywayBefore = ""
    $flywayAfter  = ""
    if ($TestPodPersistence) {
        if (-not $SkipFlywayCompare) {
            $flywayBefore = Get-FlywaySnapshot
        }

        # Remplacement d'un pod API
        $apiPodRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlArgs) + @("get", "pods", "-l", "app=smartcampus", "-o", "jsonpath={.items[0].metadata.name}"))
        if ($apiPodRes.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($apiPodRes.Output)) {
            throw "Impossible de selectionner un pod API pour le test de persistance."
        }
        $delApi = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlArgs) + @("delete", "pod", $apiPodRes.Output.Trim()))
        if ($delApi.ExitCode -ne 0) { throw "Echec suppression controlee du pod API : $($delApi.Output)" }
        $waitApi = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlArgs) + @("rollout", "status", "deployment/smartcampus", "--timeout=${RolloutTimeoutSeconds}s"))
        if ($waitApi.ExitCode -ne 0) { throw "Rollout API non retabli apres remplacement pod : $($waitApi.Output)" }

        $afterApiRead = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/api/reservations/$createdReservationId" -Headers $authHeaders
        if ($afterApiRead.StatusCode -ne 200) { throw "Reservation introuvable apres remplacement pod API : HTTP $($afterApiRead.StatusCode)" }
        $checks['persistence_after_api_pod_replacement'] = $true
        Write-Output "[PASS] Persistance verifiee apres remplacement controle d'un pod API"

        # Remplacement du pod PostgreSQL
        $pgPodRes = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlArgs) + @("get", "pods", "-l", "app=postgres", "-o", "jsonpath={.items[0].metadata.name}"))
        if ($pgPodRes.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($pgPodRes.Output)) {
            throw "Impossible de selectionner le pod PostgreSQL pour le test de persistance."
        }
        $delPg = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlArgs) + @("delete", "pod", $pgPodRes.Output.Trim()))
        if ($delPg.ExitCode -ne 0) { throw "Echec suppression controlee du pod PostgreSQL : $($delPg.Output)" }
        $waitPg = Invoke-NativeCapture -FilePath "kubectl" -Arguments ((Get-KubectlArgs) + @("rollout", "status", "deployment/postgres", "--timeout=${RolloutTimeoutSeconds}s"))
        if ($waitPg.ExitCode -ne 0) { throw "Rollout PostgreSQL non retabli apres remplacement pod : $($waitPg.Output)" }

        $afterPgReady = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/actuator/health/readiness"
        if ($afterPgReady.StatusCode -ne 200) { throw "Readiness non retablie apres remplacement pod PostgreSQL : HTTP $($afterPgReady.StatusCode)" }
        $afterPgRead = Invoke-HttpCall -Method "GET" -Url "$targetBaseUrl/api/reservations/$createdReservationId" -Headers $authHeaders
        if ($afterPgRead.StatusCode -ne 200) { throw "Reservation perdue apres remplacement pod PostgreSQL : HTTP $($afterPgRead.StatusCode)" }
        $checks['persistence_after_postgres_pod_replacement'] = $true

        if (-not $SkipFlywayCompare) {
            $flywayAfter = Get-FlywaySnapshot
            if ($flywayAfter -ne $flywayBefore) {
                throw "Incoherence Flyway avant/apres remplacement pod PostgreSQL : avant='$flywayBefore', apres='$flywayAfter'."
            }
            $checks['flyway_unchanged_before_after'] = $flywayAfter
        }
        Write-Output "[PASS] Persistance + Flyway verifies apres remplacement controle du pod PostgreSQL"
    }

    # 11. Nettoyage exclusif de la reservation d'essai via API (sauf si conservee pour controle post-rollback)
    if (-not $KeepReservationForRollbackCheck -and -not [string]::IsNullOrWhiteSpace($createdReservationId)) {
        $cancelRes = Invoke-HttpCall -Method "PATCH" -Url "$targetBaseUrl/api/reservations/$createdReservationId/cancel" -Headers $authHeaders
        if ($cancelRes.StatusCode -ne 200) {
            throw "Nettoyage API (annulation) de la reservation d'essai echoue : HTTP $($cancelRes.StatusCode)"
        }
        $checks['synthetic_reservation_cleaned_via_api'] = $true
        Write-Output "[PASS] Reservation synthetique nettoyee proprement via PATCH /api/reservations/$createdReservationId/cancel"
    }

    # Logout propre
    $logoutRes = Invoke-HttpCall -Method "POST" -Url "$targetBaseUrl/api/auth/logout" -Headers $authHeaders
    if ($logoutRes.StatusCode -ne 204) {
        throw "Logout compte test attendu 204, obtenu $($logoutRes.StatusCode)"
    }
    $checks['logout_204'] = $true
    $token = $null

    $report = [ordered]@{
        generatedAtUtc      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        passed              = $true
        kubernetesContext   = $KubernetesContext
        namespace           = $Namespace
        reservationId       = $createdReservationId
        persistenceTested   = [bool]$TestPodPersistence
        flywayBefore        = $flywayBefore
        flywayAfter         = $flywayAfter
        checks              = $checks
    }
    if (-not [string]::IsNullOrWhiteSpace($OutputJson)) {
        $oDir = Split-Path -Parent $OutputJson
        if ($oDir -and -not (Test-Path -LiteralPath $oDir)) { New-Item -ItemType Directory -Path $oDir -Force | Out-Null }
        $report | ConvertTo-Json -Depth 5 | Set-Content -Path $OutputJson -Encoding UTF8
    }

    Write-Output "=== Verifications HTTP / Reservation 168h / Persistance validees avec succes ==="
    exit 0
} finally {
    if ($token -and -not $KeepReservationForRollbackCheck -and -not [string]::IsNullOrWhiteSpace($createdReservationId) -and -not $checks.Contains('synthetic_reservation_cleaned_via_api')) {
        try {
            $null = Invoke-HttpCall -Method "PATCH" -Url "$targetBaseUrl/api/reservations/$createdReservationId/cancel" -Headers @{ Authorization = "Bearer $token" }
        } catch {}
    }
    if ($null -ne $pfProcess -and -not $pfProcess.HasExited) {
        try { Stop-Process -Id $pfProcess.Id -Force -ErrorAction SilentlyContinue } catch {}
    }
}
