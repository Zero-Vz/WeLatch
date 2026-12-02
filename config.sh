#!/system/bin/sh
# Everything below reads files under /data/data/<pkg>/files, a 0700 dir owned by the host app.
# A plain adb/terminal shell (uid 2000) cannot even stat it, which used to look exactly like a
# payload that never ran. Re-exec through su instead of reporting "no such file".
if [ "$(id -u 2>/dev/null)" != "0" ] && [ -z "$WELATCH_ELEVATED" ]; then
  if command -v su >/dev/null 2>&1; then
    if WELATCH_ELEVATED=1 su -c "WELATCH_ELEVATED=1 sh '$0' $*" >/tmp/welatch-cfg.$$ 2>&1; then
      cat /tmp/welatch-cfg.$$
      rm -f /tmp/welatch-cfg.$$
      exit 0
    fi
    rm -f /tmp/welatch-cfg.$$
  fi
  echo "! not root and su unavailable - status lives in the host app's private dir" >&2
fi
STATE=/data/adb/welatch
mkdir -p "$STATE"
[ -f "$STATE/config" ] || printf 'target=com.tencent.mm\nanti_recall=1\nrecall_style=dim\n' > "$STATE/config"
# Upgrade existing installs that predate recall_style.
grep -q '^recall_style=' "$STATE/config" || printf 'recall_style=dim\n' >> "$STATE/config"

# The host's private dir is spelled differently depending on the ROM and on which mount
# namespace the caller sees, and [ -d ] on a missing namespace looks identical to a wiped dir.
# Resolve once, and print the probe result when nothing matches.
resolve_runtime() {
  for base in /data/data /data/user/0 /data/user_de/0; do
    if [ -d "$base/$PKG/files/welatch" ]; then echo "$base/$PKG/files/welatch"; return 0; fi
  done
  return 1
}
pkg_name() {
  P=$(awk -F= '$1=="target"{print $2}' "$STATE/config" 2>/dev/null | tr -d ' \r')
  [ -n "$P" ] || P=com.tencent.mm
  echo "$P"
}

sync_host_config() {
  TARGET=$(pkg_name)
  [ -n "$TARGET" ] || return 0
  RT=$(resolve_runtime)
  if [ -z "$RT" ]; then
    for base in /data/data /data/user/0 /data/user_de/0; do
      if [ -d "$base/$TARGET" ]; then RT="$base/$TARGET/files/welatch"; break; fi
    done
  fi
  [ -n "$RT" ] || return 0
  mkdir -p "$RT" 2>/dev/null
  cp -f "$STATE/config" "$RT/config" 2>/dev/null
  OWNER=$(stat -c '%u:%g' "${RT%/files/welatch}" 2>/dev/null)
  [ -n "$OWNER" ] && chown -R "$OWNER" "$RT" 2>/dev/null
  # Only the config and the directory may change mode here. A blanket "chmod -R 0700" made
  # liblsplant.so owner-writable, and the Android linker refuses to load such a library - so
  # toggling the switch in the WebUI used to kill the module on the next WeChat start.
  chmod 0700 "$RT" 2>/dev/null
  chmod 0600 "$RT/config" 2>/dev/null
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
    PKG=$(pkg_name)
    RT=$(resolve_runtime)
    if [ -n "$RT" ] && [ -r "$RT/status.json" ]; then
      cat "$RT/status.json"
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
    TARGET=$(pkg_name)
    [ -n "$TARGET" ] || TARGET=com.tencent.mm
    am force-stop "$TARGET"
    am start -n "$TARGET/com.tencent.mm.ui.LauncherUI"
    ;;
  diag)
    TARGET=$(pkg_name)
    RT=$(resolve_runtime)
    [ -n "$RT" ] || RT="$RT"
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
    cat "$RT/diag.log" 2>/dev/null || echo "(no native diag - loader never reached postAppSpecialize)"
    echo "=== app status.json ==="
    cat "$RT/status.json" 2>/dev/null || echo "(no app status - payload did not execute)"
    echo "=== logcat WeLatch ==="
    logcat -d -s WeLatch 2>/dev/null | tail -60 || echo "(logcat unavailable)"
    echo "=== logcat LSPlant ==="
    logcat -d -s LSPlant 2>/dev/null | tail -40 || echo "(logcat unavailable)"
    echo "=== config ==="
    cat "$STATE/config"
    echo "=== files ==="
    ls -l /data/adb/modules/welatch/payload /data/adb/modules/welatch/zygisk /data/adb/modules/welatch/native 2>/dev/null
    ls -l "$RT" 2>/dev/null
    echo "=== runtime native ==="
    ls -l "$RT/native" 2>/dev/null
    ;;
  brief)
    PKG=$(pkg_name)
    echo "uid=$(id -u 2>/dev/null) target=$PKG"
    RT=$(resolve_runtime)
    if [ -z "$RT" ]; then
      echo "(no files/welatch under /data/data, /data/user/0, /data/user_de/0 for $PKG)"
      for base in /data/data /data/user/0 /data/user_de/0; do
        echo "  probe $base/$PKG: $(ls -ld "$base/$PKG" 2>&1 | head -1)"
      done
      exit 0
    fi
    echo "runtime=$RT"
    echo "=== deploy stamp ==="
    cat "$RT/deployed.txt" 2>/dev/null || cat "$RT/installed.txt" 2>/dev/null \
      || echo "(missing - runtime was not deployed by 0.8.0)"
    echo "=== loader stages ==="
    cat "$RT/stage.txt" 2>/dev/null || echo "(no stage.txt - loader never reached the payload)"
    echo "=== status ==="
    if [ -r "$RT/status.json" ]; then
      cat "$RT/status.json"
    else
      echo "(not written yet - the host has not started since the last deploy)"
    fi
    for f in "$RT"/status-*.json; do
      [ -f "$f" ] || continue
      echo "--- $(basename "$f")"
      cat "$f"
    done
    echo "=== key loader lines ==="
    if [ -r "$RT/diag.log" ]; then
      FOUND=$(grep -E '^(build=|postAppSpecialize|load_payload: (dlopen|DEX|FAIL|lsplant|payload)|init_lsplant: (OK|FAILED|aborting)|nativeHook|inline_hooker|register_bridge|resolve_fuzzy)' "$RT/diag.log" | tail -20)
      [ -n "$FOUND" ] && echo "$FOUND" || echo "(diag.log has no loader milestones)"
    else
      echo "(no diag.log - the loader has not run in this process yet)"
    fi
    ;;

  *)
    echo "usage: $0 {get|set 0|1|style dim|icon|text|status|brief|target|restart|diag}" >&2
    exit 64
    ;;
esac
