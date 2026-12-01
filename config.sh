#!/system/bin/sh
STATE=/data/adb/welatch
mkdir -p "$STATE"
[ -f "$STATE/config" ] || printf 'target=com.tencent.mm\nanti_recall=1\n' > "$STATE/config"

case "$1" in
  get)
    grep -E '^(target|anti_recall)=' "$STATE/config"
    ;;
  set)
    case "$2" in
      0|1) ;;
      *) echo "usage: $0 set 0|1" >&2; exit 2 ;;
    esac
    awk -F= -v OFS='=' -v v="$2" '$1=="anti_recall"{$2=v}1' "$STATE/config" > "$STATE/config.tmp" &&
      mv -f "$STATE/config.tmp" "$STATE/config"
    TARGET=$(awk -F= '$1=="target"{print $2}' "$STATE/config")
    if [ -n "$TARGET" ] && [ -d "/data/data/$TARGET" ]; then
      mkdir -p "/data/data/$TARGET/files/welatch"
      awk -F= -v OFS='=' -v v="$2" '$1=="anti_recall"{$2=v}1' \
        "/data/data/$TARGET/files/welatch/config" > "/data/data/$TARGET/files/welatch/config.tmp" 2>/dev/null ||
        printf 'target=%s\nanti_recall=%s\n' "$TARGET" "$2" > "/data/data/$TARGET/files/welatch/config.tmp"
      mv -f "/data/data/$TARGET/files/welatch/config.tmp" "/data/data/$TARGET/files/welatch/config"
      chown -R "$(stat -c '%u:%g' "/data/data/$TARGET" 2>/dev/null || echo 0)" "/data/data/$TARGET/files/welatch" 2>/dev/null || true
      chmod -R 0700 "/data/data/$TARGET/files/welatch" 2>/dev/null || true
    fi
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
    echo "=== native diag.log ==="
    cat "/data/data/$TARGET/files/welatch/diag.log" 2>/dev/null || echo "(no native diag - Zygisk loader did not run)"
    echo "=== app status.json ==="
    cat "/data/data/$TARGET/files/welatch/status.json" 2>/dev/null || echo "(no app status - payload did not execute)"
    echo "=== logcat WeLatch ==="
    logcat -d -t 120 -s WeLatch 2>/dev/null || echo "(logcat unavailable)"
    echo "=== config ==="
    cat "$STATE/config"
    echo "=== files ==="
    ls -l /data/adb/modules/welatch/payload /data/adb/modules/welatch/zygisk 2>/dev/null
    ls -l "/data/data/$TARGET/files/welatch" 2>/dev/null
    ;;
  *)
    echo "usage: $0 {get|set 0|1|status|target|restart|diag}" >&2
    exit 64
    ;;
esac
