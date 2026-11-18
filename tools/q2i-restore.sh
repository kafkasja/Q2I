#!/usr/bin/env bash
# Rescue: undo Q2I's package changes from a PC, without using the headset's UI.
#
# Reads Q2I's state files from the headset and puts packages back:
#   * snapshot.json (taken before Q2I changed anything): re-enables every package that was
#     enabled in the snapshot and is disabled now, and puts back the standby bucket and
#     background-run setting of every package Q2I put to sleep.
#   * only applied.json: re-enables every package Q2I disabled and wakes every package it
#     put to sleep.
#   * neither: re-enables the catalog's packages that are disabled (except ones that were
#     already disabled on a stock headset), after asking.
#   * optimizations.json (if present): puts Meta's App Manager back on the battery-saver
#     exemption list if Q2I took it off (experimental "let the headset sleep").
#   * updates.json (if present): allows system updates again (stops Q2I's update pause)
#     and turns Meta's automatic app updates back on.
#   * notifications.json (if present): lets apps whose notifications Q2I blocked notify again,
#     with the permission flags they had before.
#   * quiet.json (if present): puts Do not disturb back to the level it had before quiet mode
#     switched it on for a game (only when it is still on as Q2I set it).
#   * dns.json (if present): puts Private DNS (the ad or family filter) back exactly as it was
#     before Q2I changed it; a setting that wasn't there is deleted again.
#   * power.json (if present): lets the headset sleep again if Q2I kept it awake for downloads,
#     turns Wi-Fi and Bluetooth back on if the sleep guard turned them off, switches Android's
#     battery saver back on if Q2I switched it off, and stops the sleep guard until Q2I is opened.
#   * Shell mode: if it is on, switches it off (disables Q2I's starter component), so Horizon
#     Home is the headset's home again. Q2I notices and shows that it was switched off from a PC.
# Never reboots the headset and never touches packages that the snapshot, applied.json or
# the catalog don't mention.
#
# Exit codes: 0 ok, 1 error, 2 not a Quest, 3 cancelled, 4 some commands failed.

usage() {
    cat <<'EOF'
Usage: q2i-restore.sh [options]

  --dry-run           print the commands instead of running them
  --uninstall         also uninstall Q2I after restoring
  --yes               don't ask for confirmation
  --state-from <dir>  use snapshot.json / applied.json / optimizations.json / updates.json / quiet.json / notifications.json / dns.json / power.json saved earlier
                      (every run saves a copy and prints where) instead of reading them
                      from the headset
  --address <ip[:port]>
                      connect over Wi-Fi instead of USB
  --serial <serial>   adb serial of the headset when several devices are connected
  --adb <path>        adb binary to use
  --guided            for people who double-clicked Q2I-Restore: a menu (undo everything,
                      undo and uninstall, only show, quit); still asks before changing anything
  -h, --help          show this help
EOF
}

Q2I_SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=q2i-common.sh
. "$Q2I_SCRIPT_DIR/q2i-common.sh"

ADDRESS=""; SERIAL=""; ADB_PATH=""; UNINSTALL=0; YES=0; STATE_FROM=""; GUIDED=0
while [ $# -gt 0 ]; do
    case "$1" in
        --address) ADDRESS=$2; shift 2 ;;
        --serial) SERIAL=$2; shift 2 ;;
        --adb) ADB_PATH=$2; shift 2 ;;
        --uninstall) UNINSTALL=1; shift ;;
        --dry-run) Q2I_DRY_RUN=1; shift ;;
        --yes|-y) YES=1; shift ;;
        --state-from) STATE_FROM=$2; shift 2 ;;
        --guided) GUIDED=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; die "Unknown option: $1" ;;
    esac
done

PKG=$Q2I_PKG
STATE_DIR="/sdcard/Android/data/$PKG/files/state"

# Packages that are disabled on a stock headset. Never re-enable these from the catalog.
ORIGINALLY_DISABLED="com.meta.credentialsmanager"

W=$Q2I_WORK
PLAN="$W/plan.tsv"
: >"$PLAN"
add_action() { printf '%s\t%s\t%s\n' "$1" "$2" "$3" >>"$PLAN"; }
in_file() { [ -f "$2" ] && grep -qxF "$1" "$2"; }

