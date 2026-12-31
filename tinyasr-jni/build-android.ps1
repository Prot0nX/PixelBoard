#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Builds libtinyasr_jni.so for Android arm64-v8a from vendored tinyasr + tinyasr_jni.c
    with 16KB ELF page alignment for Android 15+ compatibility.
#>
param(
    [string]$NdkHome = $env:ANDROID_NDK_HOME,
    [int]$ApiLevel = 29,
    [string]$OutputDir = ""
)

$ErrorActionPreference = 'Stop'
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Split-Path -Parent $ScriptDir
$VendorDir = Join-Path $ScriptDir "vendor\tinyasr"
$JniSrc = Join-Path $ScriptDir "jni\tinyasr_jni.c"

if (-not $OutputDir) {
    $OutputDir = Join-Path $RepoRoot "pixelboard-patches\patches\src\main\resources\tinyasr\lib\arm64-v8a"
}

if (-not $NdkHome -or -not (Test-Path $NdkHome)) {
    $sdkCandidates = @(
        $env:ANDROID_HOME,
        $env:ANDROID_SDK_ROOT,
        (Join-Path $env:LOCALAPPDATA "Android\Sdk")
    ) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -Unique

    foreach ($sdk in $sdkCandidates) {
        $ndkRoot = Join-Path $sdk "ndk"
        if (Test-Path $ndkRoot) {
            $versions = Get-ChildItem $ndkRoot -Directory | Sort-Object Name -Descending
            foreach ($ver in $versions) {
                $candidate = $ver.FullName
                $clangProbe = Join-Path $candidate "toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android$ApiLevel-clang.cmd"
                if (Test-Path $clangProbe) {
                    $NdkHome = $candidate
                    break
                }
            }
        }
        if ($NdkHome) { break }
    }
}

if (-not $NdkHome -or -not (Test-Path $NdkHome)) {
    throw "Android NDK with aarch64-linux-android$ApiLevel-clang not found. Set ANDROID_NDK_HOME."
}

$ToolchainBin = Join-Path $NdkHome "toolchains\llvm\prebuilt\windows-x86_64\bin"
$Clang = Join-Path $ToolchainBin "aarch64-linux-android$ApiLevel-clang.cmd"
$Ar = Join-Path $ToolchainBin "llvm-ar.exe"
$Strip = Join-Path $ToolchainBin "llvm-strip.exe"
$ReadElf = Join-Path $ToolchainBin "llvm-readelf.exe"

if (-not (Test-Path $Clang)) {
    throw "NDK clang wrapper not found at: $Clang"
}

Write-Host "Using NDK: $NdkHome"
Write-Host "Building tinyasr staticlib for aarch64-linux-android..."

$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $Clang
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_AR = $Ar
$env:CC_aarch64_linux_android = $Clang
$env:AR_aarch64_linux_android = $Ar

Push-Location $VendorDir
try {
    & cargo build --release --target aarch64-linux-android --features c-api
    if ($LASTEXITCODE -ne 0) {
        throw "cargo build failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$StaticLib = Join-Path $VendorDir "target\aarch64-linux-android\release\libtinyasr.a"
if (-not (Test-Path $StaticLib)) {
    throw "Expected static library not found at: $StaticLib"
}

$BuildOutDir = Join-Path $ScriptDir "build\arm64-v8a"
New-Item -ItemType Directory -Force -Path $BuildOutDir | Out-Null
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null

$SharedLib = Join-Path $BuildOutDir "libtinyasr_jni.so"
$IncludeDir = Join-Path $VendorDir "include"

Write-Host "Linking $SharedLib (16KB page aligned)..."
& $Clang `
    -shared -O3 -fPIC -fvisibility=hidden `
    "-I$IncludeDir" `
    $JniSrc `
    $StaticLib `
    "-Wl,-z,max-page-size=16384" `
    "-Wl,-z,common-page-size=16384" `
    "-Wl,--gc-sections" `
    "-Wl,--exclude-libs,ALL" `
    -llog -lm `
    -o $SharedLib

if ($LASTEXITCODE -ne 0) {
    throw "clang link failed with exit code $LASTEXITCODE"
}

& $Strip --strip-unneeded $SharedLib
if ($LASTEXITCODE -ne 0) {
    throw "llvm-strip failed with exit code $LASTEXITCODE"
}

$DestLib = Join-Path $OutputDir "libtinyasr_jni.so"
Copy-Item -Force $SharedLib $DestLib

$sizeKb = [Math]::Round((Get-Item $DestLib).Length / 1024.0, 1)
Write-Host "Built $DestLib ($sizeKb KiB)"

if (Test-Path $ReadElf) {
    Write-Host "Verifying ELF alignment and JNI exports:"
    & $ReadElf -l $DestLib | Select-String "LOAD"
    & $ReadElf --dyn-syms $DestLib | Select-String "Java_com_akshaykadam_pixelboard"
}
