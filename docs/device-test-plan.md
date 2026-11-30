# Device test plan

Everything below is built and unit-tested, but still needs a person wearing the headset: taps, playing a game,
a restart with the PIN, or a night unplugged. Read-only checks that could be done without anyone present were
done on 2026-11-18 and are recorded in PLAN.md section 1.

The sessions are ordered. Sessions 1 and 2 cover everything that changes the headset and how to undo it; do
them first and stop if anything in them fails. Later sessions can be done in any order.

| Session | Needs | Time |
|---|---|---|
| 0. Before you start | PC, headset on Wi-Fi | 5 min |
| 1. Undo and restore | Headset on | 20 min |
| 2. Update pause and quiet mode | Headset on, one short VR game | 25 min |
| 3. Walk through the panel | Headset on | 15 min |
| 4. Files (Library → Files) | Headset on, a small APK on the PC | 15 min |
| 5. One game session | Headset on, VAIL or another VR game, controllers | 30 min |
| 6. Restart and connection | Headset on, the PIN, a USB cable | 20 min |
| 7. Overnight and 24 hours | Headset unplugged overnight | 2 mornings |
| 8. After the next system update | Whenever Meta's next update installs | 10 min |
| 9. Optional edge cases | Varies | as time allows |
| 10. Shell mode | Headset on, the PIN, one VR game, an evening for the battery check | 40 min + 1 night |
| 11. Uninstall and leftovers | Headset on, a game you can reinstall | 15 min |
| 13. Web setup | Headset on, a USB data cable, Chrome or Edge on a PC; a charge-only cable for one check | 30 min |
| 15. Setup in the headset and Home | Headset on Wi-Fi, Q2I freshly installed (no PC setup run) | 20 min |

## Conventions

- `adb` is `"$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"`. Add `-s <ip>:5555` (or the TLS address from
  `adb mdns services`) when more than one device is listed.
- `state` = Q2I's private state folder. With a **debug build** it can be read with
  `adb shell run-as dev.q2i cat files/state/<file>`. With a release build only the mirror can be read:
  `adb shell cat /sdcard/Android/data/dev.q2i/files/state/<file>`. Use the debug build for this plan.
- `updates.json` lives in device-protected storage:
  `adb shell run-as dev.q2i cat /data/user_de/0/dev.q2i/files/state/updates.json`.
- "Pass" lines say what you should see. If you see something else, write down what happened, run the "Undo"
  steps of that check, and stop that session.
- File formats are described in PLAN.md section 9.

---

## 0. Before you start (5 min)

