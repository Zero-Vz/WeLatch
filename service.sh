#!/system/bin/sh
# Re-deploy the host-side runtime on every boot.
#
# The loader no longer needs the DEX (it is compiled into the .so), but liblsplant.so and the
# config still have to live where the host app can read them: /data/data/<pkg>/files/welatch.
# Storage cleaners and WeChat's own cleanup empty that directory, and until now the only writer
# was customize.sh at install time - so a wiped directory silently disabled the module until
# the next reinstall. Restoring it at boot, with a log, removes that whole failure class.
MODDIR=${0%/*}
STATE=/data/adb/welatch
LOG="$STATE/deploy.log"

mkdir -p "$STATE" 2>/dev/null
: > "$LOG" 2>/dev/null

PKG=com.tencent.mm
CFG_PKG=$(awk -F= '$1=="target"{print $2}' "$STATE/config" 2>/dev/null | tr -d ' \r')
[ -n "$CFG_PKG" ] && PKG=$CFG_PKG

APP=""
for cand in "/data/data/$PKG" "/data/user/0/$PKG" "/data/user_de/0/$PKG"; do
  if [ -d "$cand" ]; then APP=$cand; break; fi
done
if [ -z "$APP" ]; then
  echo "no data dir for $PKG (tried /data/data, /data/user/0, /data/user_de/0)" >> "$LOG"
  chmod 0666 "$LOG" 2>/dev/null
  exit 0
fi

RT="$APP/files/welatch"
mkdir -p "$RT/native" 2>>"$LOG" || echo "mkdir $RT failed" >> "$LOG"

if [ -f "$MODDIR/native/liblsplant.so" ]; then
  cp -f "$MODDIR/native/liblsplant.so" "$RT/native/liblsplant.so" 2>>"$LOG"
else
  echo "module liblsplant.so missing" >> "$LOG"
fi
[ -f "$STATE/config" ] && cp -f "$STATE/config" "$RT/config" 2>>"$LOG"

OWNER=$(stat -c '%u:%g' "$APP" 2>/dev/null)
[ -n "$OWNER" ] && chown -R "$OWNER" "$RT" 2>/dev/null
chmod 0700 "$RT" 2>/dev/null
chmod 0500 "$RT/native/liblsplant.so" 2>/dev/null
chmod 0600 "$RT/config" 2>/dev/null

VERSION=$(awk -F= '$1=="version"{print $2}' "$MODDIR/module.prop" 2>/dev/null | tr -d '\r')
printf 'version=%s\ndeployed_at=%s\napp=%s\n' "$VERSION" "$(date '+%F %T' 2>/dev/null)" "$APP" \
  > "$RT/deployed.txt" 2>/dev/null
[ -n "$OWNER" ] && chown "$OWNER" "$RT/deployed.txt" 2>/dev/null
chmod 0600 "$RT/deployed.txt" 2>/dev/null

echo "$(date '+%F %T' 2>/dev/null) deploy ok: $RT (lsplant=$([ -f "$RT/native/liblsplant.so" ] && echo yes || echo no))" >> "$LOG"
chmod 0666 "$LOG" 2>/dev/null
