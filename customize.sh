SKIPUNZIP=1

if [ "$BOOTMODE" = true ] && [ -z "$MAGISK_VER_CODE$KSU$APATCH" ]; then
  abort "! Install from Magisk / KernelSU / APatch manager only. Recovery flashing is not supported."
fi
[ "$ARCH" = arm64 ] || abort "! Only arm64-v8a is supported: $ARCH"

ui_print "- Checking WeLatch package"
for entry in module.prop customize.sh uninstall.sh action.sh config.sh \
             payload/antirecall.dex zygisk/arm64-v8a.so native/liblsplant.so \
             webroot/index.html webroot/css/app.css \
             webroot/js/kernelsu.js webroot/js/bridge.js webroot/js/app.js
do
  unzip -o "$ZIPFILE" "$entry" -d "$MODPATH" >/dev/null ||
    abort "! Missing module entry: $entry (build the payload and native loader first)"
done

STATE=/data/adb/welatch
mkdir -p "$STATE"
chmod 0771 "$STATE" 2>/dev/null
# Fresh loader breadcrumb so stale logs can never be mistaken for a current run.
rm -f "$STATE/loader.log" 2>/dev/null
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
set_perm_recursive "$MODPATH/native" 0 0 0755 0644
set_perm "$MODPATH/payload/antirecall.dex" 0 0 0644
set_perm "$MODPATH/module.prop" 0 0 0644
for f in config.sh action.sh uninstall.sh; do
  set_perm "$MODPATH/$f" 0 0 0755
done

# LSPlant stays in the module's read-only directory: System.load() refuses writable files,
# and the module mount is never writable by the host app.
ui_print "- LSPlant native library kept at $MODPATH/native/liblsplant.so"

# The DEX is copied into the host app's private dir; InMemoryDexClassLoader reads it from memory,
# so its file permissions are not restricted by the dlopen writable-file check.
APP_DIR="/data/data/$TARGET_PKG"
if [ -d "$APP_DIR" ]; then
  RUNTIME="$APP_DIR/files/welatch"
  mkdir -p "$RUNTIME/payload" "$RUNTIME/native"
  OWNER=$(stat -c '%u:%g' "$APP_DIR" 2>/dev/null)
  cp -f "$MODPATH/payload/antirecall.dex" "$RUNTIME/payload/antirecall.dex"
  cp -f "$STATE/config" "$RUNTIME/config"
  # liblsplant.so must be loadable from the app's SELinux domain; /data/adb is normally
  # unreadable there, so keep an app-private copy as the primary path.
  cp -f "$MODPATH/native/liblsplant.so" "$RUNTIME/native/liblsplant.so"
  # Drop leftovers from the retired Pine engine so diagnostics stay unambiguous.
  rm -f "$RUNTIME/native/libpine.so" 2>/dev/null
  rm -f "$RUNTIME/diag.log" 2>/dev/null
  # Stamp the install: without it there is no way to tell "the host never restarted since the
  # install" apart from "the payload ran and failed".
  VER=$(awk -F= '$1=="version"{print $2}' "$MODPATH/module.prop")
  printf 'version=%s\ninstalled_at=%s\n' "$VER" "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null)" \
    > "$RUNTIME/installed.txt"
  [ -n "$OWNER" ] && chown -R "$OWNER" "$RUNTIME" 2>/dev/null
  chmod -R 0700 "$RUNTIME" 2>/dev/null
  # Owner-writable shared objects are rejected by the Android linker, so strip the
  # write bit from the native library even though the directory stays 0700.
  chmod 0500 "$RUNTIME/native/liblsplant.so" 2>/dev/null
  chmod 0600 "$RUNTIME/payload/antirecall.dex" "$RUNTIME/config" 2>/dev/null
  ui_print "- Runtime payload copied into $RUNTIME"
else
  ui_print "! $TARGET_PKG is not installed; payload will be copied on next install"
fi

ui_print "- Installed. Enable the module, open the WebUI, confirm the switch, then fully restart WeChat."
ui_print "- A device reboot is required on first install (or whenever the Zygisk loader changes)."
