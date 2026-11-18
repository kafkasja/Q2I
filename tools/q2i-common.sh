# Helpers shared by q2i-setup.sh and q2i-restore.sh. Source it; don't run it.
# Works with bash 3.2 (macOS) and later. Also runs under Git Bash on Windows.

Q2I_PKG=dev.q2i
ADB=""
ADB_SERIAL=""
ADB_ADDRESS=""
Q2I_DRY_RUN=0
ADB_OUT=""
ADB_RC=0
ADB_TIMED_OUT=0
JSON_TOOL=""

# Git Bash rewrites arguments that start with "/" into Windows paths, which breaks
# remote paths such as /sdcard/... Turn that off; local paths go through native_path.
export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL='*'

# adb output that means "the connection dropped", as opposed to "the command failed".
# Only these are retried.
TRANSPORT_RE="no devices/emulators found|device offline|device '[^']*' not found|device not found|error: closed|protocol fault|connection reset|failed to connect|cannot connect|broken pipe|transport endpoint|device still (connecting|authorizing)|unauthorized|connection refused|failed to get feature set|adb: error: failed to read"

Q2I_WORK=$(mktemp -d "${TMPDIR:-/tmp}/q2i.XXXXXX") || { echo "cannot create a temp dir" >&2; exit 1; }
trap 'rm -rf "$Q2I_WORK"' EXIT

# ---------------------------------------------------------------- output

if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
    C_CYAN=$'\033[36m'; C_GREEN=$'\033[32m'; C_YELLOW=$'\033[33m'; C_RED=$'\033[31m'
    C_MAGENTA=$'\033[35m'; C_OFF=$'\033[0m'
else
    C_CYAN=""; C_GREEN=""; C_YELLOW=""; C_RED=""; C_MAGENTA=""; C_OFF=""
fi

step() { printf '\n%s==> %s%s\n' "$C_CYAN" "$1" "$C_OFF"; }
ok()   { printf '%s  [ok]   %s%s\n' "$C_GREEN" "$1" "$C_OFF"; }
warn() { printf '%s  [warn] %s%s\n' "$C_YELLOW" "$1" "$C_OFF" >&2; }
fail() { printf '%s  [fail] %s%s\n' "$C_RED" "$1" "$C_OFF" >&2; }
info() { printf '         %s\n' "$1"; }
dry()  { printf '%s  [dry-run] %s%s\n' "$C_MAGENTA" "$1" "$C_OFF"; }
say()  { printf '%s%s%s\n' "$2" "$1" "$C_OFF"; }    # say <text> <color>
die()  { fail "$1"; exit "${2:-1}"; }

first_line() { printf '%s\n' "$1" | awk 'NF { sub(/^[ \t]+/, ""); print; exit }'; }

# Local path in the form adb expects (Windows path under Git Bash).
native_path() {
    if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi
}

# ---------------------------------------------------------------- processes

# run_capture <timeout-seconds> <command...>
# Sets ADB_OUT (stdout+stderr, no CR), ADB_RC and ADB_TIMED_OUT.
run_capture() {
    local t=$1; shift
    local out="$Q2I_WORK/out.$$" marker="$Q2I_WORK/timeout.$$"
    rm -f "$marker"
    "$@" >"$out" 2>&1 </dev/null &
    local pid=$!
    ( sleep "$t"; touch "$marker"; kill "$pid" ) >/dev/null 2>&1 </dev/null &
    local wd=$!
    wait "$pid" 2>/dev/null
    ADB_RC=$?
    kill "$wd" >/dev/null 2>&1
    wait "$wd" 2>/dev/null
    ADB_OUT=$(tr -d '\r' <"$out" 2>/dev/null)
    ADB_TIMED_OUT=0
    if [ -f "$marker" ]; then
        ADB_TIMED_OUT=1; ADB_RC=124; ADB_OUT="timed out after ${t}s"
    fi
    rm -f "$out" "$marker"
    return "$ADB_RC"
}