1. Connect: `adb devices`. If the headset isn't listed, `adb mdns services`, then `adb connect <ip>:<port>`.
2. Install the current debug build: `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
3. Save a "before" picture of the headset to compare against at the end of each session:

   ```
   mkdir -p before
   adb shell pm list packages -d                                   > before/disabled.txt
   adb shell am get-standby-bucket                                 > before/buckets.txt
   adb shell cmd appops get com.oculus.explore RUN_ANY_IN_BACKGROUND > before/explore-bg.txt
   adb shell cmd appops get com.oculus.browser RUN_ANY_IN_BACKGROUND > before/browser-bg.txt
   adb shell "getprop | grep debug.oculus"                          > before/props.txt
   adb shell settings get global zen_mode                           > before/zen.txt
   adb shell settings get global adb_wifi_enabled                   > before/adbwifi.txt
   adb shell "dumpsys package com.oculus.ocms | grep -A6 disabledComponents" > before/ocms.txt
   adb shell "cmd deviceidle whitelist | grep ocms"                 > before/doze.txt
   adb shell run-as dev.q2i ls -la files/state                      > before/state-ls.txt
   ```

4. In Q2I, open Settings and check the connection chip says Connected.

Pass: every command ran; `before/zen.txt` is usually `0`; `before/ocms.txt` is empty or lists no
`AutoUpdate` component.

---

## 1. Undo and restore (20 min, safety-critical)

### 1.1 Turn one app off and undo it
Steps:
1. Optimize → Each app → Explore → Deep sleep. A snackbar says it was put to deep sleep, with Undo.
2. `adb shell am get-standby-bucket com.oculus.explore` and
   `adb shell cmd appops get com.oculus.explore RUN_ANY_IN_BACKGROUND`.
3. Press Undo in the snackbar. Run the same two commands again.
4. `adb shell run-as dev.q2i cat files/state/overrides.json`.

Pass: after step 1 the bucket is `45` and the mode is `ignore`. After Undo they match `before/` (bucket 40 or
whatever it was, mode `default` or absent). `overrides.json` has no entry for `com.oculus.explore` after
Undo (or no file). Settings → Activity shows both lines, each with the right wording.

Undo if it fails: Optimize → Each app → Explore → Follow profile. If that fails too:
`adb shell am set-standby-bucket com.oculus.explore active && adb shell cmd appops set com.oculus.explore RUN_ANY_IN_BACKGROUND default`.

### 1.2 The confirm dialog for a risky app
Steps: Optimize → Each app → Browser → Turn off. A confirm dialog lists what stops working. Press Cancel.

Pass: `adb shell pm list packages -d | grep browser` prints nothing. Settings → Activity has no new line.

### 1.3 Apply a profile, watch progress, undo it
Steps:
1. Optimize → Profiles → Minimal. The preview lists about 23 changes. Untick one line (for example Store).
2. Apply. The right pane shows "Applying N of M…" with a bar, then "Checking the result…".
3. `adb shell pm list packages -d` and `adb shell am get-standby-bucket`.
4. Check the state files exist privately and in the mirror:
   `adb shell run-as dev.q2i ls files/state` and `adb shell ls /sdcard/Android/data/dev.q2i/files/state`.
5. `adb shell run-as dev.q2i cat files/state/applied.json`.
6. Press Undo in the snackbar ("Applied Minimal: N changes").
7. Repeat step 3 and compare with `before/`.

Pass: the unticked app is not changed. `snapshot.json`, `applied.json` and `log.jsonl` exist in both places.
`applied.json` lists the disabled and sleeping apps and `"profile": "minimal"`. After Undo, `pm list
packages -d` and the buckets match `before/`, and Home no longer shows Minimal as active.

Undo if it fails: go straight to 1.5.

### 1.4 Deep sleep from Optimize and its undo
Steps:
1. Optimize → Clean up & speed up → the background-apps card → Put to deep sleep (if the card says no apps need it, skip
   this check and note it).
2. Undo it from the same card.
3. `adb shell run-as dev.q2i cat files/state/overrides.json` and
   `adb shell run-as dev.q2i cat files/state/optimizations.json`.

Pass: after the undo the apps are back in their old buckets, `overrides.json` has no entries for them (apps
you had set yourself keep your setting), and `optimizations.json` has a `sleep_background` record with
status `reverted`.

### 1.5 Restore everything
Steps:
1. Apply Minimal again (Optimize → Profiles → Minimal → Apply), so there is something to restore.
2. On the PC, check the rescue script would work: `tools/q2i-restore.sh --dry-run` (or
   `tools/q2i-restore.ps1 -DryRun`). It prints the commands it would run and changes nothing.
3. Settings → Undo everything Q2I did → the dialog lists the apps → Restore N apps.
4. Run every command from step 0.3 again into `after/` and compare: `diff -r before after`.

Pass: the dry run lists `pm enable` / bucket / appops lines for the apps Minimal changed. After the restore the
message says "Everything is back to how it was before Q2I". `diff` shows no difference except `state-ls.txt`.
Overrides you set are kept (by design).

Undo if it fails: run `tools/q2i-restore.sh` (no `--dry-run`) from the PC, then compare again.

Also check (Restore everything covers more than packages):
1. Optimize → Show experimental optimizations → "Let the headset sleep" → apply it. Then Settings →
   Undo everything. Pass: `adb shell "cmd deviceidle whitelist | grep ocms"` matches `before/doze.txt` again,
   and `optimizations.json` has a `doze_allowlist_ocms` record with status `reverted`.
2. Quiet mode on (Settings), start a VR game from the Library, return to Q2I with the game still open
   (Meta menu → Q2I), Settings → Undo everything. Pass: `zen_mode` is `0` again, `quiet.json` has
   `"enabled": false` and no `journal`, and the Quiet mode switch is off.
3. Run Undo everything while a game started from Q2I is just ending (quit the game and press Restore within a
   second or two). Pass: no error; `getprop | grep debug.oculus` matches `before/props.txt` afterwards
   (Restore everything now waits for the game end to finish, and the other way round).

### 1.6 Block an app's notifications and undo it
Steps:
1. Optimize → Each app → an app that may notify (a user game that asked for notifications, or `com.oculus.socialplatform`)
   → Notifications → Blocked. Read `adb shell "dumpsys package <pkg> | grep POST_NOTIFICATIONS:"` and
   `adb shell run-as dev.q2i cat files/state/notifications.json`.
2. Choose Allowed again. Read both again.
3. Block it again and press Undo in the snackbar.
4. Block it once more, then on the PC: `tools/q2i-restore.sh --dry-run` (or `-DryRun`). Then Settings →
   Undo everything.
5. Look at `com.oculus.vrshell`, the Store and `com.oculus.systemux` in Optimize → Each app.

Pass: step 1 shows `granted=false` with USER_SET|USER_FIXED, and `notifications.json` holds the original grant
and flags; the app doesn't ask for notifications on its next start. Step 2 shows exactly the original line
again, the entry is gone from `notifications.json`, and Activity has both lines. Step 3 works like step 2.
Step 4: the dry run lists `pm clear-permission-flags`, `pm grant` and (if the app had flags)
`pm set-permission-flags` for that app only, and Undo everything restores it. Step 5: "kept on by the headset"
or the protected line, without choices. Write down whether Meta's in-headset social notifications really stop
while blocked (some may come through vrshell or systemux, which Q2I never touches).

Undo: Optimize → Each app → the app → Notifications → Allowed, or `tools/q2i-restore.sh`.

---

## 2. Update pause and quiet mode (25 min, safety-critical)

### 2.1 Pause system updates
Steps:
1. Optional: pre-grant VPN consent: `adb shell cmd appops set dev.q2i ACTIVATE_VPN allow`. Without it Android
   asks once; note how that prompt looks in the headset.
2. Settings → Updates → Pause updates.
3. `adb shell "dumpsys connectivity | grep -E 'NetworkAgentInfo.*ni\{VPN'"`
4. `adb shell run-as dev.q2i cat /data/user_de/0/dev.q2i/files/state/updates.json` and
   `adb shell cat /sdcard/Android/data/dev.q2i/files/state/updates.json`.
5. Note whether a key icon or notification appears in the headset.

Pass: one VPN line whose owner uid is dev.q2i's and whose uid range is only 10027. Both copies of
`updates.json` say `"osMode": "paused"`. Optimize shows a "System updates are paused" card.

### 2.2 Everything else still works
Steps: open the Store and browse; install a small free app; update an app from the Store if one is pending;
check friends/People; start casting to a phone or TV; start Air Link if you use it.
Also: `adb shell ping -c1 graph.oculus.com`.

Pass: all of these work as before; the ping resolves and answers.

### 2.3 The updater is really blocked
Steps:
1. `adb shell cmd jobscheduler run -f com.oculus.updater 1`
2. Wait 15 s, then `adb shell run-as dev.q2i cat /data/user_de/0/dev.q2i/files/state/update-pause-status.json`.
3. Open Meta's Settings → System → Software update.

Pass: `"state": "running"`, and `refusedLookups` or `resetConnections` is above 0. Software update can't check.

### 2.4 Update now, then pause again
Steps: Settings → Updates → Update now. Run the grep from 2.1 step 3. In Software update, check. Then press
Pause now (Pause again) and run the grep again.

Pass: during Update now the grep prints nothing and Software update can check. After Pause now the VPN line is
back. **Note:** if Software update finds an update during this window, it may download; it then installs at the
next restart. Press Pause now right away if you don't want it.

### 2.5 Meta's automatic app updates
Steps:
1. Settings → Updates → switch automatic app updates off (Pause app updates).
2. `adb shell "dumpsys package com.oculus.ocms | grep -A6 disabledComponents"` and
   `adb shell "dumpsys jobscheduler | grep -A40 AutoUpdateJobService | grep readyComponentEnabled"`.
3. Update one app by hand from the Store.
4. Switch it back on (Turn them back on) and repeat step 2.

Pass: step 2 lists `AutoUpdateJobService`, `AutoUpdateWhenChargingJobService` and
`AutoUpdateOnScreenOffAlarmReceiver`, and `readyComponentEnabled` is `false`. The manual Store update works.
After step 4 none of the three is listed (compare with `before/ocms.txt`).

### 2.6 Final-update plan
Steps: Settings → Updates. Check the timeline (today marker, v2.13, end of security fixes in December 2027).
Choose "Stay on this version", then "Update when Q2I supports it", then "Always update", reading
`updates.json` after each.

Pass: `plan` is `stay`, `when_supported`, then `always`. Always update stops the pause (VPN grep empty). With
"Update when Q2I supports it" the pause stays on, because no newer catalog is bundled.
Undo: finish on the setting you want to keep (normally Pause updates with "Stay").

### 2.7 Restore everything with the pause on
Steps: pause updates again and switch app updates off, then Settings → Undo everything Q2I did.
Alternative from the PC: `tools/q2i-restore.sh` (also checks `cmd appops get dev.q2i ACTIVATE_VPN` is back to
`default`).

Pass: VPN grep empty, `updates.json` `"osMode": "off"`, the three ocms components not disabled.
Note: the Updates panel may only refresh on the next visit; that is a known gap.

### 2.8 Quiet mode restores Do not disturb
Steps:
1. Settings → Quiet mode during games → on.
2. Library → Play a short VR game (for example the Beat Saber demo).
3. While it runs: `adb shell settings get global zen_mode` and `adb shell run-as dev.q2i cat files/state/quiet.json`.
4. Quit the game from the Meta menu. Wait 5 s. Read `zen_mode` and `quiet.json` again.
5. Start the game again. While it runs: `adb shell am force-stop dev.q2i`. Quit the game, open Q2I, wait 5 s,
   read `zen_mode`.
6. Start the game again, and during it switch Do not disturb off yourself in Meta's quick settings. Quit.
7. Watch whether Meta's own pop-ups (friend requests, store messages) still appear during the game.

Pass: step 3 shows `1` and a `journal` with `"previous": "off"`. Step 4 shows `0` and `"journal": null`. Step 5
shows `0` after reopening. In step 6 Q2I leaves your choice alone. Write down the result of step 7: it is
unknown whether Meta's VR pop-ups respect Do not disturb.

More quiet-mode checks:
8. **Repair without opening Q2I:** start the game, end Q2I's process the way a crash would (not force-stop,
   which also stops Q2I's scheduled jobs): `adb shell run-as dev.q2i kill -9 <pid>` with the pid from
   `adb shell pidof dev.q2i`. Quit the game and don't open Q2I. Wait for the next periodic battery sample (up to about 30 min; `adb shell dumpsys jobscheduler |
   grep -A3 dev.q2i` shows when it runs). Pass: `zen_mode` goes back to `0` by itself.
9. **Repair after a restart:** start the game, end Q2I's process as in step 8, then restart from Meta's
   power menu (needs the PIN, so do this in session 6 if you prefer). Pass: after unlock and the check after
   restart, `zen_mode` is `0`.
10. **No usage access:** in Android's settings take usage access away from Q2I, then Play a VR game. Pass:
    the start note says quiet mode needs usage access, and `zen_mode` stays `0`. Give usage access back.
11. **Second game without quiet:** start game A from the Library (quiet on), go back to Q2I, switch Quiet mode
    off, start game B. Pass: `zen_mode` is `0` as soon as B starts.
12. **PC rescue:** start a game with quiet on, `adb shell am force-stop dev.q2i`, then
    `tools/q2i-restore.sh --dry-run`. Pass: the plan shows "Do not disturb: back to off" with
    `cmd notification set_dnd off`. Run it without `--dry-run`; `zen_mode` becomes `0`.

Undo: Settings → Quiet mode off; if `zen_mode` is not `0`: `adb shell cmd notification set_dnd off`.

---

## 3. Walk through the panel (15 min)

1. **Focus:** with a keyboard or the controller, move through Optimize → Each app, Optimize → Profiles and Library. Pass: a visible 3 dp
   ring on the focused item; D-pad focus can reach list rows (known not to work yet; note what happens).
2. **Apps detail:** Optimize → Each app → any Meta app. Pass: four choices (Follow profile / Keep on / Deep sleep / Turn off)
   with captions; protected apps show a lock and the reason.
3. **Custom profile:** Optimize → Profiles → New profile… → name it, base Balanced → Edit apps → set one app to Keep on →
   Rename → Delete. `adb shell run-as dev.q2i cat files/state/profiles.json` after each step. Pass: the file
   follows each step and is an empty list at the end. Nothing changes on the headset (no Apply pressed).
4. **Home:** scroll to Suggestions. Pass: Suggestions show at most four cards, then "Show all N suggestions"; every card has its own
   button. Battery → Details opens Settings → Health details; "Free up" opens Optimize.
5. **Health details** (Settings → Health details): Pass: the battery chart is readable (plugged-in band, no broken lines), and the four newer
   sections show: While put away, Controller batteries, Wi-Fi and streaming, and the charging reminder switch.
   The Restart / Power off quick actions fit next to Export and Refresh. If Settings → Updates says Meta has
   downloaded an update, Settings → Health details → Restart… must show "It installs during this restart" too (then Cancel).
6. **Auto sleep card:** Open Power settings. Pass: Meta's Power page opens. Don't change anything yet (session 7).
7. **Meta settings shortcuts:** Settings → Meta settings → press each Open. Pass: each lands on the right page
   (Software update, Storage, Wi-Fi, Bluetooth, Quick settings, Settings).
8. **Library preferences:** ⋮ on any app → Favourite on. `adb shell run-as dev.q2i cat files/state/library.json`
   shows `"favourite": true`. Hide another app; the Hidden filter shows "(1)". Sort by Size. Close Q2I
   (`adb shell am force-stop dev.q2i`) and reopen. Pass: favourite, hidden and sort survive. Then turn
   Favourite off and un-hide; the entries disappear from `library.json`.
9. **Custom cover and search:** set a custom cover from a screenshot; type "bs" in Library search. Pass: the
   cover shows on the card; Beat Saber is first.
10. **Onboarding:** Settings → Show introduction again → walk to Confirm → "Skip, change nothing". Pass:
    `pm list packages -d` unchanged.

---

## 4. Files (15 min)

1. **Trash round trip:** Library → Files → Select → tap two files in Download → Move to trash → confirm. Open Trash.
   Press Undo in the snackbar. Pass: Trash shows "removed in 7 days"; after Undo the files are back where
   they were; `adb shell ls /sdcard/Q2I/.Trash` holds only `index.json` and `.nomedia`.
2. **APK install:** `adb push small.apk /sdcard/Download/` → Library → Files → Download → tap it → Install. Pass: the
   sheet shows the name, version and size; Android's installer opens; the app appears in Library.
   Undo: uninstall that app from Library.
3. **APK with OBB** (only if you have one): same, with the `.obb` next to it. Pass:
   `adb shell ls /sdcard/Android/obb/<package>` lists it.
4. **Video and thumbnails:** Captures → play a recording; scroll a folder with many pictures. Pass: playback
   works; thumbnails appear within about a second.
5. **Sorting and details:** Oculus/VideoShots → sort by size, then date; ⋮ → Details; Copy path.
6. **Launcher entry:** in Meta's app library look for "Q2I Files". Pass: it opens Q2I on the Library → Files.
7. **Apps' data:** Library → Files → Apps' data → Beat Saber → files. Pass: the list shows PlayerData.dat; folders you
   may not change show a lock and the reason.
8. **Apps' data to the trash and back:** in a game's data folder copy a file (Copy → same folder), then move
   the copy to the trash, open Trash and Restore it. Pass: the copy is named "… (1)…", the trash item shows
   where it came from and Restore puts it back in the game's folder (not Download). No `.q2ipart-` entry stays
   behind (`adb shell ls -a <folder>` and `adb shell ls -aR /sdcard/Q2I/.Trash`).
9. **Open a game's file in another app:** Apps' data → a `.txt` or `.json` file → it opens in Q2I's viewer.
   Close it, open the same file with another app (⋮ → Open with), switch back to Files and reopen the Files
   tab. Pass: the other app still shows the file; the copy is in
   `/sdcard/Android/data/dev.q2i/cache/staging/` and is removed only hours later.
10. **Meta APK refused:** if you have an APK of a Meta app (package `com.oculus.*`), tap it. Pass: the sheet
    says Q2I can't install it; no Install button.

---

## 5. One game session (30 min)

1. **Game settings during play:** Library → ⋮ on VAIL → Game settings → Refresh rate 90 Hz → Save → Play.
   While it runs: `adb shell getprop debug.oculus.refreshRate` and
   `adb shell run-as dev.q2i cat files/state/perf.json`. Pass: `90`, and `perf.json` has a `session` with
   `com.AEXLAB.VAIL`.
2. **Menu and off-face:** during the game open the Meta menu for 10 s, then take the headset off for 30 s and
   put it back. Pass: the prop stays `90`. Save `adb logcat -d -s Q2I > session-log.txt`.
3. **Game end:** quit VAIL. Within about 5 s: Pass: `getprop debug.oculus.refreshRate` is back to its value in
   `before/props.txt` (usually empty) and `perf.json` has no `session`.
4. **Session report:** play a game for more than 5 minutes, quit from the Meta menu. Pass: Settings → Activity shows
   "Played X for N min: Closed normally…" with fps; Library → ⋮ → Recent sessions shows it. A close from the
   Meta menu counts as a normal close.
5. **Controllers:** with the controllers on, refresh Settings → Health details. Pass: the controller chart gets a point with
   status Active (spelling of that status not seen yet; note it).
6. **Clean launch:** open the Store panel. Then
   `adb shell grep MemAvailable /proc/meminfo` and `adb shell "dumpsys activity lru | grep -c cch"`.
   Library → Launch options → "Clean launch for every game" on → Play BONELAB. Run the two commands again
   once the game runs. Pass: Activity and "Last clean launch" show which apps were closed and the memory
   freed; the numbers agree roughly with yours. Write the number into `research/optimizations.md` section 3
   (#10). Undo: switch clean launch off; force-stopped apps open normally.
7. **Blocked by a dialog:** leave a harmless system message open (for example the Wi-Fi panel) and Play a VR
   game. Pass: after about 12 s a "hasn't started" banner; after you close the message, Try again starts the
   game. Capture `adb shell "dumpsys activity activities | grep -E 'topResumed|ResumedActivity'"`.
8. **Global game settings from Optimize:** Optimize → Game settings → All games → 90 Hz → Apply, then clear them.
   Pass: `getprop debug.oculus.refreshRate` is `90`, then back to the `before/` value.

Undo for the whole session: `getprop | grep debug.oculus` matches `before/props.txt`; `perf.json` has no
`session`. If a prop is stuck: `adb shell setprop debug.oculus.refreshRate ""` (it also resets at restart).

---

## 6. Restart and connection (20 min, needs the PIN)

1. **Wireless debugging stays off when you turn it off:** in Meta's developer settings switch wireless
   debugging off (or `adb shell settings put global adb_wifi_enabled 0` over USB). Open Q2I and refresh
   Home. Pass: `adb -d shell settings get global adb_wifi_enabled` stays `0`; Home says wireless
   debugging is off with "Turn on". Press Turn on. Pass: it becomes `1` and Q2I connects.
2. **Set up something to re-apply:** Optimize → Game settings → All games → 90 Hz → Apply; keep updates paused.
3. **Restart from Q2I:** Settings → Restart and power off → Restart. Read the confirm text (PIN, unsaved
   progress, staged update). Time how long until the headset is back.
4. Unlock with the PIN. Then, over USB if Wi-Fi ADB isn't back yet:
   - `adb shell "logcat -b events -d | grep -E 'am_proc_start.*(dev.q2i:vpn|com.oculus.updater)'"`: the
     `dev.q2i:vpn` start should come before or very soon after the updater's. Write both times into PLAN.md
     section 1.5 (this is the boot race).
   - `adb shell "dumpsys jobscheduler | grep -A40 OSUpdateCheckJobService | grep 'Last successful run'"`.
   - `adb shell getprop debug.oculus.refreshRate`: `90` (re-applied without opening Q2I).
   - VPN grep from 2.1: the pause is back.
   - Activity: "Checked after restart: everything is as Q2I left it" (from the boot check job).
   - `adb shell run-as dev.q2i cat files/state/perf.json`: no `session`.
5. **Game end with the connection down:** right after the restart (port 5555 is closed until a PC opens it),
   start VAIL with its 90 Hz setting from session 5, then over USB:
   `adb -d shell settings put global adb_wifi_enabled 0`. Quit the game. Within 1-2 minutes set it back to `1`
   (`adb -d shell settings put global adb_wifi_enabled 1`). Pass: the game's settings are put back within
   about 4 minutes (the watcher retries); Settings → Activity has no error line if it succeeded on a retry.
6. **Power off:** Settings → Restart and power off → Power off. Time it against Meta's own power off menu
   another time. Pass: the headset turns off in seconds, not minutes.

Undo: Optimize → Game settings → clear the all-games setting. If you don't want the pause, Settings → Updates
→ Allow automatic updates.

---

## 7. Overnight and 24 hours

Evening:
1. Note the battery level, unplug, put the headset away as usual.
2. Optional, measures the biggest battery lever: in Meta's Power settings set Auto sleep to 15 minutes or
   less, and in Optimize press the Auto sleep card's verify step (it records the old value). Undo later the
   same way; the old value is in `optimizations.json` (`auto_sleep`, `settingBefore`).

Next morning:
3. Settings → Health details → While put away. Pass: drain asleep near 0.3-0.5 %/h, and any wake times listed. Compare with
   Meta's own battery figure.
4. Settings → Health details → Battery: check the sign of the live current while unplugged (should read as discharging), and
   that drain per hour when idle now has a value.
5. Controller batteries: a drain while stored shows an alert if the controllers lost 10 points or more.
6. `adb shell run-as dev.q2i cat files/state/battery.csv | tail`: PERIODIC lines about every 15 minutes
   through the night.
7. `adb shell "dumpsys meminfo dev.q2i:vpn | grep TOTAL"` (target under 30 MB) and
   `adb shell pidof dev.q2i:vpn`.
8. After 24 hours with updates paused: Optimize → the pause card shows the updater's background time before and
   after. Same for automatic app updates if you left them off (is `AutoUpdateJobService` still running?).
9. Charging reminder: Settings → Health details → switch "Remind me to unplug at 80 %" on (allow the notification prompt), plug
   in above 80 %. Pass: one notification; unplugging clears it.
10. CPU cost of the sampler: `adb shell "dumpsys batterystats dev.q2i | grep -i cpu"`. Pass: under about
    10 s of CPU a day.

Not recommended overnight: leaving Update now open (an available update would download and install at the
next restart).

---

## 8. After the next system update

1. Settings → Updates → What Meta changed. Pass: lists Meta packages added, removed, switched back on or off,
   with "Q2I had turned this off" where it applies.
2. Activity after the first restart on the new version: drift lines for anything Meta switched back on.
   With "re-apply automatically" on, Q2I re-applies only if the bundled catalog matches the new version;
   otherwise it only reports.
3. Home: "Catalog verified on vNNN, you're on vMMM".
4. If updates were paused through the update: check whether `update_engine` downloaded anyway
   (Activity: "Meta downloaded a system update … while updates were paused").

---

## 9. Optional edge cases

- **Damaged state file** (debug build): `adb shell run-as dev.q2i sh -c 'echo x > files/state/overrides.json; echo x > files/state/overrides.json.bak'`.
  Reopen Q2I. Pass: Home and Settings show the damaged-file notice and changes are disabled. "Set aside
  and start fresh" renames both to `*.damaged-<time>` and changes work again.
- **Health details without the connection:** switch wireless debugging off (session 6 step 1). Pass: bridge-only
  sections say "Needs the system connection" with Reconnect; cards needing it have a disabled button.
- **A turned-off app in the Library:** turn off Browser in Optimize → Each app, then open Library. Pass: Browser is listed;
  Play asks "Turn on Browser?". Undo: turn it on.
- **Uninstall while Library is open:** uninstall the test APK from session 4. Pass: it disappears without a crash.
- **No usage access:** `adb shell cmd appops set dev.q2i GET_USAGE_STATS default`, open Q2I. Pass: one hint to
  allow it; games still start (without settings put back automatically). Undo:
  `adb shell cmd appops set dev.q2i GET_USAGE_STATS allow`.
- **No file access:** `adb shell cmd appops set dev.q2i MANAGE_EXTERNAL_STORAGE default`. Pass: Files shows one
  empty state with Allow. Undo: `... MANAGE_EXTERNAL_STORAGE allow`.
- **Doze allowlist (experimental):** Optimize → show experimental → remove ocms from the doze allowlist, then undo.
  `adb shell "cmd deviceidle whitelist | grep ocms"` before, after, after undo. Pass: gone, then back as in
  `before/doze.txt`.
- **Clear caches:** Optimize → caches card → clear. Pass: Storage shows the freed amount for 7 days. (Caches
  regrow; nothing to undo.)
- **Release build:** install a signed release build, connect, and repeat 1.1. Pass: same result, no crash.
- **Setup script warnings:** run `tools/q2i-setup` for real on a headset where one optional grant is refused.
  Pass: a `[warn]` line that says what's missing, and setup continues.
- **First run enabling wireless debugging:** only on a fresh install (uninstalling removes Q2I's state). Pass:
  the first open switches it on once; later opens don't.
- **Brightness:** whether `settings put system screen_brightness_for_vr` moves the panel brightness
  (research item, `research/optimizations.md` section 5).

---

## 10. Shell mode (40 min, needs the PIN and one VR game)

Shell mode opens Q2I after unlock and when you quit a game. It is off by default. The read-only checks below
were done on 2026-11-18 without anyone wearing the headset: with Shell mode off, `ShellStarterReceiver` is not
enabled (`cmd package query-receivers` lists only `dev.q2i/.BootReceiver`), no `ShellWatchService` runs, and
both restore scripts' dry runs print "Shell mode is already off". Everything else needs you.

First: if the relaunch spike is still installed (`adb shell pm list packages dev.q2i.spike`), uninstall it
(`adb uninstall dev.q2i.spike`). On 2026-11-18 its watcher service was still running, and it would relaunch
the spike after every game alongside Q2I.

Useful commands for this session:

```
adb shell run-as dev.q2i cat files/state/shell.json
adb shell cmd package query-receivers --components -a android.intent.action.BOOT_COMPLETED -p dev.q2i
adb shell "dumpsys activity services dev.q2i | grep ShellWatch"
adb shell "logcat -d | grep -E 'Q2I.*(Shell mode|ended; opening)'"
```

1. **Switch on:** Settings → Shell mode → "Open Q2I after restart and when you quit a game". Read the confirm
   dialog (what happens, how to get back to Horizon Home), press Switch on.
   Pass: snackbar "Shell mode is on…"; `shell.json` has `"enabled": true`; `query-receivers` lists
   `dev.q2i/.shell.ShellStarterReceiver`; the services grep shows `ShellWatchService`; a silent "Shell mode"
   notification exists; Settings → Activity has "Shell mode on: …".
2. **Quit a game started from Q2I:** Library → Play VAIL (or any VR game), play 30 s, then Meta menu → Quit.
   Pass: Horizon Home shows briefly, then Q2I's panel opens by itself; Activity "Opened Q2I after you quit VAIL
   (x.x s)"; the game's settings are put back as before (session report present, `perf.json` has no
   `session`). Write the x.x s into PLAN.md section 1.4.
3. **Quit a game started from Meta's library:** start the same game from Meta's own library, quit it.
   Pass: Q2I comes back the same way.
4. **The way out:** with Q2I in front, quit Q2I from Meta's menu (or close its panel). Pass: Horizon Home
   stays; Q2I does not come back. Then open Browser from Horizon Home and close it. Pass: Q2I does not open.
5. **Restart:** Settings → Restart and power off → Restart, unlock with the PIN, touch nothing.
   Pass: Q2I's panel opens by itself after unlock; Activity "Opened Q2I after restart (x.x s)";
   `adb shell "logcat -b events -d | grep -E 'boot_progress_enable_screen|am_proc_start.*dev.q2i'"` and the
   `MainActivity` displayed time give the unlock → Q2I time (target: Q2I usable within 1.5 s of the receiver
   running). If a "Allow USB debugging?" or other OS prompt shows after the restart, note it: launches wait
   until it is dismissed ("Launch is blocked because: a Reprojected OS dialog is currently showing" in logcat).
6. **Battery cost of the watcher (needs an evening):** with Shell mode on, note
   `adb shell "dumpsys batterystats dev.q2i | grep -iE 'cpu:|Total cpu'"`, use the headset normally for an hour
   (Home, Q2I, one game), read it again. Pass: Q2I's CPU time grows by less than about 10 s per hour of use.
   Then leave the headset unplugged overnight (session 7) and compare Settings → Health details → While put away with an earlier
   night with Shell mode off. Pass: no measurable difference (within 0.1 %/h). Memory:
   `adb shell "dumpsys meminfo dev.q2i | grep 'TOTAL PSS'"` while Shell mode is on and a game runs; write it down.
7. **Crash guard:** with Shell mode on, make Q2I's panel impossible to open:
   `adb shell pm disable dev.q2i/dev.q2i.MainActivity`. Then start a short-loading VR game from Meta's library
   and quit it, three times within two minutes. Each quit is a failed start (Activity: "Q2I couldn't open by
   itself (after you quit …)").
   Pass after the third: a notification "Shell mode is off: Q2I couldn't open 3 times in 2 minutes…";
   `query-receivers` no longer lists `ShellStarterReceiver`; no `ShellWatchService`; Horizon Home works.
   Undo: `adb shell pm enable dev.q2i/dev.q2i.MainActivity`, open Q2I: Settings shows "Shell mode turned itself
   off … Q2I couldn't open 3 times in 2 minutes". Switch Shell mode on again for the next step.
8. **Switched off from a PC:** `tools/q2i-restore.ps1 -DryRun` (or `tools/q2i-restore.sh --dry-run`).
   Pass: the plan lists `dev.q2i  shell mode: off`. Then a real run (it also restores everything else Q2I
   changed; answer `y`). Pass: `query-receivers` no longer lists `ShellStarterReceiver`; open Q2I: Settings → Activity has
   "Shell mode was switched off from a PC" and the switch in Settings is off.
9. **No usage access:** switch Shell mode on, then `adb shell cmd appops set dev.q2i GET_USAGE_STATS default`.
   Within a minute (screen on): the watcher stops (services grep empty) and Activity says usage access is off.
   Settings: the switch can still be switched off. Undo: `adb shell cmd appops set dev.q2i GET_USAGE_STATS allow`.
10. **Damaged file:** `adb shell run-as dev.q2i sh -c 'echo x > files/state/shell.json'`, restart.
    Pass: Q2I does not open by itself; `files/state/shell.json.bad` exists; `query-receivers` no longer lists
    `ShellStarterReceiver` (it found the damaged file at boot and switched itself off); Settings shows Shell mode off.
11. **Restore everything:** with Shell mode on, Settings → Restore everything. Pass: the list includes "Shell
    mode: off, Horizon Home is the home again"; afterwards the switch is off and the component disabled.

Undo for the whole session: Settings → Shell mode off (or `tools/q2i-restore`). Check:
`query-receivers` lists only `dev.q2i/.BootReceiver`, no `ShellWatchService`, restart → Horizon Home only.

## 11. Uninstall and leftovers (15 min, needs a game you don't mind reinstalling)

Before: install a small free game you can reinstall (or sideload a test APK), open it once, and put a copy of its
APK in Download (`adb push game.apk /sdcard/Download/test-copy.apk`). Note
`adb shell ls /sdcard/Android/data /sdcard/Android/obb | grep <pkg>`.

1. **Navigation:** the rail shows Home, Library, Optimize, Settings. Library has "Games & apps / Files";
   Optimize has "Clean up & speed up / Profiles / Each app"; Settings has Health details and Activity at the top,
   each with "Back to Settings". Pass: every old screen is reachable (see the map in PLAN §2).
2. **Unused list:** Optimize → Clean up & speed up → Unused games and apps. Pass: only your own games, largest
   first, each with size and "Last opened …"; no Meta app, no Q2I. "Select all unused" ticks them all; the button
   reads "Uninstall N apps · X GB".
3. **One app:** tick only the test game → Uninstall → the confirm lists it and says saves on the headset are
   deleted and cloud saves are kept → Uninstall. Pass: "Uninstalling 1 of 1…", then a result. `adb shell pm path
   <pkg>` prints nothing; `adb shell ls /sdcard/Android/data/<pkg> /sdcard/Android/obb/<pkg>` says "No such file".
   Settings → Activity has "Uninstalled <game>".
4. **Leftovers:** Pass: the result dialog lists `test-copy.apk` as "Installer copy", ticked. Press "Move 1 item ·
   X MB to Trash". Pass: the snackbar offers Undo; Library → Files → Trash shows the file; Undo puts it back in
   Download.
5. **Without Q2I's connection:** switch the connection off (session 6 step 1), uninstall another test app from
   Library → ⋮ → Uninstall…. Pass: Android's own dialog opens; Cancel keeps the app and the result says "Kept".
6. **Refusal:** Optimize → Each app → a Meta app (Browser). Pass: no Uninstall button.

Undo: reinstall the game from Meta's library.

---

## 12. PC setup for end users (20 min, needs a USB cable; run with the user present)

The dry runs of these (`-DryRun` / `--dry-run`, against the headset over Wi-Fi) are already checked. These
steps need a person at the headset and a real USB connection.

1. **Release layout:** extract a release zip (see BUILDING.md, "Release zip"), double-click
   `tools/Q2I-Setup.cmd` (Windows) or `tools/Q2I-Setup.command` (macOS). Pass: the window shows "Step 1 of 7"
   to "Step 7 of 7", installs `Q2I.apk` from the zip folder, ends with "Setup complete." and the "Now, in the
   headset" list, and stays open until a key is pressed.
2. **No adb on the computer:** on a computer without platform-tools, answer Y. Pass: `tools/platform-tools`
   appears, setup continues. Nothing is added to PATH, Program Files or the registry.
3. **Unauthorized:** revoke USB debugging authorizations in the headset's developer settings, plug in, run
   setup. Pass: "The headset is asking for your permission" with the popup text; after Allow, setup continues.
4. **Developer mode off (Windows):** switch developer mode off in the phone app, restart, plug in. Pass: "This
   computer can see the Quest, but the headset does not allow a debugging connection" with the phone app path.
   Undo: switch developer mode back on and restart.
5. **Menu:** with Q2I installed, run Q2I-Setup and choose 2. Pass: "Step 3 of 3" switches the bridge on, no
   install. Choose 4. Pass: "Nothing was changed."
6. **Restore menu:** double-click `tools/Q2I-Restore.cmd`, choose 3. Pass: the plan is listed, "Dry run
   finished; nothing was changed."

---

## 13. Web setup (30 min, needs a USB data cable and Chrome or Edge)

The page is `web/setup` (`npm run build`, then serve `web/setup/dist`; `npx vite preview` serves it on
`http://localhost:4173`, and localhost counts as secure for WebUSB). Its unit tests run `tools/q2i-restore.sh`
against a fake adb and check both plan the same commands; nothing below was done on a headset yet. Put
`Q2I.apk` (a release build) next to `index.html` in `dist`, or use "A Q2I file on this computer". Open the
"Technical log" at the bottom before starting: every command the page sends is listed there.

