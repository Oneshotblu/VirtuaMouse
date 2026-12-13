# Publishes the next version of VirtuaMouse on GitHub (Oneshotblu/VirtuaMouse).
#   .\scripts\publish-release.ps1           builds dist\, commits, pushes and creates the release
#   .\scripts\publish-release.ps1 -DryRun   prints version, tag, notes and the files git would commit, changes nothing
#   .\scripts\publish-release.ps1 -Tag Foo  uses Foo instead of the next name in the convention
#
# The next version is the root version.json build + 1: update the CHANGELOG first, then run this.
param(
    [switch]$DryRun,
    [string]$Tag
)
$ErrorActionPreference = 'Stop'
Set-Location (Split-Path -Parent $PSScriptRoot)

$repo = 'Oneshotblu/VirtuaMouse'
$api = 'https://api.github.com'
$names = @('Alba', 'Burger', 'Chibi', 'Dalila', 'Eco', 'Fever', 'Garnet', 'Heracles', 'Imhotep',
    'Jagger', 'Kraken', 'Lynx', 'Mistral', 'Nova', 'Orion', 'Pixel', 'Quasar', 'Raven', 'Sirius',
    'Titan', 'Umbra', 'Vega', 'Wasabi', 'Xenon', 'Yeti', 'Zephyr')

# Next version, from the root version.json (the one both apps read).
$versionFile = Join-Path (Get-Location) 'version.json'
if (-not (Test-Path $versionFile)) { throw 'version.json not found' }
$version = Get-Content -Path $versionFile -Raw | ConvertFrom-Json
$nextVersion = '{0}.{1}.{2}' -f [int]$version.major, [int]$version.minor, ([int]$version.build + 1)

