#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Windows automated build & patch script for PixelBoard with TinyASR offline voice support
    (supports both arm64-v8a and armeabi-v7a base APKs/APKMs in Full and Slim profiles).
.EXAMPLE
    .\build.ps1 -Rebuild
    .\build.ps1 -Rebuild -Slim
    .\build.ps1 -MppFile "output\PixelBoard-TinyASR-1.4.3.mpp" -InputApk "input\gboard-arm64.apkm"
    .\build.ps1 -Slim -MppFile "output\PixelBoard-TinyASR-Slim-1.4.3.mpp" -InputApk "input\gboard-armv7.apkm"
#>
param(
    [switch]$Rebuild,
    [switch]$RebuildNative,
    [switch]$Slim,
    [switch]$SkipTests,
    [string]$InputApk = "",
    [string]$MppFile = ""
)

$ErrorActionPreference = 'Stop'
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $ScriptDir

if (-not $env:ANDROID_HOME) {
    $defaultSdk = Join-Path $env:LOCALAPPDATA "Android\Sdk"
    if (Test-Path $defaultSdk) {
        $env:ANDROID_HOME = $defaultSdk
    }
}

$ProfileName = if ($Slim) { "slim" } else { "full" }
$ArtifactTag = if ($Slim) { "PixelBoard-TinyASR-Slim" } else { "PixelBoard-TinyASR" }

$NativeArm64 = Join-Path $ScriptDir "pixelboard-patches\patches\src\main\resources\tinyasr\lib\arm64-v8a\libtinyasr_jni.so"
$NativeArmv7 = Join-Path $ScriptDir "pixelboard-patches\patches\src\main\resources\tinyasr\lib\armeabi-v7a\libtinyasr_jni.so"
$versionLine = Select-String -Path "pixelboard-patches\gradle.properties" -Pattern "^version\s*=" | Select-Object -First 1
$PatchVersion = ($versionLine.Line -split "=", 2)[1].Trim()
$TinyAsrMppPath = Join-Path $ScriptDir "output\$ArtifactTag-$PatchVersion.mpp"
$MppPath = if ($MppFile) {
    $MppFile
} else {
    $TinyAsrMppPath
}

if ($Rebuild -or -not (Test-Path $MppPath)) {
    if ($RebuildNative -or -not (Test-Path $NativeArm64) -or -not (Test-Path $NativeArmv7)) {
        Write-Host "=== Building TinyASR Native JNI Libraries (arm64-v8a + armeabi-v7a) ==="
        & .\tinyasr-jni\build-android.ps1
    }
    Write-Host "=== Fetching TinyASR Bundled Models (profile=$ProfileName) ==="
    python .\tools\fetch_tinyasr_models.py --profile $ProfileName
    if ($LASTEXITCODE -ne 0) { throw "Failed to fetch TinyASR models" }

    if (-not $env:GITHUB_TOKEN -and (Get-Command gh -ErrorAction SilentlyContinue)) {
        $token = (gh auth token 2>$null)
        if ($token) {
            $env:GITHUB_TOKEN = $token.Trim()
            if (-not $env:GITHUB_ACTOR) {
                $env:GITHUB_ACTOR = (gh api user --jq .login 2>$null).Trim()
            }
        }
    }

    Push-Location (Join-Path $ScriptDir "pixelboard-patches")
    try {
        if (-not $SkipTests) {
            Write-Host "=== Running PixelBoard Gradle Tests ==="
            & .\gradlew.bat test "-PtinyasrProfile=$ProfileName"
            if ($LASTEXITCODE -ne 0) { throw "Gradle tests failed" }
        }
        Write-Host "=== Compiling PixelBoard Patch Bundle (.mpp, profile=$ProfileName) ==="
        & .\gradlew.bat :patches:buildAndroid "-PtinyasrProfile=$ProfileName"
        if ($LASTEXITCODE -ne 0) { throw "Gradle :patches:buildAndroid failed" }
    } finally {
        Pop-Location
    }

    $CompiledMpp = Join-Path $ScriptDir "pixelboard-patches\patches\build\libs\patches-$PatchVersion.mpp"
    if (-not (Test-Path $CompiledMpp)) {
        $CompiledMpp = Get-ChildItem (Join-Path $ScriptDir "pixelboard-patches\patches\build\libs\patches-*.mpp") |
            Where-Object { $_.Name -notmatch 'javadoc|sources' } |
            Select-Object -First 1 -ExpandProperty FullName
    }
    if (-not $CompiledMpp -or -not (Test-Path $CompiledMpp)) {
        throw "Compiled .mpp bundle not found"
    }
    New-Item -ItemType Directory -Force -Path "output" | Out-Null
    Copy-Item -Force $CompiledMpp $TinyAsrMppPath
    $MppPath = $TinyAsrMppPath
    Write-Host "Patch bundle built & saved to: $MppPath"
}

