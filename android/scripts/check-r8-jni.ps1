# Checks that every class the bundled native libraries (or a known reflective lookup)
# ask for by name is still present in the release APK under that exact name after R8.
# Usage: powershell -File scripts\check-r8-jni.ps1 -Apk <apk> -Mapping <mapping.txt>
# Exit code 0 = all good, 1 = missing or renamed classes listed.
param(
    [Parameter(Mandatory = $true)][string]$Apk,
    [Parameter(Mandatory = $true)][string]$Mapping
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

# Packages the app ships whose classes are reached by name at runtime (JNI FindClass,
# Class.forName, service loading). Anything else found in the .so strings is a source
# path or an unrelated symbol, not a class this APK must contain.
$KeepPrefixes = @(
    'com.google.mediapipe',
    'com.google.protobuf',
    'com.google.common.flogger',
    'com.google.android.odml',
    'com.google.android.datatransport',
    'com.virtuamouse'
)
# Looked up by name from Java/reflection rather than from the .so files.
$ReflectiveNames = @(
    'com.google.common.flogger.backend.system.DefaultPlatform'  # Platform$LazyHolder: Class.forName
)

$apkPath = (Resolve-Path $Apk).Path
$mapPath = (Resolve-Path $Mapping).Path

# mapping.txt: "original.name -> obfuscated.name:" for every class that survived.
$linePattern = [regex]'^(?<old>\S+) -> (?<new>\S+):$'
$kept = @{}
foreach ($line in [IO.File]::ReadLines($mapPath)) {
    $parsed = $linePattern.Match($line)
    if ($parsed.Success) {
        $kept[$parsed.Groups['old'].Value] = $parsed.Groups['new'].Value
    }
}

$latin1 = [Text.Encoding]::GetEncoding(28591)
$classPattern = [regex]'(?:com|org|androidx|java|javax|kotlin)/[A-Za-z0-9_/$]+'
$candidates = New-Object 'System.Collections.Generic.HashSet[string]'
foreach ($n in $ReflectiveNames) { [void]$candidates.Add($n) }

$zip = [System.IO.Compression.ZipFile]::OpenRead($apkPath)
$soCount = 0
try {
    foreach ($entry in $zip.Entries) {
        if ($entry.FullName -notmatch '^lib/[^/]+/[^/]+\.so$') { continue }
        $soCount++
        $stream = $entry.Open()
        try {
            $buffer = New-Object System.IO.MemoryStream
            $stream.CopyTo($buffer)
            $text = $latin1.GetString($buffer.ToArray())
        } finally {
            $stream.Dispose()
        }
        foreach ($match in $classPattern.Matches($text)) {
            $name = $match.Value.Replace('/', '.')
            foreach ($prefix in $KeepPrefixes) {
                if ($name -eq $prefix -or $name.StartsWith($prefix + '.')) {
                    # Only class names count: the last segment is UpperCamelCase, not a folder or a file.
                    $last = ($name.Split('.')[-1]).Split('$')[-1]
                    if ($last -cmatch '^[A-Z]') { [void]$candidates.Add($name) }
                    break
                }
            }
        }
    }
} finally {
    $zip.Dispose()
}

$bad = New-Object System.Collections.Generic.List[string]
foreach ($name in ($candidates | Sort-Object)) {
    if (-not $kept.ContainsKey($name)) {
        $bad.Add("  $name  (missing from new mapping: removed by R8)")
    } elseif ($kept[$name] -ne $name) {
        $bad.Add("  $name  (renamed to $($kept[$name]))")
    }
}

Write-Output "Scanned $soCount native libraries in $apkPath"
Write-Output "Checked $($candidates.Count) classes looked up by name"
if ($bad.Count -gt 0) {
    Write-Output 'FAIL: these classes would not be found at runtime:'
    $bad | ForEach-Object { Write-Output $_ }
    exit 1
}
Write-Output 'OK: all of them are present with their original names'
exit 0