run_any_in_background() {
    adb_shell 30 "cmd appops get $1 RUN_ANY_IN_BACKGROUND"
    local v
    v=$(printf '%s\n' "$ADB_OUT" | sed -n 's/.*RUN_ANY_IN_BACKGROUND: \([A-Za-z_]*\).*/\1/p' | head -n 1)
    if [ -z "$v" ] && printf '%s' "$ADB_OUT" | grep -q 'No operations'; then v=default; fi
    printf '%s' "$v"
}

# ---------------------------------------------------------------- main

if [ "$GUIDED" = 1 ] && [ "$Q2I_DRY_RUN" != 1 ] && [ "$UNINSTALL" != 1 ] && is_interactive; then
    say "Q2I restore" "$C_CYAN"
    info "This undoes the changes Q2I made on your Quest 2: it switches Meta apps back on, wakes"
    info "sleeping apps, allows system updates again and puts back the other settings Q2I changed."
    info "It shows the list first and asks before it changes anything. It never restarts the headset."
    echo
    info "1. Undo everything Q2I changed and keep Q2I installed."
    info "2. Undo everything Q2I changed, then uninstall Q2I."
    info "3. Only show what would be undone (changes nothing)."
    info "4. Quit."
    choice=""
    while :; do
        printf 'Type 1, 2, 3 or 4 and press Enter [1]: '
        read -r choice || choice=1
        [ -n "$choice" ] || choice=1
        case "$choice" in 1|2|3|4) break ;; esac
    done
    case "$choice" in
        2) UNINSTALL=1 ;;
        3) Q2I_DRY_RUN=1 ;;
        4) echo "Nothing was changed."; exit 0 ;;
    esac
fi

init_adb "$ADB_PATH"
select_quest "$ADDRESS" "$SERIAL"

# ---- state files
SNAPSHOT=""; APPLIED=""; OPTIMIZATIONS=""; UPDATES=""; QUIET=""; NOTIFICATIONS=""; DNS=""; POWER=""
if [ -n "$STATE_FROM" ]; then
    step "Reading saved state from $STATE_FROM"
    [ -d "$STATE_FROM" ] || die "Folder not found: $STATE_FROM"
    for name in snapshot.json applied.json optimizations.json updates.json quiet.json notifications.json dns.json power.json; do
        if [ ! -f "$STATE_FROM/$name" ]; then info "$name not found"; continue; fi
        require_json_tool
        if ! json_query takenAt "$STATE_FROM/$name" >/dev/null 2>&1; then warn "Could not parse $name"; continue; fi
        ok "$name"
        case "$name" in
            snapshot.json) SNAPSHOT="$STATE_FROM/$name" ;;
            applied.json) APPLIED="$STATE_FROM/$name" ;;
            optimizations.json) OPTIMIZATIONS="$STATE_FROM/$name" ;;
            updates.json) UPDATES="$STATE_FROM/$name" ;;
            quiet.json) QUIET="$STATE_FROM/$name" ;;
            dns.json) DNS="$STATE_FROM/$name" ;;
            notifications.json) NOTIFICATIONS="$STATE_FROM/$name" ;;
            power.json) POWER="$STATE_FROM/$name" ;;
        esac
    done
else
    step "Reading Q2I's state from the headset"
    COPY_DIR="${TMPDIR:-/tmp}/q2i-restore-$(date +%Y%m%d-%H%M%S)"
    for name in snapshot.json applied.json optimizations.json updates.json quiet.json notifications.json dns.json power.json; do
        if ! adb_shell 30 "ls $STATE_DIR/$name"; then info "$name not found"; continue; fi
        mkdir -p "$COPY_DIR"
        local_file="$COPY_DIR/$name"
        if ! adb_run 60 pull "$STATE_DIR/$name" "$(native_path "$local_file")" || [ ! -f "$local_file" ]; then
            warn "Could not copy $name: $(first_line "$ADB_OUT")"
            continue
        fi
        require_json_tool
        if ! json_query takenAt "$local_file" >/dev/null 2>&1; then warn "Could not parse $name"; continue; fi
        ok "$name (copy saved to $local_file)"
        case "$name" in
            snapshot.json) SNAPSHOT=$local_file ;;
            applied.json) APPLIED=$local_file ;;
            optimizations.json) OPTIMIZATIONS=$local_file ;;
            updates.json) UPDATES=$local_file ;;
            quiet.json) QUIET=$local_file ;;
            dns.json) DNS=$local_file ;;
            notifications.json) NOTIFICATIONS=$local_file ;;
            power.json) POWER=$local_file ;;
        esac
    done
