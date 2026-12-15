#!/system/bin/sh
# AHA Console Root Backend (POSIX / BusyBox / Toybox sh compatible)
# Every response is emitted as a single-line UTF-8 Base64 encoded JSON object
# so both 3-arg callback and 1-arg single-line KernelSU/SukiSU bridges work reliably.

MOD_ID="aha_zygisk"
MODULES_ROOT="${AHA_MODULES_ROOT:-/data/adb/modules}"
ACTIVE_DIR="${AHA_ACTIVE_DIR:-$MODULES_ROOT/$MOD_ID}"
UPDATE_DIR="${AHA_UPDATE_DIR:-/data/adb/modules_update/$MOD_ID}"
SDCARD_ROOT="${AHA_SDCARD_ROOT:-/sdcard}"
DATA_MEDIA_ROOT="${AHA_DATA_MEDIA_ROOT:-/data/media/0}"
DATA_ROOT="${AHA_DATA_ROOT:-/data/data}"
PROC1_DATA_ROOT="${AHA_PROC1_DATA_ROOT:-/proc/1/root/data/user/0}"
PROC_ROOT="${AHA_PROC_ROOT:-/proc}"
ADB_TOOLS_DIR="${AHA_ADB_TOOLS_DIR:-/data/adb/aha/tools}"
TOOLS_DIR="${AHA_TOOLS_DIR:-$ACTIVE_DIR/tools}"
SDCARD_TOOLS_DIR="${AHA_SDCARD_TOOLS_DIR:-$ADB_TOOLS_DIR}"

SCOPE_FILE="$ACTIVE_DIR/scope.conf"
DEX_FILE="$ACTIVE_DIR/dex/classes.dex"
PROP_FILE="$ACTIVE_DIR/module.prop"
ACTION_FILE="$ACTIVE_DIR/action.sh"

# Output a single-line Base64-encoded UTF-8 JSON payload.
emit_b64() {
  if [ "${AHA_RAW_JSON:-0}" = "1" ]; then
    printf '%s\n' "$1"
  else
    printf '%s' "$1" | base64 | tr -d '\r\n'
    printf '\n'
  fi
}

# Stream a JSON payload from stdin without hitting shell ARG_MAX limits.
emit_b64_stdin() {
  if [ "${AHA_RAW_JSON:-0}" = "1" ]; then
    cat
    printf '\n'
  else
    base64 | tr -d '\r\n'
    printf '\n'
  fi
}

# Escape arbitrary UTF-8 text into a JSON string literal (including surrounding quotes).
json_str() {
  printf '%s' "$1" | LC_ALL=C awk '
    BEGIN {
      for (i = 1; i < 32; i++) {
        c = sprintf("%c", i)
        if (i == 8) esc[c] = "\\b"
        else if (i == 9) esc[c] = "\\t"
        else if (i == 10) esc[c] = "\\n"
        else if (i == 12) esc[c] = "\\f"
        else if (i == 13) esc[c] = "\\r"
        else esc[c] = sprintf("\\u%04x", i)
      }
      ORS = ""
      printf "\""
      first = 1
    }
    {
      if (!first) printf "\\n"
      first = 0
      s = $0
      gsub(/\\/, "\\\\", s)
      gsub(/"/, "\\\"", s)
      if (s ~ /[\001-\037]/) {
        for (i = 1; i < 32; i++) {
          c = sprintf("%c", i)
          if (index(s, c) > 0) {
            gsub(c, esc[c], s)
          }
        }
      }
      printf "%s", s
    }
    END {
      printf "\""
    }
  '
}

# Escape a file content into a JSON string literal without shell arg length limits.
json_str_file() {
  LC_ALL=C awk '
    BEGIN {
      for (i = 1; i < 32; i++) {
        c = sprintf("%c", i)
        if (i == 8) esc[c] = "\\b"
        else if (i == 9) esc[c] = "\\t"
        else if (i == 10) esc[c] = "\\n"
        else if (i == 12) esc[c] = "\\f"
        else if (i == 13) esc[c] = "\\r"
        else esc[c] = sprintf("\\u%04x", i)
      }
      ORS = ""
      printf "\""
      first = 1
    }
    {
      if (!first) printf "\\n"
      first = 0
      s = $0
      gsub(/\\/, "\\\\", s)
      gsub(/"/, "\\\"", s)
      if (s ~ /[\001-\037]/) {
        for (i = 1; i < 32; i++) {
          c = sprintf("%c", i)
          if (index(s, c) > 0) {
            gsub(c, esc[c], s)
          }
        }
      }
      printf "%s", s
    }
    END {
      printf "\""
    }
  ' "$1"
}

emit_error() {
  _err_json=$(json_str "$1")
  emit_b64 "{\"ok\":false,\"error\":$_err_json}"
  exit 1
}

# Strict Android package name validation (no :suffix, <= 255 bytes).
is_valid_package() {
  _pkg="$1"
  [ -n "$_pkg" ] && [ "${#_pkg}" -le 255 ] || return 1
  printf '%s\n' "$_pkg" | LC_ALL=C awk '
    NR == 1 && /^[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+$/ { ok = 1 }
    END { exit (ok ? 0 : 1) }
  '
}

# Strict Android process name validation (com.pkg or com.pkg:suffix, <= 255 bytes).
is_valid_process_name() {
  _proc="$1"
  [ -n "$_proc" ] && [ "${#_proc}" -le 255 ] || return 1
  printf '%s\n' "$_proc" | LC_ALL=C awk '
    NR == 1 && /^[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+(:[a-zA-Z0-9_][a-zA-Z0-9_.]*)?$/ { ok = 1 }
    END { exit (ok ? 0 : 1) }
  '
}

# Strict scope.conf entry validation (com.pkg, com.pkg:suffix, com.pkg:*, or com.pkg:prefix*, <= 255 bytes).
is_valid_scope_entry() {
  _entry="$1"
  [ -n "$_entry" ] && [ "${#_entry}" -le 255 ] || return 1
  printf '%s\n' "$_entry" | LC_ALL=C awk '
    NR == 1 && /^[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+(:([a-zA-Z0-9_][a-zA-Z0-9_.]*\*?|\*))?$/ { ok = 1 }
    END { exit (ok ? 0 : 1) }
  '
}

# Strict positive integer check.
is_uint() {
  case "$1" in
    ''|*[!0-9]*) return 1 ;;
    *) return 0 ;;
  esac
}

# Read a property value from module.prop.
read_prop() {
  _pf="$1"
  _pk="$2"
  [ -f "$_pf" ] && [ ! -L "$_pf" ] || return 0
  LC_ALL=C awk -F= -v k="$_pk" '
    $1 == k {
      sub(/^[^=]*=/, "")
      sub(/\r$/, "")
      print
      exit
    }
  ' "$_pf"
}

# Check for NUL bytes in a file (exact match to scope.hpp memchr check).
file_has_nul() {
  _f="$1"
  _raw_bytes=$(wc -c < "$_f" | tr -dc '0-9')
  _clean_bytes=$(tr -d '\000' < "$_f" | wc -c | tr -dc '0-9')
  [ "$_raw_bytes" != "$_clean_bytes" ]
}

# Validate and parse a scope file with rules strictly isomorphic to app/src/main/cpp/scope.hpp:
#   - size <= 65536 bytes (64 KiB)
#   - no NUL bytes
#   - strip '#' inline comments and trim leading/trailing [ \t\r\v\f]
#   - each entry <= 255 bytes and matches validProcessName
#   - total entries <= 256
# Prints parsed entries (one per line) on stdout on success; prints error reason on stdout and returns 1 on failure.
parse_scope_file() {
  _sf="$1"
  if [ ! -f "$_sf" ] || [ -L "$_sf" ]; then
    printf '%s' "scope.conf missing or invalid symlink"
    return 1
  fi
  _size=$(wc -c < "$_sf" | tr -dc '0-9')
  if [ -z "$_size" ] || [ "$_size" -gt 65536 ]; then
    printf '%s' "scope.conf exceeds 64 KiB limit"
    return 1
  fi
  if file_has_nul "$_sf"; then
    printf '%s' "scope.conf contains illegal NUL byte"
    return 1
  fi
  LC_ALL=C awk '
    {
      line_no++
      line = $0
      sub(/#.*/, "", line)
      sub(/^[ \t\r\v\f]+/, "", line)
      sub(/[ \t\r\v\f]+$/, "", line)
      if (length(line) == 0) next
      count++
      if (count > 256) {
        err = "Too many scope entries (max 256)"
        exit 1
      }
      if (length(line) > 255) {
        err = "Line " line_no " exceeds 255 bytes"
        exit 1
      }
      if (line !~ /^[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+(:([a-zA-Z0-9_][a-zA-Z0-9_.]*\*?|\*))?$/) {
        err = "Invalid process name at line " line_no ": " line
        exit 1
      }
      entries[count] = line
    }
    END {
      if (err != "") {
        printf "%s", err
        exit 1
      }
      for (i = 1; i <= count; i++) {
        print entries[i]
      }
    }
  ' "$_sf"
}

# Build a JSON array of strings from newline-separated lines on stdin.
lines_to_json_array() {
  LC_ALL=C awk '
    BEGIN {
      for (i = 1; i < 32; i++) {
        c = sprintf("%c", i)
        if (i == 8) esc[c] = "\\b"
        else if (i == 9) esc[c] = "\\t"
        else if (i == 10) esc[c] = "\\n"
        else if (i == 12) esc[c] = "\\f"
        else if (i == 13) esc[c] = "\\r"
        else esc[c] = sprintf("\\u%04x", i)
      }
      ORS = ""
      printf "["
      first = 1
    }
    {
      if (length($0) == 0) next
      if (!first) printf ","
      first = 0
      s = $0
      gsub(/\\/, "\\\\", s)
      gsub(/"/, "\\\"", s)
      if (s ~ /[\001-\037]/) {
        for (i = 1; i < 32; i++) {
          c = sprintf("%c", i)
          if (index(s, c) > 0) {
            gsub(c, esc[c], s)
          }
        }
      }
      printf "\"%s\"", s
    }
    END {
      printf "]"
    }
  '
}

# Detect active Zygisk implementation and version.
detect_zygisk() {
  _z_impl="Unknown"
  _z_ver=""
  _z_active="false"

  for _zid in zygisksu rezygisk neozygisk; do
    _zdir="$MODULES_ROOT/$_zid"
    if [ -f "$_zdir/module.prop" ] && [ ! -e "$_zdir/disable" ] && [ ! -e "$_zdir/remove" ]; then
      _zname=$(read_prop "$_zdir/module.prop" name)
      _zver=$(read_prop "$_zdir/module.prop" version)
      case "$_zid" in
        zygisksu) _z_impl="${_zname:-Zygisk Next}" ;;
        rezygisk) _z_impl="${_zname:-ReZygisk}" ;;
        neozygisk) _z_impl="${_zname:-NeoZygisk}" ;;
      esac
      _z_ver="$_zver"
      _z_active="true"
      break
    fi
  done

  if [ "$_z_active" = "false" ]; then
    if command -v magisk >/dev/null 2>&1; then
      _mver=$(magisk -v 2>/dev/null | head -n 1)
      if [ -n "$_mver" ]; then
        _z_impl="Magisk Zygisk"
        _z_ver="$_mver"
        if pidof zygiskd >/dev/null 2>&1 || pidof magiskd >/dev/null 2>&1; then
          _z_active="true"
        fi
      fi
    elif pidof zygiskd >/dev/null 2>&1; then
      _z_impl="Zygisk"
      _z_active="true"
    fi
  fi

  printf '%s\t%s\t%s' "$_z_impl" "$_z_ver" "$_z_active"
}

# Count resident aha_zygisk mappings in /proc/<pid>/maps.
count_resident_maps() {
  _pid="$1"
  _mfile="$PROC_ROOT/$_pid/maps"
  if [ -r "$_mfile" ]; then
    LC_ALL=C awk '/aha_zygisk/ { c++ } END { print c + 0 }' "$_mfile" 2>/dev/null
  else
    printf '%s' "-1"
  fi
}

# Get stat size and mtime (seconds) portably across Toybox / BusyBox / GNU.
stat_size_mtime() {
  _out=$(stat -c '%s %Y' "$1" 2>/dev/null)
  if [ -n "$_out" ]; then
    printf '%s' "$_out"
  else
    _sz=$(wc -c < "$1" 2>/dev/null | tr -dc '0-9')
    printf '%s 0' "${_sz:-0}"
  fi
}

