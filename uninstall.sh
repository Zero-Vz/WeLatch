#!/system/bin/sh
STATE=/data/adb/welatch
rm -f "$STATE/config" "$STATE/status.json" "$STATE/loader.log" "$STATE/webui.log" "$STATE/logcat.log"
rmdir "$STATE" 2>/dev/null || true