# ---------------------------------------------------------------- adb discovery

find_adb() {
    if [ -n "$1" ]; then
        [ -f "$1" ] && { printf '%s' "$1"; return 0; }
        die "adb not found at '$1'."
    fi
    local c
    for c in adb adb.exe; do
        if command -v "$c" >/dev/null 2>&1; then command -v "$c"; return 0; fi
    done
    for c in \
        "${ANDROID_HOME:+$ANDROID_HOME/platform-tools/adb}" \
        "${ANDROID_SDK_ROOT:+$ANDROID_SDK_ROOT/platform-tools/adb}" \
        "$HOME/Library/Android/sdk/platform-tools/adb" \
        "$HOME/Android/Sdk/platform-tools/adb" \
        "$HOME/platform-tools/adb" \
        "$HOME/Downloads/platform-tools/adb" \
        "${LOCALAPPDATA:+$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe}" \
        "${ANDROID_HOME:+$ANDROID_HOME/platform-tools/adb.exe}"; do
        if [ -n "$c" ] && [ -f "$c" ]; then printf '%s' "$c"; return 0; fi
    done
    return 1
}

init_adb() {
    step "Looking for adb"
    ADB=$(find_adb "$1")
    if [ -z "$ADB" ]; then
        fail "adb was not found."
        info "Install the Android SDK Platform-Tools and run this script again:"
        info "  https://developer.android.com/tools/releases/platform-tools"
        info "macOS: brew install android-platform-tools   Debian/Ubuntu: sudo apt install adb"
        info "Or unzip it and pass --adb <folder>/adb."
        exit 1
    fi
    run_capture 30 "$ADB" version
    ok "$ADB ($(first_line "$ADB_OUT"))"
    "$ADB" start-server >/dev/null 2>&1 </dev/null
}

# ---------------------------------------------------------------- adb calls

reconnect() {
    [ -n "$ADB_ADDRESS" ] && run_capture 20 "$ADB" connect "$ADB_ADDRESS"
    if [ -n "$ADB_SERIAL" ]; then
        run_capture 30 "$ADB" -s "$ADB_SERIAL" wait-for-device
    else
        run_capture 30 "$ADB" wait-for-device
    fi
}

# adb_run <timeout> <adb args...>
# Runs adb against the selected device, up to 3 tries. Retries only on connection
# errors, and re-runs wait-for-device between tries. Sets ADB_OUT / ADB_RC.
adb_run() {
    local t=$1; shift
    local i=1 tries=3 rc
    while :; do
        if [ -n "$ADB_SERIAL" ]; then
            run_capture "$t" "$ADB" -s "$ADB_SERIAL" "$@"
        else
            run_capture "$t" "$ADB" "$@"
        fi
        rc=$ADB_RC
        [ "$rc" -eq 0 ] && return 0
        if [ "$ADB_TIMED_OUT" -ne 1 ] && ! printf '%s' "$ADB_OUT" | grep -Eiq "$TRANSPORT_RE"; then
            return "$rc"
        fi
        [ "$i" -ge "$tries" ] && return "$rc"
        warn "adb lost the headset ($(first_line "$ADB_OUT")); retry $i of $((tries - 1))..."
        sleep $((2 * i))
        local saved_out=$ADB_OUT
        reconnect
        ADB_OUT=$saved_out; ADB_RC=$rc
        i=$((i + 1))
    done
}

adb_shell() { adb_run "$1" shell "$2"; }   # adb_shell <timeout> "<command>"

# adb_change <timeout> <adb args...>: for commands that change the headset. Prints the
# command, and skips it in dry-run mode.
adb_change() {
    local t=$1; shift
    local shown="adb" a
    for a in "$@"; do
        case "$a" in *[[:space:]]*) shown="$shown '$a'" ;; *) shown="$shown $a" ;; esac
    done
    if [ "$Q2I_DRY_RUN" = 1 ]; then
        dry "$shown"
        ADB_OUT=""; ADB_RC=0
        return 0
    fi
    info "$shown"
    adb_run "$t" "$@"
}