# ---------------- Subcommand: status ----------------
cmd_status() {
  _ver=$(read_prop "$PROP_FILE" version)
  _vcode=$(read_prop "$PROP_FILE" versionCode)
  _name=$(read_prop "$PROP_FILE" name)
  [ -n "$_ver" ] || _ver="unknown"
  [ -n "$_vcode" ] || _vcode="0"
  [ -n "$_name" ] || _name="AHA Runtime"

  _enabled="true"
  _state="active"
  if [ -e "$ACTIVE_DIR/remove" ]; then
    _enabled="false"
    _state="pending_remove"
  elif [ -e "$ACTIVE_DIR/disable" ]; then
    _enabled="false"
    _state="disabled"
  elif [ ! -d "$ACTIVE_DIR" ]; then
    _enabled="false"
    _state="not_installed"
  fi

  _staged="false"
  [ -d "$UPDATE_DIR" ] && _staged="true"

  _zinfo=$(detect_zygisk)
  _z_impl=$(printf '%s' "$_zinfo" | awk -F '\t' '{print $1}')
  _z_ver=$(printf '%s' "$_zinfo" | awk -F '\t' '{print $2}')
  _z_active=$(printf '%s' "$_zinfo" | awk -F '\t' '{print $3}')

  _dex_exists="false"
  _dex_bytes="0"
  _dex_sha12=""
  if [ -f "$DEX_FILE" ] && [ ! -L "$DEX_FILE" ]; then
    _dex_exists="true"
    _dex_bytes=$(wc -c < "$DEX_FILE" 2>/dev/null | tr -dc '0-9')
    [ -n "$_dex_bytes" ] || _dex_bytes="0"
    _dex_hash=$(sha256sum "$DEX_FILE" 2>/dev/null | awk '{print $1}')
    _dex_sha12=$(printf '%s' "$_dex_hash" | cut -c1-12)
  fi

  _scope_valid="false"
  _scope_err=""
  _scope_count="0"
  _scope_entries=""
  _scope_staged_diff="false"
  if [ -f "$SCOPE_FILE" ] && [ -f "$UPDATE_DIR/scope.conf" ] && ! cmp -s "$SCOPE_FILE" "$UPDATE_DIR/scope.conf"; then
    _scope_staged_diff="true"
  fi

  if _parsed=$(parse_scope_file "$SCOPE_FILE"); then
    _scope_valid="true"
    _scope_entries="$_parsed"
  else
    _scope_err="$_parsed"
  fi

  _procs_json="["
  _first_proc="1"
  _running_count="0"
  if [ "$_scope_valid" = "true" ] && [ -n "$_scope_entries" ]; then
    _old_ifs="$IFS"
    IFS='
'
    set -f
    for _proc in $_scope_entries; do
      [ -n "$_proc" ] || continue
      _scope_count=$((_scope_count + 1))
      _pkg="${_proc%%:*}"
      case "$_proc" in
        *\*)
          _prefix="${_proc%\*}"
          _pid=$(ps -A -o PID,ARGS 2>/dev/null | LC_ALL=C awk -v p="$_prefix" '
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
          _pid=$(pidof "$_proc" 2>/dev/null | awk '{print $1}')
          ;;
      esac
      if [ -n "$_pid" ] && is_uint "$_pid"; then
        _running="true"
        _running_count=$((_running_count + 1))
        _rmaps=$(count_resident_maps "$_pid")
      else
        _running="false"
        _pid="0"
        _rmaps="0"
      fi
      [ "$_first_proc" = "1" ] || _procs_json="$_procs_json,"
      _first_proc="0"
      _procs_json="$_procs_json{\"process\":$(json_str "$_proc"),\"package\":$(json_str "$_pkg"),\"running\":$_running,\"pid\":$_pid,\"resident_so_maps\":$_rmaps}"
    done
    set +f
    IFS="$_old_ifs"
  fi
  _procs_json="$_procs_json]"

  _json="{\"ok\":true,\"module\":{\"id\":$(json_str "$MOD_ID"),\"name\":$(json_str "$_name"),\"version\":$(json_str "$_ver"),\"version_code\":$(json_str "$_vcode"),\"enabled\":$_enabled,\"state\":$(json_str "$_state"),\"staged_update\":$_staged},\"zygisk\":{\"implementation\":$(json_str "$_z_impl"),\"version\":$(json_str "$_z_ver"),\"active\":$_z_active},\"dex\":{\"exists\":$_dex_exists,\"bytes\":$_dex_bytes,\"sha256_12\":$(json_str "$_dex_sha12")},\"scope\":{\"valid\":$_scope_valid,\"count\":$_scope_count,\"running_count\":$_running_count,\"error\":$(json_str "$_scope_err"),\"staged_diff\":$_scope_staged_diff},\"processes\":$_procs_json}"
  emit_b64 "$_json"
}

# ---------------- Subcommand: packages [user|all] ----------------
cmd_packages() {
  _filter="${1:-user}"
  case "$_filter" in
    user|all) ;;
    *) emit_error "Invalid filter: must be user or all" ;;
  esac

  _tmp_dir=$(mktemp -d "${TMPDIR:-/tmp}/aha_pkg.XXXXXX" 2>/dev/null || mktemp -d "$ACTIVE_DIR/.aha_pkg.XXXXXX") || emit_error "Cannot create temp workspace"
  _pkg_file="$_tmp_dir/pkgs.txt"
  _scope_list="$_tmp_dir/scope.txt"
  _run_file="$_tmp_dir/running.txt"

  if [ "$_filter" = "user" ]; then
    pm list packages -3 2>/dev/null | sed 's/\r$//' | sed -n 's/^package://p' | LC_ALL=C sort -u > "$_pkg_file"
  else
    pm list packages 2>/dev/null | sed 's/\r$//' | sed -n 's/^package://p' | LC_ALL=C sort -u > "$_pkg_file"
  fi

  if _parsed=$(parse_scope_file "$SCOPE_FILE"); then
    printf '%s\n' "$_parsed" > "$_scope_list"
  else
    : > "$_scope_list"
  fi

  # Fast single-pass running process discovery via ps, with pidof fallback when needed.
  if ps -A -o PID,ARGS >/dev/null 2>&1; then
    ps -A -o PID,ARGS 2>/dev/null | LC_ALL=C awk '
      $1 ~ /^[0-9]+$/ && $2 != "" {
        proc = $2
        sub(/^\[/, "", proc)
        sub(/\]$/, "", proc)
        if (!(proc in seen)) {
          seen[proc] = $1
          print proc "\t" $1
        }
      }
    ' > "$_run_file"
  else
    : > "$_run_file"
  fi

  # If ps produced no entries (or in minimal test environments), fall back to pidof for listed packages.
  if [ ! -s "$_run_file" ] && [ -s "$_pkg_file" ]; then
    while IFS= read -r _p; do
      [ -n "$_p" ] || continue
      _ppid=$(pidof "$_p" 2>/dev/null | awk '{print $1}')
      if [ -n "$_ppid" ] && is_uint "$_ppid"; then
        printf '%s\t%s\n' "$_p" "$_ppid" >> "$_run_file"
      fi
    done < "$_pkg_file"
  fi

  # Portable phase-separator awk so BusyBox / Toybox / mawk / gawk behave identically.
  _combined="$_tmp_dir/combined.txt"
  {
    cat "$_scope_list"
    printf '\n===AHA_PHASE_SEP===\n'
    cat "$_run_file"
    printf '\n===AHA_PHASE_SEP===\n'
    cat "$_pkg_file"
  } > "$_combined"

  _items=$(LC_ALL=C awk '
    BEGIN {
      ORS = ""
      phase = 0
      printf "["
      first = 1
    }
    $0 == "===AHA_PHASE_SEP===" {
      phase++
      next
    }
    phase == 0 {
      if ($0 == "") next
      entry = $0
      pkg = entry
      sub(/:.*/, "", pkg)
      if (entry == pkg) exact_scope[pkg] = 1
      else sub_scope[pkg] = 1
      next
    }
    phase == 1 {
      split($0, parts, "\t")
      if (parts[1] != "" && parts[2] ~ /^[0-9]+$/) run_pid[parts[1]] = parts[2]
      next
    }
    phase == 2 {
      pkg = $0
      if (pkg !~ /^[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+$/ || length(pkg) > 255) next
      if (!first) printf ","
      first = 0
      in_sc = (pkg in exact_scope) ? "true" : "false"
      has_sub = (pkg in sub_scope) ? "true" : "false"
      pid = (pkg in run_pid) ? run_pid[pkg] : 0
      is_run = (pid > 0) ? "true" : "false"
      printf "{\"package\":\"%s\",\"in_scope\":%s,\"has_subprocesses\":%s,\"running\":%s,\"pid\":%d}", pkg, in_sc, has_sub, is_run, pid
    }
    END {
      printf "]"
    }
  ' "$_combined")

  rm -rf -- "$_tmp_dir"
  emit_b64 "{\"ok\":true,\"filter\":$(json_str "$_filter"),\"packages\":$_items}"
}

# ---------------- Subcommand: scope-get ----------------
cmd_scope_get() {
  _exists="false"
  _bytes="0"
  _valid="false"
  _err=""
  _raw_json='""'
  _entries_json="[]"
  _count="0"
  _staged_diff="false"

  if [ -f "$SCOPE_FILE" ] && [ ! -L "$SCOPE_FILE" ]; then
    _exists="true"
    _bytes=$(wc -c < "$SCOPE_FILE" | tr -dc '0-9')
    [ -n "$_bytes" ] || _bytes="0"
    if [ "$_bytes" -le 65536 ] && ! file_has_nul "$SCOPE_FILE"; then
      _raw_json=$(json_str_file "$SCOPE_FILE")
    fi
    if _parsed=$(parse_scope_file "$SCOPE_FILE"); then
      _valid="true"
      if [ -n "$_parsed" ]; then
        _entries_json=$(printf '%s\n' "$_parsed" | lines_to_json_array)
        _count=$(printf '%s\n' "$_parsed" | awk 'NF { c++ } END { print c + 0 }')
      fi
    else
      _err="$_parsed"
    fi
  else
    _err="scope.conf not found"
  fi

  if [ -f "$SCOPE_FILE" ] && [ -f "$UPDATE_DIR/scope.conf" ] && ! cmp -s "$SCOPE_FILE" "$UPDATE_DIR/scope.conf"; then
    _staged_diff="true"
  fi

  emit_b64 "{\"ok\":true,\"exists\":$_exists,\"bytes\":$_bytes,\"valid\":$_valid,\"error\":$(json_str "$_err"),\"count\":$_count,\"staged_diff\":$_staged_diff,\"entries\":$_entries_json,\"raw\":$_raw_json}"
}

# ---------------- Subcommand: scope-set <base64_content> ----------------
cmd_scope_set() {
  _b64="$1"
  [ -d "$ACTIVE_DIR" ] && [ ! -L "$ACTIVE_DIR" ] || emit_error "Active module directory unavailable"
  [ ! -L "$SCOPE_FILE" ] && [ ! -d "$SCOPE_FILE" ] || emit_error "Target scope.conf is invalid"

  # Allow empty string for explicitly empty scope.conf; otherwise enforce strict Base64 charset and size cap.
  if [ -n "$_b64" ]; then
    [ "${#_b64}" -le 87384 ] || emit_error "Encoded scope payload exceeds 64 KiB limit"
    case "$_b64" in
      *[!A-Za-z0-9+/=]*) emit_error "Invalid Base64 characters in scope payload" ;;
    esac
  fi

  _tmp=$(mktemp "$ACTIVE_DIR/.scope.conf.tmp.XXXXXX") || emit_error "Cannot create staging file in module directory"
  if [ -n "$_b64" ]; then
    if ! printf '%s' "$_b64" | base64 -d > "$_tmp" 2>/dev/null; then
      rm -f -- "$_tmp"
      emit_error "Failed to decode Base64 scope payload"
    fi
  else
    : > "$_tmp"
  fi

  if ! _parsed=$(parse_scope_file "$_tmp"); then
    rm -f -- "$_tmp"
    emit_error "$_parsed"
  fi

  if ! chmod 0600 "$_tmp" || ! mv -f "$_tmp" "$SCOPE_FILE"; then
    rm -f -- "$_tmp"
    emit_error "Atomic replacement of scope.conf failed"
  fi

  _bytes=$(wc -c < "$SCOPE_FILE" | tr -dc '0-9')
  [ -n "$_bytes" ] || _bytes="0"
  _entries_json="[]"
  _count="0"
  if [ -n "$_parsed" ]; then
    _entries_json=$(printf '%s\n' "$_parsed" | lines_to_json_array)
    _count=$(printf '%s\n' "$_parsed" | awk 'NF { c++ } END { print c + 0 }')
  fi

  emit_b64 "{\"ok\":true,\"saved\":true,\"bytes\":$_bytes,\"count\":$_count,\"entries\":$_entries_json}"
}