fi

# ---- current state
step "Reading the current package state"
adb_shell 60 "pm list packages --user 0" || die "Could not list packages: $(first_line "$ADB_OUT")"
printf '%s\n' "$ADB_OUT" | sed -n 's/^package:\([^ ]*\).*/\1/p' >"$W/installed.txt"
adb_shell 60 "pm list packages -d --user 0" || die "Could not list disabled packages: $(first_line "$ADB_OUT")"
printf '%s\n' "$ADB_OUT" | sed -n 's/^package:\([^ ]*\).*/\1/p' >"$W/disabled.txt"
ok "$(awk 'END { print NR }' "$W/installed.txt") packages, $(awk 'END { print NR }' "$W/disabled.txt") disabled"

: >"$W/a_disabled.txt"; : >"$W/a_sleeping.txt"
if [ -n "$APPLIED" ]; then
    json_query disabled "$APPLIED" >"$W/a_disabled.txt"
    json_query sleeping "$APPLIED" >"$W/a_sleeping.txt"
fi

ASK_ALWAYS=0
if [ -n "$SNAPSHOT" ] && [ "$(json_query haspackages "$SNAPSHOT")" = 1 ]; then
    MODE=snapshot
    TAKEN=$(json_query takenAt "$SNAPSHOT")
    info "Using snapshot.json${TAKEN:+ from $TAKEN}"
    json_query snapshot "$SNAPSHOT" >"$W/snapshot.tsv"
    # Current buckets for every package, in one call.
    adb_shell 60 "am get-standby-bucket"
    printf '%s\n' "$ADB_OUT" >"$W/buckets.txt"
    adb_shell 60 "cmd appops query-op RUN_ANY_IN_BACKGROUND ignore"
    printf '%s\n' "$ADB_OUT" | awk 'NF { print $1 }' >"$W/ignored.txt"

    # Prints "A<TAB>pkg<TAB>what<TAB>command" for actions and "R<TAB>pkg<TAB>wanted" for
    # packages whose background setting has to be checked.
    awk -F'\t' -v OFS='\t' '
        BEGIN { bn[10] = "active"; bn[20] = "working_set"; bn[30] = "frequent"; bn[40] = "rare"; bn[45] = "restricted" }
        FILENAME == ARGV[1] { inst[$0] = 1; next }
        FILENAME == ARGV[2] { dis[$0] = 1; next }
        FILENAME == ARGV[3] { n = split($0, a, ": "); if (n == 2 && a[2] ~ /^[0-9]+$/) bucket[a[1]] = a[2] + 0; next }
        FILENAME == ARGV[4] { ign[$0] = 1; next }
        FILENAME == ARGV[5] { slp[$0] = 1; next }
        FILENAME == ARGV[6] {
            p = $1; snap[p] = 1
            if (!(p in inst)) next
            if ($2 == "1" && (p in dis)) print "A", p, "enable", "pm enable --user 0 " p
            # Only packages that look put to sleep are checked; buckets drift on their own.
            if (!((p in slp) || (p in ign) || ((p in bucket) && bucket[p] == 45))) next
            if ($3 ~ /^[0-9]+$/) {
                want = $3 + 0
                if (want == 50) want = 40     # "never" cannot be set; rare is the closest
                if ((want in bn) && (p in bucket) && bucket[p] != want)
                    print "A", p, "bucket " bucket[p] " -> " want, "am set-standby-bucket " p " " bn[want]
            }
            # The snapshot is a file on shared storage: only a known mode may reach a device command.
            if ($4 ~ /^(default|allow|ignore|deny|foreground)$/) print "R", p, $4
            else if ($4 != "") print "W", p, $4
            next
        }
        FILENAME == ARGV[7] {
            if (!($0 in snap) && ($0 in dis)) print "A", $0, "enable", "pm enable --user 0 " $0
            next
        }
        END {
            for (p in slp) {
                if ((p in snap) || !(p in inst)) continue
                print "A", p, "wake: bucket -> active", "am set-standby-bucket " p " active"
                print "A", p, "wake: background -> default", "cmd appops set " p " RUN_ANY_IN_BACKGROUND default"
            }
        }
    ' "$W/installed.txt" "$W/disabled.txt" "$W/buckets.txt" "$W/ignored.txt" "$W/a_sleeping.txt" \
      "$W/snapshot.tsv" "$W/a_disabled.txt" >"$W/snapplan.tsv"

    while IFS="$(printf '\t')" read -r kind p a b; do
        case "$kind" in
            A) add_action "$p" "$a" "$b" ;;
            W) warn "$p: ignoring an unknown background setting in snapshot.json" ;;
            R)
                case "$a" in
                    default|allow|ignore|deny|foreground) ;;
                    *) warn "$p: ignoring an unknown background setting in snapshot.json"; continue ;;
                esac
                now=$(run_any_in_background "$p")
                if [ -n "$now" ] && [ "$now" != "$a" ]; then
                    add_action "$p" "background $now -> $a" "cmd appops set $p RUN_ANY_IN_BACKGROUND $a"
                fi ;;
        esac
    done <"$W/snapplan.tsv"