# get_prop <name>: prints the value (empty on error).
get_prop() {
    adb_shell 30 "getprop $1" >/dev/null 2>&1
    [ "$ADB_RC" -eq 0 ] && printf '%s' "$ADB_OUT" | awk 'NF { print; exit }'
}

# ---------------------------------------------------------------- device selection

# Prints "serial state" for every device adb knows about.
list_devices() {
    run_capture 30 "$ADB" devices
    printf '%s\n' "$ADB_OUT" | awk 'NR > 1 && NF >= 2 && $1 !~ /^\*/ { print $1, $2 }'
}

# Several adb entries can be the same headset (USB plus Wi-Fi). Prints the one to use,
# preferring USB, or nothing if they are different devices.
same_headset() {
    local ids="" s id usb="" first=""
    for s in "$@"; do
        run_capture 20 "$ADB" -s "$s" shell "getprop ro.serialno"
        [ "$ADB_RC" -eq 0 ] && [ -n "$ADB_OUT" ] || return 0
        id=$(first_line "$ADB_OUT")
        if [ -n "$ids" ] && [ "$ids" != "$id" ]; then return 0; fi
        ids=$id
        [ -z "$first" ] && first=$s
        case "$s" in *:[0-9]*) ;; *) [ -z "$usb" ] && usb=$s ;; esac
    done
    if [ -n "$usb" ]; then printf '%s' "$usb"; else printf '%s' "$first"; fi
}

# select_quest <address> <serial>: waits for exactly one headset and selects it.
select_quest() {
    local address=$1 serial=$2 timeout=180
    step "Waiting for the headset"
    if [ -n "$address" ]; then
        case "$address" in *:[0-9]*) ;; *) address="$address:5555" ;; esac
        ADB_ADDRESS=$address
        serial=$address
    fi
    local start hinted_connect=0 hinted_unauth=0 hinted_plug=0 hinted_perm=0 devices ready n picked
    start=$(date +%s)
    while :; do
        if [ -n "$ADB_ADDRESS" ]; then
            run_capture 20 "$ADB" connect "$ADB_ADDRESS"
            if printf '%s' "$ADB_OUT" | grep -Eiq 'failed|cannot|unable' && [ "$hinted_connect" = 0 ]; then
                warn "Could not connect to $ADB_ADDRESS: $(first_line "$ADB_OUT")"
                info "Check the IP address and that the headset is awake and on the same network."
                info "After a headset restart, Wi-Fi debugging is off until you run setup over USB (--reconnect-only)."
                hinted_connect=1
            fi
        fi
        devices=$(list_devices)
        if [ -n "$serial" ]; then
            if printf '%s\n' "$devices" | grep -qxF "$serial device"; then ADB_SERIAL=$serial; break; fi
        else
            ready=$(printf '%s\n' "$devices" | awk '$2 == "device" { print $1 }')
            n=$(printf '%s\n' "$ready" | awk 'NF' | wc -l | tr -d ' ')
            if [ "$n" -eq 1 ]; then ADB_SERIAL=$ready; break; fi
            if [ "$n" -gt 1 ]; then
                # shellcheck disable=SC2086
                picked=$(same_headset $ready)
                if [ -n "$picked" ]; then ADB_SERIAL=$picked; break; fi
                fail "More than one device is connected:"
                printf '%s\n' "$ready" | while read -r s; do info "$s"; done
                info "Unplug the others, or pick one with --serial <serial> or --address <ip:port>."
                exit 1
            fi
        fi
        if printf '%s\n' "$devices" | grep -q ' unauthorized$' && [ "$hinted_unauth" = 0 ]; then
            warn "The headset is waiting for you to allow USB debugging."
            info "Put the headset on, tick \"Always allow from this computer\" and press Allow."
            hinted_unauth=1
        fi
        if printf '%s\n' "$devices" | grep -q ' no$' && [ "$hinted_perm" = 0 ]; then
            warn "adb has no permission to use the USB device (check your udev rules)."
            hinted_perm=1
        fi
        if [ -z "$devices" ] && [ "$hinted_plug" = 0 ]; then
            info "Plug the headset in with a USB cable that carries data, and turn it on."
            info "Developer mode must be enabled in the Meta Horizon phone app."
            hinted_plug=1
        fi
        if [ $(( $(date +%s) - start )) -ge "$timeout" ]; then die "No headset found within $timeout seconds."; fi
        sleep 2
    done

    local manufacturer model
    manufacturer=$(get_prop ro.product.manufacturer)
    model=$(get_prop ro.product.model)
    case "$model" in
        *Quest*) ;;
        *) case "$manufacturer" in
               Oculus*|Meta*) ;;
               *) die "This is not a Meta Quest ($manufacturer $model, serial $ADB_SERIAL)." 2 ;;
           esac ;;
    esac
    ok "$manufacturer $model ($ADB_SERIAL)"
}

