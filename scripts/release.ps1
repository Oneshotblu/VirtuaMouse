#requires -Version 5.1
<#
    VirtuaMouse release: build the app, the installer and the signed APK.

    - bumps "build" in version.json
    - writes that version into the [package] section of the root Cargo.toml
    - builds target\release\virtuamouse.exe
    - builds android\app (assembleRelease), verifies the signature and checks that R8 kept
      every class the bundled native libraries look up by name
    - builds installer\ (virtuamouse-setup.exe) with the app and the APK as payload (the APK is
      installed next to the app: the app serves it to the phone through a QR, no internet needed)
    - copies both artefacts into dist\ and prints their paths
    - stops the Gradle daemon when it ends (also when a step fails)

    Any failing step stops the script with a non-zero exit code.
#>

[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$versionFile = Join-Path $root 'version.json'
$cargoFile = Join-Path $root 'Cargo.toml'
$distDir = Join-Path $root 'dist'
$appExe = Join-Path $root 'target\release\virtuamouse.exe'
$installerDir = Join-Path $root 'installer'
$androidDir = Join-Path $root 'android'
$gradlew = Join-Path $androidDir 'gradlew.bat'

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

function Write-Step([string]$Text) {
    Write-Host ''
    Write-Host "==> $Text" -ForegroundColor Cyan
}

function Invoke-Checked([string]$What, [scriptblock]$Command) {
    & $Command
    if ($LASTEXITCODE -ne 0) {
        throw "$What failed with exit code $LASTEXITCODE"
    }
}

# --- 1. progressive version number -----------------------------------------

# Everything below runs inside try/finally: the Gradle daemon is stopped even when a step fails,
# so no process keeps the terminal's output pipe open.
try {

Write-Step 'Bumping the build number'

if (-not (Test-Path $versionFile)) { throw "version.json not found at $versionFile" }
$version = Get-Content -Path $versionFile -Raw | ConvertFrom-Json
$major = [int]$version.major
$minor = [int]$version.minor
$build = [int]$version.build + 1
$versionText = '{0}.{1}.{2}' -f $major, $minor, $build

$json = '{{"major": {0}, "minor": {1}, "build": {2}}}' -f $major, $minor, $build
[System.IO.File]::WriteAllText($versionFile, $json + "`r`n", $utf8NoBom)
Write-Host "  version: $versionText"

# --- 2. the [package] version line only ------------------------------------

Write-Step 'Updating the [package] version in Cargo.toml'

$lines = [System.IO.File]::ReadAllLines($cargoFile)
$inPackage = $false
$replaced = $false
for ($i = 0; $i -lt $lines.Length; $i++) {
    $line = $lines[$i]
    if ($line -match '^\s*\[([^\]]+)\]\s*$') {
        $inPackage = ($matches[1].Trim() -eq 'package')
        continue
    }
    if ($inPackage -and -not $replaced -and $line -match '^\s*version\s*=') {
        $lines[$i] = 'version = "' + $versionText + '"'
        $replaced = $true
    }
}
if (-not $replaced) { throw 'Could not find the version line in the [package] section of Cargo.toml' }
[System.IO.File]::WriteAllLines($cargoFile, $lines, $utf8NoBom)
Write-Host "  Cargo.toml [package] version = $versionText"

# --- 3. the app ------------------------------------------------------------

Write-Step 'Building the app (cargo build --release)'
Invoke-Checked 'cargo build --release' { cargo build --release }
if (-not (Test-Path $appExe)) { throw "The app executable is missing: $appExe" }

# --- 4. the Android APK ----------------------------------------------------

Write-Step 'Building the Android APK'

if (-not $env:JAVA_HOME) {
    $candidates = @(
        (Join-Path $env:ProgramFiles 'Android\Android Studio\jbr'),
        (Join-Path $env:LOCALAPPDATA 'Programs\Android Studio\jbr')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path (Join-Path $candidate 'bin\java.exe')) { $env:JAVA_HOME = $candidate; break }
    }
}
if (-not $env:JAVA_HOME) {
    throw 'JAVA_HOME is not set and no Android Studio JDK was found. Set JAVA_HOME and re-run.'
}
Write-Host "  JAVA_HOME: $env:JAVA_HOME"

Push-Location $androidDir
try {
    Invoke-Checked 'gradlew assembleRelease' { & $gradlew assembleRelease }
}
finally {
    Pop-Location
}

$apkDir = Join-Path $androidDir 'app\build\outputs\apk\release'
if (-not (Test-Path $apkDir)) { throw "The APK output folder is missing: $apkDir" }
$apk = Get-ChildItem -Path $apkDir -Filter '*.apk' | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $apk) { throw "No APK was produced in $apkDir" }
Write-Host "  APK: $($apk.FullName)"