elif [ -n "$APPLIED" ]; then
    MODE=applied
    warn "No snapshot.json; using applied.json instead."
    while read -r p; do
        [ -n "$p" ] || continue
        in_file "$p" "$W/disabled.txt" && add_action "$p" enable "pm enable --user 0 $p"
    done <"$W/a_disabled.txt"
    while read -r p; do
        [ -n "$p" ] || continue
        in_file "$p" "$W/installed.txt" || continue
        add_action "$p" "wake: bucket -> active" "am set-standby-bucket $p active"
        add_action "$p" "wake: background -> default" "cmd appops set $p RUN_ANY_IN_BACKGROUND default"
    done <"$W/a_sleeping.txt"
else
    MODE=catalog
    ASK_ALWAYS=1
    warn "No state files from Q2I. Falling back to the catalog: re-enabling catalog packages that are disabled."
    require_json_tool
    ALL=$(all_catalogs)
    [ -n "$ALL" ] || die "No catalog files found next to this script; nothing to go on."
    OS_BUILD=$(get_prop ro.build.display.id)
    USE=$(matching_catalogs "$OS_BUILD" "$(get_prop ro.product.device)")
    if [ -z "$USE" ]; then
        warn "No catalog for build $OS_BUILD; using all $(printf '%s\n' "$ALL" | awk 'END { print NR }') catalog file(s)."
        USE=$ALL
    fi
    : >"$W/ids.txt"
    printf '%s\n' "$USE" | while read -r f; do
        [ -n "$f" ] && json_query catalog "$f" | tail -n +2
    done | sort -u >"$W/ids.txt"
    while read -r p; do
        [ -n "$p" ] || continue
        in_file "$p" "$W/disabled.txt" || continue
        case " $ORIGINALLY_DISABLED " in
            *" $p "*) info "Leaving $p disabled (disabled on a stock headset)"; continue ;;
        esac
        add_action "$p" enable "pm enable --user 0 $p"
    done <"$W/ids.txt"
fi

# ---- optimizations.json: settings outside packages
# Records are history, newest last; only the latest record of each id counts. Unknown ids
# (a newer Q2I) are ignored.
AUTO_SLEEP_NOTE=""
if [ -n "$OPTIMIZATIONS" ]; then
    json_query optimizations "$OPTIMIZATIONS" | awk -F'\t' '{ last[$1] = $0 } END { for (k in last) print last[k] }' >"$W/opt.tsv"
    while IFS="$(printf '\t')" read -r id status before; do
        case "$id" in
            doze_allowlist_ocms)
                # Fixed package and command: nothing from the file reaches the shell.
                [ "$status" = applied ] && add_action com.oculus.ocms "battery saver: exempt again" "cmd deviceidle sys-whitelist +com.oculus.ocms" ;;
            auto_sleep)
                case "$before" in ''|*[!0-9]*) continue ;; esac
                [ "${#before}" -le 10 ] || continue
                [ "$status" = reverted ] && continue
                min=$(( (before + 30000) / 60000 ))
                if [ "$min" -ge 60 ] && [ $((min % 60)) -eq 0 ]; then was="$((min / 60)) hour"; [ "$min" -eq 60 ] || was="${was}s"
                else was="$min minute"; [ "$min" -eq 1 ] || was="${was}s"; fi
                AUTO_SLEEP_NOTE="Auto sleep was $was before; set it back in Settings > System > Power if you want." ;;
        esac
    done <"$W/opt.tsv"
