SKIPUNZIP=1

if [ "$BOOTMODE" = true ] && [ -z "$MAGISK_VER_CODE$KSU$APATCH" ]; then
  abort "! Install from Magisk / KernelSU / APatch manager only. Recovery flashing is not supported."
fi
[ "$ARCH" = arm64 ] || abort "! Only arm64-v8a is supported: $ARCH"

ui_print "- Checking WeLatch package"
for entry in module.prop customize.sh uninstall.sh action.sh config.sh \
             payload/antirecall.dex zygisk/arm64-v8a.so libpine.so \
             webroot/index.html webroot/css/app.css \
             webroot/js/kernelsu.js webroot/js/bridge.js webroot/js/app.js
do
  unzip -o "$ZIPFILE" "$entry" -d "$MODPATH" >/dev/null ||
    abort "! Missing module entry: $entry (build the payload and native loader first)"
done

STATE=/data/adb/welatch
mkdir -p "$STATE"
if [ ! -f "$STATE/config" ]; then
  printf 'target=com.tencent.mm\nanti_recall=1\nrecall_style=dim\n' > "$STATE/config"
fi
grep -q '^recall_style=' "$STATE/config" || printf 'recall_style=dim\n' >> "$STATE/config"

TARGET_PKG=$(awk -F= '$1=="target"{print $2}' "$STATE/config")
[ -n "$TARGET_PKG" ] || TARGET_PKG=com.tencent.mm
VERSION_LINE=$(dumpsys package "$TARGET_PKG" 2>/dev/null | grep -m1 versionName)
if [ -n "$VERSION_LINE" ]; then
  case "$VERSION_LINE" in
    *8.0.79*) ui_print "- Target host matches 8.0.79 ($VERSION_LINE)" ;;
    *) ui_print "! Target host is not 8.0.79: $VERSION_LINE" ;;
  esac
fi

set_perm_recursive "$MODPATH/zygisk" 0 0 0755 0644
set_perm "$MODPATH/payload/antirecall.dex" 0 0 0644
set_perm "$MODPATH/libpine.so" 0 0 0644
set_perm "$MODPATH/module.prop" 0 0 0644
for f in config.sh action.sh uninstall.sh; do
  set_perm "$MODPATH/$f" 0 0 0755
done

APP_DIR="/data/data/$TARGET_PKG"
if [ -d "$APP_DIR" ]; then
  RUNTIME="$APP_DIR/files/welatch"
  mkdir -p "$RUNTIME/payload" "$RUNTIME/native"
  OWNER=$(stat -c '%u:%g' "$APP_DIR" 2>/dev/null)

  # Android 10+ refuses System.load() on a writable file ("Attempt to load writable file").
  # Make the destination writable before copying, then lock it to read+execute only (0500).
  chmod 0700 "$RUNTIME/native" 2>/dev/null
  chmod 0600 "$RUNTIME/native/libpine.so" 2>/dev/null || true
  cp -f "$MODPATH/libpine.so" "$RUNTIME/native/libpine.so"
  [ -n "$OWNER" ] && chown "$OWNER" "$RUNTIME/native/libpine.so" 2>/dev/null
  chmod 0500 "$RUNTIME/native/libpine.so" 2>/dev/null

  cp -f "$MODPATH/payload/antirecall.dex" "$RUNTIME/payload/antirecall.dex"
  cp -f "$STATE/config" "$RUNTIME/config"
  [ -n "$OWNER" ] && chown -R "$OWNER" "$RUNTIME" 2>/dev/null
  chmod -R 0700 "$RUNTIME/payload" "$RUNTIME/config" 2>/dev/null
  chmod 0700 "$RUNTIME" 2>/dev/null
  chmod 0500 "$RUNTIME/native/libpine.so" 2>/dev/null
  ui_print "- Runtime payload copied into $RUNTIME"
else
  ui_print "! $TARGET_PKG is not installed; payload will be copied on next install"
fi

ui_print "- Installed. Enable the module in your root manager, open the WebUI, confirm the switch, then fully restart WeChat."
ui_print "- A reboot is required on first install or when the Zygisk native loader changes."
