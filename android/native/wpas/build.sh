#!/usr/bin/env bash
# Cross-build Morse Micro's hostap wpa_supplicant (BSD license) with OpenSSL for Android: arm64 (default) or, with
# ABI=armeabi-v7a, for the phones that only run 32-bit apps (some older Android 9 devices).
#
# wpa_supplicant owns SAE, AMPE and the 802.11s peer-link state machine; halow-core supplies the
# "mac80211 side" through the custom `halow` driver backend (driver_halow.c) over a local socket.
# The resulting PIE executable is packaged as a native library so Android lets the app exec it.
#
# Usage: [ABI=arm64-v8a|armeabi-v7a] build.sh [fetch|openssl|wpas|all]   (default: all)
# Env:   ANDROID_NDK_HOME (default $ANDROID_HOME/ndk/23.2.8568313), BUILD_DIR, OUT_DIR, ABI
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
# Pins. hostap matches the morse_driver / firmware release used by halow-core.
HOSTAP_URL=https://github.com/MorseMicro/hostap.git
HOSTAP_TAG=mm8108-2.2.3
OPENSSL_URL=https://github.com/openssl/openssl.git
OPENSSL_TAG=openssl-3.5.9 # 3.5 is an LTS line
API=26                    # = app minSdk

BUILD="${BUILD_DIR:-$HERE/.build}"
# Which CPU: the OpenSSL target, the compiler triple, and a suffix that keeps each ABI's OpenSSL build apart
ABI="${ABI:-arm64-v8a}"
case "$ABI" in
  arm64-v8a) OSSL_TARGET=android-arm64; TRIPLE=aarch64-linux-android; SUFFIX="" ;;
  armeabi-v7a) OSSL_TARGET=android-arm; TRIPLE=armv7a-linux-androideabi; SUFFIX="-armv7" ;;
  *) echo "unknown ABI '$ABI' (arm64-v8a or armeabi-v7a)" >&2; exit 2 ;;
esac
OSSL_SRC="$BUILD/openssl-src$SUFFIX"
OSSL_OUT="$BUILD/openssl$SUFFIX"
OUT="${OUT_DIR:-$HERE/../../src/main/jniLibs/$ABI}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Library/Android/sdk}/ndk/23.2.8568313}"
case "$(uname -s)" in
  Darwin) HOST_TAG=darwin-x86_64 ;;
  Linux) HOST_TAG=linux-x86_64 ;;
  *) echo "unsupported host" >&2; exit 1 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
[ -d "$TOOLCHAIN" ] || { echo "NDK toolchain not found at $TOOLCHAIN (set ANDROID_NDK_HOME)" >&2; exit 1; }
export PATH="$TOOLCHAIN/bin:$PATH"
export ANDROID_NDK_ROOT="$NDK" ANDROID_NDK_HOME="$NDK"
JOBS="$( (sysctl -n hw.ncpu 2>/dev/null || nproc) )"

fetch() {
  mkdir -p "$BUILD"
  if [ ! -d "$BUILD/hostap/.git" ]; then
    git clone --quiet --depth 1 --branch "$HOSTAP_TAG" "$HOSTAP_URL" "$BUILD/hostap"
  fi
  if [ ! -d "$OSSL_SRC/.git" ]; then
    if [ -n "$SUFFIX" ] && [ -d "$BUILD/openssl-src/.git" ]; then
      # OpenSSL builds in its source tree: a second ABI gets its own clean copy of the first one's checkout
      git clone --quiet "$BUILD/openssl-src" "$OSSL_SRC"
    else
      git clone --quiet --depth 1 --branch "$OPENSSL_TAG" "$OPENSSL_URL" "$OSSL_SRC"
    fi
  fi
  # Our patch set (idempotent): driver registration, plus the l2_packet stub keeping the radio's own address.
  # Then the driver source itself.
  for p in "$HERE"/patches/*.patch; do
    if ! git -C "$BUILD/hostap" apply --check -R "$p" 2>/dev/null; then
      git -C "$BUILD/hostap" apply "$p"
    fi
  done
  cp "$HERE/driver_halow.c" "$BUILD/hostap/src/drivers/driver_halow.c"
}

build_openssl() {
  [ -f "$OSSL_OUT/lib/libcrypto.a" ] && return 0
  ( cd "$OSSL_SRC"
    ./Configure "$OSSL_TARGET" -D__ANDROID_API__=$API \
      no-shared no-tests no-apps no-docs no-engine no-dso no-comp no-ssl3 no-legacy \
      --prefix="$OSSL_OUT" --libdir=lib
    make -j"$JOBS" build_libs
    make install_dev )
}

build_wpas() {
  local src="$BUILD/hostap/wpa_supplicant"
  cp "$HERE/wpa_supplicant.config" "$src/.config"
  ( cd "$src"
    make clean >/dev/null 2>&1 || true
    # The Morse fork names its binaries wpa_supplicant_s1g / wpa_cli_s1g, and its Makefile adds
    # -Werror through EXTRA_CFLAGS; setting EXTRA_CFLAGS on the command line replaces that.
    CC="${TRIPLE}${API}-clang" \
    CFLAGS="-O2 -fPIE -I$OSSL_OUT/include" \
    LDFLAGS="-pie" \
    LIBS="-L$OSSL_OUT/lib -lssl -lcrypto -llog" \
    LIBS_c="" LIBS_p="" \
    make -j"$JOBS" EXTRA_CFLAGS="-Wno-error -Wno-unused-parameter" wpa_supplicant_s1g )
  mkdir -p "$OUT"
  # Named lib*.so so the package manager extracts it to nativeLibraryDir, where exec is allowed.
  cp "$src/wpa_supplicant_s1g" "$OUT/libwpas_halow.so"
  "$TOOLCHAIN/bin/llvm-strip" "$OUT/libwpas_halow.so"
  ls -l "$OUT/libwpas_halow.so"
}

case "${1:-all}" in
  fetch) fetch ;;
  openssl) fetch; build_openssl ;;
  wpas) fetch; build_wpas ;;
  all) fetch; build_openssl; build_wpas ;;
  *) echo "usage: $0 [fetch|openssl|wpas|all]" >&2; exit 2 ;;
esac