# ---------------------------------------------------------------- JSON

find_json_tool() {
    local py
    for py in python3 python; do
        if command -v "$py" >/dev/null 2>&1 && "$py" -I -c 'import json, sys' >/dev/null 2>&1 </dev/null; then
            JSON_TOOL=$py; return 0
        fi
    done
    if command -v jq >/dev/null 2>&1; then JSON_TOOL=jq; return 0; fi
    return 1
}

require_json_tool() {
    find_json_tool && return 0
    die "Reading Q2I's JSON files needs python3 or jq. Install one of them and run this again."
}

JSON_PY='
import json, sys
d = json.load(sys.stdin)
q = sys.argv[1]
def s(v):
    return "" if v is None else str(v)
out = []
if q == "snapshot":
    pk = d.get("packages") or {}
    for k in sorted(pk):
        v = pk[k] or {}
        out.append("\t".join([k, "0" if v.get("enabled") is False else "1",
                              s(v.get("bucket")), s(v.get("runAnyInBackground"))]))
elif q in ("disabled", "sleeping"):
    out = [s(x) for x in (d.get(q) or []) if x]
elif q == "props":
    out = sorted((d.get("props") or {}).keys())
elif q == "catalog":
    out = ["\t".join([s(d.get("osBuild")), s(d.get("device")), s(d.get("vrosBuild"))])]
    out += [s(p.get("id")) for p in (d.get("packages") or []) if p.get("id")]
elif q == "takenAt":
    out = [s(d.get("takenAt"))]
elif q == "haspackages":
    out = ["1" if "packages" in d else "0"]
elif q == "optimizations":
    for r in (d.get("records") or []):
        if isinstance(r, dict) and r.get("id") and r.get("status"):
            out.append("\t".join([s(r.get("id")), s(r.get("status")), s(r.get("settingBefore"))]).replace("\n", " "))
elif q == "updmode":
    out = [s(d.get("osMode") or "off").replace("\n", " ").replace("\t", " ")]
elif q == "quietprev":
    j = d.get("journal")
    out = [s(j.get("previous")).replace("\n", " ").replace("\t", " ")] if isinstance(j, dict) and j.get("previous") else []
elif q == "notifications":
    b = d.get("blocked") or {}
    if isinstance(b, dict):
        for k in sorted(b):
            v = b[k] if isinstance(b[k], dict) else {}
            o = v.get("original") if isinstance(v.get("original"), dict) else {}
            fl = o.get("flags") if isinstance(o.get("flags"), list) else []
            out.append("\t".join([s(k), "1" if o.get("granted") is True else "0", ",".join(s(f) for f in fl)]).replace("\n", " "))
elif q == "components":
    c = d.get("components") or {}
    if isinstance(c, dict):
        for k in sorted(c):
            out.append(s(k).replace("\n", " ").replace("\t", " ") + "\t" + s(c[k]).replace("\n", " ").replace("\t", " "))
