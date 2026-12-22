#!/usr/bin/env bash
# Rebuild the native P1 root helper and copy it into the app assets.
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)}"
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi23-clang"

[ -x "$CC" ] || { echo "NDK clang not found: $CC" >&2; exit 1; }

"$CC" -shared -fPIC -Os -s -Wall -Wextra -o libsmprintroot.so smprintroot.c
mkdir -p ../app/src/main/assets
cp libsmprintroot.so ../app/src/main/assets/libsmprintroot.so
echo "Built $(pwd)/libsmprintroot.so ($(stat -c%s libsmprintroot.so) bytes)"
