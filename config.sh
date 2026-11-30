#!/system/bin/sh
STATE=/data/adb/recall_guard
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
      mkdir -p "/data/data/$TARGET/files/recall_guard"
      awk -F= -v OFS='=' -v v="$2" '$1=="anti_recall"{$2=v}1' \
        "/data/data/$TARGET/files/recall_guard/config" > "/data/data/$TARGET/files/recall_guard/config.tmp" 2>/dev/null ||
        printf 'target=%s\nanti_recall=%s\n' "$TARGET" "$2" > "/data/data/$TARGET/files/recall_guard/config.tmp"
      mv -f "/data/data/$TARGET/files/recall_guard/config.tmp" "/data/data/$TARGET/files/recall_guard/config"
      chown -R "$(stat -c '%u:%g' "/data/data/$TARGET" 2>/dev/null || echo 0)" "/data/data/$TARGET/files/recall_guard" 2>/dev/null || true
      chmod -R 0700 "/data/data/$TARGET/files/recall_guard" 2>/dev/null || true
    fi
    ;;
  status)
    if [ -r "$STATE/status.json" ]; then
      cat "$STATE/status.json"
    else
      TARGET=$(awk -F= '$1=="target"{print $2}' "$STATE/config")
      APP_STATUS="/data/data/$TARGET/files/recall_guard/status.json"
      if [ -n "$TARGET" ] && [ -r "$APP_STATUS" ]; then
        cat "$APP_STATUS"
      else
        printf '{"hooked":false,"reason":"payload not loaded yet"}\n'
      fi
    fi
    ;;
  target)
    awk -F= '$1=="target"{print $2}' "$STATE/config"
    ;;
  *)
    echo "usage: $0 {get|set 0|1|status|target}" >&2
    exit 64
    ;;
esac
