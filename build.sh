#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")" && pwd)
cd "$ROOT"

echo "Recall Guard build"
echo "GitHub Actions (.github/workflows/build.yml) performs the full build and uploads RecallGuard.zip."
echo "Local build requires JDK 17, Android SDK 35, Android NDK, CMake and Gradle."
echo
echo "  gradle :payload:assembleRelease --no-daemon"
echo "  scripts/build_payload.sh"
echo "  cmake -S src/native -B build/native -DCMAKE_TOOLCHAIN_FILE=\"\$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake\" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-27"
echo "  cmake --build build/native --parallel 2"
echo "  cp build/native/librecall_guard_zygisk.so zygisk/arm64-v8a.so"
echo "  zip -r RecallGuard.zip module.prop customize.sh uninstall.sh action.sh config.sh payload libpine.so zygisk webroot"
