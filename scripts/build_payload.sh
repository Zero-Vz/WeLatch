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

D8_JAR=$(find "$ANDROID_HOME/build-tools" -name 'd8.jar' -type f | sort | tail -1)
[ -n "$D8_JAR" ] || { echo "d8.jar not found" >&2; exit 1; }

rm -rf build/dexout payload/antirecall.dex
mkdir -p build/dexout
java -cp "$D8_JAR" com.android.tools.r8.D8 \
  --lib "$ANDROID_HOME/platforms/android-35/android.jar" \
  --min-api 27 \
  --output build/dexout \
  build/classes/our.jar
mv build/dexout/classes.dex payload/antirecall.dex

echo "payload/antirecall.dex ready (LSPlant bridge included, no hook-framework AAR)"