fi

# ---- updates.json: system update pause and Meta's automatic app updates
# Fixed components and commands: nothing from the file reaches the shell.
UPDATE_NOTES=""
if [ -n "$UPDATES" ]; then
    case "$(json_query updmode "$UPDATES" | head -n 1)" in
        paused|updating)
            add_action "$PKG" "update pause: stop" "cmd appops set $PKG ACTIVATE_VPN default"
            add_action "$PKG" "update pause: stop" "am force-stop $PKG"
            UPDATE_NOTES=1 ;;
    esac
    json_query components "$UPDATES" >"$W/components.tsv"
    while IFS="$(printf '\t')" read -r comp orig; do
        [ -n "$comp" ] || continue
        case "$comp" in
            com.oculus.ocms/.updates.auto.AutoUpdateJobService) ;;
            com.oculus.ocms/.updates.auto.AutoUpdateWhenChargingJobService) ;;
            com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver) ;;
            *) warn "Skipping an unknown component in updates.json: $comp"; continue ;;
        esac
        case "$orig" in
            default) add_action com.oculus.ocms "app auto-updates: back on" "pm default-state --user 0 $comp" ;;
            enabled) add_action com.oculus.ocms "app auto-updates: back on" "pm enable --user 0 $comp" ;;
            disabled) ;;
            *) warn "Skipping $comp: unknown original state in updates.json" ;;
        esac
    done <"$W/components.tsv"
fi

# ---- quiet.json: Do not disturb that quiet mode switched on for a game
# Only the four fixed levels reach the shell; anything else in the file is ignored.
QUIET_NOTE=""
if [ -n "$QUIET" ]; then
    prev=$(json_query quietprev "$QUIET" | head -n 1)
    case "$prev" in
        '') ;;
        off|priority|alarms|none)
            adb_shell 30 "settings get global zen_mode"
            if [ "$(printf '%s' "$ADB_OUT" | tr -d '\r\n ')" = 1 ]; then
                add_action android "Do not disturb: back to $prev" "cmd notification set_dnd $prev"
            else
                QUIET_NOTE="Do not disturb was changed after Q2I switched it on, so it is left as it is."
            fi ;;
        *) warn "Ignoring an unknown Do not disturb level in quiet.json" ;;
    esac
fi

# ---- dns.json: Private DNS filter (Settings > Internet)
# Only the three Android modes and a checked server name reach the shell; "null" means the
# setting wasn't there before, so it is deleted.
if [ -n "$DNS" ]; then
    dns_line=$(json_query dnsorig "$DNS" | head -n 1)
    if [ -n "$dns_line" ]; then
        dns_mode=$(printf '%s' "$dns_line" | cut -f2)
        dns_spec=$(printf '%s' "$dns_line" | cut -f3)
        dns_ok=1
        case "$dns_mode" in null|off|opportunistic|hostname) ;; *) dns_ok="" ;; esac
        if [ "$dns_spec" != null ]; then
            if [ "${#dns_spec}" -gt 253 ] || ! printf '%s' "$dns_spec" | grep -Eq '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$'; then dns_ok=""; fi
        fi
        if [ -z "$dns_ok" ]; then
            warn "Ignoring an unknown Private DNS setting in dns.json"
        else
            if [ "$dns_spec" = null ]; then
                add_action android "Private DNS: server back to not set" "settings delete global private_dns_specifier"
            else
                add_action android "Private DNS: server back to $dns_spec" "settings put global private_dns_specifier $dns_spec"
            fi
            if [ "$dns_mode" = null ]; then
                add_action android "Private DNS: back to automatic (not set)" "settings delete global private_dns_mode"
            else
                add_action android "Private DNS: back to $dns_mode" "settings put global private_dns_mode $dns_mode"
            fi
        fi
    fi
fi

