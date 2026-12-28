# Docker Desktop Linux. Ne pas donner le socket du moteur au conteneur Trivy.
$ErrorActionPreference = 'Stop'
$dir = Join-Path (Get-Location) ("ci-artifacts/trivy-" + [guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $dir -Force
$blocked = @()
try {
    foreach ($component in 'backend','frontend') {
        $image = "smartcampus-${component}:$env:IMAGE_TAG"
        Write-Host "Trivy - $image"
        docker image save --output "$dir/image.tar" $image
        if ($LASTEXITCODE -ne 0) { throw "Export impossible pour $image" }

        docker run --rm --mount "type=bind,source=$dir,target=/scan,readonly" `
            -v smartcampus-trivy-cache:/root/.cache/trivy aquasec/trivy:0.77.0 `
            image --input /scan/image.tar --scanners vuln --severity CRITICAL `
            --ignore-unfixed --exit-code 10 --no-progress --timeout 10m
        if ($LASTEXITCODE -eq 10) { $blocked += $component }
        elseif ($LASTEXITCODE -ne 0) { throw "Analyse Trivy incomplete pour $image" }
        Remove-Item -LiteralPath "$dir/image.tar"
    }
    if ($blocked.Count) { throw "Correctifs critiques requis pour $($blocked -join ', ')" }
} finally {
    Remove-Item -LiteralPath $dir -Recurse -Force
}
