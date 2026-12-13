#!/system/bin/sh
SKIPUNZIP=0

MOD_ID="protohub_zygisk"
ACTIVE_DIR="/data/adb/modules/$MOD_ID"
MOD_VER=$(sed -n 's/^version=//p' "$MODPATH/module.prop" | head -n 1)
ui_print "ProtoHub Zygisk Runtime $MOD_VER"

[ -n "$API" ] && [ "$API" -ge 28 ] || abort "! Requires Android API 28+"
case "$ARCH" in
  arm64|arm64-v8a|arm|armeabi-v7a) ;;
  *) abort "! Unsupported architecture: $ARCH" ;;
esac

for FILE in dex/classes.dex action.sh webui.sh webroot/index.html module.prop zygisk/arm64-v8a.so zygisk/armeabi-v7a.so; do
  [ -s "$MODPATH/$FILE" ] && [ ! -L "$MODPATH/$FILE" ] || abort "! Invalid $FILE"
done
[ -f "$MODPATH/scope.conf" ] && [ ! -L "$MODPATH/scope.conf" ] || abort "! Missing scope.conf"
DEX_BYTES=$(wc -c < "$MODPATH/dex/classes.dex") || abort "! Cannot read DEX"
[ "$DEX_BYTES" -le 16777216 ] || abort "! DEX exceeds the 16 MiB limit"

# The active configuration is authoritative, including an explicitly empty file.
if [ "$MODPATH" != "$ACTIVE_DIR" ] && [ -f "$ACTIVE_DIR/scope.conf" ]; then
  [ ! -L "$ACTIVE_DIR/scope.conf" ] || abort "! Invalid active scope.conf"
  cp -f "$ACTIVE_DIR/scope.conf" "$MODPATH/scope.conf" || abort "! Cannot preserve scope.conf"
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm "$MODPATH/webui.sh" 0 0 0755
set_perm "$MODPATH/scope.conf" 0 0 0600

protohub_hash() {
  [ -f "$1" ] && [ ! -L "$1" ] || return 1
  _hash=$(sha256sum "$1" 2>/dev/null) || return 1
  _hash=${_hash%% *}
  [ "${#_hash}" -eq 64 ] || return 1
  case "$_hash" in *[!0-9a-fA-F]*) return 1 ;; esac
  printf '%s' "$_hash"
}

protohub_same_native() {
  [ "$MODPATH" != "$ACTIVE_DIR" ] && [ -d "$ACTIVE_DIR/dex" ] || return 1
  [ ! -L "$ACTIVE_DIR/dex" ] && [ ! -e "$ACTIVE_DIR/disable" ] && [ ! -e "$ACTIVE_DIR/remove" ] || return 1
  for _abi in arm64-v8a armeabi-v7a; do
    _old=$(protohub_hash "$ACTIVE_DIR/zygisk/$_abi.so") || return 1
    _new=$(protohub_hash "$MODPATH/zygisk/$_abi.so") || return 1
    [ "$_old" = "$_new" ] || return 1
  done
  return 0
}

# Publish each file by same-directory rename. Never copy a staged scope over live edits.
protohub_publish() {
  _src="$MODPATH/$1"
  _dst="$ACTIVE_DIR/$1"
  _dst_dir=$(dirname "$_dst")
  [ -d "$_dst_dir" ] && [ ! -L "$_dst_dir" ] || return 1
  [ ! -d "$_dst" ] && [ ! -L "$_dst" ] || return 1
  _tmp=$(mktemp "$_dst.tmp.XXXXXX") || return 1
  if cp -f "$_src" "$_tmp" && chmod "$2" "$_tmp" && mv -f "$_tmp" "$_dst"; then
    return 0
  fi
  rm -f "$_tmp"
  return 1
}

# Atomically publish webroot/** files via same-directory rename and prune stale files.
protohub_publish_webroot() {
  _src_root="$MODPATH/webroot"
  _dst_root="$ACTIVE_DIR/webroot"
  [ -d "$_src_root" ] && [ ! -L "$_src_root" ] || return 1
  [ ! -L "$_dst_root" ] || return 1
  if [ ! -d "$_dst_root" ]; then
    mkdir -p "$_dst_root" && chmod 0755 "$_dst_root" || return 1
  fi

  _file_list=$(find "$_src_root" -type f ! -type l 2>/dev/null) || return 1
  _old_ifs="$IFS"
  IFS='
'
  for _src_file in $_file_list; do
    [ -n "$_src_file" ] || continue
    _rel="${_src_file#$_src_root/}"
    _parent_rel=$(dirname "$_rel")
    if [ "$_parent_rel" != "." ]; then
      _parent_dst="$_dst_root/$_parent_rel"
      [ ! -L "$_parent_dst" ] || { IFS="$_old_ifs"; return 1; }
      mkdir -p "$_parent_dst" && chmod 0755 "$_parent_dst" || { IFS="$_old_ifs"; return 1; }
    fi
    if ! protohub_publish "webroot/$_rel" 0644; then
      IFS="$_old_ifs"
      return 1
    fi
  done

  # Remove stale files left over from older WebUI releases.
  _existing_list=$(find "$_dst_root" -type f ! -type l 2>/dev/null)
  for _dst_file in $_existing_list; do
    [ -n "$_dst_file" ] || continue
    _rel="${_dst_file#$_dst_root/}"
    case "$_rel" in
      *.tmp.*) continue ;;
    esac
    if [ ! -f "$_src_root/$_rel" ]; then
      rm -f "$_dst_file"
    fi
  done
  IFS="$_old_ifs"
  return 0
}

if protohub_same_native; then
  if protohub_publish dex/classes.dex 0644; then
    ui_print "- DEX published for the next cold start. No device reboot required."
    protohub_publish action.sh 0755 && protohub_publish module.prop 0644 \
      || ui_print "! Diagnostics metadata pending until reboot"
    if protohub_publish webui.sh 0755 && protohub_publish_webroot; then
      ui_print "- WebUI (webui.sh + webroot/) hot-synced without reboot."
    else
      ui_print "! WebUI hot-sync pending until reboot"
    fi
  else
    ui_print "! DEX publication failed. Staged files take effect after reboot."
  fi
else
  ui_print "- Reboot required for initial installation or a pending native update."
fi