Before starting: quit SideQuest, Meta Quest Developer Hub and Android Studio, and run `adb kill-server`, or the
page can't claim the headset (that is check 6).

1. **Unsupported browser:** open the page in Firefox (and, if at hand, Safari or an iPhone). Pass: a red box
   "Firefox can't talk to USB devices" naming Chrome or Edge; every button is greyed out.
2. **Happy path (Windows, Chrome):** revoke USB debugging authorizations in the headset's developer settings
   first, so the browser key is new. Click "My headset is plugged in", then Connect. Pass: Chrome's device list
   shows the Quest (as "Quest 2" or a serial); after picking it, the page says "Now put on your headset…".
   Put it on: "Allow USB debugging?" shows a key fingerprint. Tick Always allow, Allow. Pass: the page shows
   "Oculus Quest 2", the build, "Q2I knows this system version", and moves to step 3.
3. **Set up:** click Set up Q2I with "The latest version". Pass: six tasks go green in order (Check, Get Q2I
   with a download bar, Install with a copy bar, permissions with one line each, Check everything, Switch on
   the wireless connection). The last one says "The headset's connection restarts for a moment…", then
   "Wireless connection is on (port 5555)" and the headset's Wi-Fi address. Step 4 "Done!" shows "Q2I is
   installed and ready." Check from the PC: `adb shell getprop service.adb.tcp.port` is `5555`;
   `adb shell appops get dev.q2i GET_USAGE_STATS` is `allow`; `adb shell dumpsys package dev.q2i | grep granted=true`
   lists WRITE_SECURE_SETTINGS, PACKAGE_USAGE_STATS, DUMP, BATTERY_STATS, POST_NOTIFICATIONS. (Run `adb
   kill-server` again afterwards, before the next check.) If "Allow USB debugging?" showed up again after the
   restart of the connection, write that down: it means the browser key wasn't remembered.
