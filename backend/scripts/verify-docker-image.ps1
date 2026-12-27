<#
.SYNOPSIS
    Controles automatises et reproductibles des proprietes de securite et de conformite
    de l'image Docker du backend SmartCampus (SC-133).

.DESCRIPTION
    Verifie sur une image locale deja construite :
      - Metadata Docker (USER 10001:10001, EXPOSE 8080, ENTRYPOINT exec java, HEALTHCHECK readiness, labels OCI)
      - Execution effective en non-root (UID/GID 10001), rootfs read-only + tmpfs /tmp, cap-drop ALL, no-new-privileges
      - Version Java 21 LTS effective (JRE uniquement)
      - Absence de javac, Maven, mvnw, sources .java, repertoire /workspace et fichiers sensibles
      - Droits lecture seule sur /app et /app/app.jar pour l'utilisateur applicatif

.EXAMPLE
    .\backend\scripts\verify-docker-image.ps1 -Image "smartcampus-backend:sha-7498e0b"
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$Image,

    [int]$ExpectedUid = 10001,
    [int]$ExpectedGid = 10001
)

$ErrorActionPreference = 'Continue'
$failures = New-Object System.Collections.Generic.List[string]

function Assert-Check {
    param([string]$Name, [bool]$Condition, [string]$Detail)
    if ($Condition) {
        Write-Output "[PASS] $Name — $Detail"
    } else {
        Write-Output "[FAIL] $Name — $Detail"
        $failures.Add("$Name ($Detail)")
    }
}

Write-Output "=== Verification de l'image Docker : $Image ==="

$inspectRaw = & docker image inspect $Image 2>&1
if ($LASTEXITCODE -ne 0) {
    Write-Error "Image introuvable localement : $Image"
    exit 1
}

$img = ($inspectRaw | Out-String | ConvertFrom-Json)[0]
$cfg = $img.Config

# 1. Utilisateur numerique non-root
$expectedUser = "${ExpectedUid}:${ExpectedGid}"
Assert-Check "Image Config.User" ($cfg.User -eq $expectedUser) "User=$($cfg.User) (attendu: $expectedUser)"

# 2. Port 8080 expose
$hasPort8080 = ($null -ne $cfg.ExposedPorts) -and ($null -ne $cfg.ExposedPorts.'8080/tcp')
Assert-Check "Port 8080 expose" $hasPort8080 "ExposedPorts=$(($cfg.ExposedPorts | ConvertTo-Json -Compress))"

# 3. ENTRYPOINT au format exec (java ... -jar /app/app.jar)
$ep = @($cfg.Entrypoint)
$epValid = ($ep.Count -ge 3) -and ($ep[0] -eq 'java') -and ($ep -contains '/app/app.jar')
Assert-Check "ENTRYPOINT format exec" $epValid "Entrypoint=$($ep -join ' ')"

# 4. HEALTHCHECK sur /actuator/health/readiness
$hc = @($cfg.Healthcheck.Test)
$hcJoined = $hc -join ' '
$hcValid = ($hc.Count -gt 0) -and ($hcJoined -match '/actuator/health/readiness')
Assert-Check "HEALTHCHECK Actuator readiness" $hcValid "Test=$hcJoined"

# 5. Labels OCI essentiels
$requiredLabels = @(
    'org.opencontainers.image.title',
    'org.opencontainers.image.description',
    'org.opencontainers.image.source',
    'org.opencontainers.image.revision',
    'org.opencontainers.image.version',
    'org.opencontainers.image.base.name'
)
foreach ($lbl in $requiredLabels) {
    $val = $cfg.Labels.$lbl
    Assert-Check "Label OCI $lbl" (-not [string]::IsNullOrWhiteSpace($val)) "valeur='$val'"
}

# 6. Controles en execution isolee durcie (read-only, cap-drop ALL, no-new-privileges)
# Passage direct par `sh -c` (sans pipe stdin) pour eviter toute corruption UTF-8 BOM / CRLF
# sous Windows PowerShell ou le lanceur Durable Task de Jenkins.
$probeCmd = 'echo UID=$(id -u); echo GID=$(id -g); echo JAVA=$(java -version 2>&1 | head -n 1); echo JAVAC=$(command -v javac || echo ABSENT); echo MVN=$(command -v mvn || echo ABSENT); echo MVNW=$(find / -name mvnw 2>/dev/null | wc -l); echo SOURCES=$(find / -name "*.java" 2>/dev/null | wc -l); echo WORKSPACE=$(ls -d /workspace 2>/dev/null || echo ABSENT); echo SECRETS=$(find /app \( -name "*.env*" -o -name "*.pem" -o -name "*.key" -o -name "*secret*" \) 2>/dev/null | wc -l); (touch /app/ro_test 2>/dev/null && echo APP_RO=FAIL || echo APP_RO=OK); (touch /tmp/rw_test 2>/dev/null && rm -f /tmp/rw_test && echo TMP_RW=OK || echo TMP_RW=FAIL); exit 0'

$probeOut = & docker run --rm `
    --read-only `
    --tmpfs /tmp:rw,noexec,nosuid,size=64m `
    --cap-drop=ALL `
    --security-opt=no-new-privileges:true `
    --entrypoint sh `
    $Image -c $probeCmd 2>&1

Assert-Check "Execution conteneur durci (read-only/cap-drop)" ($LASTEXITCODE -eq 0) "exit=$LASTEXITCODE"

$kv = @{}
foreach ($line in $probeOut) {
    if ($line -match '^([A-Z0-9_]+)=(.*)$') {
        $kv[$matches[1]] = $matches[2].Trim()
    }
}

Assert-Check "UID effectif" ($kv['UID'] -eq "$ExpectedUid") "UID=$($kv['UID'])"
Assert-Check "GID effectif" ($kv['GID'] -eq "$ExpectedGid") "GID=$($kv['GID'])"
Assert-Check "Java 21 LTS effectif" ($kv['JAVA'] -match '"21\.') "JAVA=$($kv['JAVA'])"
Assert-Check "Absence de javac (JRE uniquement)" ($kv['JAVAC'] -eq 'ABSENT') "JAVAC=$($kv['JAVAC'])"
Assert-Check "Absence de Maven" ($kv['MVN'] -eq 'ABSENT') "MVN=$($kv['MVN'])"
Assert-Check "Absence de mvnw" ($kv['MVNW'] -eq '0') "MVNW=$($kv['MVNW'])"
Assert-Check "Absence de sources .java" ($kv['SOURCES'] -eq '0') "SOURCES=$($kv['SOURCES'])"
Assert-Check "Absence du repertoire /workspace" ($kv['WORKSPACE'] -eq 'ABSENT') "WORKSPACE=$($kv['WORKSPACE'])"
Assert-Check "Absence de secrets dans /app" ($kv['SECRETS'] -eq '0') "SECRETS=$($kv['SECRETS'])"
Assert-Check "/app non inscriptible" ($kv['APP_RO'] -eq 'OK') "APP_RO=$($kv['APP_RO'])"
Assert-Check "/tmp inscriptible en tmpfs" ($kv['TMP_RW'] -eq 'OK') "TMP_RW=$($kv['TMP_RW'])"

Write-Output "=== Resume : $($failures.Count) echec(s) ==="
if ($failures.Count -gt 0) {
    foreach ($f in $failures) { Write-Output "  - $f" }
    exit 1
}
exit 0
