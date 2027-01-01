#!/usr/bin/env bash
# Builds libtinyasr_jni.so for Android arm64-v8a (16KB ELF page aligned) and
# armeabi-v7a (ARMv7 NEON) from vendored tinyasr + tinyasr_jni.c.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
VENDOR_DIR="$SCRIPT_DIR/vendor/tinyasr"
JNI_SRC="$SCRIPT_DIR/jni/tinyasr_jni.c"
API_LEVEL="${TINYASR_ANDROID_API:-29}"
OUTPUT_BASE_DIR="${1:-$REPO_ROOT/pixelboard-patches/patches/src/main/resources/tinyasr/lib}"
ABIS="${TINYASR_ABIS:-arm64-v8a armeabi-v7a}"

resolve_ndk() {
    if [[ -n "${ANDROID_NDK_HOME:-}" && -d "$ANDROID_NDK_HOME" ]]; then
        echo "$ANDROID_NDK_HOME"
        return 0
    fi
    if [[ -n "${ANDROID_NDK_ROOT:-}" && -d "$ANDROID_NDK_ROOT" ]]; then
        echo "$ANDROID_NDK_ROOT"
        return 0
    fi
    for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk"; do
        if [[ -n "$sdk" && -d "$sdk/ndk" ]]; then
            for candidate in $(ls -1d "$sdk/ndk/"* 2>/dev/null | sort -r); do
                if find "$candidate/toolchains/llvm/prebuilt" -maxdepth 3 -name "aarch64-linux-android${API_LEVEL}-clang" 2>/dev/null | grep -q .; then
                    echo "$candidate"
                    return 0
                fi
            done
        fi
    done
    return 1
}

NDK_HOME="$(resolve_ndk)" || {
    echo "Error: Android NDK with API ${API_LEVEL} clang not found. Set ANDROID_NDK_HOME." >&2
    exit 1
}

HOST_TAG=""
for tag in linux-x86_64 darwin-x86_64 darwin-arm64; do
    if [[ -d "$NDK_HOME/toolchains/llvm/prebuilt/$tag/bin" ]]; then
        HOST_TAG="$tag"
        break
    fi
done
if [[ -z "$HOST_TAG" ]]; then
    echo "Error: Unsupported NDK host prebuilt directory in $NDK_HOME" >&2
    exit 1
fi

TOOLCHAIN_BIN="$NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
AR="$TOOLCHAIN_BIN/llvm-ar"
STRIP="$TOOLCHAIN_BIN/llvm-strip"
READELF="$TOOLCHAIN_BIN/llvm-readelf"

echo "Using NDK: $NDK_HOME ($HOST_TAG)"

for ABI in $ABIS; do
    if [[ "$ABI" == "arm64-v8a" ]]; then
        RUST_TARGET="aarch64-linux-android"
        CLANG="$TOOLCHAIN_BIN/aarch64-linux-android${API_LEVEL}-clang"
        EXTRA_CFLAGS=()
        EXTRA_LDFLAGS=("-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
        RUST_TARGET_FLAGS=""
        export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"
        export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$AR"
        export CC_aarch64_linux_android="$CLANG"
        export AR_aarch64_linux_android="$AR"
    elif [[ "$ABI" == "armeabi-v7a" ]]; then
        RUST_TARGET="armv7-linux-androideabi"
        CLANG="$TOOLCHAIN_BIN/armv7a-linux-androideabi${API_LEVEL}-clang"
        EXTRA_CFLAGS=("-march=armv7-a" "-mfpu=neon" "-mfloat-abi=softfp")
        EXTRA_LDFLAGS=("-Wl,-z,max-page-size=4096")
        RUST_TARGET_FLAGS="-C target-feature=+neon"
        export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$CLANG"
        export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_AR="$AR"
        export CC_armv7_linux_androideabi="$CLANG"
        export AR_armv7_linux_androideabi="$AR"
    else
        echo "Unsupported ABI: $ABI" >&2
        exit 1
    fi

    echo "=== Building tinyasr for $ABI ($RUST_TARGET) ==="
    rustup target add "$RUST_TARGET" >/dev/null 2>&1 || true

    (
        cd "$VENDOR_DIR"
        if [[ -n "$RUST_TARGET_FLAGS" ]]; then
            RUSTFLAGS="$RUST_TARGET_FLAGS" cargo build --release --target "$RUST_TARGET" --features c-api
        else
            cargo build --release --target "$RUST_TARGET" --features c-api
        fi
    )

    STATIC_LIB="$VENDOR_DIR/target/$RUST_TARGET/release/libtinyasr.a"
    BUILD_OUT="$SCRIPT_DIR/build/$ABI"
    OUTPUT_DIR="$OUTPUT_BASE_DIR/$ABI"
    mkdir -p "$BUILD_OUT" "$OUTPUT_DIR"

    SHARED_LIB="$BUILD_OUT/libtinyasr_jni.so"
    "$CLANG" \
        -shared -O3 -fPIC -fvisibility=hidden \
        "${EXTRA_CFLAGS[@]}" \
        -I"$VENDOR_DIR/include" \
        "$JNI_SRC" \
        "$STATIC_LIB" \
        "${EXTRA_LDFLAGS[@]}" \
        -Wl,--gc-sections \
        -Wl,--exclude-libs,ALL \
        -llog -lm \
        -o "$SHARED_LIB"

    "$STRIP" --strip-unneeded "$SHARED_LIB"
    cp "$SHARED_LIB" "$OUTPUT_DIR/libtinyasr_jni.so"
    echo "Built $OUTPUT_DIR/libtinyasr_jni.so ($(du -h "$OUTPUT_DIR/libtinyasr_jni.so" | cut -f1))"

    if [[ -x "$READELF" ]]; then
        "$READELF" -h "$OUTPUT_DIR/libtinyasr_jni.so" | grep "Machine:" || true
        "$READELF" -l "$OUTPUT_DIR/libtinyasr_jni.so" | grep "LOAD" || true
        SYM_COUNT=$("$READELF" --dyn-syms "$OUTPUT_DIR/libtinyasr_jni.so" | grep -c "Java_com_akshaykadam_pixelboard" || true)
        echo "Exported PixelBoard JNI symbols ($ABI): $SYM_COUNT"
        if [[ "$SYM_COUNT" -lt 14 ]]; then
            echo "Error: expected at least 14 JNI symbols for $ABI, found $SYM_COUNT" >&2
            exit 1
        fi
    fi
done
