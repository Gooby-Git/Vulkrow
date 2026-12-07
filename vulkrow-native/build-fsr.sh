#!/usr/bin/env bash
# Builds libvulkrow_fsr (FSR 3.1 + frame interpolation + optical flow, Vulkan backend, JNI shim) from AMD's MIT SDK v1.1.4 (+ 3.1.6 parity, see fsr/check-shader-delta.sh).
#   ./build-fsr.sh            Linux x64 -> natives/linux-x64/libvulkrow_fsr.so ; Windows x64 too when mingw-w64 is installed
#   ./build-fsr.sh --linux-only | --windows-only | --jobs N
# Needs: git, patch, python3, cmake >= 3.23, ninja, g++, glslangValidator (glslang), a JDK 21 (jni.h), Vulkan headers,
# libvulkan (linking). No GPU, no game, no network after the first fetch. Output natives/ is git-ignored.
# OFFLINE rebuild (no fetch): from vulkrow-native,
#   FFX_SDK_CACHE=<dir with the 1.1.4 SDK> FFX_SDK24_CACHE=<dir with the 2.4.0 SDK> \
#   bwrap --dev-bind / / --unshare-net ./build-fsr.sh
# --unshare-net makes a missing cache fail at once instead of hanging on a git fetch.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
F="$HERE/fsr"; B="${VULKROW_FSR_BUILD:-$HERE/build-fsr}"
WANT_LINUX=1; WANT_WIN=auto; JOBS=$(( $(nproc) / 2 )); [ "$JOBS" -lt 1 ] && JOBS=1
while [ $# -gt 0 ]; do case "$1" in
  --linux-only) WANT_WIN=0;; --windows-only) WANT_LINUX=0; WANT_WIN=1;; --jobs) JOBS="$2"; shift;; *) echo "unknown arg $1" >&2; exit 2;; esac; shift; done
JAVA_HOME="${VULKROW_JAVA_HOME:-/usr/lib/jvm/java-21-openjdk}"
[ -f "$JAVA_HOME/include/jni.h" ] || { echo "build-fsr: no jni.h under $JAVA_HOME (set VULKROW_JAVA_HOME to a JDK 21)" >&2; exit 1; }
for t in git patch python3 cmake ninja g++ glslangValidator; do command -v $t >/dev/null || { echo "build-fsr: missing tool: $t" >&2; exit 1; }; done
mkdir -p "$B"
"$F/fetch-sdk.sh" "$B/sdk-src"
# prove the 3.1.6 shader claim against SDK v2.4.0 (fails the build on any other shader line)
"$F/check-shader-delta.sh" "$B/sdk-src" "$B/sdk24-src"
# the stamp names the generator's hash: headers from an older generator are redone (the old one listed the read-only
# r_counters buffer as a UAV, which left frame interpolation's frame counter unbound)
# the key also covers every input of the compiled SPIR-V (SDK pin + patch + compiler): a reused gen/ cache keyed on the
# generator alone shipped rgba8 rw_luma_history (older shaders) after the patch had moved to rgba16f
GSHA=$( { cat "$F/gen_permutations.py" "$F/fetch-sdk.sh" "$F/patches/ffx-1.1.4-vulkrow.patch"; glslangValidator --version; } | sha256sum | cut -c1-12)
for e in fsr3upscaler frameinterpolation opticalflow; do
  if [ ! -f "$B/gen/$e/.done-$GSHA" ]; then
    rm -f "$B/gen/$e"/.done*
    python3 -I "$F/gen_permutations.py" "$B/sdk-src" "$B/gen/$e" --effect $e --jobs "$JOBS"
    touch "$B/gen/$e/.done-$GSHA"
  fi
done
if [ "$WANT_LINUX" = 1 ]; then
  cmake -S "$F" -B "$B/linux" -G Ninja -DCMAKE_BUILD_TYPE=Release -DVULKROW_SDK_DIR="$B/sdk-src" -DVULKROW_GEN_DIR="$B/gen" \
        -DVULKROW_JNI_INCLUDE="$JAVA_HOME/include;$JAVA_HOME/include/linux" >/dev/null
  ninja -C "$B/linux"
  mkdir -p "$HERE/natives/linux-x64"; strip -o "$HERE/natives/linux-x64/libvulkrow_fsr.so" "$B/linux/libvulkrow_fsr.so"
  echo "build-fsr: $HERE/natives/linux-x64/libvulkrow_fsr.so $(stat -c %s "$HERE/natives/linux-x64/libvulkrow_fsr.so") bytes sha256 $(sha256sum "$HERE/natives/linux-x64/libvulkrow_fsr.so" | cut -c1-16)"
fi
if [ "$WANT_WIN" != 0 ]; then
  if command -v x86_64-w64-mingw32-g++ >/dev/null; then
    VKINC="$B/vkinc"; mkdir -p "$VKINC"; cp -r /usr/include/vulkan /usr/include/vk_video "$VKINC/"   # headers only; never -I/usr/include
    x86_64-w64-mingw32-dlltool -d "$F/shim/vulkan-1.def" -l "$B/libvulkan-1.a"
    cmake -S "$F" -B "$B/windows" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_SYSTEM_NAME=Windows \
          -DCMAKE_C_COMPILER=x86_64-w64-mingw32-gcc -DCMAKE_CXX_COMPILER=x86_64-w64-mingw32-g++ \
          -DVULKROW_SDK_DIR="$B/sdk-src" -DVULKROW_GEN_DIR="$B/gen" -DVULKROW_JNI_INCLUDE="$JAVA_HOME/include" \
          -DVULKROW_VK_INCLUDE="$VKINC" -DVULKROW_VULKAN_IMPORT_LIB="$B/libvulkan-1.a" >/dev/null
    ninja -C "$B/windows"
    mkdir -p "$HERE/natives/windows-x64"; x86_64-w64-mingw32-strip -o "$HERE/natives/windows-x64/vulkrow_fsr.dll" "$B/windows/vulkrow_fsr.dll"
    echo "build-fsr: $HERE/natives/windows-x64/vulkrow_fsr.dll $(stat -c %s "$HERE/natives/windows-x64/vulkrow_fsr.dll") bytes (NOT run: no Windows here)"
  elif [ "$WANT_WIN" = 1 ]; then echo "build-fsr: mingw-w64 missing (x86_64-w64-mingw32-g++)" >&2; exit 1
  else echo "build-fsr: mingw-w64 not installed, skipping the Windows DLL"; fi
fi
