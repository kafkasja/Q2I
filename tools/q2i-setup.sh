#!/usr/bin/env bash
# One-time PC setup for Q2I on a Meta Quest: installs the app, grants its permissions
# and switches on the local ADB bridge.
#
#   ./q2i-setup.sh                    first setup, headset plugged in over USB
#   ./q2i-setup.sh --reconnect-only   only on a new Wi-Fi network, or if wireless debugging
#                                     was declined (Q2I reconnects by itself after a restart)
#   ./q2i-setup.sh --close-tcp        close port 5555 once Q2I shows "Connected" (USB only)
#
# Exit codes: 0 ok, 1 error, 2 not a Quest, 3 install failed, 4 usage access (the one
# required permission) could not be granted, 5 finished but the health check found
# problems. Optional permissions that can't be granted only print a warning.

usage() {
    cat <<'EOF'
Usage: q2i-setup.sh [options]

  --apk <file>        APK to install (default: the release build in the repository,
                      then the debug build, then q2i.apk next to this script). Use
                      release builds for everyday use: a debug build lets anyone with
                      USB access read Q2I's connection key.
  --address <ip[:port]>
                      connect over Wi-Fi instead of USB
  --serial <serial>   adb serial of the headset when several devices are connected
  --adb <path>        adb binary to use
  --reconnect-only    only switch the bridge back on. Q2I reconnects by itself after a
                      restart; this is only needed on a new Wi-Fi network or when
                      wireless debugging was declined on the headset
  --close-tcp         only close port 5555 (adb usb) once Q2I has connected; USB only
  --dry-run           print the commands that would change the headset, don't run them
  -h, --help          show this help
EOF
}

Q2I_SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=q2i-common.sh
. "$Q2I_SCRIPT_DIR/q2i-common.sh"

APK=""; ADDRESS=""; SERIAL=""; ADB_PATH=""; RECONNECT_ONLY=0; CLOSE_TCP=0
while [ $# -gt 0 ]; do
    case "$1" in
        --apk) APK=$2; shift 2 ;;
        --address) ADDRESS=$2; shift 2 ;;
        --serial) SERIAL=$2; shift 2 ;;
        --adb) ADB_PATH=$2; shift 2 ;;
        --reconnect-only) RECONNECT_ONLY=1; shift ;;
        --close-tcp) CLOSE_TCP=1; shift ;;
        --dry-run) Q2I_DRY_RUN=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; die "Unknown option: $1" ;;
    esac
done

PKG=$Q2I_PKG
BRIDGE_PORT=5555

headset_ip() {
    adb_shell 30 "ip -4 addr show wlan0" || return 0
    printf '%s\n' "$ADB_OUT" | sed -n 's/.*inet \([0-9][0-9.]*\)\/.*/\1/p' | head -n 1
}

# adb tcpip makes adbd listen on port 5555 until the next reboot. Q2I connects to it
# on localhost; that is its privileged bridge.
enable_bridge() {
    step "Switching on the bridge (adbd on port $BRIDGE_PORT)"
    local ip port
    ip=$(headset_ip)
    if ! adb_change 30 tcpip "$BRIDGE_PORT"; then
        fail "adb tcpip failed: $(first_line "$ADB_OUT")"
        return 1
    fi
    if [ "$Q2I_DRY_RUN" != 1 ]; then
        # adbd restarts; the USB (or Wi-Fi) connection drops for a moment.
        sleep 3
        [ -n "$ADB_ADDRESS" ] && run_capture 20 "$ADB" connect "$ADB_ADDRESS"
        run_capture 45 "$ADB" -s "$ADB_SERIAL" wait-for-device
        port=$(get_prop service.adb.tcp.port)
        if [ "$port" = "$BRIDGE_PORT" ]; then ok "adbd is listening on port $BRIDGE_PORT"
        else warn "Could not confirm the port (service.adb.tcp.port='$port')."; fi
    fi
    if [ -n "$ip" ]; then
        ok "Headset IP: $ip"
        info "From this PC you can also use: adb connect $ip:$BRIDGE_PORT"
    else
        warn "Could not read the headset IP (is Wi-Fi on?)."
    fi
    return 0
}

# ---------------------------------------------------------------- main

init_adb "$ADB_PATH"
select_quest "$ADDRESS" "$SERIAL"

if [ "$CLOSE_TCP" = 1 ]; then
    # Over Wi-Fi, "adb usb" would cut the very connection this script uses.
    case "$ADDRESS$ADB_SERIAL" in
        *:*|*_adb*) die "Closing port 5555 needs the headset connected over USB. Plug it in and run this again without --address." ;;
    esac
    step "Closing port $BRIDGE_PORT"
    info "Q2I keeps working over wireless debugging; its connection drops for a moment and comes back."
    adb_change 30 usb || die "adb usb failed: $(first_line "$ADB_OUT")"
    echo
    say "Done. Port $BRIDGE_PORT is closed." "$C_GREEN"
    exit 0