sys.stdout.write("".join(x + "\n" for x in out))
'

# json_query <query> <file>: prints lines. Queries: snapshot (pkg TAB enabled TAB bucket
# TAB runAnyInBackground), disabled, sleeping, props, catalog (osBuild TAB device TAB
# vrosBuild, then
# ids), takenAt, haspackages, optimizations (id TAB status TAB settingBefore, file order),
# updmode (updates.json osMode, "off" when missing), components (updates.json: name TAB
# original state, sorted by name), quietprev (quiet.json: the Do not disturb level to put back,
# nothing when none is pending), notifications (notifications.json: pkg TAB 1|0 granted
# before TAB original flags, comma-separated). Returns non-zero if the file can't be parsed.
json_query() {
    local q=$1 f=$2 filter
    if [ "$JSON_TOOL" = jq ]; then
        case "$q" in
            snapshot) filter='(.packages // {}) | to_entries | sort_by(.key)[] | [.key, (if .value.enabled == false then "0" else "1" end), (.value.bucket // "" | tostring), (.value.runAnyInBackground // "" | tostring)] | @tsv' ;;
            disabled) filter='(.disabled // [])[] | tostring' ;;
            sleeping) filter='(.sleeping // [])[] | tostring' ;;
            props) filter='(.props // {}) | keys[]' ;;
            catalog) filter='([(.osBuild // "" | tostring), (.device // "" | tostring), (.vrosBuild // "" | tostring)] | @tsv), ((.packages // [])[] | (.id // empty) | tostring)' ;;
            takenAt) filter='.takenAt // "" | tostring' ;;
            haspackages) filter='if has("packages") then "1" else "0" end' ;;
            updmode) filter='.osMode // "off" | tostring' ;;
            quietprev) filter='if (.journal | type) == "object" and .journal.previous != null then (.journal.previous | tostring) else empty end' ;;
            notifications) filter='(.blocked // {}) | to_entries | sort_by(.key)[] | [.key, (if .value.original.granted == true then "1" else "0" end), ((.value.original.flags // []) | map(tostring) | join(","))] | @tsv' ;;
            components) filter='(.components // {}) | to_entries | sort_by(.key)[] | [.key, (.value | tostring)] | @tsv' ;;
            optimizations) filter='(.records // [])[] | select(type == "object" and .id != null and .status != null) | [(.id | tostring), (.status | tostring), (.settingBefore // "" | tostring)] | @tsv' ;;
        esac
        jq -r "$filter" <"$f" | tr -d '\r'
        return "${PIPESTATUS[0]}"
    fi
    "$JSON_TOOL" -I -c "$JSON_PY" "$q" <"$f" | tr -d '\r'
    return "${PIPESTATUS[0]}"
}

# ---------------------------------------------------------------- catalog

find_catalog_dir() {
    local d
    for d in "$Q2I_SCRIPT_DIR/../catalog" "$Q2I_SCRIPT_DIR/catalog"; do
        [ -d "$d" ] && { (cd "$d" && pwd); return 0; }
    done
    return 1
}

# matching_catalogs <osBuild> <device>: prints catalog files for this build.
# all_catalogs: prints every catalog file.
all_catalogs() {
    local dir f
    dir=$(find_catalog_dir) || return 0
    for f in "$dir"/*.json; do
        [ -f "$f" ] || continue
        [ "$(json_query haspackages "$f" 2>/dev/null)" = 1 ] && printf '%s\n' "$f"
    done
}

matching_catalogs() {
    local f meta build dev
    for f in $(all_catalogs); do
        meta=$(json_query catalog "$f" 2>/dev/null | head -n 1)
        build=$(printf '%s' "$meta" | cut -f1)
        dev=$(printf '%s' "$meta" | cut -f2)
        [ "$build" = "$1" ] || continue
        if [ -n "$dev" ] && [ -n "$2" ] && [ "$dev" != "$2" ]; then continue; fi
        printf '%s\n' "$f"
    done
}
