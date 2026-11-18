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

# Steps are numbered ("Step 3 of 7: ...") when a script sets Q2I_STEP_TOTAL.
Q2I_STEP_NO=0
Q2I_STEP_TOTAL=0
step() {
    if [ "$Q2I_STEP_TOTAL" -gt 0 ]; then
        Q2I_STEP_NO=$((Q2I_STEP_NO + 1))
        [ "$Q2I_STEP_NO" -le "$Q2I_STEP_TOTAL" ] || Q2I_STEP_TOTAL=$Q2I_STEP_NO
        printf '\n%sStep %s of %s: %s%s\n' "$C_CYAN" "$Q2I_STEP_NO" "$Q2I_STEP_TOTAL" "$1" "$C_OFF"
    else
        printf '\n%s==> %s%s\n' "$C_CYAN" "$1" "$C_OFF"
    fi
}
ok()   { printf '%s  [ok]   %s%s\n' "$C_GREEN" "$1" "$C_OFF"; }
warn() { printf '%s  [warn] %s%s\n' "$C_YELLOW" "$1" "$C_OFF" >&2; }
fail() { printf '%s  [fail] %s%s\n' "$C_RED" "$1" "$C_OFF" >&2; }
info() { printf '         %s\n' "$1"; }
dry()  { printf '%s  [dry-run] %s%s\n' "$C_MAGENTA" "$1" "$C_OFF"; }
say()  { printf '%s%s%s\n' "$2" "$1" "$C_OFF"; }    # say <text> <color>
die()  { fail "$1"; exit "${2:-1}"; }

# True when someone can answer questions on this terminal.
is_interactive() { [ -t 0 ] && [ -t 1 ]; }

# read_yes_no "<question>" <default 1|0>: Enter alone gives the default; without a
# terminal, returns the default. Returns 0 for yes.
read_yes_no() {
    local q=$1 def=${2:-1} hint="[Y/n]" a
    [ "$def" = 1 ] || hint="[y/N]"
    if ! is_interactive; then [ "$def" = 1 ]; return; fi
    printf '%s %s ' "$q" "$hint"
    read -r a || a=""
    case "$a" in
        "") [ "$def" = 1 ] ;;
        y|Y|yes|YES|Yes) return 0 ;;
        *) return 1 ;;
    esac
}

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
        "${ANDROID_HOME:+$ANDROID_HOME/platform-tools/adb.exe}" \
        "$Q2I_SCRIPT_DIR/platform-tools/adb" \
        "$Q2I_SCRIPT_DIR/platform-tools/adb.exe"; do
        if [ -n "$c" ] && [ -f "$c" ]; then printf '%s' "$c"; return 0; fi
    done
    return 1
}

