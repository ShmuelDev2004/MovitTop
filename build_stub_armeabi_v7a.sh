#!/usr/bin/env bash
# Rebuilds app/src/main/jniLibs/armeabi-v7a/libmovitop_stub.so — a ~1 KB,
# deliberately EMPTY 32-bit ARM shared library.
#
# Why it exists: the MOTIS routing engine (libmotis.so) only exists for
# 64-bit ABIs, but the rest of the app is plain Kotlin and runs fine on
# 32-bit devices. Android refuses to install an APK that ships native
# libraries for some ABIs but none for the device's own ABI
# (INSTALL_FAILED_NO_MATCHING_ABIS), so a 32-bit phone could not install
# an arm64-only APK at all. Packaging this empty armeabi-v7a library makes
# the APK installable there; the app then runs in "limited mode" (map, line
# schedules, stations and manual location work; route search and navigation
# are disabled — see EngineSupport.kt).
#
# The stub is never loaded or executed. It does NOT contain MOTIS.
#
# Requires: clang + ld.lld (any recent LLVM). No Android NDK needed.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
OUT="$ROOT/app/src/main/jniLibs/armeabi-v7a/libmovitop_stub.so"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo '/* Intentionally empty. See build_stub_armeabi_v7a.sh. */' > "$TMP/stub.c"

mkdir -p "$(dirname "$OUT")"
clang --target=armv7a-linux-androideabi21 \
  -nostdlib -shared -fuse-ld=lld \
  -Wl,-soname,libmovitop_stub.so \
  -Wl,--build-id=none \
  -Wl,-z,max-page-size=4096 \
  -s -o "$OUT" "$TMP/stub.c"

echo "Wrote $OUT ($(wc -c < "$OUT") bytes)"