# --- 4b. R8 kept the classes the native libraries ask for by name ----------

Write-Step 'Checking the R8 output (classes looked up by name)'

$mapping = Join-Path $androidDir 'app\build\outputs\mapping\release\mapping.txt'
if (-not (Test-Path $mapping)) { throw "The R8 mapping file is missing: $mapping" }
& (Join-Path $androidDir 'scripts\check-r8-jni.ps1') -Apk $apk.FullName -Mapping $mapping
if ($LASTEXITCODE -ne 0) { throw 'check-r8-jni.ps1 failed: R8 removed or renamed a class the app looks up by name' }

# --- 4c. signature check ----------------------------------------------------

Write-Step 'Verifying the APK signature'

$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) {
    $localProperties = Join-Path $androidDir 'local.properties'
    if (Test-Path $localProperties) {
        $sdkLine = Get-Content $localProperties | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
        if ($sdkLine) {
            $sdk = ($sdkLine -split '=', 2)[1].Trim() -replace '\\\\', '\' -replace '\\:', ':'
        }
    }
}
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }

$apksigner = $null
$buildTools = Join-Path $sdk 'build-tools'
if (Test-Path $buildTools) {
    $sorted = Get-ChildItem -Path $buildTools -Directory | Sort-Object -Property @(
        @{ Expression = { try { [version]$_.Name } catch { [version]'0.0.0' } }; Descending = $true }
    )
    foreach ($dir in $sorted) {
        $candidate = Join-Path $dir.FullName 'apksigner.bat'
        if (Test-Path $candidate) { $apksigner = $candidate; break }
    }
}
if (-not $apksigner) { throw "apksigner.bat not found under $buildTools" }

Invoke-Checked 'apksigner verify' { & $apksigner verify --verbose $apk.FullName }
Write-Host '  signature: valid'

# --- 5. the installer (the APK goes in the payload next to the app) --------

Write-Step 'Building the installer'

$previousPayload = $env:VM_PAYLOAD
$previousApk = $env:VM_APK_PAYLOAD
$previousVersion = $env:VM_VERSION
try {
    $env:VM_PAYLOAD = $appExe
    $env:VM_APK_PAYLOAD = $apk.FullName
    $env:VM_VERSION = $versionText
    Push-Location $installerDir
    try {
        Invoke-Checked 'installer build' { cargo build --release }
    }
    finally {
        Pop-Location
    }
}
finally {
    $env:VM_PAYLOAD = $previousPayload
    $env:VM_APK_PAYLOAD = $previousApk
    $env:VM_VERSION = $previousVersion
}

$setupExe = Join-Path $installerDir 'target\release\virtuamouse-setup.exe'
if (-not (Test-Path $setupExe)) { throw "The installer executable is missing: $setupExe" }

# --- 6. publish into dist\ -------------------------------------------------

Write-Step 'Publishing'

New-Item -ItemType Directory -Force -Path $distDir | Out-Null
# Only the newest build stays in dist\ (dist\.gitkeep is not matched by these filters).
Get-ChildItem -Path $distDir -Filter 'VirtuaMouse-Setup-*.exe' -File | Remove-Item -Force
Get-ChildItem -Path $distDir -Filter 'VirtuaMouse-*.apk' -File | Remove-Item -Force
$setupTarget = Join-Path $distDir ("VirtuaMouse-Setup-{0}.exe" -f $versionText)
$apkTarget = Join-Path $distDir ("VirtuaMouse-{0}.apk" -f $versionText)

Copy-Item -Path $setupExe -Destination $setupTarget -Force
Copy-Item -Path $apk.FullName -Destination $apkTarget -Force

Write-Host ''
Write-Host "VirtuaMouse $versionText" -ForegroundColor Green
Write-Host "  installer: $setupTarget"
Write-Host "  android:   $apkTarget"

}
finally {
    # --- 7. stop the Gradle daemon (also on failure) -----------------------
    if (Test-Path $gradlew) {
        Push-Location $androidDir
        try { & $gradlew --stop 2>&1 | Out-Null } catch { Write-Verbose "gradlew --stop failed: $_" }
        finally { Pop-Location }
    }
}