# Downloads Google's official platform-tools into a "platform-tools" folder next to these
# scripts. Nothing is installed system-wide and no admin rights are needed. Prints the path
# of adb; returns non-zero on failure.
install_platform_tools() {
    local os exe=adb url target work zip
    case "$(uname -s)" in
        Darwin) os=darwin ;;
        Linux) os=linux ;;
        MINGW*|MSYS*|CYGWIN*) os=windows; exe=adb.exe ;;
        *) fail "No platform-tools download for $(uname -s)."; return 1 ;;
    esac
    url="https://dl.google.com/android/repository/platform-tools-latest-$os.zip"
    target="$Q2I_SCRIPT_DIR/platform-tools"
    work="$Q2I_SCRIPT_DIR/platform-tools-download-$$"
    zip="$work/platform-tools.zip"
    mkdir -p "$work" || { fail "Cannot write to $Q2I_SCRIPT_DIR."; return 1; }
    # Under Git Bash, path conversion is off (see the top), so Windows programs get Windows paths.
    info "Downloading $url ..." >&2
    if command -v curl >/dev/null 2>&1; then
        curl -fsSL --retry 2 -o "$(native_path "$zip")" "$url"
    elif command -v wget >/dev/null 2>&1; then
        wget -q -O "$(native_path "$zip")" "$url"
    else
        fail "Neither curl nor wget is available to download adb."; rm -rf "$work"; return 1
    fi || { fail "The download failed. Check the internet connection and try again."; rm -rf "$work"; return 1; }
    info "Unpacking ..." >&2
    if command -v unzip >/dev/null 2>&1; then
        unzip -q -o "$(native_path "$zip")" -d "$(native_path "$work")"
    elif [ "$os" = darwin ] && command -v ditto >/dev/null 2>&1; then
        ditto -x -k "$zip" "$work"
    elif command -v python3 >/dev/null 2>&1; then
        python3 -I -m zipfile -e "$(native_path "$zip")" "$(native_path "$work")"
    elif command -v bsdtar >/dev/null 2>&1; then
        bsdtar -xf "$(native_path "$zip")" -C "$(native_path "$work")"
    else
        fail "Cannot unpack the download: install unzip (or python3) and try again."; rm -rf "$work"; return 1
    fi || { fail "Could not unpack the download."; rm -rf "$work"; return 1; }
    [ -f "$work/platform-tools/$exe" ] || { fail "The download does not contain platform-tools/$exe."; rm -rf "$work"; return 1; }
    chmod +x "$work/platform-tools/$exe" 2>/dev/null
    if ! "$work/platform-tools/$exe" version 2>/dev/null </dev/null | grep -q 'Android Debug Bridge'; then
        fail "The downloaded adb does not run on this computer."; rm -rf "$work"; return 1
    fi
    rm -rf "$target"
    mv "$work/platform-tools" "$target" || { rm -rf "$work"; return 1; }
    rm -rf "$work"
    printf '%s' "$target/$exe"
}

init_adb() {
    step "Finding adb (the tool that talks to the headset)"
    ADB=$(find_adb "$1")
    if [ -z "$ADB" ]; then
        warn "adb is not on this computer yet."
        info "adb is a free tool from Google (Android SDK Platform-Tools). This script can download it"
        info "(10 to 16 MB) into a folder next to it: $Q2I_SCRIPT_DIR/platform-tools"
        info "Nothing is installed on the computer and no administrator rights are needed."
        if is_interactive && read_yes_no "Download it now?" 1; then
            ADB=$(install_platform_tools) || ADB=""
        fi
    fi
    if [ -z "$ADB" ]; then
        fail "adb was not found."
        info "Run this again and answer Y to download it, or get it yourself:"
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

# Prints "serial state model" for every device adb knows about. The state "no permissions"
# is printed as "no"; model is "-" when unknown.
list_devices() {
    run_capture 30 "$ADB" devices -l
    printf '%s\n' "$ADB_OUT" | awk 'NR > 1 && NF >= 2 && $1 !~ /^\*/ {
        m = "-"; for (i = 3; i <= NF; i++) if ($i ~ /^model:/) m = substr($i, 7)
        print $1, $2, m }'
}

is_quest_model() {
    case "$1" in *Quest*|*hollywood*|*eureka*|*seacliff*|*monterey*|*panther*) return 0 ;; esac
    return 1
}

