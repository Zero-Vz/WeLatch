#!/system/bin/sh
MODDIR=${0%/*}
CONFIG=$MODDIR/config.sh
export PATH=/system/bin:/system/xbin:/vendor/bin:/product/bin:/apex/com.android.runtime/bin:$PATH

echo "Recall Guard status"
"$CONFIG" get
"$CONFIG" status

if [ -e "${MODDIR}/disable" ]; then
  echo "Module is disabled in the root manager."
elif [ -e "${MODDIR}/remove" ]; then
  echo "Module is pending removal."
else
  echo "Module is enabled."
fi

TARGET=$("$CONFIG" target)
[ -n "$TARGET" ] || TARGET=com.tencent.mm
case "$1" in
  restart)
    am force-stop "$TARGET"
    am start -n "$TARGET/com.tencent.mm.ui.LauncherUI" >/dev/null 2>&1
    echo "Restarted $TARGET"
    ;;
  *)
    echo "Open the module WebUI to toggle anti-recall. Optional: action.sh restart"
    ;;
esac