if (-not $InputApk) {
    foreach ($candidate in @("input\gboard-18.8.4.apkm", "input\gboard-18.8.4.apk", "input\gboard-18.6.10-merged.apk", "input\gboard.apk")) {
        if (Test-Path $candidate) {
            $InputApk = $candidate
            break
        }
    }
}

if (-not $InputApk -or -not (Test-Path $InputApk)) {
    Write-Host "Note: No stock Gboard APK/APKM found in input\. Patch bundle (.mpp) is ready; pass -InputApk <path> to build APK."
    exit 0
}

# Prefer OpenJDK / Android Studio JBR over Oracle JDK so shaded BouncyCastle JCE works in patcher.jar.
$JavaBin = $null
$javaCandidates = @(
    $(if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" }),
    "C:\Program Files\Android\Android Studio\jbr\bin\java.exe",
    (Get-ChildItem "C:\Program Files\Eclipse Adoptium\*\bin\java.exe" -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName),
    (Get-ChildItem "C:\Program Files\Microsoft\jdk-*\bin\java.exe" -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName),
    (Get-Command java -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source)
) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -Unique

foreach ($candidate in $javaCandidates) {
    $verOut = (& $candidate -version 2>&1) -join " "
    if ($verOut -match 'OpenJDK' -or -not $JavaBin) {
        $JavaBin = $candidate
        if ($verOut -match 'OpenJDK') { break }
    }
}
if (-not $JavaBin) {
    throw "Java 21+ (OpenJDK / Android Studio JBR) is required."
}
Write-Host "Using Java: $JavaBin"
$KeytoolBin = Join-Path (Split-Path -Parent $JavaBin) "keytool.exe"
if (-not (Test-Path $KeytoolBin)) {
    $KeytoolBin = (Get-Command keytool -ErrorAction Stop).Source
}

New-Item -ItemType Directory -Force -Path "output", "tools\patcher-data" | Out-Null
$KeystorePath = if ($env:PIXELBOARD_KEYSTORE_PATH) { $env:PIXELBOARD_KEYSTORE_PATH } else { "tools\patcher-data\pixelboard.keystore" }
$KeystoreAlias = if ($env:PIXELBOARD_KEYSTORE_ALIAS) { $env:PIXELBOARD_KEYSTORE_ALIAS } else { "pixelboard" }
$KeystorePassword = $env:PIXELBOARD_KEYSTORE_PASSWORD
$PasswordFile = "tools\patcher-data\.keystore-password"

if (-not (Test-Path $KeystorePath)) {
    if (-not $KeystorePassword) {
        $KeystorePassword = (python -c "import secrets; print(secrets.token_urlsafe(24))").Trim()
        Set-Content -NoNewline -Path $PasswordFile -Value $KeystorePassword
    }
    Write-Host "Generating local development keystore at $KeystorePath..."
    & $KeytoolBin -genkeypair `
        -keystore $KeystorePath -alias $KeystoreAlias `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass $KeystorePassword -keypass $KeystorePassword `
        -dname "CN=PixelBoard Dev, OU=PixelBoard, O=PixelBoard, L=Unknown, ST=Unknown, C=US" | Out-Null
} elseif (-not $KeystorePassword) {
    if (Test-Path $PasswordFile) {
        $KeystorePassword = (Get-Content -Raw $PasswordFile).Trim()
    } else {
        throw "Set PIXELBOARD_KEYSTORE_PASSWORD for $KeystorePath"
    }
}
$KeyPassword = if ($env:PIXELBOARD_KEY_PASSWORD) { $env:PIXELBOARD_KEY_PASSWORD } else { $KeystorePassword }

$StageDir = Join-Path $ScriptDir ("output\.pixelboard-build-" + [System.Guid]::NewGuid().ToString("N").Substring(0, 8))
New-Item -ItemType Directory -Force -Path $StageDir | Out-Null
try {
    $ResolvedInput = (Resolve-Path $InputApk).Path
    if ($ResolvedInput.EndsWith(".apkm", [System.StringComparison]::OrdinalIgnoreCase)) {
        if (-not (Test-Path "tools\APKEditor.jar")) {
            throw "tools\APKEditor.jar is required to merge .apkm bundles."
        }
        $StageApkm = Join-Path $StageDir "input.apkm"
        $MergedApk = Join-Path $StageDir "merged.apk"
        Copy-Item -Force $ResolvedInput $StageApkm
        & $JavaBin -jar tools\APKEditor.jar m -i $StageApkm -o $MergedApk -validate-modules
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path $MergedApk)) { throw "APKEditor merge failed" }
        $ResolvedInput = $MergedApk
    }

    # Auto-detect target ABI inside merged/input APK (arm64-v8a vs armeabi-v7a).
    $DetectedAbi = (python -c @"
import zipfile
with zipfile.ZipFile(r'$ResolvedInput') as zf:
    abis = sorted({n.split('/')[1] for n in zf.namelist() if n.startswith('lib/') and n.count('/') >= 2})
if 'armeabi-v7a' in abis and 'arm64-v8a' not in abis:
    print('armeabi-v7a')
elif 'arm64-v8a' in abis:
    print('arm64-v8a')
elif abis:
    print(abis[0])
else:
    print('arm64-v8a')
"@).Trim()
    Write-Host "Detected input APK ABI: $DetectedAbi"

    $CertDigest = (python -c @"
import hashlib, subprocess
raw = subprocess.check_output([r'$KeytoolBin', '-exportcert', '-keystore', r'$KeystorePath', '-alias', r'$KeystoreAlias', '-storepass', r'$KeystorePassword'])
print(hashlib.sha256(raw).hexdigest())
"@).Trim()

    $StageOptions = Join-Path $StageDir "options.json"
    python -c @"
import json
with open('options.json', encoding='utf-8') as f:
    profiles = json.load(f)
for profile in profiles:
    patch = profile['patches'].get('Package Rename')
    if patch is not None:
        patch.setdefault('options', {})['signing_certificate_sha256'] = '$CertDigest'
with open(r'$StageOptions', 'w', encoding='utf-8') as f:
    json.dump(profiles, f)
"@

    $StageApk = Join-Path $StageDir "PixelBoard.apk"
    $StageResult = Join-Path $StageDir "patching-result.json"

    Write-Host "=== Patching $ResolvedInput (profile=$ProfileName, abi=$DetectedAbi, patches=$MppPath) ==="
    & $JavaBin "-Dpixelboard.includeUpdater=false" -jar tools\patcher.jar patch `
        "--patches=$MppPath" `
        "--options-file=$StageOptions" `
        "--striplibs=$DetectedAbi" `
        "--signer=PixelBoard" `
        "--keystore=$KeystorePath" `
        "--keystore-password=$KeystorePassword" `
        "--keystore-entry-alias=$KeystoreAlias" `
        "--keystore-entry-password=$KeyPassword" `
        "--temporary-files-path=tools\patcher-data\tmp" `
        "-o=$StageApk" `
        "-r=$StageResult" `
        $ResolvedInput
    if ($LASTEXITCODE -ne 0) { throw "patcher.jar failed" }

    $env:PIXELBOARD_KEYSTORE_ALIAS = $KeystoreAlias
    $env:PIXELBOARD_KEYSTORE_PASSWORD = $KeystorePassword
    $env:PIXELBOARD_KEY_PASSWORD = $KeyPassword
    python tools\sanitize_apk_resources.py $StageApk $ResolvedInput $KeystorePath
    if ($LASTEXITCODE -ne 0) { throw "sanitize_apk_resources.py failed" }

    $FinalApk = "output\$ArtifactTag-$PatchVersion-$DetectedAbi.apk"
    Move-Item -Force $StageApk $FinalApk
    Move-Item -Force $StageResult "output\patching-result-$ProfileName-$DetectedAbi.json"
    if (-not $Slim -and $DetectedAbi -eq "arm64-v8a") {
        Copy-Item -Force $FinalApk "output\PixelBoard.apk"
        Copy-Item -Force "output\patching-result-$ProfileName-$DetectedAbi.json" "output\patching-result.json"
    }
    Write-Host "Successfully built $FinalApk!"
} finally {
    Remove-Item -Recurse -Force $StageDir -ErrorAction SilentlyContinue
}
