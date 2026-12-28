<#
.SYNOPSIS
    Controles automatises de l'image Docker du frontend SmartCampus (Next.js / Node 24).
.DESCRIPTION
    Verifie sur une image locale deja construite :
      - metadata OCI (revision, version, created, title, source, base.name)
      - USER numerique non-root 10001:10001, EXPOSE 3000, ENTRYPOINT exec 'next start',
        HEALTHCHECK sur http://127.0.0.1:3000/
      - execution effective non-root, Node >= 24, absence de secrets dans /app
      - absence de dependances de developpement (playwright/vitest) dans l'image runtime
    N'effectue aucun docker build, aucun push ni aucune ecriture cluster.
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

Write-Output "=== Verification de l'image Docker Frontend : $Image ==="

$inspectRaw = & docker image inspect $Image 2>&1
if ($LASTEXITCODE -ne 0) {
    Write-Error "Image introuvable localement : $Image"
    exit 1
}

$img = ($inspectRaw | Out-String | ConvertFrom-Json)[0]
$cfg = $img.Config

$expectedUser = "${ExpectedUid}:${ExpectedGid}"
Assert-Check "Image Config.User" ($cfg.User -eq $expectedUser) "User=$($cfg.User) (attendu: $expectedUser)"

$hasPort3000 = ($null -ne $cfg.ExposedPorts) -and ($null -ne $cfg.ExposedPorts.'3000/tcp')
Assert-Check "Port 3000 expose" $hasPort3000 "ExposedPorts=$(($cfg.ExposedPorts | ConvertTo-Json -Compress))"

$ep = @($cfg.Entrypoint)
$epJoined = $ep -join ' '
$epValid = ($ep.Count -ge 5) -and ($ep[0] -eq 'node') -and ($epJoined -match 'next') -and ($epJoined -match 'start')
Assert-Check "ENTRYPOINT format exec (next start)" $epValid "Entrypoint=$epJoined"

$hc = @($cfg.Healthcheck.Test)
$hcJoined = $hc -join ' '
$hcValid = ($hc.Count -gt 0) -and ($hcJoined -match '127\.0\.0\.1:3000')
Assert-Check "HEALTHCHECK HTTP localhost:3000" $hcValid "Test=$hcJoined"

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

$probeCmd = 'echo UID=$(id -u); echo GID=$(id -g); echo NODE=$(node --version); echo SECRETS=$(find /app \( -name "*.env*" -o -name "*.pem" -o -name "*.key" -o -name "*secret*" \) 2>/dev/null | wc -l); echo DEVDEPS=$(find /app/node_modules -maxdepth 2 \( -name playwright -o -name vitest \) 2>/dev/null | wc -l); exit 0'

$probeOut = & docker run --rm `
    --cap-drop=ALL `
    --security-opt=no-new-privileges:true `
    --entrypoint sh `
    $Image -c $probeCmd 2>&1
Assert-Check "Execution conteneur isolee (cap-drop)" ($LASTEXITCODE -eq 0) "exit=$LASTEXITCODE"

$kv = @{}
foreach ($line in $probeOut) {
    if ($line -match '^([A-Z0-9_]+)=(.*)$') {
        $kv[$matches[1]] = $matches[2].Trim()
    }
}

Assert-Check "UID effectif" ($kv['UID'] -eq "$ExpectedUid") "UID=$($kv['UID'])"
Assert-Check "GID effectif" ($kv['GID'] -eq "$ExpectedGid") "GID=$($kv['GID'])"
Assert-Check "Node.js >= 24" ($kv['NODE'] -match '^v(2[4-9]|[3-9][0-9])\.') "NODE=$($kv['NODE'])"
Assert-Check "Absence de secrets dans /app" ($kv['SECRETS'] -eq '0') "SECRETS=$($kv['SECRETS'])"
Assert-Check "Absence de dependances dev (playwright/vitest)" ($kv['DEVDEPS'] -eq '0') "DEVDEPS=$($kv['DEVDEPS'])"

Write-Output "=== Resume : $($failures.Count) echec(s) ==="
if ($failures.Count -gt 0) {
    foreach ($f in $failures) { Write-Output "  - $f" }
    exit 1
}
exit 0