4. **Open Q2I as step 4 says:** App Library → All → Unknown Sources → Q2I. Pass: the wording on the page matches
   what the headset shows; Q2I's own "Allow USB debugging?" appears once; Q2I shows Connected.
5. **Local file and the release zip:** reload the page, Connect, choose "A Q2I file on this computer" and pick
   the release zip (not the APK). Pass: "Using Q2I-…/Q2I.apk from Q2I-<version>.zip", install succeeds
   (`pm install -r` keeps Q2I's data: its Activity log still has older entries). Then pick a random `.txt`
   renamed to `.apk`. Pass: "That file isn't Q2I". Remove `Q2I.apk` from `dist` and use "The latest version".
   Pass: "Couldn't download Q2I" with the Releases link, and the file option is selected.
6. **Device busy:** run `adb devices` on the PC (starts the adb server, which grabs the headset), then click
   Connect on a freshly loaded page. Pass: "Another program is using the headset" with SideQuest / restart /
   Task Manager adb.exe steps (Windows) and the technical cause. Run `adb kill-server`, click Connect again.
   Pass: connects.
7. **Charge-only cable:** plug in with a charge-only cable and click Connect. Pass: the device list is empty;
   closing it shows "No headset was chosen" with the data-cable, Developer Mode and (Windows) driver steps.
8. **Deny / no answer:** revoke authorizations, Connect, press Deny in the headset. Pass: after 60 s the page
   adds "Still waiting for Allow" with what to do; Cancel stops the wait and Connect works again after
   unplug/replug.
9. **Unplug mid-setup:** start Set up Q2I and pull the cable during "Install". Pass: "The headset
   disconnected" with plain steps; the page goes back to step 2; after Connect, Set up Q2I completes.
10. **Fix connection:** restart the headset (needs the PIN), plug in, More tools → Fix connection. Pass: "Wireless
    connection is on (port 5555)"; Q2I shows Connected within a few seconds.
11. **Close the network port:** with Q2I Connected, More tools → Close the network port. Pass: "Port 5555 is
    closed"; `getprop service.adb.tcp.port` is empty or 0; Q2I reconnects over wireless debugging.
12. **Undo everything, preview only:** apply the Balanced profile and block one app's notifications in Q2I
    first. More tools → Show what would be undone. Pass: the list matches `tools/q2i-restore.ps1 -DryRun` line
    for line (same packages, same commands under each line), with the same notes; "Save a copy of Q2I's
    records" downloads a JSON with the six files found. Nothing changed on the headset (`pm list packages -d`
    is the same before and after).