# Token from Git Credential Manager; it is never printed.
$env:GIT_TERMINAL_PROMPT = '0'
$q = Join-Path $env:TEMP 'virtuamouse-cred-query.txt'
[IO.File]::WriteAllText($q, "protocol=https`nhost=github.com`n`n", (New-Object Text.ASCIIEncoding))
$cred = (cmd /c "git credential fill < `"$q`"" 2>$null) -join "`n"
Remove-Item -LiteralPath $q -Force -ErrorAction SilentlyContinue
$secret = ($cred -split "`r?`n" | Where-Object { $_ -like 'password=*' } | Select-Object -First 1)
$headers = $null
if ($secret) {
    $headers = @{
        'User-Agent'    = 'VirtuaMouse-publish'
        'Accept'        = 'application/vnd.github+json'
        'Authorization' = 'Bearer ' + $secret.Substring('password='.Length)
    }
}
elseif (-not $DryRun) {
    throw 'No GitHub token found. Sign in to GitHub with git first (git push once from a terminal), then run this script again.'
}
else {
    Write-Warning 'No GitHub token found: the dry run assumes no release exists yet.'
}

# Releases already published (none without a token, e.g. the first dry run).
$releases = @()
if ($headers) {
    try {
        $me = Invoke-RestMethod -Uri "$api/user" -Headers $headers -Method Get
        Write-Output "Signed in as $($me.login)"
        # In PowerShell 5.1 Invoke-RestMethod restituisce l'array JSON come un solo oggetto, la pipe lo scompone.
        $releases = @(Invoke-RestMethod -Uri "$api/repos/$repo/releases?per_page=30" -Headers $headers -Method Get | ForEach-Object { $_ })
    }
    catch {
        if (-not $DryRun) { throw }
        Write-Warning "GitHub not reachable ($($_.Exception.Message)): assuming no release exists yet."
    }
}

# Already released?
$assetName = "VirtuaMouse-Setup-$nextVersion.exe"
foreach ($r in $releases) {
    foreach ($a in $r.assets) {
        if ($a.name -eq $assetName) {
            Write-Output "Version $nextVersion is already released ($($r.tag_name))"
            exit 0
        }
    }
}

# Previous release and its version (read from the setup asset name).
$previous = $releases | Where-Object { -not $_.draft } | Sort-Object { [datetime]$_.published_at } -Descending | Select-Object -First 1
$prevVersion = $null
if ($previous) {
    foreach ($a in $previous.assets) {
        if ($a.name -match '^VirtuaMouse-Setup-(\d+\.\d+\.\d+)\.exe$') { $prevVersion = $Matches[1]; break }
    }
}

# Tag: next name in the alphabetical sequence (Alba, Burger, ... Zephyr, then Alba2, ...).
if ($Tag) {
    $tag = $Tag
}
else {
    $lastTag = ''
    if ($previous) { $lastTag = [string]$previous.tag_name }
    $base = $lastTag -replace '\d+$', ''
    $index = -1
    for ($i = 0; $i -lt $names.Count; $i++) {
        if ($names[$i] -eq $base) { $index = $i }
    }
    $next = $index + 1
    if ($next -ge $names.Count) { $next = 0 }
    $tag = $names[$next]
    $used = @($releases | ForEach-Object { [string]$_.tag_name })
    if ($used -contains $tag) {
        $n = 2
        while ($used -contains ($tag + $n)) { $n++ }
        $tag = $tag + $n
    }
}

# Release notes: the "### New in X.Y.Z" sections newer than the previous release, newest first.
$sections = @()
$current = $null
foreach ($line in (Get-Content 'CHANGELOG.md' -Encoding UTF8)) {
    if ($line -match '^### New in (\d+\.\d+\.\d+)(.*)$') {
        $current = @{
            Version = [version]$Matches[1]
            Title   = ($Matches[1] + $Matches[2]).Trim()
            Lines   = New-Object System.Collections.ArrayList
        }
        $sections += $current
    }
    elseif ($line -match '^#{1,3} ') {
        $current = $null
    }
    elseif ($current -and $line -match '^\s*-\s+') {
        [void]$current.Lines.Add('- ' + ($line -replace '^\s*-\s+', ''))
    }
}

if (-not ($sections | Where-Object { $_.Version -eq [version]$nextVersion })) {
    throw "CHANGELOG.md has no `"### New in $nextVersion`" section: add it before publishing."
}

$selected = $sections | Where-Object {
    $_.Version -le [version]$nextVersion -and (-not $prevVersion -or $_.Version -gt [version]$prevVersion)
} | Sort-Object { $_.Version } -Descending

$noteLines = New-Object System.Collections.ArrayList
[void]$noteLines.Add("# VirtuaMouse $nextVersion")
foreach ($s in $selected) {
    [void]$noteLines.Add('')
    [void]$noteLines.Add('## ' + $s.Title)
    foreach ($l in $s.Lines) { [void]$noteLines.Add($l) }
}
[void]$noteLines.Add('')
[void]$noteLines.Add("**Packages:** ``VirtuaMouse-Setup-$nextVersion.exe`` = the Windows app with its installer; ``VirtuaMouse-$nextVersion.apk`` = the Android app.")
$notes = $noteLines -join "`n"

if ($DryRun) {
    Write-Output "Version: $nextVersion"
    if ($previous) {
        $shown = 'unknown'
        if ($prevVersion) { $shown = $prevVersion }
        Write-Output "Previous release: $($previous.tag_name) (version $shown)"
    }
    else {
        Write-Output 'Previous release: none'
    }
    Write-Output "Tag: $tag"
    Write-Output ''
    Write-Output $notes
    Write-Output ''
    Write-Output 'Files git would commit:'
    git add -A -n
    git status --short
    exit 0
}

# Build and publish.
try {
    & (Join-Path $PSScriptRoot 'release.ps1')
}
catch {
    throw "release.ps1 failed: $($_.Exception.Message)"
}
if ($LASTEXITCODE -ne 0) { throw 'release.ps1 failed' }

foreach ($file in @("dist\VirtuaMouse-Setup-$nextVersion.exe", "dist\VirtuaMouse-$nextVersion.apk")) {
    if (-not (Test-Path $file)) { throw "missing $file (release.ps1 should have created it)" }
}

git add -A
if ($LASTEXITCODE -ne 0) { throw 'git add failed' }
$changes = git status --porcelain
if ($changes) {
    git commit -m "Release $nextVersion"
    if ($LASTEXITCODE -ne 0) { throw 'git commit failed' }
}
git push origin HEAD:main
if ($LASTEXITCODE -ne 0) { throw 'git push failed' }

$payload = @{
    tag_name         = $tag
    name             = $tag
    target_commitish = 'main'
    body             = $notes
    draft            = $false
    prerelease       = $false
} | ConvertTo-Json
$json = [System.Text.Encoding]::UTF8.GetBytes($payload)
$release = Invoke-RestMethod -Uri "$api/repos/$repo/releases" -Method Post -Headers $headers -ContentType 'application/json; charset=utf-8' -Body $json

$uploads = @(
    @{ File = "dist\VirtuaMouse-Setup-$nextVersion.exe"; Type = 'application/vnd.microsoft.portable-executable' },
    @{ File = "dist\VirtuaMouse-$nextVersion.apk"; Type = 'application/vnd.android.package-archive' }
)
foreach ($u in $uploads) {
    $name = Split-Path $u.File -Leaf
    $upload = "https://uploads.github.com/repos/$repo/releases/$($release.id)/assets?name=" + [uri]::EscapeDataString($name)
    Invoke-RestMethod -Uri $upload -Method Post -Headers $headers -ContentType $u.Type -InFile $u.File | Out-Null
}

Write-Output $release.html_url
