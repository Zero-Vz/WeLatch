#!/usr/bin/env bash
# Builds WeLatch.apk: a plain Xposed module (no native code, no Zygisk payload).
#
# The previous build produced a flashable ZIP with a Zygisk library that carried its own
# LSPlant + Dobby. That approach cannot work on this device: its libart.so is LTO'd and
# stripped, LSPlant's Init could never finish, and Hook() on a half-initialised engine
# segfaulted the host. The Xposed framework already solves that, so the module is Java only.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
SRC="$ROOT/src/xposed"
OUT="$ROOT/build/apk"

SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}
BT=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)
PLATFORM=$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)
ANDROID_JAR="$PLATFORM/android.jar"
[ -f "$ANDROID_JAR" ] || { echo "android.jar not found under $SDK/platforms" >&2; exit 1; }
[ -x "$BT/aapt2" ] || { echo "aapt2 not found under $BT" >&2; exit 1; }

AAPT2="$BT/aapt2"
D8="$BT/d8"
ZIPALIGN="$BT/zipalign"
APKSIGNER="$BT/apksigner"
[ -x "$D8" ] && [ -x "$ZIPALIGN" ] && [ -x "$APKSIGNER" ] || {
  echo "build-tools incomplete: $BT" >&2; exit 1;
}

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

# Classic rovo89 Xposed API. Aliyun mirrors it; Maven Central no longer hosts this artifact.
XPOSED_JAR="$ROOT/build/xposed-api-82.jar"
if [ ! -f "$XPOSED_JAR" ]; then
  mkdir -p "$(dirname "$XPOSED_JAR")"
  curl -fsSL -o "$XPOSED_JAR" \
    https://maven.aliyun.com/repository/public/de/robv/android/xposed/api/82/api-82.jar
fi
[ -s "$XPOSED_JAR" ] || { echo "xposed api jar is empty" >&2; exit 1; }

echo "== aapt2 compile/link"
"$AAPT2" compile --dir "$SRC/res" -o "$OUT/res.zip"
"$AAPT2" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$SRC/AndroidManifest.xml" \
  --java "$OUT/gen" \
  -A "$SRC/assets" \
  --min-sdk-version 28 \
  --target-sdk-version 35 \
  --auto-add-overlay \
  "$OUT/res.zip"

echo "== javac"
find "$SRC/java" -name '*.java' > "$OUT/sources.txt"
find "$OUT/gen" -name '*.java' >> "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$ANDROID_JAR" \
  -classpath "$XPOSED_JAR" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt" 2>&1 | grep -v 'bootstrap class path\|source value 8\|target value 8\|deprecat' || true
[ -f "$OUT/classes/com/silentguard/welatch/xposed/ModuleMain.class" ] || {
  echo "compile did not produce ModuleMain.class" >&2; exit 1;
}

echo "== d8"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$D8" --release --min-api 28 --lib "$ANDROID_JAR" --output "$OUT/dex" @"$OUT/classes.txt"
[ -f "$OUT/dex/classes.dex" ] || { echo "d8 produced no classes.dex" >&2; exit 1; }

echo "== package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
# xposed_init must survive as a plain file inside assets/ for the framework to read it.
unzip -l "$OUT/unsigned.apk" | grep -q 'assets/xposed_init' || {
  echo "assets/xposed_init missing from the apk" >&2; exit 1;
}

"$ZIPALIGN" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "== sign"
# A fixed key: Android refuses to replace an installed package whose signature changed, and a
# per-build keytool keystore made every update fail with INSTALL_FAILED_UPDATE_INCOMPATIBLE.
# This is a throwaway self-signed key for a personal module, not a distribution identity.
KS="$ROOT/keystore/welatch.p12"
if [ ! -f "$KS" ]; then
  echo "keystore/welatch.p12 missing, generating a one-off key" >&2
  KS="$ROOT/build/welatch.jks"
  keytool -genkeypair -keystore "$KS" -storepass welatch -keypass welatch \
    -alias welatch -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=WeLatch, OU=silentguard, O=silentguard, C=CN" >/dev/null 2>&1
fi
"$APKSIGNER" sign --ks "$KS" --ks-key-alias welatch \
  --ks-pass pass:welatch --key-pass pass:welatch \
  --out "$ROOT/WeLatch.apk" "$OUT/aligned.apk"
"$APKSIGNER" verify --print-certs "$ROOT/WeLatch.apk" | head -5

echo "== verify"
# A module whose xposed meta-data sits outside <application> installs fine and is invisible
# in the manager; aapt2 does not warn. Fail the build instead of shipping that again.
python3 "$ROOT/scripts/verify_apk.py" "$ROOT/WeLatch.apk"

echo "== done: $ROOT/WeLatch.apk ($(stat -c %s "$ROOT/WeLatch.apk") bytes)"
