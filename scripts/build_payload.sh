#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

AAR=$(find src/payload/build/outputs/aar -name 'payload-release.aar' | head -1)
[ -n "$AAR" ] || { echo "payload AAR not found" >&2; exit 1; }

rm -rf build/classes
mkdir -p build/classes

unzip -o -q "$AAR" classes.jar -d build/classes
mv build/classes/classes.jar build/classes/our.jar

CORE_AAR=$(find "$HOME/.gradle/caches/modules-2/files-2.1/top.canyie.pine/core" -name 'core-0.3.0.aar' | head -1)
XPOSED_AAR=$(find "$HOME/.gradle/caches/modules-2/files-2.1/top.canyie.pine/xposed" -name 'xposed-0.2.0.aar' | head -1)
[ -n "$CORE_AAR" ] && [ -n "$XPOSED_AAR" ] || { echo "Pine AARs not found" >&2; exit 1; }

mkdir -p build/classes/core build/classes/xposed
unzip -o -q "$CORE_AAR" classes.jar -d build/classes/core
unzip -o -q "$XPOSED_AAR" classes.jar -d build/classes/xposed

D8_JAR=$(find "$ANDROID_HOME/build-tools/35.0.0" -name 'd8.jar' -type f | head -1)
[ -n "$D8_JAR" ] || { echo "d8.jar not found" >&2; exit 1; }
rm -f payload/classes.dex payload/antirecall.dex
java -cp "$D8_JAR" com.android.tools.r8.D8 \
  --lib "$ANDROID_HOME/platforms/android-35/android.jar" \
  --min-api 27 \
  --output payload \
  build/classes/our.jar \
  build/classes/core/classes.jar \
  build/classes/xposed/classes.jar
mv payload/classes.dex payload/antirecall.dex

unzip -o -q "$CORE_AAR" jni/arm64-v8a/libpine.so -d build/classes/core
cp build/classes/core/jni/arm64-v8a/libpine.so libpine.so

echo "payload/antirecall.dex and libpine.so are ready"