# ---------------- Subcommand: scope-add <process_or_pkg> ----------------
cmd_scope_add() {
  _entry="$1"
  is_valid_scope_entry "$_entry" || emit_error "Invalid process or package name"
  [ -d "$ACTIVE_DIR" ] && [ ! -L "$ACTIVE_DIR" ] || emit_error "Active module directory unavailable"
  [ ! -L "$SCOPE_FILE" ] && [ ! -d "$SCOPE_FILE" ] || emit_error "Target scope.conf is invalid"

  _existing=""
  if [ -f "$SCOPE_FILE" ]; then
    _existing=$(parse_scope_file "$SCOPE_FILE") || emit_error "$_existing"
  fi
  _already="false"
  if [ -n "$_existing" ] && printf '%s\n' "$_existing" | grep -Fx -- "$_entry" >/dev/null 2>&1; then
    _already="true"
  fi

  if [ "$_already" = "true" ]; then
    _count=$(printf '%s\n' "$_existing" | awk 'NF { c++ } END { print c + 0 }')
    emit_b64 "{\"ok\":true,\"entry\":$(json_str "$_entry"),\"added\":false,\"already_present\":true,\"count\":$_count}"
    return 0
  fi

  _tmp=$(mktemp "$ACTIVE_DIR/.scope.conf.tmp.XXXXXX") || emit_error "Cannot create staging file in module directory"
  if [ -f "$SCOPE_FILE" ]; then
    cat "$SCOPE_FILE" > "$_tmp"
    # Ensure trailing newline before appending
    if [ -s "$_tmp" ] && [ "$(tail -c 1 "$_tmp" | wc -l | tr -dc '0-9')" = "0" ]; then
      printf '\n' >> "$_tmp"
    fi
  else
    printf '%s\n' "# AHA Runtime Target Process Scope Whitelist" > "$_tmp"
  fi
  printf '%s\n' "$_entry" >> "$_tmp"

  if ! _parsed=$(parse_scope_file "$_tmp"); then
    rm -f -- "$_tmp"
    emit_error "$_parsed"
  fi
  if ! chmod 0600 "$_tmp" || ! mv -f "$_tmp" "$SCOPE_FILE"; then
    rm -f -- "$_tmp"
    emit_error "Atomic replacement of scope.conf failed"
  fi
  _count=$(printf '%s\n' "$_parsed" | awk 'NF { c++ } END { print c + 0 }')
  emit_b64 "{\"ok\":true,\"entry\":$(json_str "$_entry"),\"added\":true,\"already_present\":false,\"count\":$_count}"
}

# ---------------- Subcommand: scope-remove <process_or_pkg> ----------------
cmd_scope_remove() {
  _entry="$1"
  is_valid_scope_entry "$_entry" || emit_error "Invalid process or package name"
  [ -d "$ACTIVE_DIR" ] && [ ! -L "$ACTIVE_DIR" ] || emit_error "Active module directory unavailable"
  [ ! -L "$SCOPE_FILE" ] && [ ! -d "$SCOPE_FILE" ] || emit_error "Target scope.conf is invalid"

  if [ ! -f "$SCOPE_FILE" ]; then
    emit_b64 "{\"ok\":true,\"entry\":$(json_str "$_entry"),\"removed\":false,\"count\":0}"
    return 0
  fi

  _tmp=$(mktemp "$ACTIVE_DIR/.scope.conf.tmp.XXXXXX") || emit_error "Cannot create staging file in module directory"
  _removed_flag=$(LC_ALL=C awk -v target="$_entry" -v out="$_tmp" '
    {
      line = $0
      stripped = line
      sub(/#.*/, "", stripped)
      sub(/^[ \t\r\v\f]+/, "", stripped)
      sub(/[ \t\r\v\f]+$/, "", stripped)
      if (stripped == target) {
        removed++
        next
      }
      print line > out
    }
    END {
      close(out)
      print removed + 0
    }
  ' "$SCOPE_FILE")

  if [ "${_removed_flag:-0}" -eq 0 ]; then
    rm -f -- "$_tmp"
    _cur=$(parse_scope_file "$SCOPE_FILE" 2>/dev/null || true)
    _count=$(printf '%s\n' "$_cur" | awk 'NF { c++ } END { print c + 0 }')
    emit_b64 "{\"ok\":true,\"entry\":$(json_str "$_entry"),\"removed\":false,\"count\":$_count}"
    return 0
  fi

  if ! _parsed=$(parse_scope_file "$_tmp"); then
    rm -f -- "$_tmp"
    emit_error "$_parsed"
  fi
  if ! chmod 0600 "$_tmp" || ! mv -f "$_tmp" "$SCOPE_FILE"; then
    rm -f -- "$_tmp"
    emit_error "Atomic replacement of scope.conf failed"
  fi
  _count=$(printf '%s\n' "$_parsed" | awk 'NF { c++ } END { print c + 0 }')
  emit_b64 "{\"ok\":true,\"entry\":$(json_str "$_entry"),\"removed\":true,\"count\":$_count}"
}

# ---------------- Subcommand: restart <pkg> ----------------
cmd_restart() {
  _pkg="$1"
  is_valid_package "$_pkg" || emit_error "Invalid package name"
  if am force-stop "$_pkg" >/dev/null 2>&1; then
    emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"stopped\":true}"
  else
    emit_error "Failed to force-stop $_pkg"
  fi
}

# Strict tool JSON filename validation (no path separators, no '..' or hidden dotfiles).
is_valid_tool_filename() {
  _fn="$1"
  [ -n "$_fn" ] && [ "${#_fn}" -le 200 ] || return 1
  case "$_fn" in
    .*|*..*|*/*) return 1 ;;
  esac
  printf '%s\n' "$_fn" | LC_ALL=C awk '
    NR == 1 && /^[A-Za-z0-9][A-Za-z0-9._-]*\.json$/ { ok = 1 }
    END { exit (ok ? 0 : 1) }
  '
}

# Resolve internal capture directory with /proc/1/root/data/user/0 mount-namespace fallback.
resolve_internal_capture_dir() {
  _pkg="$1"
  _direct="$DATA_ROOT/$_pkg/files/aha_captures"
  if [ -d "$_direct" ] && [ ! -L "$_direct" ]; then
    printf '%s' "$_direct"
    return 0
  fi
  _ns_fallback="$PROC1_DATA_ROOT/$_pkg/files/aha_captures"
  if [ -d "$_ns_fallback" ] && [ ! -L "$_ns_fallback" ]; then
    printf '%s' "$_ns_fallback"
    return 0
  fi
  printf '%s' "$_direct"
}

# Read raw mode directive ("drop" | "auth_only" | "errors_only") from settled_endpoints.txt.
read_settled_raw_mode() {
  _mf="$1"
  if [ ! -f "$_mf" ] || [ -L "$_mf" ]; then
    printf 'drop'
    return 0
  fi
  LC_ALL=C awk '
    BEGIN { mode = "drop" }
    {
      s = tolower($0)
      if (s ~ /^[ \t]*#/) {
        if (index(s, "mode=auth_only") > 0 || index(s, "mode=auth-only") > 0 || index(s, "mode=silent") > 0) {
          mode = "auth_only"
        } else if (index(s, "mode=errors_only") > 0 || index(s, "mode=errors-only") > 0) {
          mode = "errors_only"
        } else if (index(s, "mode=drop") > 0 || index(s, "mode=full") > 0) {
          mode = "drop"
        }
      }
    }
    END { printf "%s", mode }
  ' "$_mf"
}

raw_mode_to_external() {
  case "$1" in
    auth_only) printf 'auth_only' ;;
    errors_only) printf 'errors_only' ;;
    *) printf 'full' ;;
  esac
}

# Count complete & partial entries in captured_endpoints.idx (supports v1 & v2).
# Outputs "<complete> <partial>".
count_captured_index_counts() {
  _idx="$1"
  if [ ! -f "$_idx" ] || [ -L "$_idx" ]; then
    printf '0 0'
    return 0
  fi
  LC_ALL=C awk -F '\t' '
    BEGIN { is_v1 = 0; comp = 0; part = 0 }
    /^[ \t]*#/ {
      if (index($0, "captured_index.v1") > 0) is_v1 = 1
      else if (index($0, "captured_index.v2") > 0) is_v1 = 0
      next
    }
    /^[ \t]*$/ { next }
    {
      c = tolower($2)
      gsub(/^[ \t]+|[ \t]+$/, "", c)
      if (!is_v1 && NF >= 6) {
        if (c == "2") comp++
        else if (c == "1") part++
      } else {
        if (c == "1" || c == "true" || c == "2") comp++
      }
    }
    END { printf "%d %d", comp + 0, part + 0 }
  ' "$_idx"
}

# Read dedup_mode ("once_complete" | "off") from capture_policy.conf.
read_policy_dedup_mode() {
  _pf="$1"
  if [ ! -f "$_pf" ] || [ -L "$_pf" ]; then
    printf 'once_complete'
    return 0
  fi
  LC_ALL=C awk '
    BEGIN { m = "once_complete" }
    /^[ \t]*#/ || /^[ \t]*$/ { next }
    {
      line = $0
      sub(/#.*/, "", line)
      idx = index(line, "=")
      if (idx <= 1) next
      k = tolower(substr(line, 1, idx - 1))
      v = tolower(substr(line, idx + 1))
      gsub(/^[ \t]+|[ \t]+$/, "", k)
      gsub(/^[ \t]+|[ \t]+$/, "", v)
      if (k == "dedup_mode") {
        if (v == "off" || v == "none" || v == "disabled") m = "off"
        else if (v == "once_complete" || v == "on") m = "once_complete"
      }
    }
    END { printf "%s", m }
  ' "$_pf"
}

