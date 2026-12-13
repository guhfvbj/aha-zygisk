#!/system/bin/sh
# SukiSU Ultra / KernelSU / APatch / Magisk Action Button script
MODDIR="${0%/*}"
MOD_ID="protohub_zygisk"
ACTIVE_DIR="/data/adb/modules/$MOD_ID"
UPDATE_DIR="/data/adb/modules_update/$MOD_ID"

case "$(uname -m)" in
  aarch64|arm64) ABI_NAME="arm64-v8a" ;;
  armv7*|armv8l|arm) ABI_NAME="armeabi-v7a" ;;
  *) ABI_NAME="arm64-v8a" ;;
esac

echo "=== ProtoHub Runtime Container (Zygisk) ==="

if [ -f "$MODDIR/module.prop" ]; then
  VER=$(grep '^version=' "$MODDIR/module.prop" | head -n 1 | cut -d= -f2-)
  echo "Module: $VER ($MODDIR)"
fi

if [ -f "/data/adb/modules/zygisksu/module.prop" ]; then
  ZN_VER=$(grep '^version=' /data/adb/modules/zygisksu/module.prop | head -n 1 | cut -d= -f2-)
  echo "Zygisk Next: $ZN_VER"
elif [ -f "/data/adb/modules/rezygisk/module.prop" ]; then
  RZ_VER=$(grep '^version=' /data/adb/modules/rezygisk/module.prop | head -n 1 | cut -d= -f2-)
  echo "ReZygisk: $RZ_VER"
fi

# Hot-sync pending DEX / scope.conf update if present and native .so SHA-256 matches
if [ -f "$UPDATE_DIR/dex/classes.dex" ] && [ -f "$ACTIVE_DIR/zygisk/$ABI_NAME.so" ] && [ -f "$UPDATE_DIR/zygisk/$ABI_NAME.so" ]; then
  OLD_H=$(sha256sum "$ACTIVE_DIR/zygisk/$ABI_NAME.so" 2>/dev/null | awk '{print $1}')
  NEW_H=$(sha256sum "$UPDATE_DIR/zygisk/$ABI_NAME.so" 2>/dev/null | awk '{print $1}')
  if [ -n "$OLD_H" ] && [ "$OLD_H" = "$NEW_H" ]; then
    mkdir -p "$ACTIVE_DIR/dex"
    cp -f "$UPDATE_DIR/dex/classes.dex" "$ACTIVE_DIR/dex/classes.dex.tmp" \
      && chmod 0644 "$ACTIVE_DIR/dex/classes.dex.tmp" \
      && mv -f "$ACTIVE_DIR/dex/classes.dex.tmp" "$ACTIVE_DIR/dex/classes.dex"
    if [ -f "$UPDATE_DIR/scope.conf" ]; then
      cp -f "$UPDATE_DIR/scope.conf" "$ACTIVE_DIR/scope.conf.tmp" \
        && chmod 0644 "$ACTIVE_DIR/scope.conf.tmp" \
        && mv -f "$ACTIVE_DIR/scope.conf.tmp" "$ACTIVE_DIR/scope.conf"
    fi
    [ -f "$UPDATE_DIR/module.prop" ] && cp -f "$UPDATE_DIR/module.prop" "$ACTIVE_DIR/module.prop" && chmod 0644 "$ACTIVE_DIR/module.prop"
    [ -f "$UPDATE_DIR/action.sh" ] && cp -f "$UPDATE_DIR/action.sh" "$ACTIVE_DIR/action.sh" && chmod 0755 "$ACTIVE_DIR/action.sh"
    echo "DEX & scope.conf hot-synced from modules_update (no reboot needed)."
  else
    echo "Pending native .so update detected -> reboot required once."
  fi
fi

if [ -f "$ACTIVE_DIR/dex/classes.dex" ]; then
  DEX_SHA=$(sha256sum "$ACTIVE_DIR/dex/classes.dex" 2>/dev/null | awk '{print substr($1,1,16)}')
  DEX_SZ=$(wc -c < "$ACTIVE_DIR/dex/classes.dex" 2>/dev/null)
  echo "Active DEX: ${DEX_SZ} bytes (sha256=${DEX_SHA}...)"
fi

SCOPE_FILE="$ACTIVE_DIR/scope.conf"
[ -f "$UPDATE_DIR/scope.conf" ] && SCOPE_FILE="$UPDATE_DIR/scope.conf"

if [ ! -f "$SCOPE_FILE" ]; then
  echo "Scope file not found: $SCOPE_FILE"
  exit 0
fi

TARGETS=$(sed 's/#.*$//' "$SCOPE_FILE" | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' | grep -v '^$')
if [ -z "$TARGETS" ]; then
  echo "Scope whitelist ($SCOPE_FILE): 0 active target processes."
  echo "Edit $ACTIVE_DIR/scope.conf to add exact target process names (one per line)."
  exit 0
fi

echo "Scope whitelist ($SCOPE_FILE):"
for PROC in $TARGETS; do
  PID=$(pidof "$PROC" 2>/dev/null | awk '{print $1}')
  if [ -n "$PID" ]; then
    SO_RESIDENT=$(grep -c "protohub_zygisk" "/proc/$PID/maps" 2>/dev/null || echo 0)
    echo "  - $PROC (running pid=$PID, resident .so maps=$SO_RESIDENT) -> restarting for fresh DEX"
    PKG=$(printf '%s' "$PROC" | cut -d: -f1)
    am force-stop "$PKG" 2>/dev/null || kill "$PID" 2>/dev/null
  else
    echo "  - $PROC (stopped; ready for next cold start)"
  fi
done
echo "Done."