# ---- notifications.json: apps whose notifications Q2I blocked
# Fixed permission and commands; package names are checked and flags come from a fixed list.
NOTIF_PERM=android.permission.POST_NOTIFICATIONS
if [ -n "$NOTIFICATIONS" ]; then
    json_query notifications "$NOTIFICATIONS" >"$W/notifications.tsv"
    while IFS="$(printf '\t')" read -r p granted flags; do
        [ -n "$p" ] || continue
        if ! printf '%s' "$p" | grep -Eq '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' || [ "${#p}" -gt 255 ]; then
            warn "Skipping an invalid package name in notifications.json"; continue
        fi
        if ! in_file "$p" "$W/installed.txt"; then info "$p: not installed; nothing to put back"; continue; fi
        if [ "$granted" != 1 ]; then warn "$p: notifications.json says it wasn't allowed before; left as it is"; continue; fi
        set_flags=""; bad=""
        for f in $(printf '%s' "$flags" | tr ',' ' '); do
            case "$f" in
                USER_SET) set_flags="$set_flags user-set" ;;
                USER_FIXED) set_flags="$set_flags user-fixed" ;;
                REVIEW_REQUIRED) set_flags="$set_flags review-required" ;;
                REVOKED_COMPAT) set_flags="$set_flags revoked-compat" ;;
                REVOKE_WHEN_REQUESTED) set_flags="$set_flags revoke-when-requested" ;;
                *) bad=1 ;;
            esac
        done
        if [ -n "$bad" ]; then warn "$p: unknown permission flag in notifications.json; skipped"; continue; fi
        add_action "$p" "notifications: allowed again" "pm clear-permission-flags --user 0 $p $NOTIF_PERM user-set user-fixed"
        add_action "$p" "notifications: allowed again" "pm grant --user 0 $p $NOTIF_PERM"
        [ -n "$set_flags" ] && add_action "$p" "notifications: original flags" "pm set-permission-flags --user 0 $p $NOTIF_PERM$set_flags"
    done <"$W/notifications.tsv"
fi

# ---- power.json: keep-awake for downloads, the sleep guard, Android's battery saver
# Fixed commands only; the file only decides which of them run.
POWER_NOTE=""
if [ -n "$POWER" ]; then
    IFS="$(printf '\t')" read -r p_guard p_keep p_wifi p_bt p_saver <<EOF_POWER
$(json_query power "$POWER" | head -n 1)
EOF_POWER
    if [ "$p_guard" = 1 ] && in_file "$PKG" "$W/installed.txt"; then
        # Stops the sleep guard (and its alarms) until Q2I is opened again.
        add_action "$PKG" "sleep guard: stop" "am force-stop $PKG"
        POWER_NOTE="The sleep guard is stopped until you open Q2I. Switch its options off in Q2I > Settings > Sleep and downloads."
    fi
    [ "$p_keep" = 1 ] && add_action com.oculus.vrpowermanager "keep awake: let the headset sleep again" "am broadcast -a com.oculus.vrpowermanager.automation_disable"
    [ "$p_bt" = 1 ] && add_action android "Bluetooth: back on" "cmd bluetooth_manager enable"
    [ "$p_wifi" = 1 ] && add_action android "Wi-Fi: back on" "cmd wifi set-wifi-enabled enabled"
    if [ "$p_saver" = 1 ]; then
        # Only when the read worked: an unreadable setting is left alone.
        if adb_shell 30 "settings get global low_power" && [ "$(printf '%s' "$ADB_OUT" | tr -d '\r\n ')" != 1 ]; then
            add_action android "battery saver: back on" "cmd power set-mode 1"
        fi
    fi
fi

# ---- Shell mode: on while Q2I's starter component is enabled (the manifest leaves it disabled)
# Fixed component and commands; nothing from a file reaches the shell.
SHELL_STARTER="$PKG/dev.q2i.shell.ShellStarterReceiver"
SHELL_NOTE=""
if in_file "$PKG" "$W/installed.txt"; then
    if ! adb_shell 30 "cmd package query-receivers --components -a android.intent.action.BOOT_COMPLETED -p $PKG"; then
        # Can't tell: disabling an already disabled component is harmless.
        add_action "$PKG" "shell mode: off" "pm disable $SHELL_STARTER"
    elif printf '%s' "$ADB_OUT" | grep -q 'ShellStarterReceiver'; then
        add_action "$PKG" "shell mode: off" "pm disable $SHELL_STARTER"
    else
        SHELL_NOTE="Shell mode is already off."
    fi
fi