# Read upgrade_on_new_params ("true" | "false") from capture_policy.conf.
read_policy_upgrade_params() {
  _pf="$1"
  if [ ! -f "$_pf" ] || [ -L "$_pf" ]; then
    printf 'true'
    return 0
  fi
  LC_ALL=C awk '
    BEGIN { u = "true" }
    /^[ \t]*#/ || /^[ \t]*$/ { next }
    {
      line = $0
      sub(/#.*/, "", line)
      idx = index(line, "=")
      if (idx <= 1) next
      k = tolower(substr(line, 1, idx - 1))
      v = tolower(substr(line, idx + 1))
      gsub(/^[ \t]+|[ \t]+$/, "", k)
      gsub(/^[ \t]+|[ \t]+$/, "", v)
      if (k == "upgrade_on_new_params") {
        if (v == "false" || v == "0" || v == "off" || v == "no") u = "false"
        else if (v == "true" || v == "1" || v == "on" || v == "yes") u = "true"
      }
    }
    END { printf "%s", u }
  ' "$_pf"
}

# Read allow_protobuf ("true" | "false") from capture_policy.conf.
read_policy_allow_protobuf() {
  _pf="$1"
  if [ ! -f "$_pf" ] || [ -L "$_pf" ]; then
    printf 'false'
    return 0
  fi
  LC_ALL=C awk '
    BEGIN { ap = "false" }
    /^[ \t]*#/ || /^[ \t]*$/ { next }
    {
      line = $0
      sub(/#.*/, "", line)
      idx = index(line, "=")
      if (idx <= 1) next
      k = tolower(substr(line, 1, idx - 1))
      v = tolower(substr(line, idx + 1))
      gsub(/^[ \t]+|[ \t]+$/, "", k)
      gsub(/^[ \t]+|[ \t]+$/, "", v)
      if (k == "allow_protobuf") {
        if (v == "true" || v == "1" || v == "on" || v == "yes") ap = "true"
        else if (v == "false" || v == "0" || v == "off" || v == "no") ap = "false"
      }
    }
    END { printf "%s", ap }
  ' "$_pf"
}

is_valid_policy_pattern() {
  _pat="$1"
  [ -n "$_pat" ] && [ "${#_pat}" -le 255 ] || return 1
  printf '%s\n' "$_pat" | LC_ALL=C awk '
    NR == 1 && /^[A-Za-z0-9_.:\/*{}\-\[\] ]+$/ && $0 !~ /^[ \t]*$/ { ok = 1 }
    END { exit (ok ? 0 : 1) }
  '
}

is_valid_endpoint_key() {
  _ek="$1"
  [ -n "$_ek" ] && [ "${#_ek}" -le 255 ] || return 1
  printf '%s\n' "$_ek" | LC_ALL=C awk '
    NR == 1 && /^[A-Za-z]+ [A-Za-z0-9._:\/{}\-\[\]~@+%]+$/ { ok = 1 }
    END { exit (ok ? 0 : 1) }
  '
}

# Resolve preferred capture directory for a package (existing ext -> existing int -> ext).
resolve_pkg_capture_dir() {
  _pkg="$1"
  _ext_dir="$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures"
  _int_dir=$(resolve_internal_capture_dir "$_pkg")
  if [ -d "$_ext_dir" ] && [ ! -L "$_ext_dir" ]; then
    printf '%s' "$_ext_dir"
  elif [ -d "$_int_dir" ] && [ ! -L "$_int_dir" ]; then
    printf '%s' "$_int_dir"
  else
    printf '%s' "$_ext_dir"
  fi
}

# ---------------- Subcommand: captures ----------------
cmd_captures() {
  _pkgs=""
  if _parsed=$(parse_scope_file "$SCOPE_FILE"); then
    if [ -n "$_parsed" ]; then
      _pkgs=$(printf '%s\n' "$_parsed" | sed 's/:.*//' | LC_ALL=C sort -u)
    fi
  fi

  _arr="["
  _first="1"
  if [ -n "$_pkgs" ]; then
    _old_ifs="$IFS"
    IFS='
'
    for _pkg in $_pkgs; do
      is_valid_package "$_pkg" || continue
      _ext_dir="$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures"
      _int_dir=$(resolve_internal_capture_dir "$_pkg")
      _shards="0"
      _total_bytes="0"
      _latest_mtime="0"
      _primary_path="$_ext_dir"
      _ext_shards="0"
      _int_shards="0"

      for _dir in "$_ext_dir" "$_int_dir"; do
        [ -d "$_dir" ] && [ ! -L "$_dir" ] || continue
        for _f in "$_dir"/capture-*.jsonl; do
          [ -f "$_f" ] && [ ! -L "$_f" ] || continue
          _sm=$(stat_size_mtime "$_f")
          _fsz=${_sm%% *}
          _fmt=${_sm#* }
          is_uint "$_fsz" || _fsz=0
          is_uint "$_fmt" || _fmt=0
          _shards=$((_shards + 1))
          _total_bytes=$((_total_bytes + _fsz))
          if [ "$_dir" = "$_ext_dir" ]; then
            _ext_shards=$((_ext_shards + 1))
          else
            _int_shards=$((_int_shards + 1))
          fi
          if [ "$_fmt" -ge "$_latest_mtime" ]; then
            _latest_mtime="$_fmt"
            _primary_path="$_dir"
          fi
        done
      done

      if [ "$_ext_shards" -eq 0 ] && [ "$_int_shards" -gt 0 ]; then
        _primary_path="$_int_dir"
      fi

      _cap_raw_mode=$(read_settled_raw_mode "$_primary_path/settled_endpoints.txt")
      _cap_ext_mode=$(raw_mode_to_external "$_cap_raw_mode")
      _cap_dedup=$(read_policy_dedup_mode "$_primary_path/capture_policy.conf")
      _idx_counts=$(count_captured_index_counts "$_primary_path/captured_endpoints.idx")
      _cap_unique=${_idx_counts%% *}
      _cap_partial=${_idx_counts#* }
      if [ "${_cap_unique:-0}" -eq 0 ] && [ "${_cap_partial:-0}" -eq 0 ]; then
        if [ "$_primary_path" = "$_ext_dir" ]; then
          _idx_counts=$(count_captured_index_counts "$_int_dir/captured_endpoints.idx")
        else
          _idx_counts=$(count_captured_index_counts "$_ext_dir/captured_endpoints.idx")
        fi
        _cap_unique=${_idx_counts%% *}
        _cap_partial=${_idx_counts#* }
      fi
      is_uint "$_cap_unique" || _cap_unique="0"
      is_uint "$_cap_partial" || _cap_partial="0"

      [ "$_first" = "1" ] || _arr="$_arr,"
      _first="0"
      _arr="$_arr{\"package\":$(json_str "$_pkg"),\"shards\":$_shards,\"external_shards\":$_ext_shards,\"internal_shards\":$_int_shards,\"total_bytes\":$_total_bytes,\"latest_mtime\":$_latest_mtime,\"capture_mode\":$(json_str "$_cap_ext_mode"),\"dedup_mode\":$(json_str "$_cap_dedup"),\"captured_unique_endpoints\":$_cap_unique,\"captured_partial_endpoints\":$_cap_partial,\"path\":$(json_str "$_primary_path")}"
    done
    IFS="$_old_ifs"
  fi
  _arr="$_arr]"

  emit_b64 "{\"ok\":true,\"apps\":$_arr}"
}

# Find the latest capture-*.jsonl shard for a validated package.
find_latest_shard() {
  _pkg="$1"
  _best=""
  _best_mtime="-1"
  _int_dir=$(resolve_internal_capture_dir "$_pkg")
  for _dir in "$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures" "$_int_dir"; do
    [ -d "$_dir" ] && [ ! -L "$_dir" ] || continue
    for _f in "$_dir"/capture-*.jsonl; do
      [ -f "$_f" ] && [ ! -L "$_f" ] || continue
      _sm=$(stat_size_mtime "$_f")
      _fmt=${_sm#* }
      is_uint "$_fmt" || _fmt=0
      if [ -z "$_best" ] || [ "$_fmt" -gt "$_best_mtime" ]; then
        _best="$_f"
        _best_mtime="$_fmt"
      elif [ "$_fmt" -eq "$_best_mtime" ]; then
        # Tie-break lexicographically (capture-%013d-%04d.jsonl sorts chronologically).
        _b1=$(basename "$_best")
        _b2=$(basename "$_f")
        if [ "$(printf '%s\n%s\n' "$_b1" "$_b2" | LC_ALL=C sort | tail -n 1)" = "$_b2" ]; then
          _best="$_f"
        fi
      fi
    done
  done
  printf '%s' "$_best"
}

# ---------------- Subcommand: capture-tail <pkg> [limit] ----------------
cmd_capture_tail() {
  _pkg="$1"
  _limit="${2:-20}"
  is_valid_package "$_pkg" || emit_error "Invalid package name"
  is_uint "$_limit" && [ "$_limit" -ge 1 ] || emit_error "Invalid limit"
  [ "$_limit" -le 50 ] || _limit=50

  _latest=$(find_latest_shard "$_pkg")
  if [ -z "$_latest" ]; then
    emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"shard_path\":\"\",\"shard_name\":\"\",\"limit\":$_limit,\"lines\":[]}"
    return 0
  fi

  _sname=$(basename "$_latest")
  _pkg_json=$(json_str "$_pkg")
  _path_json=$(json_str "$_latest")
  _sname_json=$(json_str "$_sname")
  {
    printf '{"ok":true,"package":%s,"shard_path":%s,"shard_name":%s,"limit":%s,"lines":' \
      "$_pkg_json" "$_path_json" "$_sname_json" "$_limit"
    tail -n "$_limit" "$_latest" 2>/dev/null | lines_to_json_array
    printf '}'
  } | emit_b64_stdin
}

# ---------------- Subcommand: capture-export <pkg> ----------------
cmd_capture_export() {
  _pkg="$1"
  is_valid_package "$_pkg" || emit_error "Invalid package name"

  _export_dir="$SDCARD_ROOT/Download/AhaCaptures/$_pkg"
  _ext_dir="$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures"
  _int_dir=$(resolve_internal_capture_dir "$_pkg")

  _exported="0"
  _bytes="0"

  for _dir in "$_ext_dir" "$_int_dir"; do
    [ -d "$_dir" ] && [ ! -L "$_dir" ] || continue
    for _f in "$_dir"/capture-*.jsonl; do
      [ -f "$_f" ] && [ ! -L "$_f" ] || continue
      if [ "$_exported" -eq 0 ]; then
        mkdir -p "$_export_dir" || emit_error "Cannot create export directory"
      fi
      _bn=$(basename "$_f")
      _dst="$_export_dir/$_bn"
      if [ "$_dir" = "$_int_dir" ] && [ -e "$_dst" ]; then
        _dst="$_export_dir/internal-$_bn"
      fi
      cp -f "$_f" "$_dst" || emit_error "Failed to copy $_bn"
      _sm=$(stat_size_mtime "$_dst")
      _fsz=${_sm%% *}
      is_uint "$_fsz" || _fsz=0
      _exported=$((_exported + 1))
      _bytes=$((_bytes + _fsz))
    done
  done

  emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"export_dir\":$(json_str "$_export_dir"),\"exported_files\":$_exported,\"total_bytes\":$_bytes}"
}

# ---------------- Subcommand: capture-clear <pkg> ----------------
cmd_capture_clear() {
  _pkg="$1"
  is_valid_package "$_pkg" || emit_error "Invalid package name"

  _int_dir=$(resolve_internal_capture_dir "$_pkg")
  _deleted="0"
  _idx_cleared="false"
  for _dir in "$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures" "$_int_dir"; do
    [ -d "$_dir" ] && [ ! -L "$_dir" ] || continue
    for _f in "$_dir"/capture-*.jsonl; do
      [ -f "$_f" ] && [ ! -L "$_f" ] || continue
      if rm -f -- "$_f"; then
        _deleted=$((_deleted + 1))
      fi
    done
    if [ -f "$_dir/captured_endpoints.idx" ] && [ ! -L "$_dir/captured_endpoints.idx" ]; then
      if rm -f -- "$_dir/captured_endpoints.idx"; then
        _idx_cleared="true"
      fi
    fi
    for _tf in "$_dir"/.captured_endpoints.idx.tmp*; do
      [ -f "$_tf" ] && [ ! -L "$_tf" ] || continue
      rm -f -- "$_tf" 2>/dev/null || true
    done
  done

  emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"deleted_files\":$_deleted,\"index_cleared\":$_idx_cleared}"
}

# ---------------- Subcommand: tools ----------------
cmd_tools() {
  _max_files="64"
  _max_file_bytes="524288"
  _agent_cmd="AHA_RAW_JSON=1 sh /data/adb/modules/$MOD_ID/webui.sh tools"
  _tdir_json=$(json_str "$TOOLS_DIR")
  _sdir_json=$(json_str "$SDCARD_TOOLS_DIR")
  _acmd_json=$(json_str "$_agent_cmd")

  {
    printf '{"ok":true,"storage_dirs":[%s,%s],"agent_command":%s,"files":[' \
      "$_tdir_json" "$_sdir_json" "$_acmd_json"
    _first="1"
    _count="0"
    for _src_tag in module adb; do
      if [ "$_src_tag" = "module" ]; then
        _tdir="$TOOLS_DIR"
      else
        _tdir="$SDCARD_TOOLS_DIR"
      fi
      [ -d "$_tdir" ] && [ ! -L "$_tdir" ] || continue
      for _f in "$_tdir"/*.json; do
        [ -f "$_f" ] && [ ! -L "$_f" ] || continue
        [ "$_count" -lt "$_max_files" ] || break
        _bn=$(basename "$_f")
        is_valid_tool_filename "$_bn" || continue
        _sm=$(stat_size_mtime "$_f")
        _fsz=${_sm%% *}
        _fmt=${_sm#* }
        is_uint "$_fsz" || _fsz=0
        is_uint "$_fmt" || _fmt=0
        if [ "$_fsz" -eq 0 ] || [ "$_fsz" -gt "$_max_file_bytes" ]; then
          continue
        fi
        [ "$_first" = "1" ] || printf ','
        _first="0"
        _count=$((_count + 1))
        printf '{"source":%s,"name":%s,"path":%s,"bytes":%s,"mtime":%s,"content_b64":"' \
          "$(json_str "$_src_tag")" "$(json_str "$_bn")" "$(json_str "$_f")" "$_fsz" "$_fmt"
        base64 < "$_f" 2>/dev/null | tr -d '\r\n'
        printf '"}'
      done
    done
    printf ']}'
  } | emit_b64_stdin
}

# ---------------- Subcommand: tool-delete <source> <filename> ----------------
cmd_tool_delete() {
  _src_tag="$1"
  _fname="$2"
  case "$_src_tag" in
    module) _tdir="$TOOLS_DIR" ;;
    adb|download) _tdir="$SDCARD_TOOLS_DIR" ;;
    *) emit_error "Invalid tool source: must be adb or module" ;;
  esac
  is_valid_tool_filename "$_fname" || emit_error "Invalid tool filename"
  [ -d "$_tdir" ] && [ ! -L "$_tdir" ] || emit_error "Tool directory unavailable"

  _target="$_tdir/$_fname"
  [ -f "$_target" ] && [ ! -L "$_target" ] || emit_error "Tool file not found"
  rm -f -- "$_target" || emit_error "Failed to delete tool file"
  emit_b64 "{\"ok\":true,\"source\":$(json_str "$_src_tag"),\"name\":$(json_str "$_fname"),\"deleted\":true}"
}

# Extract "<package>\t<endpoint_key>" rules from a contract JSON file using portable awk.
extract_settled_rules_from_json() {
  _jfile="$1"
  _stem="$2"
  LC_ALL=C awk -v stem="$_stem" '
    BEGIN {
      pkg = ""
      if (stem ~ /^[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+$/) pkg = stem
    }
    {
      buf = buf " " $0
    }
    END {
      # Walk quoted key-value tokens sequentially
      s = buf
      in_ignore_arr = 0
      while (match(s, /"[^"\\]*"/)) {
        tok = substr(s, RSTART + 1, RLENGTH - 2)
        s = substr(s, RSTART + RLENGTH)

        # Detect end of ignore array before next token
        if (in_ignore_arr && match(s, /^[ \t\r\n]*\]/)) {
          # handled after current token
        }

        if (tok == "package_name" || tok == "package") {
          if (match(s, /^[ \t\r\n]*:[ \t\r\n]*"[^"\\]*"/)) {
            val = substr(s, RSTART, RLENGTH)
            sub(/^[ \t\r\n]*:[ \t\r\n]*"/, "", val)
            sub(/"$/, "", val)
            if (val ~ /^[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+$/) {
              pkg = val
            }
            s = substr(s, RSTART + RLENGTH)
          }
          continue
        }

        if (tok == "endpoint_key" || tok == "endpoint") {
          if (match(s, /^[ \t\r\n]*:[ \t\r\n]*"[^"\\]*"/)) {
            val = substr(s, RSTART, RLENGTH)
            sub(/^[ \t\r\n]*:[ \t\r\n]*"/, "", val)
            sub(/"$/, "", val)
            if (pkg != "" && val ~ /^[A-Z*]+ [^\t\r\n]+$/) {
              print pkg "\t" val
            }
            s = substr(s, RSTART + RLENGTH)
          }
          continue
        }

        if (tok == "noise_endpoints_excluded" || tok == "ignore_endpoints" || tok == "settled_endpoints") {
          if (match(s, /^[ \t\r\n]*:[ \t\r\n]*\[[^\]]*\]/)) {
            arr = substr(s, RSTART, RLENGTH)
            s = substr(s, RSTART + RLENGTH)
            while (match(arr, /"[A-Z*]+ [a-zA-Z0-9._-]+\/[^"\\]*"/)) {
              raw_item = substr(arr, RSTART + 1, RLENGTH - 2)
              nparts = split(raw_item, parts, /[ \t]+/)
              if (pkg != "" && nparts >= 2) print pkg "\t" parts[1] " " parts[2]
              arr = substr(arr, RSTART + RLENGTH)
            }
          }
          continue
        }
      }
    }
  ' "$_jfile"
}

# Align UID:GID and SELinux MCS context on root-written files inside an app's capture directory
# so untrusted_app can always read settled_endpoints.txt under Android FUSE + SELinux Enforcing.
fix_app_file_perms() {
  _dst_dir="$1"
  _manifest="$2"
  _pkg="$3"
  _bn=$(basename "$_manifest")

  _media_pkg_dir="$DATA_MEDIA_ROOT/Android/data/$_pkg"
  _media_cap_dir="$_media_pkg_dir/files/aha_captures"
  _media_file="$_media_cap_dir/$_bn"

  if [ "$_dst_dir" = "$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures" ] && [ -f "$_media_file" ] && [ ! -L "$_media_file" ]; then
    _ref_dir=""
    if [ -d "$_media_cap_dir" ]; then
      _ref_dir="$_media_cap_dir"
    elif [ -d "$_media_pkg_dir" ]; then
      _ref_dir="$_media_pkg_dir"
    fi
    if [ -n "$_ref_dir" ]; then
      _ug=$(stat -c '%u:%g' "$_ref_dir" 2>/dev/null || true)
      _ctx=$(stat -c '%C' "$_ref_dir" 2>/dev/null || true)
      case "$_ug" in
        [0-9]*:[0-9]*)
          chown "$_ug" "$_media_file" 2>/dev/null || true
          ;;
      esac
      if [ -n "$_ctx" ] && [ "$_ctx" != "?" ] && command -v chcon >/dev/null 2>&1; then
        chcon "$_ctx" "$_media_file" 2>/dev/null || true
      fi
      chmod 0660 "$_media_file" 2>/dev/null || chmod 0644 "$_media_file" 2>/dev/null || true
      return 0
    fi
  fi

  _dir_ug=$(stat -c '%u:%g' "$_dst_dir" 2>/dev/null || true)
  case "$_dir_ug" in
    0:0|"") ;;
    [0-9]*:[0-9]*)
      chown "$_dir_ug" "$_manifest" 2>/dev/null || true
      ;;
  esac
  _dir_ctx=$(stat -c '%C' "$_dst_dir" 2>/dev/null || true)
  if [ -n "$_dir_ctx" ] && [ "$_dir_ctx" != "?" ] && command -v chcon >/dev/null 2>&1; then
    chcon "$_dir_ctx" "$_manifest" 2>/dev/null || true
  fi
  chmod 0644 "$_manifest" 2>/dev/null || true
}

# ---------------- Subcommand: sync-settled [pkg] ----------------
cmd_sync_settled() {
  _target_pkg="$1"
  if [ -n "$_target_pkg" ]; then
    is_valid_package "$_target_pkg" || emit_error "Invalid package name"
  fi

  _tmp_dir=$(mktemp -d "${TMPDIR:-/tmp}/aha_settled.XXXXXX" 2>/dev/null || mktemp -d "$ACTIVE_DIR/.aha_settled.XXXXXX") || emit_error "Cannot create temp workspace"
  _pairs_file="$_tmp_dir/pairs.tsv"
  : > "$_pairs_file"

  for _tdir in "$TOOLS_DIR" "$SDCARD_TOOLS_DIR"; do
    [ -d "$_tdir" ] && [ ! -L "$_tdir" ] || continue
    for _f in "$_tdir"/*.json; do
      [ -f "$_f" ] && [ ! -L "$_f" ] || continue
      _bn=$(basename "$_f")
      is_valid_tool_filename "$_bn" || continue
      _sz=$(wc -c < "$_f" 2>/dev/null | tr -dc '0-9')
      [ -n "$_sz" ] && [ "$_sz" -gt 0 ] && [ "$_sz" -le 524288 ] || continue
      _stem="${_bn%.json}"
      extract_settled_rules_from_json "$_f" "$_stem" >> "$_pairs_file"
    done
  done

  _pkgs=$(LC_ALL=C awk -F '\t' -v tp="$_target_pkg" '
    NF >= 2 && $1 != "" && (tp == "" || $1 == tp) { seen[$1] = 1 }
    END { for (p in seen) print p }
  ' "$_pairs_file" | LC_ALL=C sort)

  _synced_json="["
  _first="1"
  if [ -n "$_pkgs" ]; then
    _old_ifs="$IFS"
    IFS='
'
    for _pkg in $_pkgs; do
      is_valid_package "$_pkg" || continue
      _rules_file="$_tmp_dir/rules_$_pkg.txt"
      LC_ALL=C awk -F '\t' -v p="$_pkg" '$1 == p && NF >= 2 { print $2 }' "$_pairs_file" \
        | LC_ALL=C sort -u | head -n 512 > "$_rules_file"
      _rcount=$(wc -l < "$_rules_file" | tr -dc '0-9')
      [ -n "$_rcount" ] || _rcount=0

      _ext_dir="$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures"
      _int_dir=$(resolve_internal_capture_dir "$_pkg")
      _dst_dir="$_ext_dir"
      if [ -d "$_ext_dir" ] && [ ! -L "$_ext_dir" ]; then
        _dst_dir="$_ext_dir"
      elif [ -d "$_int_dir" ] && [ ! -L "$_int_dir" ]; then
        _dst_dir="$_int_dir"
      else
        mkdir -p "$_ext_dir" 2>/dev/null || continue
        _dst_dir="$_ext_dir"
      fi

      _manifest="$_dst_dir/settled_endpoints.txt"
      [ ! -L "$_manifest" ] || continue
      _keep_mode=$(read_settled_raw_mode "$_manifest")
      _stage=$(mktemp "$_dst_dir/.settled.tmp.XXXXXX" 2>/dev/null) || continue
      {
        printf '%s\n' "# Auto-synced by AHA from settled contracts"
        printf '# mode=%s\n' "$_keep_mode"
        cat "$_rules_file"
      } > "$_stage"
      chmod 0644 "$_stage" 2>/dev/null || true
      if mv -f "$_stage" "$_manifest"; then
        fix_app_file_perms "$_dst_dir" "$_manifest" "$_pkg"
        _ext_mode=$(raw_mode_to_external "$_keep_mode")
        [ "$_first" = "1" ] || _synced_json="$_synced_json,"
        _first="0"
        _synced_json="$_synced_json{\"package\":$(json_str "$_pkg"),\"rules\":$_rcount,\"mode\":$(json_str "$_ext_mode"),\"path\":$(json_str "$_manifest")}"
      else
        rm -f -- "$_stage"
      fi
    done
    IFS="$_old_ifs"
  fi
  _synced_json="$_synced_json]"

  rm -rf -- "$_tmp_dir"
  emit_b64 "{\"ok\":true,\"synced\":$_synced_json}"
}

# ---------------- Subcommand: capture-mode <pkg> [get|full|auth_only|errors_only] ----------------
cmd_capture_mode() {
  _pkg="$1"
  _action="${2:-get}"
  is_valid_package "$_pkg" || emit_error "Invalid package name"

  case "$_action" in
    get|full|drop|auth_only|errors_only) ;;
    *) emit_error "Invalid capture mode: must be get, full, auth_only, or errors_only" ;;
  esac

  _dst_dir=$(resolve_pkg_capture_dir "$_pkg")
  _manifest="$_dst_dir/settled_endpoints.txt"
  [ ! -L "$_manifest" ] || emit_error "Manifest path must not be a symlink"

  if [ "$_action" = "get" ]; then
    _raw_mode=$(read_settled_raw_mode "$_manifest")
    _ext_mode=$(raw_mode_to_external "$_raw_mode")
    _rcount=0
    if [ -f "$_manifest" ]; then
      _rcount=$(LC_ALL=C awk '!/^[ \t]*#/ && NF > 0 { c++ } END { print c + 0 }' "$_manifest")
    fi
    emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"mode\":$(json_str "$_ext_mode"),\"raw_mode\":$(json_str "$_raw_mode"),\"rules\":$_rcount,\"path\":$(json_str "$_manifest")}"
    return 0
  fi

  case "$_action" in
    full|drop) _new_raw="drop" ;;
    auth_only) _new_raw="auth_only" ;;
    errors_only) _new_raw="errors_only" ;;
  esac
  _new_ext=$(raw_mode_to_external "$_new_raw")

  mkdir -p "$_dst_dir" 2>/dev/null || emit_error "Cannot create capture directory"
  _stage=$(mktemp "$_dst_dir/.settled.mode.tmp.XXXXXX" 2>/dev/null) || emit_error "Cannot create staging file"
  {
    printf '%s\n' "# Auto-synced by AHA from settled contracts"
    printf '# mode=%s\n' "$_new_raw"
    if [ -f "$_manifest" ]; then
      LC_ALL=C awk '
        /^[ \t]*#/ { next }
        NF > 0 { print $0 }
      ' "$_manifest"
    fi
  } > "$_stage"
  chmod 0644 "$_stage" 2>/dev/null || true
  if ! mv -f "$_stage" "$_manifest"; then
    rm -f -- "$_stage"
    emit_error "Failed to update settled_endpoints.txt"
  fi
  fix_app_file_perms "$_dst_dir" "$_manifest" "$_pkg"

  _rcount=$(LC_ALL=C awk '!/^[ \t]*#/ && NF > 0 { c++ } END { print c + 0 }' "$_manifest")
  emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"mode\":$(json_str "$_new_ext"),\"raw_mode\":$(json_str "$_new_raw"),\"rules\":$_rcount,\"path\":$(json_str "$_manifest")}"
}

# Emit current capture_policy.conf + settled + captured index summary for a package.
emit_capture_policy_summary() {
  _pkg="$1"
  _dst_dir="$2"
  _policy="$_dst_dir/capture_policy.conf"
  _manifest="$_dst_dir/settled_endpoints.txt"
  _idx_file="$_dst_dir/captured_endpoints.idx"

  _raw_mode=$(read_settled_raw_mode "$_manifest")
  _ext_mode=$(raw_mode_to_external "$_raw_mode")
  _dedup_mode=$(read_policy_dedup_mode "$_policy")
  _upgrade_params=$(read_policy_upgrade_params "$_policy")
  _allow_protobuf=$(read_policy_allow_protobuf "$_policy")

  _settled_cnt=0
  if [ -f "$_manifest" ] && [ ! -L "$_manifest" ]; then
    _settled_cnt=$(LC_ALL=C awk '!/^[ \t]*#/ && NF > 0 { c++ } END { print c + 0 }' "$_manifest")
  fi
  _idx_counts=$(count_captured_index_counts "$_idx_file")
  _cap_comp=${_idx_counts%% *}
  _cap_part=${_idx_counts#* }
  is_uint "$_cap_comp" || _cap_comp=0
  is_uint "$_cap_part" || _cap_part=0

  _inc_json="[]"
  _exc_json="[]"
  _bin_json="[]"
  if [ -f "$_policy" ] && [ ! -L "$_policy" ]; then
    _inc_lines=$(LC_ALL=C awk '
      /^[ \t]*#/ || /^[ \t]*$/ { next }
      {
        line = $0; sub(/#.*/, "", line)
        idx = index(line, "=")
        if (idx <= 1) next
        k = tolower(substr(line, 1, idx - 1)); gsub(/^[ \t]+|[ \t]+$/, "", k)
        v = substr(line, idx + 1); gsub(/^[ \t]+|[ \t]+$/, "", v)
        if (k == "include" && v != "") print v
      }
    ' "$_policy")
    if [ -n "$_inc_lines" ]; then
      _inc_json=$(printf '%s\n' "$_inc_lines" | lines_to_json_array)
    fi
    _exc_lines=$(LC_ALL=C awk '
      /^[ \t]*#/ || /^[ \t]*$/ { next }
      {
        line = $0; sub(/#.*/, "", line)
        idx = index(line, "=")
        if (idx <= 1) next
        k = tolower(substr(line, 1, idx - 1)); gsub(/^[ \t]+|[ \t]+$/, "", k)
        v = substr(line, idx + 1); gsub(/^[ \t]+|[ \t]+$/, "", v)
        if (k == "exclude" && v != "") print v
      }
    ' "$_policy")
    if [ -n "$_exc_lines" ]; then
      _exc_json=$(printf '%s\n' "$_exc_lines" | lines_to_json_array)
    fi
    _bin_lines=$(LC_ALL=C awk '
      /^[ \t]*#/ || /^[ \t]*$/ { next }
      {
        line = $0; sub(/#.*/, "", line)
        idx = index(line, "=")
        if (idx <= 1) next
        k = tolower(substr(line, 1, idx - 1)); gsub(/^[ \t]+|[ \t]+$/, "", k)
        v = substr(line, idx + 1); gsub(/^[ \t]+|[ \t]+$/, "", v)
        if (k == "allow_binary_pattern" && v != "") print v
      }
    ' "$_policy")
    if [ -n "$_bin_lines" ]; then
      _bin_json=$(printf '%s\n' "$_bin_lines" | lines_to_json_array)
    fi
  fi

  emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"capture_mode\":$(json_str "$_ext_mode"),\"dedup_mode\":$(json_str "$_dedup_mode"),\"upgrade_on_new_params\":$_upgrade_params,\"allow_protobuf\":$_allow_protobuf,\"include\":$_inc_json,\"exclude\":$_exc_json,\"allow_binary_pattern\":$_bin_json,\"settled_rules\":$_settled_cnt,\"captured_complete\":$_cap_comp,\"captured_partial\":$_cap_part,\"policy_path\":$(json_str "$_policy")}"
}

# ---------------- Subcommand: capture-policy <pkg> <action> [args...] ----------------
cmd_capture_policy() {
  _pkg="$1"
  _action="${2:-show}"
  _arg1="${3:-}"
  _arg2="${4:-}"
  _arg3="${5:-}"
  is_valid_package "$_pkg" || emit_error "Invalid package name"

  _dst_dir=$(resolve_pkg_capture_dir "$_pkg")
  _policy="$_dst_dir/capture_policy.conf"
  [ ! -L "$_policy" ] || emit_error "Policy path must not be a symlink"

  if [ "$_action" = "show" ]; then
    emit_capture_policy_summary "$_pkg" "$_dst_dir"
    return 0
  fi

  _cur_dedup=$(read_policy_dedup_mode "$_policy")
  _cur_upgrade=$(read_policy_upgrade_params "$_policy")
  _cur_allow_pb=$(read_policy_allow_protobuf "$_policy")
  _new_dedup="$_cur_dedup"
  _new_upgrade="$_cur_upgrade"
  _new_allow_pb="$_cur_allow_pb"
  _add_inc=""
  _add_exc=""
  _add_bin=""
  _rm_pat=""
  _clear_rules="0"

  case "$_action" in
    set)
      if [ -n "$_arg1" ] && [ "$_arg1" != "-" ]; then
        case "$_arg1" in
          once_complete|off) _new_dedup="$_arg1" ;;
          *) emit_error "Invalid dedup_mode: must be once_complete, off, or -" ;;
        esac
      fi
      if [ -n "$_arg2" ] && [ "$_arg2" != "-" ]; then
        case "$_arg2" in
          true|on|1) _new_upgrade="true" ;;
          false|off|0) _new_upgrade="false" ;;
          *) emit_error "Invalid upgrade_on_new_params: must be true, false, on, off, or -" ;;
        esac
      fi
      if [ -n "$_arg3" ] && [ "$_arg3" != "-" ]; then
        case "$_arg3" in
          true|on|1) _new_allow_pb="true" ;;
          false|off|0) _new_allow_pb="false" ;;
          *) emit_error "Invalid allow_protobuf: must be true, false, on, off, or -" ;;
        esac
      fi
      ;;
    include)
      is_valid_policy_pattern "$_arg1" || emit_error "Invalid include pattern"
      _add_inc="$_arg1"
      ;;
    exclude)
      is_valid_policy_pattern "$_arg1" || emit_error "Invalid exclude pattern"
      _add_exc="$_arg1"
      ;;
    allow-binary)
      is_valid_policy_pattern "$_arg1" || emit_error "Invalid allow-binary pattern"
      _add_bin="$_arg1"
      ;;
    remove-rule)
      is_valid_policy_pattern "$_arg1" || emit_error "Invalid rule pattern"
      _rm_pat="$_arg1"
      ;;
    clear-rules)
      _clear_rules="1"
      ;;
    *)
      emit_error "Unsupported capture-policy action: $_action"
      ;;
  esac

  mkdir -p "$_dst_dir" 2>/dev/null || emit_error "Cannot create capture directory"
  _stage=$(mktemp "$_dst_dir/.capture_policy.tmp.XXXXXX" 2>/dev/null) || emit_error "Cannot create staging file"
  {
    printf '%s\n' "# AHA per-app capture policy"
    printf 'dedup_mode=%s\n' "$_new_dedup"
    printf 'upgrade_on_new_params=%s\n' "$_new_upgrade"
    printf 'allow_protobuf=%s\n' "$_new_allow_pb"
    if [ "$_clear_rules" = "0" ] && [ -f "$_policy" ]; then
      LC_ALL=C awk -v rm_pat="$_rm_pat" -v add_inc="$_add_inc" -v add_exc="$_add_exc" -v add_bin="$_add_bin" '
        /^[ \t]*#/ || /^[ \t]*$/ { next }
        {
          line = $0; sub(/#.*/, "", line)
          idx = index(line, "=")
          if (idx <= 1) next
          k = tolower(substr(line, 1, idx - 1)); gsub(/^[ \t]+|[ \t]+$/, "", k)
          v = substr(line, idx + 1); gsub(/^[ \t]+|[ \t]+$/, "", v)
          if ((k == "include" || k == "exclude" || k == "allow_binary_pattern") && v != "") {
            if (rm_pat != "" && v == rm_pat) next
            if (k == "include" && v == add_inc) seen_inc = 1
            if (k == "exclude" && v == add_exc) seen_exc = 1
            if (k == "allow_binary_pattern" && v == add_bin) seen_bin = 1
            key = k "=" v
            if (!(key in emitted)) {
              emitted[key] = 1
              print key
            }
          }
        }
        END {
          if (add_inc != "" && !seen_inc) print "include=" add_inc
          if (add_exc != "" && !seen_exc) print "exclude=" add_exc
          if (add_bin != "" && !seen_bin) print "allow_binary_pattern=" add_bin
        }
      ' "$_policy"
    else
      [ -n "$_add_inc" ] && printf 'include=%s\n' "$_add_inc"
      [ -n "$_add_exc" ] && printf 'exclude=%s\n' "$_add_exc"
      [ -n "$_add_bin" ] && printf 'allow_binary_pattern=%s\n' "$_add_bin"
    fi
  } > "$_stage"
  chmod 0644 "$_stage" 2>/dev/null || true
  if ! mv -f "$_stage" "$_policy"; then
    rm -f -- "$_stage"
    emit_error "Failed to update capture_policy.conf"
  fi
  fix_app_file_perms "$_dst_dir" "$_policy" "$_pkg"

  emit_capture_policy_summary "$_pkg" "$_dst_dir"
}

