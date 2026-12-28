# Docker Personal : un depot prive, deux tags distincts par build de main.
$ErrorActionPreference = 'Stop'
$user = $env:HUB_USER
if ($user -cnotmatch '^[a-z0-9][a-z0-9_-]*$' -or !$env:HUB_PAT) { throw 'Identifiants Docker Hub manquants ou incorrects.' }
if ($env:IMAGE_TAG -cnotmatch '^ci-[0-9]+-[0-9a-f]{40}$') { throw 'Tag CI invalide.' }
$repo = 'smartcampus'
$hub = 'https://hub.docker.com/v2'
function Assert-PrivateRepository {
    try {
        $r = Invoke-RestMethod -Uri "$hub/namespaces/$user/repositories/$repo" -Headers @{Authorization="Bearer $jwt"} -TimeoutSec 30
    } catch {
        throw "Controle impossible pour $user/$repo. Verifier son existence et les droits du jeton."
    }
    if ($r.namespace -cne $user -or $r.name -cne $repo -or $r.is_private -isnot [bool] -or !$r.is_private) {
        throw "Publication refusee : depot inattendu ou visibilite privee non confirmee pour $user/$repo."
    }
}
try {
    $body = @{identifier=$user; secret=$env:HUB_PAT} | ConvertTo-Json -Compress
    $jwt = (Invoke-RestMethod -Uri "$hub/auth/token" -Method Post -ContentType 'application/json' -Body $body -TimeoutSec 30).access_token
    if (!$jwt) { throw 'Jeton absent.' }
} catch {
    throw 'Authentification Docker Hub refusee. Verifier le Docker ID et le jeton personnel.'
}

# Ne pas utiliser les identifiants Docker Desktop ni conserver le jeton dans le workspace.
$cfg = Join-Path ([IO.Path]::GetTempPath()) ("sc-docker-" + [guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $cfg
try {
    $auth = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("${user}:$env:HUB_PAT"))
    $config = @{auths=@{'https://index.docker.io/v1/'=@{auth=$auth}}} | ConvertTo-Json -Depth 4 -Compress
    [IO.File]::WriteAllText((Join-Path $cfg 'config.json'), $config)
    $env:HUB_PAT = $null
    # Preparer les deux tags avant le premier envoi. Ne jamais pousser tous les tags.
    $tags = @()
    foreach ($component in 'backend','frontend') {
        $source = "smartcampus-${component}:$env:IMAGE_TAG"
        $tag = "${component}-$env:IMAGE_TAG"
        $target = "docker.io/$user/${repo}:$tag"
        docker image tag $source $target
        if ($LASTEXITCODE -ne 0) { throw "Tag impossible pour $source" }
        $tags += $tag
    }
    foreach ($tag in $tags) {
        $target = "docker.io/$user/${repo}:$tag"
        Assert-PrivateRepository
        docker --config "$cfg" image push $target
        if ($LASTEXITCODE -ne 0) { throw "Echec de publication pour $target" }
    }
    $headers = @{Authorization="Bearer $jwt"}
    $url = "$hub/namespaces/$user/repositories/$repo"
    foreach ($tag in $tags) {
        $found = $false
        for ($i = 0; $i -lt 8; $i++) {
            try {
                $remote = Invoke-RestMethod -Uri "$url/tags/$tag" -Headers $headers -TimeoutSec 15
                if ($remote.name -ceq $tag) { $found = $true; break }
            } catch { if ($i -eq 7) { break } }
            Start-Sleep -Seconds 3
        }
        if (!$found) { throw "Push effectue mais tag non confirme par Docker Hub : $tag" }
        Write-Host "[OK] Tag distant confirme : $tag"
    }
    Assert-PrivateRepository
    Write-Host "[OK] Deux tags confirmes dans le depot prive $user/$repo."
} finally {
    Remove-Item -LiteralPath $cfg -Recurse -Force
}