fi

if [ "$RECONNECT_ONLY" = 1 ]; then
    enable_bridge || exit 1
    echo
    say "Done. Q2I can use its bridge again." "$C_GREEN"
    exit 0
fi

# ---- build / catalog
step "Checking the OS build"
OS_BUILD=$(get_prop ro.build.display.id)
DEVICE=$(get_prop ro.product.device)
VROS=$(get_prop ro.vros.build.version)
ok "Build $OS_BUILD (device $DEVICE, vros $VROS)"
CATALOG_OK=0
if ! find_json_tool; then
    warn "python3 or jq is needed to read the catalog; skipping the build check."
elif [ -z "$(all_catalogs)" ]; then
    warn "No catalog files found next to this script; cannot check build support."
else
    MATCH=$(matching_catalogs "$OS_BUILD" "$DEVICE" | head -n 1)
    if [ -n "$MATCH" ]; then
        CATALOG_OK=1
        ok "Catalog: $(basename "$MATCH")"
        CAT_VROS=$(json_query catalog "$MATCH" | head -n 1 | cut -f3)
        if [ -n "$CAT_VROS" ] && [ -n "$VROS" ] && [ "$CAT_VROS" != "$VROS" ]; then
            warn "The catalog was made on vros $CAT_VROS; this headset runs vros $VROS."
        fi
    else
        warn "No catalog for build $OS_BUILD. Q2I will install, but it won't change any packages on this build."
    fi
fi

# ---- APK
step "Installing Q2I"
REPO_ROOT=$(cd "$Q2I_SCRIPT_DIR/.." && pwd)
if [ -n "$APK" ]; then
    [ -f "$APK" ] || die "APK not found: $APK"
    APK_PATH=$APK
else
    APK_PATH=""
    for c in "$REPO_ROOT/app/build/outputs/apk/release/app-release.apk" \
             "$REPO_ROOT/app/build/outputs/apk/debug/app-debug.apk" \
             "$REPO_ROOT/core/build/outputs/apk/debug/core-debug.apk" \
             "$Q2I_SCRIPT_DIR/q2i.apk"; do
        if [ -f "$c" ]; then APK_PATH=$c; break; fi
    done
    [ -n "$APK_PATH" ] || die "No APK found. Download q2i.apk from the release page into this folder, or pass --apk <path>." 3
fi
info "APK: $APK_PATH"
case "$APK_PATH" in
    *debug*)
        warn "This is a debug build. Anyone with USB access to the headset can copy Q2I's connection key from it."
        warn "Use a release build for everyday use." ;;
esac
if ! adb_change 300 install -r "$(native_path "$APK_PATH")" || printf '%s' "$ADB_OUT" | grep -q 'Failure'; then
    msg=$(printf '%s\n' "$ADB_OUT" | grep -Ei 'failure|error' | head -n 1)
    [ -n "$msg" ] || msg=$(first_line "$ADB_OUT")
    fail "Install failed: $msg"
    if printf '%s' "$ADB_OUT" | grep -q 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'; then
        info "A Q2I build signed with a different key is installed. Run q2i-restore.sh --uninstall first."
    fi
    exit 3
fi
[ "$Q2I_DRY_RUN" = 1 ] || ok "Installed"

# ---- permissions
step "Granting permissions"
GRANT_FAILED=0
# Only usage access is required. Without an optional one, Q2I still works; the last field
# says what is missing.  required|name|command|without
GRANTS="1|Usage access (GET_USAGE_STATS)|appops set $PKG GET_USAGE_STATS allow|Q2I cannot tell which apps you use.
0|Reconnect after restart (WRITE_SECURE_SETTINGS)|pm grant $PKG android.permission.WRITE_SECURE_SETTINGS|Q2I cannot switch wireless debugging back on after a restart; run this script with --reconnect-only after each restart.
0|Running apps (PACKAGE_USAGE_STATS)|pm grant $PKG android.permission.PACKAGE_USAGE_STATS|Health lists running apps only while the system connection is on.
0|Diagnostics (DUMP)|pm grant $PKG android.permission.DUMP|Health reads heat, controllers and the sleep list only while the system connection is on.
0|Battery statistics (BATTERY_STATS)|pm grant $PKG android.permission.BATTERY_STATS|Some battery details need the system connection.
0|File access (MANAGE_EXTERNAL_STORAGE)|appops set $PKG MANAGE_EXTERNAL_STORAGE allow|Health cannot find old recordings, downloads and duplicate APKs to clean up.
0|Notifications|pm grant $PKG android.permission.POST_NOTIFICATIONS|Q2I cannot show notifications.
0|VPN permission (system update pause)|appops set $PKG ACTIVATE_VPN allow|Q2I asks for the update pause permission in the headset when needed."
while IFS='|' read -r required name cmd without; do
    [ -n "$cmd" ] || continue
    if adb_change 30 shell "$cmd" && ! printf '%s' "$ADB_OUT" | grep -Eq 'Exception|Error|Security'; then
        [ "$Q2I_DRY_RUN" = 1 ] || ok "$name"
    elif [ "$required" = 1 ]; then
        fail "$name: $(first_line "$ADB_OUT")"
        info "$without"
        GRANT_FAILED=1
    elif printf '%s' "$ADB_OUT" | grep -Eq 'has not requested permission|Unknown permission'; then
        info "$name: not used by this build (skipped)"
    else
        warn "$name: not granted ($(first_line "$ADB_OUT")). Optional, setup continues."
        info "$without"
    fi