# ---------------- Subcommand: capture-index <pkg> <action> [endpoint_key] ----------------
cmd_capture_index() {
  _pkg="$1"
  _action="${2:-list}"
  _ep_key="${3:-}"
  is_valid_package "$_pkg" || emit_error "Invalid package name"

  _dst_dir=$(resolve_pkg_capture_dir "$_pkg")
  _int_dir=$(resolve_internal_capture_dir "$_pkg")
  _idx_file="$_dst_dir/captured_endpoints.idx"
  [ ! -L "$_idx_file" ] || emit_error "Index path must not be a symlink"

  case "$_action" in
    list)
      _comp=0
      _part=0
      _entries_json="[]"
      if [ -f "$_idx_file" ]; then
        _idx_counts=$(count_captured_index_counts "$_idx_file")
        _comp=${_idx_counts%% *}
        _part=${_idx_counts#* }
        is_uint "$_comp" || _comp=0
        is_uint "$_part" || _part=0
        _entries_json=$(LC_ALL=C awk -F '\t' '
          function jesc(s,   r) {
            r = s
            gsub(/\\/, "\\\\", r)
            gsub(/"/, "\\\"", r)
            gsub(/\r/, "", r)
            return "\"" r "\""
          }
          BEGIN { is_v1 = 0; first = 1; printf "[" }
          /^[ \t]*#/ {
            if (index($0, "captured_index.v1") > 0) is_v1 = 1
            else if (index($0, "captured_index.v2") > 0) is_v1 = 0
            next
          }
          /^[ \t]*$/ { next }
          {
            ek = $1; gsub(/^[ \t]+|[ \t]+$/, "", ek)
            if (ek == "") next
            c = tolower($2); gsub(/^[ \t]+|[ \t]+$/, "", c)
            if (!is_v1 && NF >= 6) {
              lvl = (c == "2") ? 2 : ((c == "1") ? 1 : 0)
              if (lvl == 0) next
              score = $3 + 0
              kept = $4 + 0
              ts = $5 + 0
              fp = $6; if (fp == "-") fp = ""
              pk_raw = (NF >= 7) ? $7 : "-"
              lk_raw = (NF >= 8) ? tolower($8) : "0"
              locked = (lk_raw == "1" || lk_raw == "true") ? "true" : "false"
            } else {
              if (c != "1" && c != "true" && c != "2") next
              lvl = 2
              score = 600
              kept = (NF >= 3) ? ($3 + 0) : 1
              ts = (NF >= 4) ? ($4 + 0) : 0
              fp = (NF >= 5) ? $5 : ""
              pk_raw = "-"
              locked = "false"
            }
            st = (lvl == 2) ? "COMPLETE" : ((lvl == 1) ? "PARTIAL" : "INCOMPLETE")
            pk_json = "["
            if (pk_raw != "" && pk_raw != "-") {
              n = split(pk_raw, pks, ",")
              pf = 1
              for (i = 1; i <= n; i++) {
                gsub(/^[ \t]+|[ \t]+$/, "", pks[i])
                if (pks[i] == "") continue
                if (!pf) pk_json = pk_json ","
                pf = 0
                pk_json = pk_json jesc(pks[i])
              }
            }
            pk_json = pk_json "]"
            if (!first) printf ","
            first = 0
            printf "{\"endpoint_key\":%s,\"level\":%d,\"status\":%s,\"score\":%d,\"samples_kept\":%d,\"captured_at_ms\":%s,\"schema_fingerprint\":%s,\"param_keys\":%s,\"manual_locked\":%s}", jesc(ek), lvl, jesc(st), score, kept, ts, jesc(fp), pk_json, locked
          }
          END { printf "]" }
        ' "$_idx_file")
      fi
      emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"path\":$(json_str "$_idx_file"),\"complete\":$_comp,\"partial\":$_part,\"entries\":$_entries_json}"
      ;;
    reset)
      if [ -z "$_ep_key" ]; then
        _removed=0
        for _d in "$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures" "$_int_dir"; do
          [ -d "$_d" ] && [ ! -L "$_d" ] || continue
          if [ -f "$_d/captured_endpoints.idx" ] && [ ! -L "$_d/captured_endpoints.idx" ]; then
            _c=$(LC_ALL=C awk '!/^[ \t]*#/ && NF > 0 { n++ } END { print n + 0 }' "$_d/captured_endpoints.idx")
            rm -f -- "$_d/captured_endpoints.idx"
            _removed=$((_removed + _c))
          fi
          for _tf in "$_d"/.captured_endpoints.idx.tmp*; do
            [ -f "$_tf" ] && [ ! -L "$_tf" ] || continue
            rm -f -- "$_tf" 2>/dev/null || true
          done
        done
        emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"reset_all\":true,\"removed\":$_removed,\"path\":$(json_str "$_idx_file")}"
        return 0
      fi
      is_valid_endpoint_key "$_ep_key" || emit_error "Invalid endpoint_key"
      _removed=0
      if [ -f "$_idx_file" ]; then
        _stage=$(mktemp "$_dst_dir/.captured_endpoints.idx.tmp.XXXXXX" 2>/dev/null) || emit_error "Cannot create staging file"
        _removed=$(LC_ALL=C awk -F '\t' -v target="$_ep_key" -v out="$_stage" '
          BEGIN { rem = 0 }
          /^[ \t]*#/ || /^[ \t]*$/ { print $0 > out; next }
          {
            ek = $1; gsub(/^[ \t]+|[ \t]+$/, "", ek)
            if (ek == target) {
              rem++
              next
            }
            print $0 > out
          }
          END { printf "%d", rem + 0 }
        ' "$_idx_file")
        chmod 0644 "$_stage" 2>/dev/null || true
        if ! mv -f "$_stage" "$_idx_file"; then
          rm -f -- "$_stage"
          emit_error "Failed to update captured_endpoints.idx"
        fi
        fix_app_file_perms "$_dst_dir" "$_idx_file" "$_pkg"
      fi
      emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"reset_all\":false,\"endpoint_key\":$(json_str "$_ep_key"),\"removed\":$_removed,\"path\":$(json_str "$_idx_file")}"
      ;;
    lock)
      is_valid_endpoint_key "$_ep_key" || emit_error "Invalid endpoint_key"
      mkdir -p "$_dst_dir" 2>/dev/null || emit_error "Cannot create capture directory"
      _now_ms=$(date +%s 2>/dev/null || echo 0)
      is_uint "$_now_ms" || _now_ms=0
      _now_ms="${_now_ms}000"
      _stage=$(mktemp "$_dst_dir/.captured_endpoints.idx.tmp.XXXXXX" 2>/dev/null) || emit_error "Cannot create staging file"
      {
        printf '%s\n' "# aha.captured_index.v2"
        printf '%s\n' "# app_version_code=0"
        if [ -f "$_idx_file" ]; then
          LC_ALL=C awk -F '\t' -v target="$_ep_key" '
            BEGIN { is_v1 = 0 }
            /^[ \t]*#/ {
              if (index($0, "captured_index.v1") > 0) is_v1 = 1
              else if (index($0, "captured_index.v2") > 0) is_v1 = 0
              next
            }
            /^[ \t]*$/ { next }
            {
              ek = $1; gsub(/^[ \t]+|[ \t]+$/, "", ek)
              if (ek == "" || ek == target) next
              if (!is_v1 && NF >= 6) {
                print $0
              } else {
                c = tolower($2); gsub(/^[ \t]+|[ \t]+$/, "", c)
                if (c == "1" || c == "true" || c == "2") {
                  kept = (NF >= 3) ? ($3 + 0) : 1
                  ts = (NF >= 4) ? ($4 + 0) : 0
                  fp = (NF >= 5 && $5 != "") ? $5 : "-"
                  printf "%s\t2\t600\t%d\t%s\t%s\t-\t0\n", ek, kept, ts, fp
                }
              }
            }
          ' "$_idx_file"
        fi
        printf '%s\t2\t1000\t1\t%s\t-\t-\t1\n' "$_ep_key" "$_now_ms"
      } > "$_stage"
      chmod 0644 "$_stage" 2>/dev/null || true
      if ! mv -f "$_stage" "$_idx_file"; then
        rm -f -- "$_stage"
        emit_error "Failed to update captured_endpoints.idx"
      fi
      fix_app_file_perms "$_dst_dir" "$_idx_file" "$_pkg"
      emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"endpoint_key\":$(json_str "$_ep_key"),\"locked\":true,\"path\":$(json_str "$_idx_file")}"
      ;;
    *)
      emit_error "Unsupported capture-index action: $_action"
      ;;
  esac
}