# What the computer itself sees on USB from Meta (vendor id 2833), so "no headset" can be
# told apart from "headset plugged in but developer mode is off". Prints none, present or
# unknown. (On Windows, q2i-setup.ps1 checks this in more detail.)
usb_quest_state() {
    local d
    case "$(uname -s)" in
        Linux)
            [ -d /sys/bus/usb/devices ] || { echo unknown; return; }
            for d in /sys/bus/usb/devices/*/idVendor; do
                [ -f "$d" ] && [ "$(cat "$d" 2>/dev/null)" = 2833 ] && { echo present; return; }
            done
            echo none ;;
        Darwin)
            if system_profiler SPUSBDataType 2>/dev/null | grep -Eqi 'quest|oculus|0x2833'; then echo present
            else echo none; fi ;;
        *) echo unknown ;;
    esac
}

no_headset_help() {
    if [ "$1" = present ]; then
        warn "This computer can see the Quest, but the headset does not allow a debugging connection."
        info "That almost always means developer mode is off. Switch it on in the Meta Horizon phone app:"
        info "  headset icon > your Quest 2 > Headset settings > Developer mode > on."
        info "Then restart the headset, and unplug and plug the cable back in."
        return
    fi
    info "No headset found yet. Please check:"
    info "  1. The headset is on and awake: press its power button, then look inside; the screen should be lit."
    info "  2. The USB-C cable is plugged into the headset and directly into this computer (not a USB hub)."
    info "  3. The cable carries data. Some cables can only charge. The cable that came with the Quest 2 works."
    info "     If nothing happens, try another cable or another USB port."
    info "  4. Developer mode is on (Meta Horizon phone app > headset icon > Headset settings > Developer mode)."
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
    step "Connecting to the headset"
    if [ -n "$address" ]; then
        case "$address" in *:[0-9]*) ;; *) address="$address:5555" ;; esac
        ADB_ADDRESS=$address
        serial=$address
    fi
    local start hinted_connect=0 hinted_unauth=0 hinted_plug="" hinted_perm=0 hinted_offline=0 devices ready quests n nq picked usb
    local first_pass=1 next_note
    start=$(date +%s)
    next_note=$((start + 30))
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
            if printf '%s\n' "$devices" | awk -v s="$serial" '$1 == s && $2 == "device" { f = 1 } END { exit !f }'; then
                ADB_SERIAL=$serial; break
            fi
        else
            ready=$(printf '%s\n' "$devices" | awk '$2 == "device" { print $1, $3 }')
            n=$(printf '%s\n' "$ready" | awk 'NF' | wc -l | tr -d ' ')
            # Another Android device (a phone, an emulator) doesn't count when a Quest is there too.
            quests=$(printf '%s\n' "$ready" | while read -r s m; do
                [ -n "$s" ] && is_quest_model "$m" && printf '%s %s\n' "$s" "$m"; done)
            nq=$(printf '%s\n' "$quests" | awk 'NF' | wc -l | tr -d ' ')
            if [ "$nq" -ge 1 ] && [ "$nq" -lt "$n" ]; then ready=$quests; n=$nq; fi
            if [ "$n" -eq 1 ]; then ADB_SERIAL=$(printf '%s\n' "$ready" | awk 'NF { print $1; exit }'); break; fi
            if [ "$n" -gt 1 ]; then
                # shellcheck disable=SC2046
                picked=$(same_headset $(printf '%s\n' "$ready" | awk '{ print $1 }'))
                if [ -n "$picked" ]; then ADB_SERIAL=$picked; break; fi
                fail "More than one headset or phone is connected to this computer:"
                printf '%s\n' "$ready" | while read -r s m; do [ -n "$s" ] && info "$s  $m"; done
                info "Unplug everything except the Quest 2 you want to set up, then run this again."
                info "(Advanced: pick one with --serial <serial> or --address <ip:port>.)"
                exit 1
            fi
        fi
        if printf '%s\n' "$devices" | awk '$2 == "unauthorized" { f = 1 } END { exit !f }' && [ "$hinted_unauth" = 0 ]; then
            warn "The headset is asking for your permission."
            info "Put the headset on. You should see \"Allow USB debugging?\"."
            info "Tick \"Always allow from this computer\", then press Allow."
            info "No popup? Unplug the cable, plug it back in and look again."
            hinted_unauth=1
        fi
        if printf '%s\n' "$devices" | awk '$2 == "offline" { f = 1 } END { exit !f }' && [ "$hinted_offline" = 0 ]; then
            warn "The headset is connected but not answering yet."
            info "Unplug the cable, wait 5 seconds and plug it back in. If that does not help, restart the headset."
            hinted_offline=1
        fi
        if printf '%s\n' "$devices" | awk '$2 == "no" { f = 1 } END { exit !f }' && [ "$hinted_perm" = 0 ]; then
            warn "This computer does not let adb use the USB connection (Linux: missing udev rules)."
            info "Install your system's \"android-udev-rules\" or \"android-sdk-platform-tools-common\" package,"
            info "then unplug the headset and plug it back in."
            hinted_perm=1
        fi
        if [ -z "$devices" ] && [ "$first_pass" = 0 ]; then
            usb=$(usb_quest_state)
            case " $hinted_plug " in
                *" $usb "*) ;;
                *) no_headset_help "$usb"; hinted_plug="$hinted_plug $usb" ;;
            esac
        fi
        first_pass=0
        if [ $(( $(date +%s) - start )) -ge "$timeout" ]; then
            if is_interactive && read_yes_no "Still no headset. Keep waiting?" 1; then
                start=$(date +%s); next_note=$((start + 30))
                hinted_unauth=0; hinted_plug=""; hinted_perm=0; hinted_offline=0
            else
                die "No headset found within $timeout seconds."
            fi
        elif [ "$(date +%s)" -ge "$next_note" ]; then
            info "Still waiting for the headset... (press Ctrl+C to stop)"
            next_note=$(( $(date +%s) + 30 ))
        fi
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
elif q == "power":
    c = d.get("config") if isinstance(d.get("config"), dict) else {}
    h = c.get("powerOffHours")
    on = any(c.get(k) is True for k in ("wifiOff", "bluetoothOff", "autoKeepAwake")) or (isinstance(h, int) and not isinstance(h, bool) and h > 0)
    sl = d.get("sleep") if isinstance(d.get("sleep"), dict) else {}
    out = ["\t".join(["1" if on else "0", "1" if isinstance(d.get("keepAwake"), dict) else "0",
                      "1" if sl.get("wifiOffByQ2i") is True else "0", "1" if sl.get("bluetoothOffByQ2i") is True else "0",
                      "1" if isinstance(d.get("saver"), dict) else "0"])]
elif q == "components":
    c = d.get("components") or {}
    if isinstance(c, dict):
        for k in sorted(c):
            out.append(s(k).replace("\n", " ").replace("\t", " ") + "\t" + s(c[k]).replace("\n", " ").replace("\t", " "))
elif q == "dnsorig":
    o = d.get("original")
    def n(v):
        return "null" if v is None else s(v).replace("\n", " ").replace("\t", " ")
    out = ["\t".join(["1", n(o.get("mode")), n(o.get("specifier"))])] if isinstance(o, dict) else []
sys.stdout.write("".join(x + "\n" for x in out))
'

# json_query <query> <file>: prints lines. Queries: snapshot (pkg TAB enabled TAB bucket
# TAB runAnyInBackground), disabled, sleeping, props, catalog (osBuild TAB device TAB
# vrosBuild, then
# ids), takenAt, haspackages, optimizations (id TAB status TAB settingBefore, file order),
# updmode (updates.json osMode, "off" when missing), components (updates.json: name TAB
# original state, sorted by name), quietprev (quiet.json: the Do not disturb level to put back,
# nothing when none is pending), notifications (notifications.json: pkg TAB 1|0 granted
# before TAB original flags, comma-separated), dnsorig (dns.json: 1 TAB original mode TAB
# original specifier, "null" for unset; nothing when Q2I hasn't changed Private DNS), power (power.json:
# guard-on TAB keep-awake TAB Wi-Fi off by Q2I TAB Bluetooth off by Q2I TAB battery saver off by Q2I, each 1|0).
# Returns non-zero if the file can't be parsed.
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
            dnsorig) filter='if (.original | type) == "object" then ["1", (.original.mode // "null" | tostring), (.original.specifier // "null" | tostring)] | @tsv else empty end' ;;
            power) filter='[(if ((.config | type) == "object") and (.config.wifiOff == true or .config.bluetoothOff == true or .config.autoKeepAwake == true or ((.config.powerOffHours | type) == "number" and .config.powerOffHours > 0)) then "1" else "0" end), (if (.keepAwake | type) == "object" then "1" else "0" end), (if (.sleep | type) == "object" and .sleep.wifiOffByQ2i == true then "1" else "0" end), (if (.sleep | type) == "object" and .sleep.bluetoothOffByQ2i == true then "1" else "0" end), (if (.saver | type) == "object" then "1" else "0" end)] | @tsv' ;;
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
