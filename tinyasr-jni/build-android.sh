#!/usr/bin/env bash
# Builds libtinyasr_jni.so for Android arm64-v8a from vendored tinyasr + tinyasr_jni.c
# with 16KB ELF page alignment for Android 15+ compatibility.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
VENDOR_DIR="$SCRIPT_DIR/vendor/tinyasr"
JNI_SRC="$SCRIPT_DIR/jni/tinyasr_jni.c"
API_LEVEL="${TINYASR_ANDROID_API:-29}"
OUTPUT_DIR="${1:-$REPO_ROOT/pixelboard-patches/patches/src/main/resources/tinyasr/lib/arm64-v8a}"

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
    echo "Error: Android NDK with aarch64-linux-android${API_LEVEL}-clang not found. Set ANDROID_NDK_HOME." >&2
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
CLANG="$TOOLCHAIN_BIN/aarch64-linux-android${API_LEVEL}-clang"
AR="$TOOLCHAIN_BIN/llvm-ar"
STRIP="$TOOLCHAIN_BIN/llvm-strip"
READELF="$TOOLCHAIN_BIN/llvm-readelf"

echo "Using NDK: $NDK_HOME ($HOST_TAG)"
rustup target add aarch64-linux-android >/dev/null 2>&1 || true

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$AR"
export CC_aarch64_linux_android="$CLANG"
export AR_aarch64_linux_android="$AR"

(
    cd "$VENDOR_DIR"
    cargo build --release --target aarch64-linux-android --features c-api
)

STATIC_LIB="$VENDOR_DIR/target/aarch64-linux-android/release/libtinyasr.a"
BUILD_OUT="$SCRIPT_DIR/build/arm64-v8a"
mkdir -p "$BUILD_OUT" "$OUTPUT_DIR"

SHARED_LIB="$BUILD_OUT/libtinyasr_jni.so"
"$CLANG" \
    -shared -O3 -fPIC -fvisibility=hidden \
    -I"$VENDOR_DIR/include" \
    "$JNI_SRC" \
    "$STATIC_LIB" \
    -Wl,-z,max-page-size=16384 \
    -Wl,-z,common-page-size=16384 \
    -Wl,--gc-sections \
    -Wl,--exclude-libs,ALL \
    -llog -lm \
    -o "$SHARED_LIB"

"$STRIP" --strip-unneeded "$SHARED_LIB"
cp "$SHARED_LIB" "$OUTPUT_DIR/libtinyasr_jni.so"
echo "Built $OUTPUT_DIR/libtinyasr_jni.so ($(du -h "$OUTPUT_DIR/libtinyasr_jni.so" | cut -f1))"

if [[ -x "$READELF" ]]; then
    "$READELF" -l "$OUTPUT_DIR/libtinyasr_jni.so" | grep "LOAD" || true
    "$READELF" --dyn-syms "$OUTPUT_DIR/libtinyasr_jni.so" | grep "Java_com_akshaykadam_pixelboard" || true
fi
