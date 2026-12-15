#!/system/bin/sh
# Read-only diagnostics. The manager owns installation and the application owns its lifecycle.
MOD_ID="aha_zygisk"
ACTIVE_DIR="/data/adb/modules/$MOD_ID"
UPDATE_DIR="/data/adb/modules_update/$MOD_ID"
SCOPE="$ACTIVE_DIR/scope.conf"

echo "AHA Runtime"
if [ -e "$ACTIVE_DIR/disable" ] || [ -e "$ACTIVE_DIR/remove" ]; then
  echo "Module disabled or pending removal"
  exit 0
fi
[ -f "$ACTIVE_DIR/module.prop" ] && sed -n 's/^version=/Active version  /p' "$ACTIVE_DIR/module.prop"
if [ -f "$ACTIVE_DIR/dex/classes.dex" ]; then
  DEX_BYTES=$(wc -c < "$ACTIVE_DIR/dex/classes.dex")
  echo "Active DEX  $DEX_BYTES bytes"
else
  echo "Active DEX unavailable"
fi

if [ ! -f "$SCOPE" ] || [ -L "$SCOPE" ]; then
  echo "Scope unavailable"
  exit 0
fi
if [ -f "$UPDATE_DIR/scope.conf" ] && ! cmp -s "$SCOPE" "$UPDATE_DIR/scope.conf"; then
  echo "Staged scope differs. Review both configurations before reboot."
fi
SIZE=$(wc -c < "$SCOPE") || exit 1
[ "$SIZE" -le 65536 ] || { echo "Scope exceeds 64 KiB"; exit 1; }
TARGETS=$(LC_ALL=C awk '
  {
    sub(/#.*/, "")
    sub(/^[[:space:]]+/, "")
    sub(/[[:space:]]+$/, "")
    if (!length($0)) next
    n++
    if (length($0)>255 || $0 !~ /^[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+(:([a-zA-Z0-9_][a-zA-Z0-9_.]*\*?|\*))?$/) bad=1
    else print $0
  }
  END {
    if (bad || n>256) exit 1
  }
' "$SCOPE") || { echo "Invalid scope. No processes admitted."; exit 1; }

COUNT=0
set -f
for PROC in $TARGETS; do
  COUNT=$((COUNT + 1))
done
echo "Configured process entries  $COUNT"

if [ "$COUNT" -gt 0 ]; then
  for PROC in $TARGETS; do
    case "$PROC" in
      *\*)
        PREFIX="${PROC%\*}"
        PID=$(ps -A -o PID,ARGS 2>/dev/null | LC_ALL=C awk -v p="$PREFIX" '
          $1 ~ /^[0-9]+$/ && $2 != "" {
            proc = $2
            sub(/^\[/, "", proc)
            sub(/\]$/, "", proc)
            if (substr(proc, 1, length(p)) == p) {
              if (substr(p, length(p), 1) == ":" && length(proc) <= length(p)) next
              print $1
              exit
            }
          }
        ')
        ;;
      *)
        PID=$(pidof "$PROC" 2>/dev/null | awk '{print $1}')
        ;;
    esac
    if [ -n "$PID" ]; then
      if [ -r "/proc/$PID/maps" ]; then
        SO_RESIDENT=$(LC_ALL=C awk '/aha_zygisk/ { c++ } END { print c + 0 }' "/proc/$PID/maps" 2>/dev/null)
        [ -n "$SO_RESIDENT" ] || SO_RESIDENT=0
      else
        SO_RESIDENT=0
      fi
      echo "  $PROC  pid=$PID  resident_so_maps=$SO_RESIDENT"
    else
      echo "  $PROC  stopped"
    fi
  done
fi
set +f
