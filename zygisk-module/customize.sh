#!/system/bin/sh
SKIPUNZIP=0

MOD_ID="protohub_zygisk"
ACTIVE_DIR="/data/adb/modules/$MOD_ID"
MOD_VER=$(grep '^version=' "$MODPATH/module.prop" 2>/dev/null | head -n 1 | cut -d= -f2-)
[ -z "$MOD_VER" ] && MOD_VER="v0.1.0"

count_scope_entries() {
  _f="$1"
  [ -f "$_f" ] || { echo 0; return; }
  sed 's/#.*$//' "$_f" | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' | grep -c -v '^$' 2>/dev/null || echo 0
}

ui_print "========================================="
ui_print " ProtoHub Runtime Container (Zygisk) $MOD_VER"
ui_print "========================================="

if [ -n "$API" ] && [ "$API" -lt 28 ]; then
  abort "! Requires Android 9.0+ (API 28+); current API=$API"
fi

case "$ARCH" in
  arm64|arm64-v8a)
    ABI_NAME="arm64-v8a"
    ;;
  arm|armeabi-v7a)
    ABI_NAME="armeabi-v7a"
    ;;
  *)
    abort "! Unsupported architecture: $ARCH (requires arm64 or arm)"
    ;;
esac

if [ ! -f "$MODPATH/dex/classes.dex" ]; then
  abort "! Missing payload dex/classes.dex"
fi

if [ ! -f "$MODPATH/zygisk/$ABI_NAME.so" ]; then
  abort "! Missing zygisk/$ABI_NAME.so"
fi

if [ ! -f "$MODPATH/scope.conf" ]; then
  abort "! Missing scope.conf template"
fi

# Detect Root manager (SukiSU Ultra / KernelSU / APatch / Magisk)
if [ "$KSU" = "true" ]; then
  ui_print "- Root: SukiSU Ultra / KernelSU (ksud=${KSU_VER:-unknown}, code=${KSU_VER_CODE:-?}, kver=${KSU_KERNEL_VER_CODE:-?})"
elif [ "$APATCH" = "true" ]; then
  ui_print "- Root: APatch (${APATCH_VER:-unknown})"
elif [ -n "$MAGISK_VER" ]; then
  ui_print "- Root: Magisk ($MAGISK_VER / $MAGISK_VER_CODE)"
else
  ui_print "- Root: generic module installer"
fi

# Detect Zygisk Next / ReZygisk / Built-in Zygisk
ZN_PROP="/data/adb/modules/zygisksu/module.prop"
RZ_PROP="/data/adb/modules/rezygisk/module.prop"
if [ -f "$ZN_PROP" ] && [ ! -f "/data/adb/modules/zygisksu/disable" ]; then
  ZN_VER=$(grep '^version=' "$ZN_PROP" | head -n 1 | cut -d= -f2-)
  ui_print "- Zygisk: Zygisk Next detected ($ZN_VER)"
elif [ -f "$RZ_PROP" ] && [ ! -f "/data/adb/modules/rezygisk/disable" ]; then
  RZ_VER=$(grep '^version=' "$RZ_PROP" | head -n 1 | cut -d= -f2-)
  ui_print "- Zygisk: ReZygisk detected ($RZ_VER)"
else
  ui_print "- Zygisk: ensure Zygisk Next / ReZygisk / Magisk Zygisk is active"
fi

# Preserve existing customized scope.conf if the newly flashed package ships an empty template.
NEW_SCOPE_COUNT=$(count_scope_entries "$MODPATH/scope.conf")
if [ -f "$ACTIVE_DIR/scope.conf" ]; then
  OLD_SCOPE_COUNT=$(count_scope_entries "$ACTIVE_DIR/scope.conf")
  if [ "$OLD_SCOPE_COUNT" -gt 0 ] && [ "$NEW_SCOPE_COUNT" -eq 0 ]; then
    cp -f "$ACTIVE_DIR/scope.conf" "$MODPATH/scope.conf"
    ui_print "- Preserved existing scope.conf ($OLD_SCOPE_COUNT active target(s))"
  fi
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
[ -f "$MODPATH/action.sh" ] && set_perm "$MODPATH/action.sh" 0 0 0755

# Rebootless hot-update detection:
# If the active module already has an identical native zygisk/<abi>.so registered in zygiskd,
# atomically sync dex/classes.dex + scope.conf + action.sh + module.prop so Companion refreshes
# its sealed memfd and whitelist cache on the next scoped process cold start without rebooting.
HOT_UPDATED=0
if [ -d "$ACTIVE_DIR" ] && [ -f "$ACTIVE_DIR/zygisk/$ABI_NAME.so" ] && [ "$MODPATH" != "$ACTIVE_DIR" ]; then
  OLD_SO_HASH=$(sha256sum "$ACTIVE_DIR/zygisk/$ABI_NAME.so" 2>/dev/null | awk '{print $1}')
  NEW_SO_HASH=$(sha256sum "$MODPATH/zygisk/$ABI_NAME.so" 2>/dev/null | awk '{print $1}')
  if [ -n "$OLD_SO_HASH" ] && [ "$OLD_SO_HASH" = "$NEW_SO_HASH" ]; then
    mkdir -p "$ACTIVE_DIR/dex"
    cp -f "$MODPATH/dex/classes.dex" "$ACTIVE_DIR/dex/classes.dex.tmp" \
      && chmod 0644 "$ACTIVE_DIR/dex/classes.dex.tmp" \
      && mv -f "$ACTIVE_DIR/dex/classes.dex.tmp" "$ACTIVE_DIR/dex/classes.dex"
    cp -f "$MODPATH/scope.conf" "$ACTIVE_DIR/scope.conf.tmp" \
      && chmod 0644 "$ACTIVE_DIR/scope.conf.tmp" \
      && mv -f "$ACTIVE_DIR/scope.conf.tmp" "$ACTIVE_DIR/scope.conf"
    cp -f "$MODPATH/module.prop" "$ACTIVE_DIR/module.prop" && chmod 0644 "$ACTIVE_DIR/module.prop"
    if [ -f "$MODPATH/action.sh" ]; then
      cp -f "$MODPATH/action.sh" "$ACTIVE_DIR/action.sh" && chmod 0755 "$ACTIVE_DIR/action.sh"
    fi
    HOT_UPDATED=1
  fi
fi

FINAL_SCOPE_COUNT=$(count_scope_entries "$MODPATH/scope.conf")
ui_print "- Scope: $FINAL_SCOPE_COUNT configured target process(es) in scope.conf"
ui_print "- Transport: sealed memfd + SCM_RIGHTS + InMemoryDexClassLoader + auto dlclose"

if [ "$HOT_UPDATED" = "1" ]; then
  SHORT_HASH=$(printf '%s' "$NEW_SO_HASH" | cut -c1-12)
  ui_print "- [NO REBOOT NEEDED] Native .so unchanged (sha256=${SHORT_HASH}...); DEX & scope.conf synced atomically."
  ui_print "- Restart target app(s) or tap module Action to load $MOD_VER on the next cold start."
else
  ui_print "- [REBOOT REQUIRED ONCE] Initial install or native .so updated."
  ui_print "  Reboot once so Zygisk registers zygisk/$ABI_NAME.so; subsequent DEX/scope updates are rebootless."
fi
