#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Builds libtinyasr_jni.so for Android arm64-v8a (16KB ELF page aligned) and
    armeabi-v7a (ARMv7 NEON) from vendored tinyasr + tinyasr_jni.c.
#>
param(
    [string]$NdkHome = $env:ANDROID_NDK_HOME,
    [int]$ApiLevel = 29,
    [string[]]$Abis = @("arm64-v8a", "armeabi-v7a"),
    [string]$OutputBaseDir = ""
)

$ErrorActionPreference = 'Stop'
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Split-Path -Parent $ScriptDir
$VendorDir = Join-Path $ScriptDir "vendor\tinyasr"
$JniSrc = Join-Path $ScriptDir "jni\tinyasr_jni.c"

if (-not $OutputBaseDir) {
    $OutputBaseDir = Join-Path $RepoRoot "pixelboard-patches\patches\src\main\resources\tinyasr\lib"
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
    throw "Android NDK with API $ApiLevel clang not found. Set ANDROID_NDK_HOME."
}

$ToolchainBin = Join-Path $NdkHome "toolchains\llvm\prebuilt\windows-x86_64\bin"
$Ar = Join-Path $ToolchainBin "llvm-ar.exe"
$Strip = Join-Path $ToolchainBin "llvm-strip.exe"
$ReadElf = Join-Path $ToolchainBin "llvm-readelf.exe"
$IncludeDir = Join-Path $VendorDir "include"

Write-Host "Using NDK: $NdkHome"

foreach ($abi in $Abis) {
    if ($abi -eq "arm64-v8a") {
        $rustTarget = "aarch64-linux-android"
        $clangName = "aarch64-linux-android$ApiLevel-clang.cmd"
        $extraCFlags = @()
        $extraLdFlags = @("-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384")
        $rustFlags = ""
        $envLinkerKey = "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
        $envArKey = "CARGO_TARGET_AARCH64_LINUX_ANDROID_AR"
        $envCcKey = "CC_aarch64_linux_android"
        $envArCcKey = "AR_aarch64_linux_android"
    } elseif ($abi -eq "armeabi-v7a") {
        $rustTarget = "armv7-linux-androideabi"
        $clangName = "armv7a-linux-androideabi$ApiLevel-clang.cmd"
        $extraCFlags = @("-march=armv7-a", "-mfpu=neon", "-mfloat-abi=softfp")
        $extraLdFlags = @("-Wl,-z,max-page-size=4096")
        $rustFlags = "-C target-feature=+neon"
        $envLinkerKey = "CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER"
        $envArKey = "CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_AR"
        $envCcKey = "CC_armv7_linux_androideabi"
        $envArCcKey = "AR_armv7_linux_androideabi"
    } else {
        throw "Unsupported ABI: $abi"
    }

    $Clang = Join-Path $ToolchainBin $clangName
    if (-not (Test-Path $Clang)) {
        throw "NDK clang wrapper not found at: $Clang"
    }

    & rustup target add $rustTarget | Out-Null

    Write-Host "=== Building tinyasr staticlib for $abi ($rustTarget) ==="
    Set-Item -Path "Env:$envLinkerKey" -Value $Clang
    Set-Item -Path "Env:$envArKey" -Value $Ar
    Set-Item -Path "Env:$envCcKey" -Value $Clang
    Set-Item -Path "Env:$envArCcKey" -Value $Ar
    $prevRustFlags = $env:RUSTFLAGS
    if ($rustFlags) {
        $env:RUSTFLAGS = $rustFlags
    } else {
        Remove-Item Env:RUSTFLAGS -ErrorAction SilentlyContinue
    }

    Push-Location $VendorDir
    try {
        & cargo build --release --target $rustTarget --features c-api
        if ($LASTEXITCODE -ne 0) {
            throw "cargo build ($rustTarget) failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
        if ($null -ne $prevRustFlags) {
            $env:RUSTFLAGS = $prevRustFlags
        } else {
            Remove-Item Env:RUSTFLAGS -ErrorAction SilentlyContinue
        }
    }

    $StaticLib = Join-Path $VendorDir "target\$rustTarget\release\libtinyasr.a"
    if (-not (Test-Path $StaticLib)) {
        throw "Expected static library not found at: $StaticLib"
    }

    $BuildOutDir = Join-Path $ScriptDir "build\$abi"
    $OutputDir = Join-Path $OutputBaseDir $abi
    New-Item -ItemType Directory -Force -Path $BuildOutDir | Out-Null
    New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null

    $SharedLib = Join-Path $BuildOutDir "libtinyasr_jni.so"
    Write-Host "Linking $SharedLib ($abi)..."

    $linkArgs = @(
        "-shared", "-O3", "-fPIC", "-fvisibility=hidden"
    ) + $extraCFlags + @(
        "-I$IncludeDir",
        $JniSrc,
        $StaticLib
    ) + $extraLdFlags + @(
        "-Wl,--gc-sections",
        "-Wl,--exclude-libs,ALL",
        "-llog", "-lm",
        "-o", $SharedLib
    )

    & $Clang @linkArgs
    if ($LASTEXITCODE -ne 0) {
        throw "clang link ($abi) failed with exit code $LASTEXITCODE"
    }

    & $Strip --strip-unneeded $SharedLib
    if ($LASTEXITCODE -ne 0) {
        throw "llvm-strip ($abi) failed with exit code $LASTEXITCODE"
    }

    $DestLib = Join-Path $OutputDir "libtinyasr_jni.so"
    Copy-Item -Force $SharedLib $DestLib

    $sizeKb = [Math]::Round((Get-Item $DestLib).Length / 1024.0, 1)
    Write-Host "Built $DestLib ($sizeKb KiB)"

    if (Test-Path $ReadElf) {
        Write-Host "Verifying ELF headers and JNI exports ($abi):"
        & $ReadElf -h $DestLib | Select-String "Machine:"
        & $ReadElf -l $DestLib | Select-String "LOAD"
        $symCount = (& $ReadElf --dyn-syms $DestLib | Select-String "Java_com_akshaykadam_pixelboard").Count
        Write-Host "Exported PixelBoard JNI symbols ($abi): $symCount"
        if ($symCount -lt 14) {
            throw "Expected at least 14 JNI symbols for $abi, found $symCount"
        }
    }
}