# ---- applied.json props: performance and recording-quality properties Q2I set (debug.oculus.*)
# Cleared now instead of waiting for a restart. Only debug.oculus.* names with plain characters reach the shell.
PROPS=""
if [ -n "$APPLIED" ]; then
    json_query props "$APPLIED" | awk 'NF' | LC_ALL=C sort >"$W/props.txt"
    while IFS= read -r k; do
        if ! printf '%s' "$k" | LC_ALL=C grep -Eq '^debug\.oculus\.[A-Za-z0-9_.]+$' || [ "${#k}" -gt 91 ]; then
            warn "Skipping an unknown property name in applied.json"; continue
        fi
        PROPS="${PROPS:+$PROPS, }$k"
        add_action android "property: clear $k" "setprop $k ''"
    done <"$W/props.txt"
fi

# ---- plan
step "Plan ($MODE)"
COUNT=$(awk 'END { print NR }' "$PLAN")
if [ "$COUNT" -eq 0 ]; then
    ok "Nothing to restore."
else
    awk -F'\t' '{ printf "         %-48s %s\n", $1, $2 }' "$PLAN"
fi
[ -n "$PROPS" ] && info "Performance and recording-quality properties set by Q2I ($PROPS) are cleared; any that can't be cleared reset at the next headset restart."
[ -n "$AUTO_SLEEP_NOTE" ] && info "$AUTO_SLEEP_NOTE"
[ -n "$QUIET_NOTE" ] && info "$QUIET_NOTE"
[ -n "$SHELL_NOTE" ] && info "$SHELL_NOTE"
[ -n "$POWER_NOTE" ] && info "$POWER_NOTE"
if [ -n "$UPDATE_NOTES" ]; then
    info "System updates are allowed again. Q2I asks again the next time you pause them."
    info "Open Q2I once so it runs after restarts again (Android keeps a force-stopped app from starting by itself)."
fi
[ "$UNINSTALL" = 1 ] && info "Then uninstall $PKG."

if { [ "$COUNT" -gt 0 ] || [ "$UNINSTALL" = 1 ]; } && [ "$Q2I_DRY_RUN" != 1 ] && [ "$YES" != 1 ]; then
    printf 'Go ahead? [y/N] '
    answer=""
    read -r answer || answer=""
    case "$answer" in
        y|Y|yes|YES|Yes) ;;
        *) warn "Cancelled; nothing was changed."; exit 3 ;;
    esac
elif [ "$ASK_ALWAYS" = 1 ] && [ "$COUNT" -gt 0 ] && [ "$Q2I_DRY_RUN" = 1 ]; then
    info "(A real run asks for confirmation here.)"
fi

# ---- run
FAILED=0
if [ "$COUNT" -gt 0 ]; then
    step "Restoring"
    while IFS="$(printf '\t')" read -r p what cmd; do
        if ! adb_change 60 shell "$cmd" || printf '%s' "$ADB_OUT" | grep -Eq 'Exception|Error:'; then
            fail "$p: $(first_line "$ADB_OUT")"
            FAILED=$((FAILED + 1))
        fi
    done <"$PLAN"
fi

if [ "$UNINSTALL" = 1 ]; then
    step "Uninstalling $PKG"
    adb_shell 30 "pm path $PKG"
    if ! printf '%s' "$ADB_OUT" | grep -q 'package:'; then
        ok "$PKG is not installed"
    else
        adb_shell 60 "dumpsys device_policy"
        if printf '%s' "$ADB_OUT" | grep -qF "$PKG"; then
            warn "$PKG is a device admin/owner; turn off update control in Q2I first or the uninstall fails."
        fi
        if ! adb_change 120 uninstall "$PKG" || printf '%s' "$ADB_OUT" | grep -q 'Failure'; then
            fail "Uninstall failed: $(first_line "$ADB_OUT")"
            FAILED=$((FAILED + 1))
        elif [ "$Q2I_DRY_RUN" != 1 ]; then
            ok "Uninstalled"
            info "Q2I's bridge key stays authorised until you revoke USB debugging authorisations"
            info "in the headset's developer settings."
        fi
    fi
fi

echo
if [ "$Q2I_DRY_RUN" = 1 ]; then say "Dry run finished; nothing was changed." "$C_MAGENTA"; exit 0; fi
if [ "$FAILED" -gt 0 ]; then say "Finished with $FAILED failed command(s)." "$C_YELLOW"; exit 4; fi
say "Restore complete. No restart needed." "$C_GREEN"
exit 0