done <<EOF
$GRANTS
EOF
[ "$GRANT_FAILED" = 0 ] || die "Usage access could not be granted." 4

# ---- bridge
BRIDGE_OK=1
enable_bridge || BRIDGE_OK=0
echo
say "Next, in the headset:" "$C_CYAN"
info "1. Put the headset on and open Q2I (Library > Unknown Sources)."
info "2. Q2I connects to its bridge and the headset asks \"Allow USB debugging?\"."
info "   Tick \"Always allow from this computer\" and press Allow. This is Q2I itself asking,"
info "   so it only appears once."
info "3. Q2I reconnects by itself after a headset restart. Only on a new Wi-Fi network, or if"
info "   \"Allow wireless debugging?\" was declined, plug in and run: ./q2i-setup.sh --reconnect-only"
info "Port $BRIDGE_PORT stays open to your local network until the headset restarts. Once Q2I shows"
info "'Connected', you can close it with the headset on USB: ./q2i-setup.sh --close-tcp"

# ---- health check
step "Health check"
PROBLEMS=0
if adb_shell 30 "pm path $PKG" && printf '%s' "$ADB_OUT" | grep -q 'package:'; then
    adb_shell 60 "dumpsys package $PKG"
    DUMP=$ADB_OUT
    VER=$(printf '%s\n' "$DUMP" | sed -n 's/.*versionName=\([^ ]*\).*/\1/p' | head -n 1)
    ok "Q2I installed (version ${VER:-?})"

    adb_shell 30 "appops get $PKG GET_USAGE_STATS"
    if printf '%s' "$ADB_OUT" | grep -q 'GET_USAGE_STATS: allow'; then ok "Usage access"
    else fail "Usage access not granted"; PROBLEMS=$((PROBLEMS + 1)); fi

    # Optional permissions: a missing one is a warning, never a failed setup.
    while IFS='|' read -r required name cmd without; do
        case "$cmd" in "pm grant $PKG android.permission."*) ;; *) continue ;; esac
        perm=${cmd##*.}
        if printf '%s' "$DUMP" | grep -q "android\.permission\.$perm: granted=true"; then ok "$name"
        elif printf '%s' "$DUMP" | grep -q "android\.permission\.$perm:"; then warn "$name not granted. $without"; fi
    done <<EOF
$GRANTS
EOF
    adb_shell 30 "appops get $PKG MANAGE_EXTERNAL_STORAGE"
    if printf '%s' "$ADB_OUT" | grep -q 'MANAGE_EXTERNAL_STORAGE: allow'; then ok "File access (MANAGE_EXTERNAL_STORAGE)"
    else warn "File access not allowed. Health cannot find old recordings, downloads and duplicate APKs to clean up."; fi
    adb_shell 30 "appops get $PKG ACTIVATE_VPN"
    if printf '%s' "$ADB_OUT" | grep -q 'ACTIVATE_VPN: allow'; then ok "Update pause permission"
    else info "Q2I asks for the update pause permission in the headset when needed"; fi
else
    fail "Q2I is not installed"
    PROBLEMS=$((PROBLEMS + 1))
fi

PORT=$(get_prop service.adb.tcp.port)
if [ "$PORT" = "$BRIDGE_PORT" ]; then ok "Bridge port $BRIDGE_PORT open"
else fail "Bridge port is not open (service.adb.tcp.port='$PORT')"; PROBLEMS=$((PROBLEMS + 1)); fi

IP=$(headset_ip)
if [ -n "$IP" ]; then ok "Headset IP $IP"; else warn "No Wi-Fi IP"; fi

if [ "$CATALOG_OK" = 1 ]; then ok "Build $OS_BUILD is supported"
else warn "Build $OS_BUILD has no catalog; package changes stay off"; fi

echo
if [ "$Q2I_DRY_RUN" = 1 ]; then say "Dry run finished; nothing was changed." "$C_MAGENTA"; exit 0; fi
if [ "$PROBLEMS" -gt 0 ] || [ "$BRIDGE_OK" = 0 ]; then
    say "Setup finished with $PROBLEMS problem(s)." "$C_YELLOW"
    exit 5
fi
say "Setup complete." "$C_GREEN"
exit 0