# Parse non-secret fields from a bridge endpoint JSON file.
# Prints: "<port>\t<pid>\t<process>\t<alive>\t<sub_app_ids_json>"
parse_bridge_endpoint_meta() {
  _ef="$1"
  _fallback_proc="$2"
  _port=$(LC_ALL=C awk 'match($0, /"port"[ \t]*:[ \t]*([0-9]+)/) { s=substr($0, RSTART, RLENGTH); sub(/.*:/, "", s); gsub(/[ \t]/, "", s); print s; exit }' "$_ef")
  _pid=$(LC_ALL=C awk 'match($0, /"pid"[ \t]*:[ \t]*([0-9]+)/) { s=substr($0, RSTART, RLENGTH); sub(/.*:/, "", s); gsub(/[ \t]/, "", s); print s; exit }' "$_ef")
  _proc=$(LC_ALL=C awk 'match($0, /"process"[ \t]*:[ \t]*"[^"\\]*"/) { s=substr($0, RSTART, RLENGTH); sub(/.*:[ \t]*"/, "", s); sub(/"$/, "", s); print s; exit }' "$_ef")
  _sub_arr=$(LC_ALL=C awk '
    { buf = buf " " $0 }
    END {
      if (match(buf, /"sub_app_ids"[ \t]*:[ \t]*\[[^]]*\]/)) {
        s = substr(buf, RSTART, RLENGTH)
        sub(/^"sub_app_ids"[ \t]*:[ \t]*/, "", s)
        gsub(/[\r\n]/, "", s)
        print s
      } else {
        print "[]"
      }
    }
  ' "$_ef")
  is_uint "$_port" || _port=0
  is_uint "$_pid" || _pid=0
  [ -n "$_proc" ] || _proc="$_fallback_proc"
  [ -n "$_sub_arr" ] || _sub_arr="[]"
  _alive="false"
  if [ "$_port" -gt 0 ]; then
    if [ "$_pid" -gt 0 ] && [ -d "$PROC_ROOT/$_pid" ]; then
      _alive="true"
    elif [ "$_pid" -eq 0 ]; then
      _alive="true"
    fi
  fi
  printf '%s\t%s\t%s\t%s\t%s\n' "$_port" "$_pid" "$_proc" "$_alive" "$_sub_arr"
}