13. **Undo everything, run:** click "Undo N change(s)" and confirm. Pass: every line green, "Done. Q2I's changes
    are undone."; `pm list packages -d --user 0` matches the stock list; the blocked app can notify again;
    Shell mode is off. Show what would be undone again: "Nothing to undo".
14. **Undo and remove:** tick "Also remove Q2I", run. Pass: "Q2I removed"; `pm path dev.q2i` prints nothing.
    Then do check 3 again to put Q2I back.
15. **Mac and Android:** on a Mac with Chrome, repeat checks 2 and 3. On an Android phone with Chrome and a
    USB-C to USB-C cable (phone as host), repeat check 2. Pass: same as on Windows. Write down the phone model.
16. **Windows driver (only if the Quest never appears in Chrome's list on some PC with a data cable and
    Developer Mode on):** check Device Manager for the Quest's ADB interface. Install the Oculus ADB Drivers as
    the page says, replug, Connect. Pass: it appears. Write down the Windows version and what Device Manager
    showed before.

Undo for the whole session: More tools → Undo everything (or `tools/q2i-restore`), then set Q2I up again.

## 14. Saved games and the internet filter (30 min, needs a small game with a save, and Wi-Fi)

Saves (play the game once so it has a save first):

1. **Scan:** Library > Unused (or the app's Uninstall) on the game. Pass: the dialog shows "Looking for saved
   games…", then "Keep a copy of my saves · <size>" ticked. Compare with
   `adb shell "find /sdcard/Android/data/<pkg> -type f -exec stat -c '%s|%n' {} +"`: the size counts only files
   outside cache/logs/il2cpp/Unity folders and under 64 MB.
2. **Backup and uninstall:** confirm. Pass: "Backing up saves 1 of 1…", then "Uninstalled … Saves backed up
   (<size>)". `adb shell ls -R /sdcard/Q2I/Saves` shows `<label>-<pkg>-<date>/data/files/…` and `q2i-saves.json`;
   no `.q2ipart-*` folder is left.
3. **Restore:** reinstall the game, open it once until its menu shows, quit. Library > Files > Saved games >
   Restore… > "Restore and overwrite". Pass: "Saves of <game> restored"; a second entry "saves replaced by a
   restore" appears; the game starts with the old progress. Undo in the snackbar brings the newer save back.
   Check `adb shell ls -ln /sdcard/Android/data/<pkg>/files` that the restored files are readable by the game
   (the game loads them; owner/group like the files the game made itself).
4. **Restore before first run:** uninstall, reinstall, don't open the game, Restore. Pass: "hasn't made its folder
   yet", with "Open game"; nothing written to `Android/data/<pkg>`.
5. **Low space:** only if easy to arrange. Pass: "Saves weren't fully backed up … Not enough free space";
   "Keep the apps" uninstalls nothing.

Internet filter (Settings > Internet):

6. **Before:** `adb shell settings get global private_dns_mode` and `private_dns_specifier`: both `null`.
7. **Block ads and trackers:** tap it. Pass within ~10 s: "Block ads and trackers is on"; the settings read
   `hostname` / `dns.adguard-dns.com`; `/sdcard/Android/data/dev.q2i/files/state/dns.json` has
   `"original":{}`. Store, login (sign out of nothing; just open the Store and a friend list), a multiplayer
   lobby and Air Link still work. Write down anything that stops working.
8. **Family filter** and **Custom** (`dns.adguard-dns.com` typed as `tls://DNS.AdGuard-DNS.com`): same checks.
9. **Automatic switch back:** Custom `dns.invalid-server-q2i.com`. Pass: "couldn't reach Meta's servers, so Q2I
   switched it back"; the settings are what they were before.
10. **Off / Undo everything / PC script:** each one puts both settings back to `null` (`settings get` prints
   `null`), and dns.json no longer has `original`. For the PC script: switch a filter on, run
   `tools/q2i-restore.ps1 -DryRun`, then for real. Pass: it lists "Private DNS: back to automatic (not set)".

## 15. Setup in the headset and Home (20 min, needs Wi-Fi and a fresh Q2I install)

Setup without a computer (Settings > Connection > Set up in the headset, or the intro's Check access). Start from a
clean state: uninstall Q2I, then in Developer options tap **Wireless debugging > Paired devices** and forget "Q2I"
if it is listed, and switch Wireless debugging off. Install the debug APK (`adb install`, then unplug; don't run
the setup script).

1. **Home first:** open Q2I and skip the intro. Pass: the app opens on **Home**, with a "Q2I isn't set up yet"
   banner and a **Set up in the headset** button.
2. **Live checks:** open the setup. Pass: step 1 (Wi-Fi) is ticked. "Open About" opens Android's About page in a
   window next to Q2I (write down whether it opens beside Q2I or on top of it). Tap Build number 7 times: within
   ~1 s step 2 ticks in Q2I without pressing anything.
3. **Wireless debugging:** "Open Developer options". Pass: the list opens at or near Wireless debugging. Switch it
   on; accept "Always allow on this network". Step 3 ticks.
4. **Wrong code:** open "Pair device with pairing code", type a wrong code in Q2I, Connect. Pass within ~20 s:
   "That code didn't work…"; Q2I doesn't crash.
5. **Closed window:** close the code window, type any 6 digits, Connect. Pass within ~10 s: "Q2I can't see the
   pairing window…".
6. **Pair:** open the code window again, type the right code. Pass: "Connecting…", then step 5 lists the
   permissions with ticks (at least the first two: reconnect after a restart, usage access). The code window
   closes by itself or shows "Q2I" under Paired devices. Done returns to where the setup was opened; Home no longer shows the setup banner. Back (controller) also returns there instead of closing Q2I.
   `adb shell dumpsys package dev.q2i | grep WRITE_SECURE_SETTINGS` shows `granted=true`.
7. **Restart:** restart the headset, unlock, wait a minute, open Q2I. Pass: Connected, without any prompt.
8. **Home tiles:** Pass: battery (level, time left or "Full in", drain, temperature, health, cycles), controllers
   (L/R %), storage (free of total with a bar, games/apps and media sizes), memory (free of total, Meta apps
   running), heat (front of the headset, processor/graphics), Wi-Fi (signal word, band, dBm, link speed, drops),
   play time (today, week, 2 weeks, most played) and system (Horizon OS version, updates, patch, uptime,
   connection) all show values, and each tile opens its details page (Health, Optimize, Play time, Settings).
   With the connection off, tiles that need it say "Needs Q2I's connection" instead of a wrong number.

## Results, 2026-11-18 evening (v210, headset off-face, driven over adb)

- **Game presets:** Smooth on SUPERHOT VR Demo set `refreshRate=90`, `foveation.level=2`, `foveation.dynamic=1`; the
  runtime reported `TargetRefreshRate : 90` and the session report "90 fps on average (target 90)". Props were cleared
  when the game closed. Default sets nothing. Tune all preview listed 28 games (cancelled).
- **Play time:** works; the Store was counted as a game, now left out with Meta's utility apps.
- **Internet filter:** Block ads set `private_dns_mode=hostname`, `dns.adguard-dns.com`; Meta hosts resolved,
  doubleclick.net went to 127.0.0.1. Off deleted both settings (back to null). Family filter checked by hand: same.
- **Meta Power Saving:** not `low_power`. `dumpsys DumpsysProxy VrRuntime` shows `batterySaverModeEnabled 1/0`
  (verified both ways). Meta's Power page opens with action `com.oculus.action.SETTINGS` and extra `uri=/power`.
- **Keep awake:** `prox_close` / `automation_disable` verified. A store-like session (`pm install-create -i
  com.oculus.ocms`) showed the downloads card; keep-awake started and ended by itself about 2 minutes after the session
  was abandoned. A staged updater session from August 2025 had been mistaken for a download; fixed.
- **Bluetooth off:** `cmd bluetooth_manager disable` leaves both Touch controllers connected (own link).
- **Recording quality:** Sharp sets width/height/bitrate (read back). Recordings can't be started over adb
  (`horizonos.appactions.START_RECORDING` needs a result messenger), so the clip check needs the user.
  A real recording made by hand with Sharp set (4.5 s, `/sdcard/Oculus/VideoShots/com.oculus.vrshell-...mp4`) is
  1920x1080 at about 30 fps (133 video frames), so the capture props take effect without a restart.
- **Saved games:** the backup listing (`find ... -exec stat -c '%s|%n' {} +`) and free-space read (`stat -f`) work on
  v210. A file the shell writes into `Android/data/<pkg>` gets the game's own uid (10007:1015 for SUPERHOT, same as
  its files), so restored saves stay readable by the game. Full uninstall-and-restore not run (needs an app to remove).
- **PC restore dry-run:** reads dns.json and power.json, plans only expected steps.
- **Open:** a real Store download; Wi-Fi off while asleep (drops adb over Wi-Fi, test over USB).
