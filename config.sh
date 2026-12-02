#!/system/bin/sh
STATE=/data/adb/welatch
mkdir -p "$STATE"
[ -f "$STATE/config" ] || printf 'target=com.tencent.mm\nanti_recall=1\nrecall_style=dim\n' > "$STATE/config"
# Upgrade existing installs that predate recall_style.
grep -q '^recall_style=' "$STATE/config" || printf 'recall_style=dim\n' >> "$STATE/config"

sync_host_config() {
  TARGET=$(awk -F= '$1=="target"{print $2}' "$STATE/config")
  [ -n "$TARGET" ] || return 0
  [ -d "/data/data/$TARGET" ] || return 0
  mkdir -p "/data/data/$TARGET/files/welatch"
  cp "$STATE/config" "/data/data/$TARGET/files/welatch/config"
  chown -R "$(stat -c '%u:%g' "/data/data/$TARGET" 2>/dev/null || echo 0)" "/data/data/$TARGET/files/welatch" 2>/dev/null || true
  chmod -R 0700 "/data/data/$TARGET/files/welatch" 2>/dev/null || true
}

case "$1" in
  get)
    grep -E '^(target|anti_recall|recall_style)=' "$STATE/config"
    ;;
  set)
    case "$2" in
      0|1) ;;
      *) echo "usage: $0 set 0|1" >&2; exit 2 ;;
    esac
    awk -F= -v OFS='=' -v v="$2" '$1=="anti_recall"{$2=v}1' "$STATE/config" > "$STATE/config.tmp" &&
      mv -f "$STATE/config.tmp" "$STATE/config"
    sync_host_config
    ;;
  style)
    case "$2" in
      dim|icon|text) ;;
      *) echo "usage: $0 style dim|icon|text" >&2; exit 2 ;;
    esac
    awk -F= -v OFS='=' -v v="$2" '$1=="recall_style"{$2=v}1' "$STATE/config" > "$STATE/config.tmp" &&
      mv -f "$STATE/config.tmp" "$STATE/config"
    sync_host_config
    ;;
  status)
    TARGET=$(awk -F= '$1=="target"{print $2}' "$STATE/config")
    APP_STATUS="/data/data/$TARGET/files/welatch/status.json"
    if [ -r "$APP_STATUS" ]; then
      cat "$APP_STATUS"
    elif [ -r "$STATE/status.json" ]; then
      cat "$STATE/status.json"
    else
      printf '{"hooked":false,"reason":"payload not loaded yet"}\n'
    fi
    ;;
  target)
    awk -F= '$1=="target"{print $2}' "$STATE/config"
    ;;
  restart)
    # Android toybox xargs has no -I, so do this in shell directly.
    TARGET=$(awk -F= '$1=="target"{print $2}' "$STATE/config")
    [ -n "$TARGET" ] || TARGET=com.tencent.mm
    am force-stop "$TARGET"
    am start -n "$TARGET/com.tencent.mm.ui.LauncherUI"
    ;;
  diag)
    TARGET=$(awk -F= '$1=="target"{print $2}' "$STATE/config")
    echo "=== module state ==="
    if [ -f /data/adb/modules/welatch/disable ]; then echo "DISABLED (disable flag present)"; fi
    if [ -f /data/adb/modules/welatch/remove ]; then echo "PENDING REMOVE (remove flag present)"; fi
    if [ -d /data/adb/modules_update/welatch ]; then echo "STAGED IN modules_update - reboot required"; fi
    echo "installed: $(grep -E '^version=' /data/adb/modules/welatch/module.prop 2>/dev/null)"
    echo "sdk: $(getprop ro.build.version.sdk) abi: $(getprop ro.product.cpu.abi)"
    # A loader changed after the last boot is not active yet: Zygisk maps module .so once.
    SO_MTIME=$(stat -c '%Y' /data/adb/modules/welatch/zygisk/arm64-v8a.so 2>/dev/null)
    UP_SEC=$(awk '{print int($1)}' /proc/uptime 2>/dev/null)
    NOW=$(date +%s 2>/dev/null)
    if [ -n "$SO_MTIME" ] && [ -n "$UP_SEC" ] && [ -n "$NOW" ]; then
      BOOTED=$((NOW - UP_SEC))
      if [ "$SO_MTIME" -gt "$BOOTED" ]; then
        echo "NOTE: zygisk .so on disk is newer than the current boot (only a native change needs a reboot)"
      else
        echo "loader .so is older than the current boot (active)"
      fi
    fi
    echo "=== host process ==="
    if pidof "$TARGET" >/dev/null 2>&1; then
      echo "running pids: $(pidof "$TARGET")"
    else
      echo "(WeChat not running - start it, then refresh to see loader output)"
    fi
    echo "=== loader.log (zygote stage) ==="
    cat "$STATE/loader.log" 2>/dev/null || echo "(empty - Zygisk never loaded the module)"
    echo "=== native diag.log ==="
    cat "/data/data/$TARGET/files/welatch/diag.log" 2>/dev/null || echo "(no native diag - loader never reached postAppSpecialize)"
    echo "=== app status.json ==="
    cat "/data/data/$TARGET/files/welatch/status.json" 2>/dev/null || echo "(no app status - payload did not execute)"
    echo "=== logcat WeLatch ==="
    logcat -d -s WeLatch 2>/dev/null | tail -60 || echo "(logcat unavailable)"
    echo "=== logcat LSPlant ==="
    logcat -d -s LSPlant 2>/dev/null | tail -40 || echo "(logcat unavailable)"
    echo "=== config ==="
    cat "$STATE/config"
    echo "=== files ==="
    ls -l /data/adb/modules/welatch/payload /data/adb/modules/welatch/zygisk /data/adb/modules/welatch/native 2>/dev/null
    ls -l "/data/data/$TARGET/files/welatch" 2>/dev/null
    echo "=== runtime native ==="
    ls -l "/data/data/$TARGET/files/welatch/native" 2>/dev/null
    ;;
  brief)
    TARGET=$(awk -F= '$1=="target"{print $2}' "$STATE/config")
    [ -n "$TARGET" ] || TARGET=com.tencent.mm
    echo "=== status ==="
    cat "/data/data/$TARGET/files/welatch/status.json" 2>/dev/null || echo "(no status.json)"
    echo "=== key loader lines ==="
    grep -E '^(build=|postAppSpecialize|load_payload: (dlopen|DEX|FAIL|lsplant)|init_lsplant: (OK|FAILED|aborting)|nativeHook|inline_hooker|register_bridge|resolve_fuzzy)' \
      "/data/data/$TARGET/files/welatch/diag.log" 2>/dev/null | tail -20 ||
      echo "(no diag.log)"
    ;;
  *)
    echo "usage: $0 {get|set 0|1|style dim|icon|text|status|brief|target|restart|diag}" >&2
    exit 64
    ;;
esac