# ---------------- Subcommand: bridge-info [pkg] ----------------
cmd_bridge_info() {
  _target_pkg="$1"
  if [ -n "$_target_pkg" ]; then
    is_valid_package "$_target_pkg" || emit_error "Invalid package name"
    _pkgs="$_target_pkg"
  else
    _pkgs=""
    if _parsed=$(parse_scope_file "$SCOPE_FILE"); then
      if [ -n "$_parsed" ]; then
        _pkgs=$(printf '%s\n' "$_parsed" | sed 's/:.*//' | LC_ALL=C sort -u)
      fi
    fi
  fi

  _arr="["
  _first="1"
  if [ -n "$_pkgs" ]; then
    _old_ifs="$IFS"
    IFS='
'
    for _pkg in $_pkgs; do
      is_valid_package "$_pkg" || continue
      _ext_dir="$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures"
      _int_dir=$(resolve_internal_capture_dir "$_pkg")

      _has="false"
      _port="0"
      _pid="0"
      _alive="false"
      _ep_file=""
      _primary_proc="$_pkg"
      _primary_sub_apps="[]"
      _proc_eps_json="["
      _first_pe="1"
      _seen_pe=""

      # Collect per-process endpoints first from .bridge_endpoints/*.json, then legacy .bridge_endpoint
      for _cdir in "$_ext_dir" "$_int_dir"; do
        [ -d "$_cdir" ] && [ ! -L "$_cdir" ] || continue
        _ep_dir="$_cdir/.bridge_endpoints"
        if [ -d "$_ep_dir" ] && [ ! -L "$_ep_dir" ]; then
          for _pef in "$_ep_dir"/*.json; do
            [ -f "$_pef" ] && [ ! -L "$_pef" ] || continue
            _meta=$(parse_bridge_endpoint_meta "$_pef" "$_pkg")
            _p_port=$(printf '%s' "$_meta" | awk -F '\t' '{print $1}')
            _p_pid=$(printf '%s' "$_meta" | awk -F '\t' '{print $2}')
            _p_proc=$(printf '%s' "$_meta" | awk -F '\t' '{print $3}')
            _p_alive=$(printf '%s' "$_meta" | awk -F '\t' '{print $4}')
            _p_subs=$(printf '%s' "$_meta" | awk -F '\t' '{print $5}')
            _dedup_k="|$_p_proc:$_p_port:$_p_pid|"
            case "$_seen_pe" in
              *"$_dedup_k"*) continue ;;
            esac
            _seen_pe="$_seen_pe$_dedup_k"
            [ "$_first_pe" = "1" ] || _proc_eps_json="$_proc_eps_json,"
            _first_pe="0"
            _proc_eps_json="$_proc_eps_json{\"process\":$(json_str "$_p_proc"),\"port\":$_p_port,\"pid\":$_p_pid,\"alive\":$_p_alive,\"sub_app_ids\":$_p_subs,\"path\":$(json_str "$_pef")}"
            if [ "$_has" = "false" ] || [ "$_p_proc" = "$_pkg" ] || { [ "$_alive" = "false" ] && [ "$_p_alive" = "true" ]; }; then
              _has="true"
              _port="$_p_port"
              _pid="$_p_pid"
              _alive="$_p_alive"
              _ep_file="$_pef"
              _primary_proc="$_p_proc"
              _primary_sub_apps="$_p_subs"
            fi
          done
        fi
        _leg_ep="$_cdir/.bridge_endpoint"
        if [ -f "$_leg_ep" ] && [ ! -L "$_leg_ep" ]; then
          _meta=$(parse_bridge_endpoint_meta "$_leg_ep" "$_pkg")
          _p_port=$(printf '%s' "$_meta" | awk -F '\t' '{print $1}')
          _p_pid=$(printf '%s' "$_meta" | awk -F '\t' '{print $2}')
          _p_proc=$(printf '%s' "$_meta" | awk -F '\t' '{print $3}')
          _p_alive=$(printf '%s' "$_meta" | awk -F '\t' '{print $4}')
          _p_subs=$(printf '%s' "$_meta" | awk -F '\t' '{print $5}')
          _dedup_k="|$_p_proc:$_p_port:$_p_pid|"
          case "$_seen_pe" in
            *"$_dedup_k"*) ;;
            *)
              _seen_pe="$_seen_pe$_dedup_k"
              [ "$_first_pe" = "1" ] || _proc_eps_json="$_proc_eps_json,"
              _first_pe="0"
              _proc_eps_json="$_proc_eps_json{\"process\":$(json_str "$_p_proc"),\"port\":$_p_port,\"pid\":$_p_pid,\"alive\":$_p_alive,\"sub_app_ids\":$_p_subs,\"path\":$(json_str "$_leg_ep")}"
              ;;
          esac
          if [ "$_has" = "false" ] || { [ "$_alive" = "false" ] && [ "$_p_alive" = "true" ]; }; then
            _has="true"
            _port="$_p_port"
            _pid="$_p_pid"
            _alive="$_p_alive"
            _ep_file="$_leg_ep"
            _primary_proc="$_p_proc"
            _primary_sub_apps="$_p_subs"
          fi
        fi
      done
      _proc_eps_json="$_proc_eps_json]"

      _cap_dir_mode=$(read_settled_raw_mode "$(resolve_pkg_capture_dir "$_pkg")/settled_endpoints.txt")
      _cap_ext=$(raw_mode_to_external "$_cap_dir_mode")

      [ "$_first" = "1" ] || _arr="$_arr,"
      _first="0"
      _arr="$_arr{\"package\":$(json_str "$_pkg"),\"process\":$(json_str "$_primary_proc"),\"has_endpoint\":$_has,\"port\":$_port,\"pid\":$_pid,\"alive\":$_alive,\"sub_app_ids\":$_primary_sub_apps,\"processes\":$_proc_eps_json,\"capture_mode\":$(json_str "$_cap_ext"),\"path\":$(json_str "$_ep_file")}"
    done
    IFS="$_old_ifs"
  fi
  _arr="$_arr]"
  emit_b64 "{\"ok\":true,\"bridges\":$_arr}"
}

# Discover the best main-process ContentProvider authority for a package from dumpsys package.
discover_main_provider_authority() {
  _pkg="$1"
  command -v dumpsys >/dev/null 2>&1 || return 0
  dumpsys package "$_pkg" 2>/dev/null | LC_ALL=C awk -v pkg="$_pkg" '
    function flush_cand() {
      if (cur_auth == "" || !belongs_to_pkg || bad_proc) return
      lower = tolower(cur_auth)
      prio = 3
      if (index(lower, "androidx-startup") > 0) {
        prio = 1
      } else if (index(lower, "initprovider") > 0 || index(lower, "startup") > 0) {
        prio = 2
      } else if (index(lower, "fileprovider") > 0 || index(lower, "push") > 0 || index(lower, "adhost") > 0 || index(lower, "process.server") > 0 || index(lower, "workmanager") > 0) {
        prio = 4
      }
      if (best_auth == "" || prio < best_prio) {
        best_prio = prio
        best_auth = cur_auth
      }
    }
    BEGIN {
      in_sec = 0
      cur_auth = ""
      belongs_to_pkg = 0
      bad_proc = 0
      best_prio = 99
      best_auth = ""
    }
    /^[ \t]*ContentProvider Authorities:[ \t]*$/ {
      in_sec = 1
      next
    }
    in_sec == 1 {
      # End section when a new top-level heading at column 0-2 appears without [authority]:
      if ($0 ~ /^[^ \t]/ || ($0 ~ /^  [^ \t[]/ && $0 ~ /:$/)) {
        flush_cand()
        in_sec = 0
        next
      }
      if (match($0, /\[[^][]+\]:/)) {
        flush_cand()
        cur_auth = substr($0, RSTART + 1, RLENGTH - 3)
        belongs_to_pkg = 0
        bad_proc = 0
        next
      }
      if (cur_auth != "") {
        if (index($0, " " pkg "/") > 0 || index($0, "{" pkg " ") > 0 || index($0, " " pkg "}") > 0) {
          belongs_to_pkg = 1
        }
        if (match($0, /processName=[^ \t}]+/)) {
          pn = substr($0, RSTART + 12, RLENGTH - 12)
          if (pn != "" && pn != pkg) {
            bad_proc = 1
          }
        }
      }
    }
    END {
      flush_cand()
      if (best_auth != "") print best_auth
    }
  '
}

# Check whether a package has a live HostBridgeServer endpoint file matching a running PID.
# Prints: "<ready:0|1> <pid> <port> <path>"
probe_live_bridge_endpoint() {
  _pkg="$1"
  _ext_ep="$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures/.bridge_endpoint"
  _int_dir=$(resolve_internal_capture_dir "$_pkg")
  _int_ep="$_int_dir/.bridge_endpoint"
  _ep_file=""
  if [ -f "$_ext_ep" ] && [ ! -L "$_ext_ep" ]; then
    _ep_file="$_ext_ep"
  elif [ -f "$_int_ep" ] && [ ! -L "$_int_ep" ]; then
    _ep_file="$_int_ep"
  fi
  if [ -z "$_ep_file" ]; then
    printf '0 0 0 \n'
    return 0
  fi
  _port=$(LC_ALL=C awk 'match($0, /"port"[ \t]*:[ \t]*([0-9]+)/) { s=substr($0, RSTART, RLENGTH); sub(/.*:/, "", s); gsub(/[ \t]/, "", s); print s; exit }' "$_ep_file")
  _pid=$(LC_ALL=C awk 'match($0, /"pid"[ \t]*:[ \t]*([0-9]+)/) { s=substr($0, RSTART, RLENGTH); sub(/.*:/, "", s); gsub(/[ \t]/, "", s); print s; exit }' "$_ep_file")
  is_uint "$_port" || _port=0
  is_uint "$_pid" || _pid=0
  _ready=0
  if [ "$_port" -gt 0 ]; then
    if [ "$_pid" -gt 0 ]; then
      if [ -d "$PROC_ROOT/$_pid" ]; then
        _ready=1
      fi
    else
      _live_pids=$(pidof "$_pkg" 2>/dev/null || true)
      if [ -n "$_live_pids" ]; then
        _ready=1
      fi
    fi
  fi
  printf '%s %s %s %s\n' "$_ready" "$_pid" "$_port" "$_ep_file"
}

# ---------------- Subcommand: wake-headless <pkg> [wait_sec] ----------------
cmd_wake_headless() {
  _pkg="$1"
  _wait_sec="${2:-5}"
  is_valid_package "$_pkg" || emit_error "Invalid package name"
  is_uint "$_wait_sec" && [ "$_wait_sec" -ge 1 ] || emit_error "Invalid wait_sec"
  [ "$_wait_sec" -le 15 ] || _wait_sec=15

  if command -v cmd >/dev/null 2>&1; then
    cmd deviceidle tempwhitelist -d 30000 "$_pkg" >/dev/null 2>&1 || true
  fi

  _existing_pid=$(pidof "$_pkg" 2>/dev/null | awk '{print $1}' || true)
  is_uint "$_existing_pid" || _existing_pid=0

  _auth=$(discover_main_provider_authority "$_pkg")

  if [ "$_existing_pid" -gt 0 ]; then
    if command -v am >/dev/null 2>&1; then
      am unfreeze "$_pkg" >/dev/null 2>&1 || true
    fi
    # Trigger a synchronous ContentProvider.call ping so OEM background-freezers (e.g. ColorOS HANS)
    # unfreeze the running process (reason=Provider) before the caller connects over 127.0.0.1.
    if [ -n "$_auth" ] && command -v content >/dev/null 2>&1; then
      content call --uri "content://$_auth/" --method ping >/dev/null 2>&1 || true
    fi
    _probe=$(probe_live_bridge_endpoint "$_pkg")
    _b_ready=$(printf '%s' "$_probe" | awk '{print $1}')
    _b_pid=$(printf '%s' "$_probe" | awk '{print $2}')
    _b_port=$(printf '%s' "$_probe" | awk '{print $3}')
    _b_path=$(printf '%s' "$_probe" | awk '{print $4}')
    if [ "$_b_ready" = "1" ]; then
      emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"woken\":false,\"method\":\"already_running\",\"authority\":$(json_str "$_auth"),\"pid\":$_b_pid,\"port\":$_b_port,\"bridge_ready\":true,\"path\":$(json_str "$_b_path")}"
      return 0
    fi
  fi

  _method="broadcast"
  if [ -n "$_auth" ] && command -v content >/dev/null 2>&1; then
    _method="provider"
    content query --uri "content://$_auth/" >/dev/null 2>&1 || true
  else
    _auth=""
    if command -v am >/dev/null 2>&1; then
      am broadcast -p "$_pkg" -a "com.aha.zygisk.HEADLESS_WAKE" --include-stopped-packages >/dev/null 2>&1 || true
    fi
  fi

  _b_ready="0"
  _b_pid="0"
  _b_port="0"
  _b_path=""
  _ticks=$((_wait_sec * 4))
  _i=0
  _subsec_ok=1
  while [ "$_i" -le "$_ticks" ]; do
    _probe=$(probe_live_bridge_endpoint "$_pkg")
    _b_ready=$(printf '%s' "$_probe" | awk '{print $1}')
    _b_pid=$(printf '%s' "$_probe" | awk '{print $2}')
    _b_port=$(printf '%s' "$_probe" | awk '{print $3}')
    _b_path=$(printf '%s' "$_probe" | awk '{print $4}')
    if [ "$_b_ready" = "1" ]; then
      break
    fi
    [ "$_i" -lt "$_ticks" ] || break
    if [ "$_subsec_ok" = "1" ]; then
      if sleep 0.25 2>/dev/null; then
        _i=$((_i + 1))
      else
        _subsec_ok=0
        sleep 1
        _i=$((_i + 4))
      fi
    else
      sleep 1
      _i=$((_i + 4))
    fi
  done

  if [ "$_b_pid" -eq 0 ]; then
    _live_pid=$(pidof "$_pkg" 2>/dev/null | awk '{print $1}' || true)
    is_uint "$_live_pid" && _b_pid="$_live_pid"
  fi

  _woken_bool="false"
  if [ "$_b_pid" -gt 0 ] || [ "$_b_ready" = "1" ]; then
    _woken_bool="true"
  fi
  _ready_bool="false"
  [ "$_b_ready" = "1" ] && _ready_bool="true"

  emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"woken\":$_woken_bool,\"method\":$(json_str "$_method"),\"authority\":$(json_str "$_auth"),\"pid\":$_b_pid,\"port\":$_b_port,\"bridge_ready\":$_ready_bool,\"path\":$(json_str "$_b_path")}"
}

# ---------------- Subcommand: stop-headless <pkg> ----------------
cmd_stop_headless() {
  _pkg="$1"
  is_valid_package "$_pkg" || emit_error "Invalid package name"
  command -v am >/dev/null 2>&1 || emit_error "am command unavailable"
  am force-stop "$_pkg" >/dev/null 2>&1 || emit_error "am force-stop failed"

  _ext_dir="$SDCARD_ROOT/Android/data/$_pkg/files/aha_captures"
  _int_dir=$(resolve_internal_capture_dir "$_pkg")
  for _cdir in "$_ext_dir" "$_int_dir"; do
    _ep="$_cdir/.bridge_endpoint"
    [ -f "$_ep" ] && [ ! -L "$_ep" ] && rm -f -- "$_ep" 2>/dev/null || true
    if [ -d "$_cdir/.bridge_endpoints" ] && [ ! -L "$_cdir/.bridge_endpoints" ]; then
      for _pef in "$_cdir/.bridge_endpoints"/*.json; do
        [ -f "$_pef" ] && [ ! -L "$_pef" ] && rm -f -- "$_pef" 2>/dev/null || true
      done
    fi
  done

  emit_b64 "{\"ok\":true,\"package\":$(json_str "$_pkg"),\"stopped\":true}"
}

# ---------------- Subcommand: logs [lines] ----------------
cmd_logs() {
  _lines="${1:-120}"
  is_uint "$_lines" && [ "$_lines" -ge 1 ] || emit_error "Invalid lines count"
  [ "$_lines" -le 1000 ] || _lines=1000

  _tmp_dir=$(mktemp -d "${TMPDIR:-/tmp}/aha_logs.XXXXXX" 2>/dev/null || mktemp -d "$ACTIVE_DIR/.aha_logs.XXXXXX") || emit_error "Cannot create temp workspace"
  _log_file="$_tmp_dir/logcat.txt"
  _diag_file="$_tmp_dir/diag.txt"

  if command -v logcat >/dev/null 2>&1; then
    logcat -d -t "$_lines" -s AhaRuntime > "$_log_file" 2>&1 || true
  else
    printf '%s\n' "logcat command unavailable" > "$_log_file"
  fi

  if [ -f "$ACTION_FILE" ] && [ ! -L "$ACTION_FILE" ]; then
    sh "$ACTION_FILE" > "$_diag_file" 2>&1 || true
  else
    printf '%s\n' "action.sh unavailable" > "$_diag_file"
  fi

  {
    printf '{"ok":true,"lines_requested":%s,"logcat":' "$_lines"
    json_str_file "$_log_file"
    printf ',"diagnostics":'
    json_str_file "$_diag_file"
    printf '}'
  } | emit_b64_stdin
  rm -rf -- "$_tmp_dir"
}

# ---------------- Main Dispatch ----------------
CMD="$1"
case "$CMD" in
  status)
    [ "$#" -eq 1 ] || emit_error "Usage: webui.sh status"
    cmd_status
    ;;
  packages)
    [ "$#" -le 2 ] || emit_error "Usage: webui.sh packages [user|all]"
    cmd_packages "${2:-user}"
    ;;
  scope-get)
    [ "$#" -eq 1 ] || emit_error "Usage: webui.sh scope-get"
    cmd_scope_get
    ;;
  scope-set)
    [ "$#" -eq 2 ] || emit_error "Usage: webui.sh scope-set <base64_content>"
    cmd_scope_set "$2"
    ;;
  scope-add)
    [ "$#" -eq 2 ] || emit_error "Usage: webui.sh scope-add <pkg>"
    cmd_scope_add "$2"
    ;;
  scope-remove)
    [ "$#" -eq 2 ] || emit_error "Usage: webui.sh scope-remove <pkg>"
    cmd_scope_remove "$2"
    ;;
  restart)
    [ "$#" -eq 2 ] || emit_error "Usage: webui.sh restart <pkg>"
    cmd_restart "$2"
    ;;
  captures)
    [ "$#" -eq 1 ] || emit_error "Usage: webui.sh captures"
    cmd_captures
    ;;
  capture-tail)
    [ "$#" -ge 2 ] && [ "$#" -le 3 ] || emit_error "Usage: webui.sh capture-tail <pkg> [limit]"
    cmd_capture_tail "$2" "${3:-20}"
    ;;
  capture-export)
    [ "$#" -eq 2 ] || emit_error "Usage: webui.sh capture-export <pkg>"
    cmd_capture_export "$2"
    ;;
  capture-clear)
    [ "$#" -eq 2 ] || emit_error "Usage: webui.sh capture-clear <pkg>"
    cmd_capture_clear "$2"
    ;;
  tools)
    [ "$#" -eq 1 ] || emit_error "Usage: webui.sh tools"
    cmd_tools
    ;;
  tool-delete)
    [ "$#" -eq 3 ] || emit_error "Usage: webui.sh tool-delete <module|download> <filename.json>"
    cmd_tool_delete "$2" "$3"
    ;;
  sync-settled)
    [ "$#" -le 2 ] || emit_error "Usage: webui.sh sync-settled [pkg]"
    cmd_sync_settled "${2:-}"
    ;;
  capture-mode)
    [ "$#" -ge 2 ] && [ "$#" -le 3 ] || emit_error "Usage: webui.sh capture-mode <pkg> [get|full|auth_only|errors_only]"
    cmd_capture_mode "$2" "${3:-get}"
    ;;
  capture-policy)
    [ "$#" -ge 2 ] && [ "$#" -le 6 ] || emit_error "Usage: webui.sh capture-policy <pkg> <show|set|include|exclude|allow-binary|remove-rule|clear-rules> [args...]"
    cmd_capture_policy "$2" "${3:-show}" "${4:-}" "${5:-}" "${6:-}"
    ;;
  capture-index)
    [ "$#" -ge 2 ] && [ "$#" -le 4 ] || emit_error "Usage: webui.sh capture-index <pkg> <list|reset|lock> [endpoint_key]"
    cmd_capture_index "$2" "${3:-list}" "${4:-}"
    ;;
  bridge-info)
    [ "$#" -le 2 ] || emit_error "Usage: webui.sh bridge-info [pkg]"
    cmd_bridge_info "${2:-}"
    ;;
  wake-headless)
    [ "$#" -ge 2 ] && [ "$#" -le 3 ] || emit_error "Usage: webui.sh wake-headless <pkg> [wait_sec]"
    cmd_wake_headless "$2" "${3:-5}"
    ;;
  stop-headless)
    [ "$#" -eq 2 ] || emit_error "Usage: webui.sh stop-headless <pkg>"
    cmd_stop_headless "$2"
    ;;
  logs)
    [ "$#" -le 2 ] || emit_error "Usage: webui.sh logs [lines]"
    cmd_logs "${2:-120}"
    ;;
  *)
    emit_error "Unsupported command: $CMD"
    ;;
esac
