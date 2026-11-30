# Q2I — Plan

Q2I is a Meta Quest 2 app that replaces the Horizon experience with a fast, clean shell. Every Meta feature (Store, social, Horizon Worlds, Link, Browser, TV) stays available, but nothing is forced on the user. Target: public release via SideQuest and GitHub.

Status as of 2026-11-18: the 2D control panel (`app/`, Android Compose) and the system layer (`core/`) are built and run on the headset. Shell mode is built with the 2D panel as its target (off by default); its immersive VR view (Godot) is not started. Checks that still need someone wearing the headset are collected in [docs/device-test-plan.md](docs/device-test-plan.md).

## 1. Verified device constraints (Quest 2, Horizon OS on Android 14 / SDK 34)

Tested on a retail Quest 2 on 2026-11-17 and 2026-11-18 (Horizon OS v210, build `UP1A.231005.007.A1`, during the 11-18 checks). Every change was reverted afterwards.

### 1.1 System access

| Capability | Result | Consequence |
|---|---|---|
| `pm disable-user` from the ADB shell | Works on most Meta packages (Horizon Worlds, Explore, Store, Social, Assistant, promotions, metrics, ad ID) | Debloat is feasible and reversible |
| Disabling `com.oculus.vrshell` | **Allowed. That is dangerous** | Hard-coded protected list is required |
| Disabling `com.oculus.updater` | Blocked (protected package) | Update control uses a VPN that only applies to the updater (section 3.4) |
| `setprop debug.oculus.*`, `settings put` | Works from the shell; properties reset on reboot | Performance profiles are feasible; they must be re-applied after boot |
| Third-party HOME app | **Blocked.** Meta filters third-party HOME activities; the HOME role is locked to `com.oculus.systemux` | Q2I cannot replace Horizon Home; it runs on top of it (section 3.1) |
| Device owner (`dpm set-device-owner`) | **Refused:** "there are already some accounts on the device" (tested 2026-11-18) | Update control uses a per-app VPN (section 3.4) |
| Deep sleep (`am set-standby-bucket <pkg> restricted` + `RUN_ANY_IN_BACKGROUND ignore`) | Works from the shell; fully reversible (tested 2026-11-18, `com.oculus.explore` bucket 40 → 45 → 40) | A softer option than disabling: the app still opens on demand but can't run in the background |
| Root | Not available on retail Quest 2 | No changes to the boot logo, Meta menu, Guardian or the compositor |
| `svc power reboot` / `svc power shutdown` | Both listed in `svc power` usage on v210 (read-only check; not run yet) | Restart and Power off buttons (section 3.12) |
| Do not disturb | `settings get global zen_mode` readable; `cmd notification set_dnd` exists (not run yet) | Quiet mode (section 3.12); whether Meta's VR pop-ups respect it is unverified |
| Meta settings pages | All six shortcut actions resolve on v210 (`cmd package resolve-activity`), including `com.oculus.action.BLUETOOTH_SETTINGS` | Settings shortcuts (section 3.12) |

### 1.2 Bridge (shell access on the headset)

| Capability | Result | Consequence |
|---|---|---|
| Wireless debugging (Android 11+ pairing) | Setting `adb_wifi_enabled=1` opens an "Allow wireless debugging on this network?" prompt. Until the user accepts, the setting flips back to 0. `persist.adb.tcp.port` can't be set | After the user accepted "always allow on this network", `adb_wifi_enabled=1` stuck and adbd opened a TLS port (advertised over mDNS as `_adb-tls-connect._tcp`). That port accepts any already-authorized key without a pairing code. **Reboot test passed (2026-11-18):** a boot receiver with `WRITE_SECURE_SETTINGS` set `adb_wifi_enabled=1` at about 37 s of uptime, no prompt appeared, and an ADB client connected over TLS at about 45 s. The first acceptance did not survive a reboot. The second did, once the user had approved the network again. **No PC needed after the first setup** |
| ADB over TCP after `adb tcpip 5555` | adbd listens on all interfaces, including localhost, until the next reboot | Fallback transport for the bridge (section 3.2) |
| libadb-android 3.1.1 end of stream | Unreliable: a command's close can arrive while output is still queued, which hangs the read or cuts output short (70 000 bytes came back as 16 384). Reproduced on both TLS and TCP | The bridge never relies on the library's close handling: it ends each command with a random marker and its exit code (section 3.2) |
| Large command output through the bridge | After the fix: 7 KB, 288 KB and 3 MB outputs read completely on both transports, 3 rounds each (3 MB in 95-140 ms) | `dumpsys batterystats` and file listings are practical |

### 1.3 What the app can read without the bridge (dev-grants from setup)

| Capability | Result | Consequence |
|---|---|---|
| Usage access (`GET_USAGE_STATS` app-op) | An app granted it can read app-switch events, screen on/off events and usage stats (tested 2026-11-18) | Watcher, session watcher, "you never use this app" insights, sleep guard |
| `DUMP` + `BATTERY_STATS` granted with `pm grant` | Partly useful. In-app `dumpsys` works for `thermalservice`, `OVRRemoteService` (controllers), `deviceidle`, `wifi` (event list in about 0.5 s) and `activity exit-info`. `dumpsys activity lru` also needs `pm grant … PACKAGE_USAGE_STATS` (the app-op alone isn't enough). `vrpowermanager` and `diskstats` are hidden from apps ("Can't find service"), and `batterystats -c` needs `INTERACT_ACROSS_USERS` | These three use the bridge; the rest work read-only |
| `ActivityManager.getHistoricalProcessExitReasons` for other apps | Works in-app with `DUMP` granted | Session reports explain why a game closed without the bridge |
| `logcat` as the app uid | No `READ_LOGS`; `logcat -d` as the app hung instead of failing | Frame-rate lines (VrApi) need the bridge |
| VrApi lines in the main log | The buffer is 256 KiB and holds only about 9 minutes of VrApi lines | Session reports read the log every 4 minutes during a game |
| `dumpsys vrpowermanager` event log | A ring of about 200 entries covering about 2.5 hours | Useless overnight; the sleep guard uses UsageStats screen events instead |
| JobScheduler | A 15-minute periodic job (5-minute flex, persisted) ran on schedule; the first periodic run came about 13 minutes after scheduling | Battery history sampling without a running service |

### 1.4 Boot, shell and launcher behaviour

| Capability | Result | Consequence |
|---|---|---|
| Boot auto-start | A `BOOT_COMPLETED` receiver ran at about 37 s of uptime (after the PIN unlock) and launched the app (tested 2026-11-18) | Shell mode auto-start works |
| Watcher relaunch after an immersive app exits | Works: Horizon Home resumed, and the spike was back in front about 0.5 s later (tested 2026-11-18). The spike's `SYSTEM_ALERT_WINDOW` app-op was never granted (`appops get dev.q2i.spike SYSTEM_ALERT_WINDOW` → `default`, with a rejected check), so the background start worked without it | Shell mode is viable; a short flash of Home is unavoidable. Q2I still falls back to the bridge (`am start`) when a start doesn't show within 3 s |
| Which receivers are enabled | `cmd package query-receivers --components -a android.intent.action.BOOT_COMPLETED -p dev.q2i` lists only enabled receivers (read-only, 2026-11-18) | The restore script uses it to see whether Shell mode is on |
| Horizon Home while a 2D app is open | `vrshell` HomeActivity stays resumed next to 2D panel apps | The watcher only needs to act when an immersive app exits |
| VR app launch while an OS dialog is open | Blocked ("a Reprojected OS dialog is currently showing") | The launcher shows a "hasn't started" banner instead of silently failing |
| Screenshots while off-face | `screencap` is black when nobody wears the headset; controller input can't be injected | UI checks without the user are limited to `uiautomator dump` |
| App start time | Release build (R8, 5.5 MB): cold start 193-233 ms, 148-157 ms after the baseline-profile compile. Debug build (40 MB): about 1.3 s | Use release builds for everyday use |

### 1.5 Updates

| Capability | Result | Consequence |
|---|---|---|
| How updates arrive (read-only, 2026-11-18) | `com.oculus.updater` (uid 10027, the only package on that uid) runs its check job every 4 h and about 15 s after boot. If it finds an update, `update_engine` (root) downloads it in the background into the inactive slot: uid 1061 received 216 MB on 11-17 and 1.1 GB on 11-07. The next restart installs it (boot reason `reboot,ota`). No setting, property or Meta key switches updates off | Q2I keeps the updater itself offline; a download that already started still installs at the next restart, and Q2I shows it |
| Download bytes | `dumpsys netstats --full --uid 1061` gives the bytes received since a given time (matched the real dump: 216 813 013 bytes) | "Meta downloaded an update anyway" notice |
| Host-name blocking | OS updates, the Store, login, social and casting share `graph.oculus.com` and Meta's CDNs (`*.oculuscdn.com`, `*.fbcdn.net`) | A DNS blocklist cannot stop OS updates alone; it would break the Store and login |
| Meta's automatic app updates | `com.oculus.ocms` has three components for them (`.updates.auto.AutoUpdateJobService`, `.AutoUpdateWhenChargingJobService`, `.AutoUpdateOnScreenOffAlarmReceiver`), all in their default state on v210. `dumpsys package` on Android 14 prints column-0 `overlay paths:` lines inside the user block | The parser skips those lines |
| Support timeline | Meta announced on 2026-11-02 that v2.13 (Jan-Mar 2027) is the last feature update for Quest 2, with quarterly security fixes until December 2027 | Final-update planner (section 3.4) |

## 2. What the user experiences

1. **One-time setup on a PC.** Plug in the headset and run `q2i-setup` (Windows/macOS/Linux). It installs Q2I, grants its permissions, and runs a health check. The PC is not needed after that.
2. **First launch.** Q2I shows a four-step introduction (built):
   - What Q2I does.
   - Check access: connection, usage access and catalog, with "Continue read-only".
   - Choose a debloat profile: Minimal, Balanced, Stock or Decide later, with a live preview where each line can be unticked.
   - Confirm, including "Pause system updates (recommended)", on by default. "Skip, change nothing" is always possible.
3. **Shell mode on (off by default; Settings → Shell mode).** After boot and unlock, Q2I opens automatically. Quitting a game returns you to Q2I, not to Horizon Home. Turning Shell mode off returns the headset to normal. Today Q2I opens as its 2D panel; its own VR environment is planned.
4. **Inside Q2I (the 2D panel today):**
   - Library: every app, including sideloaded ones, with search, favourites and sorting. No store rows, ads or Horizon promotions.
   - One-tap launch. Q2I applies that game's performance profile and can close background apps first.
   - Four tabs (since 2026-11-18; before that eight):
     - **Home:** what Q2I did (one sentence), key numbers (profile, battery, free storage, Meta apps running), up to four suggestions each with its own button ("Show all"), recent changes with Undo.
     - **Library:** "Games & apps" (the library) and "Files" (the file manager; the "Q2I Files" launcher entry opens it). An app's ⋮ dialog can uninstall your own apps.
     - **Optimize:** "Clean up & speed up" (unused games and apps as a multi-select uninstall list, then every measured optimization card), "Profiles", "Each app" (per-app control, notifications, uninstall).
     - **Settings:** links to **Health details** (battery, history, heat, memory, Wi-Fi, background work, storage) and **Activity** (the log, export), then Updates, Headset (power, quiet mode), Shell mode, Q2I's connection, what Q2I does by itself, Undo everything, Meta settings shortcuts, About.
   - Everything shown can be acted on where it is shown: unused apps uninstall from Home or Optimize, background drainers sleep from Home, Health details or Optimize, large temporary files clear from Health details.
   - Uninstall: only games and apps the user installed (never Meta's, protected, catalog-listed, system or Q2I; enforced in `core` `UninstallPolicy`). With Q2I's connection: `pm uninstall` one by one (never `-k`) with "Uninstalling 3 of 7…", then Android/data and Android/obb of that exact app are removed if the OS left them. Without it: Android's dialog per app. Then a leftovers step: installer copies (matched by the package the APK declares), OBB copies, that game's mod folders (ticked), folders named after the app (ticked only when empty) and its captures (never ticked) go to Q2I's Trash (7 days, Undo).
   - An "Update now" button: lifts the update pause, lets the OS update, then pauses again.
   - "Undo everything Q2I did" (Restore everything): returns every package and setting to how it was before Q2I.

## 3. Components

### 3.1 Shell mode ("runs like an OS") — built with the 2D panel as the target (device checks open); VR view planned
- Settings → Shell mode switch, off by default, with a confirm dialog and "How to get back to Horizon Home". Needs usage access to switch on; switching off always works.
- On/off lives in two places that must agree: `shell.json` (`enabled`) and the component `dev.q2i.shell.ShellStarterReceiver` (disabled in the manifest, enabled only while Shell mode is on). The PC restore script switches Shell mode off with one `pm disable` of that component; Q2I then writes `enabled=false` and logs "Shell mode was switched off from a PC". Every disagreement resolves to off.
- `ShellStarterReceiver` (`BOOT_COMPLETED`) opens Q2I after unlock and starts the watcher; on `MY_PACKAGE_REPLACED` it only restarts the watcher. `BootReceiver` is unchanged and runs in parallel.
- `ShellWatchService` (foreground, `specialUse`, minimal notification, sticky) reads app-switch events (UsageStats, shared reader `launch/UsageEvents.kt`). When Horizon Home resumes right after an immersive app other than Q2I (`ShellWatch` in core), it opens Q2I. Not after Q2I itself (quitting Q2I is the way out to Home), not after 2D apps, not for Meta's overlay, lock screen or Guardian, not when the user went on to another app in the same moment, and never for events older than 10 s.
- Battery: no wake lock, no alarm. Events are read at the "Shell mode return speed" from Settings: Balanced (default) every 1 s while a game is in front and every 3 s otherwise, Fast 0.5 s / 2 s, Battery saver 3 s / 5 s; not at all while the screen is off (the loop waits for the screen-on broadcast). Each read is one binder call. Measuring it is in the device test plan (section 10).
- Opening: `MainActivity` with `REORDER_TO_FRONT` and the start id; if it doesn't report ready within 3 s, the bridge runs `am start -n dev.q2i/dev.q2i.MainActivity --activity-reorder-to-front --el shell_start <id>`.
- Crash guard (`ShellGuard` in core): each start is written as pending before it happens; ready when `MainActivity` resumes with the id; failed after 15 s, or when Q2I's process crashed or froze after the start (`getHistoricalProcessExitReasons`). 3 failures within 2 minutes switch Shell mode off, disable the component, post one notification and show the reason in Settings. Two automatic starts are at least 3 s apart.
- Horizon Home stays installed underneath as the system fallback. It is never disabled; Q2I never touches `com.oculus.vrshell`, `com.oculus.systemux` or the HOME role.
- Planned: Q2I's own immersive VR view (Godot 4 OpenXR, its own process), replacing the panel as the target once its feasibility checks pass.
- Limits we cannot change:
  - The Meta button still opens Meta's menu.
  - The boot logo, the lock screen, Guardian and system prompts stay Meta's.
  - Horizon Home briefly appears before Q2I opens.
- Reused: the game session watcher's event reader and query windows (section 3.5) and the relaunch spike in `spikes/home-test`.

### 3.2 Privileged bridge (shell access on the headset) — built
- `app/.../bridge/Bridge.kt` with an embedded ADB client (libadb-android 3.1.1) and Q2I's own key in `files/adb/`.
- **Transport order: TLS first.** Q2I finds wireless debugging's TLS port over mDNS (`_adb-tls-connect._tcp`) and connects with its key. The key is already authorized, so no pairing code is needed. This needs the user to have accepted "always allow wireless debugging on this network" once; on a new Wi-Fi network the prompt appears again. Fallback: plain ADB to `127.0.0.1:5555`, open after a PC ran `adb tcpip 5555`, until the next reboot. The first connection there shows a one-time "Allow USB debugging?" prompt for Q2I's key.
- **When Q2I may switch wireless debugging on** (`adb_wifi_enabled=1`, using `WRITE_SECURE_SETTINGS` from setup): only at boot when "Reconnect automatically after restart" is on, on an explicit Reconnect / Turn on, and on the very first app open before any successful connection. Opening Q2I or refreshing never switches it on. If the user switched it off, Overview and Settings say so and offer "Turn on".
- **Wireless debugging "Only when needed"** (Settings, default; the other choice is "Always on"): Q2I switches it off again 2 minutes after its last use of the connection (a one-off job, `WirelessKeeper`), and switches it back on by itself when it needs the connection. It is "in use" while a Q2I screen is visible, while a game session that needs its settings put back runs, and while a command or connect is in flight. Rules (`WirelessPolicy` in core, unit-tested): only what Q2I switched on itself is ever switched off, and only what Q2I switched off is switched back on without asking; any change by the user or a PC, and every restart, ends that. Never while another ADB client (a PC over Wi-Fi or port 5555) is connected: adbd's established sockets in `/proc/net/tcp*` are checked first, and an unreadable list counts as "connected". While it is off, a PC can't connect over Wi-Fi until Q2I is opened (which switches it back on) or, over USB, `q2i-setup -ReconnectOnly` / `--reconnect-only` opens port 5555.

- **Command protocol:** each command runs as `( cmd ) 2>&1; echo <random marker>$?`, and output is read until the marker line, so a command's exit code is exact and the library's end-of-stream bug (section 1.2) never matters. Default timeout 30 s; after a timeout a 3 s probe decides whether the connection is dead. A dropped connection reconnects on the next command (at most once per 10 s, 20 s budget). Output is capped at 32 MB. Commands are logged, output never.
- If the key files are damaged, Q2I never replaces them silently: it says "run q2i-restore -Uninstall, then q2i-setup".
- **Setup without a PC (2026-11-30, device check open: test plan session 15):** "Set up in the headset" (`SelfSetupScreen` / `SelfSetupViewModel`) walks through Wi-Fi, developer options (Build number x7), Wireless debugging and "Pair device with pairing code", reading `development_settings_enabled` and `adb_wifi_enabled` once a second so each step ticks by itself. `Bridge.pair(code)` finds the pairing port over mDNS (`_adb-tls-pairing._tcp`, 10 s), pairs Q2I's key with libadb's `pair(host, port, code)` (the mDNS address first, then loopback), then connects over TLS as usual. Then it runs the same grants as `tools/q2i-setup.sh` (WRITE_SECURE_SETTINGS and usage access required, the rest optional) and lists each result. Without WRITE_SECURE_SETTINGS nothing can switch wireless debugging on at boot, so that grant is what makes the PC-free setup survive restarts. It does not open port 5555 (`tcpip`), so the loopback-only features (sleep guard Wi-Fi off) still need the PC setup after each restart, as before. Home shows a "set up" banner until the first connection.
- Fallback when no transport works (new network, prompt dismissed): "Set up in the headset" again, or `q2i-setup --reconnect-only` from a PC.
- Without the bridge, Q2I still works read-only: disabled packages and deep-sleep buckets survive reboots. Only `debug.oculus.*` performance properties are lost, and every screen shows one plain notice with Reconnect.
- Verified 2026-11-18: after a reboot the TLS route reconnected with no PC and no prompt. Over the TLS link, `tcpip:5555` can be re-enabled as well.

### 3.3 Debloat engine — built
- A package catalog (JSON, versioned by OS build; format in `catalog/SCHEMA.md`). For each package: category, a plain description, what stops working when it is disabled, a risk level, a `protected` flag, the allowed actions and what each profile does.
- **Profiles:**
  - **Minimal:** everything optional is off. Store, social, Horizon Worlds, Explore, promotions, telemetry, assistant and ads are disabled.
  - **Balanced:** promotions, Explore, Horizon Worlds, telemetry and ads are off. Store, social, browser and TV stay on.
  - **Stock:** nothing is changed.
  - **Custom profiles:** start from Minimal or Balanced and set each app to As base / Keep on / Deep sleep / Turn off. They can be renamed and deleted (`profiles.json`).
- **Per-app overrides** always win over profiles: Follow profile (default), Keep on, Deep sleep, Turn off (`overrides.json`). A manual toggle is recorded as an override. Protection and the catalog's allowed actions still win over an override. Overrides are kept by Restore everything (they are preferences).
- **Plans:** every profile apply is a dry-run plan first; each line can be unticked; applying always asks for confirmation and lists risky lines first. Progress shows "Applying 7 of 23…". Each step re-reads overrides and skips a step the user contradicted since the preview ("Skipped: you changed this app since the preview").
- **Checked results:** after each disable/enable Q2I reads the headset's actual state (`pm`'s "new state:" line or `pm list packages -d`). A half-done change stays recorded so it can be undone; a change the headset ignored is not recorded. DISABLE and SLEEP are recorded in `applied.json` before the shell command runs.
- **Snapshot:** before the first change, Q2I records each package's original state (enabled, standby bucket, background mode) in `snapshot.json`. Existing entries always win, and a package Q2I already changed is never recorded as "original". Package states are read in batches (one bucket call plus one `appops get` per 40 packages).
- **Protected list,** which can never be disabled or put to sleep: `vrshell`, `systemux`, `systemdriver`, `guardian*`, `vrruntimeservice`, the input, tracking and permission services, plus anything the catalog marks `protected`. Packages missing from the catalog are protected, except user-installed apps (not system apps), which may be put into deep sleep only. Restore re-checks protection: a protected package is never restored into a disabled, restricted or `ignore` state.
- **Drift:** if Meta re-enabled or woke something Q2I had changed, Q2I reports it. It re-applies automatically only when "re-apply automatically" is on and the catalog was verified on this exact Horizon OS version; Keep-on overrides are never re-applied. The drift card offers "Re-apply" and "Keep it on".
- One engine-wide lock covers apply, re-apply, restore, snapshot and drift, so they never interleave.

### 3.4 Update control — built (device checks open)
- **Route A (ruled out 2026-11-18):** Q2I as device owner applying Android's `SystemUpdatePolicy`. Device owner is refused while accounts exist.
- **Route B (built): a local VPN that only applies to `com.oculus.updater`.** `UpdatePauseService` (process `:vpn`) lists the updater as its only app (`addAllowedApplication`), so no other app, the Store, login, casting or Air Link goes through it. Every packet the updater sends is answered at once with a failure (`Blackhole.kt`): lookups get "no such name", connections get a reset; everything else is dropped. Q2I refuses to start when the updater shares its uid with other apps (only its own app uid of 10000 or more qualifies). If Q2I stops, Android removes the VPN and updates are allowed again (fail-open; no always-on or lockdown mode). The service writes its counters to `update-pause-status.json` every 10 s.
- **Starts before unlock:** `UpdatePauseStarter` (direct-boot aware, `LOCKED_BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`) reads `updates.json` from device-protected storage and starts the VPN if the pause should be on. The boot race (how many seconds the updater has before the VPN is up) is still to be measured (device test plan, session 4).
- **Paused by default:** onboarding offers "Pause system updates (recommended)", switched on; existing installs get one question on Overview. Pausing asks for Android's VPN consent (setup can pre-grant `ACTIVATE_VPN`).
- **Update now:** opens a 24-hour window, asks the updater to check at once (with the bridge: `cmd jobscheduler run -f com.oculus.updater 1`), records Meta's package list, and opens Meta's Software update page. Q2I pauses again when the build fingerprint changed after a restart, or after 24 hours, and says why in Activity. The re-pause is checked at boot (also before unlock), by the 15-minute job, and by a one-off job scheduled for the end of the window.
- **Final-update planner** (Settings > Updates): a timeline of Meta's support dates (`SupportTimeline`) and a three-way plan stored in `updates.json`:
  - **Stay on this version:** keep the pause; reminder every 90 days (Meta's quarterly security fixes).
  - **Update when Q2I supports it:** the window opens only when this Q2I bundles a catalog for a newer Horizon OS version than the installed one, and stays open until the build changes. Q2I can't know the target before the download, so a skipped version may arrive; the screen says so.
  - **Always allow:** no pause.
- **What Meta changed:** Q2I keeps the list of installed and disabled packages for the current build (`update-history.json`). After a build change it shows Meta packages added, removed, switched back on or switched off, with "Q2I had turned this off" notes.
- **Reminder:** after 30 days paused (90 with "Stay"), Overview reminds the user that updates include security fixes (Update now, or remind again later). The security patch date is always shown in Settings > Updates.
- **Known gap:** a download that started before the pause, or in the seconds after a restart before the VPN is up, still installs at the next restart (`update_engine` runs as root, outside any VPN). Q2I reads uid 1061's download bytes after boot and tells the user plainly; it can't cancel it.
- **App auto-updates:** with the bridge, Q2I disables exactly the three ocms components (section 1.5) and records their original state in `updates.json`; undo runs `pm default-state` (or `pm enable`). The installer itself stays enabled, so the Store still installs and updates apps on request. Q2I re-applies them at boot if Meta switched them back on (when re-apply is on). Without the bridge, a guided card asks the user to switch it off in Meta's settings.
- **Measured:** both are optimization records (`pause_os_updates`, `auto_update_apps`) with a baseline; Health shows the updater's background time and the number of automatic update runs before and after.
- **Later option ("strict mode"):** a DNS-only VPN for all apps that refuses lookups by owner uid (including root), only if the boot race shows that the window leaks in practice.

### 3.5 Library / launcher — built
- The first tab and the default. Indexes every launchable app (Oculus VR, launcher and info activities, exported only), including VR, 2D and sideloaded apps; kind (VR / panel) and source (store / Meta / sideloaded) are detected per app. Meta setup, environment and system panels are hidden (catalog categories `setup`, `environment`, `system` plus a short list); non-Meta apps are always listed.
- Covers: custom cover → store banner → the app's `vr_splash.png` → icon. Users can set custom covers.
- Search (fuzzy, "bs" finds Beat Saber), filters with counts, sort by name / last played / size, favourites, hide, "Continue playing" (Meta panels left out) and Favourites rows.
- Labels and kinds are cached on disk (`cacheDir/library/library-cache.json`); a cold load takes about 230 ms instead of 500 ms.
- **Launch path (`GameLauncher`, one lock):** put back any earlier game's settings → start the session watcher (VR games, needs usage access) → optional clean launch → the game's performance profile → quiet mode → start the game.
- **Session watcher (`GameSessionService`):** a foreground service that polls UsageStats every second. States: waiting, blocked (a system dialog stops the game after 12 s: banner with Try again), running, leaving, over; gives up after 120 s. When the game ends, it puts the global settings back and retries with backoff for about 4 minutes if the bridge is down. A newer launch always wins over an older session.
- **Clean launch:** `am force-stop` of optional Meta apps the catalog allows, `am kill-all` for idle cached apps, and third-party apps the user picked. A NEVER list and the catalog's protection always apply. Q2I reads free memory before and after and shows the result.

### 3.6 Performance profiles — built
- Global and per-game settings: refresh rate (72/80/90/120), CPU/GPU level, eye-texture size and foveation, all set through `debug.oculus.*` properties. Only known properties and allowed values reach `setprop`.
- Global settings are re-applied at boot through the bridge. Game settings are applied just before the game starts and put back when it ends; the props in use are recorded in `perf.json` (`session`) before the first `setprop`, so a killed Q2I can still put them back.
- Optional "clean launch" (section 3.5).
- Not built yet: bundled presets for common games, and settings for games started from Meta's own library.

#### 3.6.1 Game presets and "Tune all my games" — built
- `GamePreset` (core `GamePresets.kt`): Default (no game settings), Balanced (dynamic foveation only), Smooth (90 Hz, foveation 2, dynamic), Sharp (1.2x eye texture, foveation 2, dynamic), Long battery (72 Hz, CPU 2 / GPU 2, foveation 3, dynamic), Custom (the detailed controls, unchanged). Values stay within stock limits: CPU/GPU 0-4, foveation 0-3, eye texture at most 1.2x.
- Stored as plain values in `perf.json` `games` (no new field per game): older versions, the launch path and the restore scripts see a normal profile. The preset is recognised again from the values; anything else is Custom.
- The game's sheet in the Library and the "One game" settings tab show the presets with one sentence on the trade-off; a tap saves at once (Undo in the message). Cards show a small badge with the preset.
- "Tune all my games" (Library header): a starting rule (Balanced, Prefer smooth, Prefer battery), then a preview of every VR game that is not Meta's own, each line adjustable; games with custom values keep them unless changed. Apply writes `perf.json` `games` and `tuneUndo` (previous and new profile per changed game). Undo (message action or "Undo last tune-up") restores the previous profiles, except games changed by hand since. No device change is involved (props are only set at game start), so "Undo everything" and the restore scripts are unaffected.

### 3.7 Works while closed
Q2I does not need to stay open. Once a change is applied it stays in effect:

| Change | How it persists |
|---|---|
| Disabled packages, deep sleep | Stored by Android's package manager and standby buckets. Survives closing Q2I and rebooting. |
| Update pause | The VPN service (process `:vpn`) keeps the updater offline; it starts before unlock after a restart. If Q2I stops, updates are allowed again. The disabled app auto-update components are stored by the package manager. When nothing is paused, the `:vpn` process ends itself about 2 s after its boot/update check (it used to stay cached, about 40 MB), and Q2I never starts it just to stop nothing. |
| Performance defaults (`debug.oculus.*`) | Reset on reboot. `BootReceiver` reconnects and re-applies them within a 40 s budget without opening the UI. |
| Per-game profiles | `GameSessionService` (foreground, minimal notification) puts the settings back when the game ends, independently of the UI. |
| Battery and controller history | `SampleJobService` every 15 minutes by default (30, 60 or off in Settings; off means no standby report; with history off it runs hourly only for the controller check, or not at all) plus a receiver for level and plug changes. |

| Shell mode | `ShellStarterReceiver` after a restart, `ShellWatchService` (foreground, minimal notification) while Shell mode is on. |

- The UI is only needed to change settings.
- After boot, `BootCheckJobService` runs the slower checks: drift, Meta's app-update components, and "downloaded while paused". If Meta re-enabled anything Q2I had disabled (for example after an OTA), Q2I reports it, and re-applies it when allowed (section 3.3).

### 3.8 File manager (based on KFM) — essentials built
A built-in file manager modelled on KFM, the user's existing file manager for mobile and PC. Built (essentials): a Files tab (also its own launcher entry, "Q2I Files") with places, breadcrumb, list/grid, type filter, sort, name search, KFM's selection rules (Select only adds, Edit selection removes), copy/move/rename/new folder/duplicate that never overwrite (` (1)` names), a 7-day trash in `/sdcard/Q2I/.Trash` with last-operation Undo, picture/video/text viewers, Details with a Quest-specific "what is this", APK install with OBB copy, captures by month and app, and storage per app. Shared storage is read with java.io; `Android/data` and `Android/obb` only through the bridge, as text commands (`FilePaths` holds the rules). Health's cleanup stays the only permanent delete outside Trash. Game save backup and restore: see "Saved games" below. Not built yet: mod folders, Wi-Fi transfer.
- Storage access:
  - Shared storage through `MANAGE_EXTERNAL_STORAGE`, granted at setup.
  - `Android/data` and `Android/obb` (needed for mods, saves and OBB files) through the shell bridge, since Android 14 blocks direct app access to them.
- Refused with a reason: changes inside `Android`, `Android/data`, package roots, `com.oculus.vrshell/**`, `dev.q2i/**` and `Android/media/**`.
- Planned Quest-specific features: back up and restore game saves, manage mod folders, transfer from a PC or phone over Wi-Fi (local web or SMB share) and over USB.

### 3.9 Safety and recovery — built
- A dry-run preview before any change is applied, with per-line untick.
- Undo on every change (snackbar and per row in Activity). Profile undo restores each changed package and the previous profile name.
- A full action log (`log.jsonl`), exportable for bug reports.
- **Damaged state files:** every important state file has a `.bak` copy of its last good version. If neither can be read, Q2I refuses all changes, shows a notice on Overview and Settings, and offers "Set aside and start fresh", which renames the file to `*.damaged-<time>` (never deletes).
- A PC rescue script (`tools/q2i-restore.ps1` / `.sh`) that re-enables every package, restores buckets and background modes, puts `com.oculus.ocms` back on the doze allowlist if Q2I removed it, stops the update pause (removes Q2I's VPN permission and stops Q2I), turns Meta's automatic app updates back on, lets apps whose notifications Q2I blocked notify again (`notifications.json`: `pm clear-permission-flags` / `pm grant` / `pm set-permission-flags` on POST_NOTIFICATIONS only, flags from a fixed list), puts Do not disturb back to the level in `quiet.json` when it is still on as Q2I set it (`cmd notification set_dnd off|priority|alarms|none` only), and optionally uninstalls Q2I, without needing the headset's UI. It only acts on fixed commands and validated values from the state files; unknown values are skipped with a warning.
- A factory reset always fully reverts everything Q2I does.
- In-app Restore everything also undoes the experimental doze-allowlist change, puts Do not disturb back and switches quiet mode off, and runs under the game launcher's lock, so it can't interleave with a game starting or ending.
- Do not disturb left on by a game whose session is gone (Q2I killed mid-game, a restart) is put back by the periodic job and by the check after a restart, not only when Q2I is opened. Quiet mode only starts for a watched session (usage access).

### 3.10 Home ("what Q2I did for you") — built
The Home tab (called Overview before 2026-11-18). Q2I opens on it (since 2026-11-30; Library before). Clean and readable at a glance:
- **At a glance** (`HomeGlance.kt`, 2026-11-30): two rows of tiles, each opening its details: headset battery (level bar, time left or "Full in", drain, temperature, health, cycles), controllers, storage (free of total, used bar, games/apps and media), memory (free of total, pressure, Meta apps vs stock), heat, Wi-Fi (signal, band, standard, dBm, link speed, drops in 24 h), play time (today, week, 2 weeks, most played; goal bar) and system (Horizon OS version, update mode, security patch, uptime, connection). Values come from the Health read Home already starts and the play-time history; a value that needs the bridge says so.
- **Hero:** "N apps turned off, M in deep sleep" (counted from what Q2I applied, not stock-disabled packages), plus the profile. Battery, storage and Meta apps moved to the tiles above.
- **Suggestions:** cards with one-tap actions, warnings first, "Not now" hides a card for 30 days. For example:
  - "16 apps you haven't opened in 30+ days use 55.6 GB." Choose apps to uninstall (a checklist dialog right on Home).
  - "X runs in the background but you never open it." Put it to deep sleep.
  - "Meta switched Y back on after the update." Re-apply / Keep it on.
  - "Catalog verified on v209, you're on v210."
  - "Q2I can only look right now." Let Q2I make changes.
- **Top optimizations:** up to three cards from Optimize, in the same list as the suggestions. Home shows four suggestions, then "Show all".
- **Meta apps running:** when some can be put to deep sleep, the button is right under the number.
- **Alerts** from Health details: abnormal standby drain, controller battery, a game closed for low memory (2 days).
- **Update banner:** pause question, reminder, Update now window, "What Meta changed".
- **Recent changes** in plain language with Undo, for example "Put Horizon Worlds into deep sleep · 2 min ago · Undo".
- Built from the action log, usage stats, storage stats and the drift check, by a deterministic, unit-tested insights engine in `core`.

### 3.11 Health, diagnostics and measured optimizations — built
- **Readers:** in-app `dumpsys` where `DUMP` allows it, the bridge otherwise (`ChainedReader`); each source is logged ("Health sources: …"). The screen shows app-API values within about 2 s, then the rest; each section ends in Ready, Unavailable (with the reason) or Failed. Results are cached for 2 minutes.
- **Battery:** level, live current (every 5 s, 5-minute average), drain per hour when idle and in use, time left, temperature, charge cycles and health, a history chart (plugged-in bands, gaps and restarts), and an optional charging reminder at 80 % (notification once per plug-in; Q2I can't stop charging).
- **Heat and memory:** temperatures per sensor, throttling state, free memory, Meta processes running.
- **Background:** apps ranked by CPU and awake time per day from batterystats, with why an app can't be put to sleep (exempt, protected, your choice).
- **Storage:** categories, top caches, old recordings and downloads, duplicate APKs, leftover folders of uninstalled apps (on request, up to 2 minutes).
- **Optimizations (`OptimizationEngine`):** each one is a record in `optimizations.json` with a baseline and a measured effect (batterystats counters first, sampled idle drain as fallback, at least 6 hours each side): auto sleep (guided: opens Meta's Power page and verifies), deep sleep for background apps, automatic app updates, update pause, clear caches, clean files, clean leftovers, game settings, and (experimental) removing ocms from the doze allowlist.
- **Reports:**
  - **While put away (sleep guard):** the newest stretch of 3 h or more on battery with no app use, split into asleep / awake / off from UsageStats screen events; drain asleep and awake, wakes, plain advice. Abnormal standby goes to Overview. No automatic power off.
  - **Controller batteries:** `controllers.csv` (a reading on change or every 6 h; sampled at most hourly while the headset is awake, on Health refresh and at game end). Alerts below 20 % and for a drain while stored.
  - **Game sessions:** why the game closed (`getHistoricalProcessExitReasons`, or `dumpsys activity exit-info` over the bridge), heat during play and, with the bridge, frame rate from VrApi log lines. Stored in `session-reports.json`, shown in Activity and in the Library app dialog ("Recent sessions"), with "Always clean launch" after a low-memory close.
  - **Wi-Fi and streaming:** band, signal, link speed and Wi-Fi standard (no network name is read), disconnects with the screen on in the last 24 h, advice for Air Link and Virtual Desktop.
- **Export:** a plain-text health report shared from Health (the four reports above are not in it yet).

### 3.12 Device controls — built (device checks open)
- **Power:** Restart and Power off (`svc power reboot` / `shutdown`, needs the bridge), from Settings and Health. The confirmation says unsaved progress is lost, the PIN is needed after a restart, and a downloaded system update installs. The Activity entry is written before the command.
- **Quiet mode:** a Settings switch. For VR games started from Q2I, it sets Do not disturb to priority and writes the previous level to `quiet.json` first; at game end it restores the level only if Do not disturb is still what Q2I set (a change by the user wins). A killed Q2I repairs it on the next open. Meta's own pop-ups may ignore it, and the screen says so.
- **Meta settings shortcuts:** six pages (Meta action with an Android fallback; hidden when nothing resolves), plus a short how-to for settings that have no direct link.

### 3.13 Play time and recording quality — built (device checks open)
- **Play time** (Library > Play time, `core/Playtime.kt`, `playtime/PlaytimeData.kt`): foreground stretches of Library apps from UsageStats events (resumed until no activity is resumed; screen off pauses a stretch and screen on resumes it; shutdown ends all; one stretch is capped at 8 h), split at midnight, summed per day and package. Android keeps events about a week, so daily totals go to `playtime.json`; a merge keeps the larger value per day and app, so a day Android forgot never shrinks. Read when the page or a game's options open, and once a day from the existing periodic job (no job of its own). Shows today, this calendar week, the last 14 days (with a daily average), this calendar month, all time, the best day and days played; a 7-day / 14-day bar chart stacked by the 4 most played games (+ Other), a 4-week chart, most played (week / 14 days / 30 days / all time) with Play and Options, and week / 14 days / all time in each game's options. Days older than 400 are folded into `archived` per app, so all time never shrinks. **Before Q2I:** once (first save with usage access, `before` null), Q2I sums `totalTimeVisible` of all yearly UsageStats buckets (Android keeps about 2 years) per Library app and subtracts the larger of the daily buckets since Q2I's first saved day and what Q2I counted; results under a minute are dropped. Stored as `before` / `beforeFrom` in playtime.json and shown as "about". Verified on v210 (2026-11-18): the yearly bucket for Blade & Sorcery (41 min) matches the event-based count. On the test headset the records went back to April 2024 (about 358 h, mostly VRChat). Chats (`com.oculus.socialplatform`) no longer counts as play: as a panel beside games it read 43 h; apps that leave the play list are removed from saved days, `before` and `archived` on the next save; apps left open while the headset is off can read higher, so the estimate is labelled. One query, no background work. Optional daily goal (off by default): the periodic job checks today's total and notifies once a day, so it can be up to one job period late and needs the job to run.
- **Recording quality** (Files > Captures, `core/CaptureQuality.kt`): presets Default (Meta; sets nothing), Sharp (1920 x 1080, 20 Mbit/s), Small files (3 Mbit/s), Smooth motion (full frame rate under both names `debug.oculus.capture.fullRate` and `debug.oculus.fullRateCapture`, 10 Mbit/s). Only whitelisted values. Each prop is read back; what Q2I set is stored in applied.json `props` (so the PC restore scripts list it), set again at boot after the performance props, and cleared by Undo everything. `PerfEngine` leaves capture keys alone (its clear and boot replay skip them). Undo in the panel goes back to the previous preset.

### 3.14 Saved games: backup before uninstall, restore after reinstall — built (device checks open)
- **Where saves are:** Quest games keep saves in `Android/data/<pkg>` (mostly `files/`); Android 14 keeps that from Q2I, so everything runs through the bridge as `find`/`stat`/`cp` command lines (`SaveBackup` in core; file bytes never pass through the connection). Saves inside the app's private storage or only in Meta's cloud backup can't be reached; the dialogs say so.
- **What is copied:** every file under `Android/data/<pkg>` except folders named like caches, logs, crash reports, analytics, Unity/Unreal caches and downloads (`cache`, `logs`, `il2cpp`, `Unity`, `Paks`, …), game-content types (`.obb`, `.pak`, `.bundle`, `.assets`, …) and files over 64 MB (`SaveRules`). Folders in shared storage named after the game survive an uninstall anyway and are left to the leftover review.
- **Uninstall:** the confirm dialog looks for saves while it is open and shows "Keep a copy of my saves · 12 MB", ticked when saves were found. Confirm backs up first (free space plus 200 MB checked first), into `/sdcard/Q2I/Saves/<label>-<pkg>-<date>/data/…` with `q2i-saves.json`, built under a `.q2ipart-` name and renamed when complete; the copy is checked by listing it again (same paths and sizes). Any backup that failed or is incomplete stops before anything is uninstalled: "Uninstall anyway" or "Keep the apps". The result says "Saves backed up (12 MB)".
- **Restore:** Library > Files > Saved games lists the backups (game, date, why, files, size; incomplete ones say so). Restore… (game installed, connection on) warns that it overwrites the game's current saves; Q2I first backs up the current saves ("saves replaced by a restore"; if that copy fails, nothing changes), stops the game (`am force-stop`), copies the files back over the same paths and checks them. Undo restores the copy it just made. If the game never ran, its folder doesn't exist yet and Q2I asks to open it once (it never creates `Android/data/<pkg>` itself, so the owner is right). Backups go to Trash like any file.
- Every backup and restore is in Activity. Nothing runs in the background.

### 3.15 Internet filter (Private DNS) — built (device checks open for login, Store and multiplayer)
- Settings > Internet: Off, "Block ads and trackers" (AdGuard DNS, `dns.adguard-dns.com`), "Family filter" (AdGuard Family, `family.adguard-dns.com`: ads, trackers and adult sites blocked, safe search forced; picked over Cloudflare's family servers because those don't block ads) and Custom (a DNS-over-TLS server name, checked; `tls://`, ports and paths are stripped; IP addresses are refused because Android needs a name).
- Applied as `private_dns_specifier <host>` then `private_dns_mode hostname`, through Q2I's own WRITE_SECURE_SETTINGS, with the bridge's `settings put global` as a fallback. Deleting a setting needs the bridge (`settings delete global …`); without it the value is set to null, which Android treats as unset.
- Before the first change, the original values (on a stock headset both `null`) go to `dns.json` (mirrored). Off, Undo in the snackbar, "Undo everything", `tools/q2i-restore.*` and the browser page's Undo everything put them back exactly; a value that was unset is deleted again.
- Health check: Meta's hosts (`graph.oculus.com`, `graph.facebook.com`, `scontent.oculuscdn.com`, `securecdn.oculus.com`, `auth.meta.com`) are looked up with `DnsResolver` and `FLAG_NO_CACHE_LOOKUP` before the switch (no answers = no internet: Q2I refuses and says to connect to Wi-Fi) and up to four times in about 10 s after it. An answer of 0.0.0.0, 127.x or :: counts as blocked. If a host that answered before doesn't answer now, the previous setting goes back automatically and the user is told. Verified on v210 (2026-11-18): with both AdGuard servers all five hosts resolve normally and an ad domain resolves to 127.0.0.1.
- Never blocks Meta domains on purpose. Ads in free games may stop loading and some links may not open; the panel says "Turn it off if something stops working".

### 3.16 Sleep and downloads — built (device checks open)
- **45 fps check:** Meta's Power Saving mode (v76+) caps games at 45 fps. Verified on v210: it does not touch Android's `low_power`; it shows only in `dumpsys DumpsysProxy VrRuntime` (`batterySaverModeEnabled 1`, PerformanceMgr section). `PowerSavingSources` in core is the one place that names the command and flags. Checked through the bridge on resume, Home refresh, the Library app dialog and Game settings (no polling); without the bridge the screen says "can't check". No shell command switches Meta's mode off, so the card opens Meta's Power page and re-checks on return. Android's battery saver is the secondary check; Q2I switches it off (`cmd power set-mode 0`, fallback `settings put global low_power 0` with WRITE_SECURE_SETTINGS) with Undo; "I want battery saver on" hides the card until the mode is off again.
- **Keep awake while downloading:** Meta's store sessions from Android's PackageInstaller (fallback: the "Active install sessions" part of `dumpsys package` through the bridge, at most every 2 minutes from screens). Home and Settings offer "Keep awake until done"; the optional setting (off by default, suggested) does it by itself when the screen turns off during a download. `am broadcast -a com.oculus.vrpowermanager.prox_close` (journal in `power.json` first); `PowerGuardService` checks downloads once a minute and sends `automation_disable` after 2 checks without a download, after 3 hours, on Stop (notification or Q2I), or on Undo everything. A journal left by a dead process is resumed only in the same boot and before its limit, otherwise undone (app open, restart, Q2I update). While it is on the headset counts as worn, so the sleep guard stays out of the way.
- **Sleep guard** (each option off by default; power off after 8 h recommended): power off after 2/4/8/12 h asleep (not while charging unless allowed, not during downloads or keep-awake), Wi-Fi off and Bluetooth off while asleep (verified on v210: `cmd bluetooth_manager disable` leaves the Touch controllers connected; they use their own link, not Android Bluetooth). Event-driven: `PowerGuardService` (foreground, `specialUse`, runs only while an option is on) receives screen off/on; screen off sets two inexact allow-while-idle alarms (settle 5 min, power off after N h) that survive process death; the alarm hands the work to an expedited job. Each alarm re-checks that the headset is still asleep in the same sleep. Screen on cancels both alarms and puts the radios back.
- **Wi-Fi and Q2I's own connection:** Wi-Fi off ends a wireless-debugging connection, and Android switches wireless debugging off with Wi-Fi. So Q2I turns Wi-Fi off only when adbd also listens on 127.0.0.1:5555 (opened by the PC setup until the next restart), no download runs and no computer is connected. Sequence: journal, Bluetooth off, Wi-Fi off (last). On wake: connect over 127.0.0.1:5555, Wi-Fi and Bluetooth on (only what Q2I switched off and is still off), wait for Wi-Fi, `adb_wifi_enabled=1` again, and the usual connection works. Before power off Q2I turns both back on (they survive a restart). When it can't, the journal stays, a notification and a Home card say so, and every wake and app open retries.
- **One lock:** settle, wake, power off, repair, Undo everything and keep-awake start/stop run under one process-wide mutex in `PowerGuards`, so a wake queued during settle waits and then sees its journal; "still asleep" is re-checked right before each radio command. A radio command that was sent stays journalled even if the radio doesn't read off in time (wake only switches on a radio that reads off). An unreadable download count counts as "downloading" (settle and power off skip).
- **Keep-awake that won't end:** a failed `automation_disable` is retried by a one-off job (2, 4, 8, then every 15 min, 8 tries), then a notification. Repair, the retries and a screen-off with a leftover journal read `Virtual proximity state:` first and clear a journal the headset no longer matches without sending anything (no assumption that a restart reset it). A leftover journal shows on Home ("The headset may not go to sleep by itself", Try again); while it stays, settle and power off skip.
- Logged in Activity; listed on the footprint page (service, keep-awake checks, the pending power-off alarm, jobs); Undo everything and the PC/web restore undo all three (`power.json`).

## 4. Technology

- **Control panel (built):** a 2D Android app in Kotlin with Jetpack Compose (`app/`, package `dev.q2i`, minSdk 34), one design system (`Theme.kt`, `Components.kt`) sized for VR (16 sp minimum text, focus rings).
- **System layer (built):** a pure Kotlin JVM module (`core/`, `dev.q2i.core`) with JUnit tests: debloat engine, policy, insights, diagnostics parsers, optimizations, update control, library, files, reports.
- **Shell UI and environment (planned):** Godot 4 (OpenXR + Meta vendor plugin) calling into the same Kotlin layer.
- **Setup and rescue tools:** cross-platform scripts (PowerShell + bash), with a small GUI later if needed.
- Build and signing: see `BUILDING.md`.
- **Repository layout:**
  ```
  Q2I/
    app/          Android control panel (bridge, UI, services, receivers)
    core/         pure Kotlin system layer + unit tests
    catalog/      package catalog JSON per OS build (format: catalog/SCHEMA.md)
    tools/        setup / restore scripts
    research/     device research
    docs/         device test plan
    spikes/       throwaway feasibility tests
    shell/        Godot project (planned)
  ```

## 5. Milestones

1. **Feasibility — done.**
   - Self-ADB bridge on the headset: done (TLS after reboot without a PC).
   - Device owner and update policy: ruled out; replaced by the per-app VPN.
   - Boot auto-start and the watcher relaunch: verified with the spike.
2. **Core without VR UI — done.** Kotlin layer + setup/restore scripts + the 2D control panel: debloat profiles, overrides, snapshot/restore, performance properties, Health. Memory measured; boot time against the baseline (Horizon Home resumed at ~9.5 s of uptime; 27 Meta processes; ~3.9 GB free memory) still open.
3. **Library + performance profiles — done, device checks open.** Game launch handling, session watcher, clean launch, boot re-apply and drift check. Open: bundled presets, a real game session on the headset.
4. **File manager — essentials done.** Open: save backup, mods, Wi-Fi transfer.
5. **Shell mode — panel target built, device checks open.** Auto-start, watcher, crash guard, Settings switch, PC restore. Open: the on-device checks in `docs/device-test-plan.md` section 10, then the Godot VR view.
6. **Update control — built (Route B), device checks open.** Per-app VPN pause, Update now, final-update planner, app auto-update components, "What Meta changed". Open: the on-device checks in `docs/device-test-plan.md`, including the boot race.
7. **Public release — open.**
   - Test across OS versions.
   - Catalog review (the bundled catalog is for v209; the headset runs v210).
   - Onboarding (built) and documentation.
   - Signed release builds (signing config built; see `BUILDING.md`).
   - SideQuest listing.
   - Disclaimer: unofficial, reversible, not affiliated with Meta.

## 6. Risks

- Meta OS updates can add packages to the protected list, change package names or close the self-ADB route. The catalog is versioned by OS build, and Q2I refuses to apply changes on a build that has no catalog. On a newer Horizon OS version with the same build id it warns and never re-applies automatically.
- Disabling the wrong package could break the headset's UI. This is mitigated by the protected list, the snapshot and the PC rescue script.
- Shell mode depends on relaunching after Horizon Home appears, so there is a short visible switch. This cannot be removed without root.
- Boot gets faster mainly from Horizon content, services and promotions no longer loading. Horizon Home itself still starts. Real gains will be measured, not promised.
- Quest 2 support ends in December 2027 (section 1.5). After v2.13 the catalog is effectively final.
- The `:vpn` process stays cached after each boot or update (about 41 MB until Android reclaims it), because the starter receiver lives there.

## 7. Roadmap v2 (from first hands-on feedback, 2026-11-18)

Goal: Q2I should feel professional, be easy to use, and be clearly better than a stock Quest 2. Status markers: **done**, **partial**, **open**. "Device check open" means it is built and unit-tested, but still needs the checks in `docs/device-test-plan.md`.

### 7.1 Full user control — done (device check open)
- **Per-app overrides** that always win over profiles — done:
  - **Keep on:** for example, keep the Browser even in Minimal.
  - **Deep sleep**, **Turn off**, or **Follow profile** (the default).
- **Custom profile:** start from Minimal or Balanced and adjust it app by app. It's saved and can be renamed — done.
- Every plan shows each change, so the user can untick a line before applying — done.
- Overrides survive drift checks and updates. Q2I never re-applies something the user switched back on — done.

### 7.2 Optimizations (each one measured, never just claimed) — partial
- **Background:** deep sleep for apps that wake the headset in the background — done; stop Meta services that aren't needed — done through the catalog and clean launch.
- **Battery:** shorter auto sleep when the headset is off your face — done (guided); ocms doze allowlist — done (experimental); the Wi-Fi sleep feature, lower brightness, background sync limits — open.
- **Performance:** per-game refresh rate, CPU/GPU level, foveation and texture size, plus a "clean launch" that closes background apps first — done.
- **Storage:** unused apps, caches, and large leftover OBB and data folders — done.
- Every optimization shows its measured effect: battery drain per hour, background time, free memory and background process count before and after — done; boot time — open.

### 7.3 Diagnostics — done (device check open)
- **Battery:** current drain (mA and %/h), estimated time left, temperature, charge cycles and battery health, a history chart, which apps used the most power from batterystats — done.
- **Thermals and performance:** CPU/GPU temperature and throttling state, and memory pressure — done.
- **Health report:** one-tap summary that can be exported — done, including the standby report, controller history, recent game sessions, Wi-Fi check, update status and plan, and quiet mode. It never contains network names or addresses, serial numbers, account names or package names.
- Added: standby report, controller history, game session reports, Wi-Fi check, charging reminder — done.

### 7.4 Quality — partial
- One design system: typography, spacing, states for loading, empty, error and read-only, plus confirmations and undo everywhere — done.
- Onboarding on first run — done.
- Clear plain-language text, with no jargon in the main UI — done.
- Unit tests for all logic in `core` — done; on-device checks for the bridge and every command parser — partial (read-only checks done; the rest in `docs/device-test-plan.md`).
- Keyboard and D-pad focus into list rows — open.

### 7.5 From the complaints research (`research/quest2-complaints.md`)
- Done: final-update planner (#1), sleep guard (#2), power menu (#3), Wi-Fi check (#4), session report (#7), controller history (#8), quiet mode (#9), charging reminder (#10), settings shortcuts (#11).
- Done (device check open): per-app notification blocking (second half of #9).
- Open: Wi-Fi file transfer (#5), game version safety for mods (#6).

## 8. Data flows

Each flow lists the entry point, the code path, the state files read (R) and written (W), and the shell commands. "Bridge" means the command runs through section 3.2.

**Apply a profile**
- Entry: Profiles → preview → Apply (or onboarding Confirm) → `MainViewModel.applyPlan`.
- `DebloatEngine.planProfile(profile, overrides)` → `Plan.excluding(unticked)` → `apply(plan, by, progress)` under the engine lock.
- R: `overrides.json`, `profiles.json`, `applied.json`, `snapshot.json` (apply refuses if any is damaged).
- First change: `ensureSnapshot` reads states in batches (`am get-standby-bucket`, `cmd appops get … RUN_ANY_IN_BACKGROUND`) and W `snapshot.json`.
- Each step: W `applied.json` first, then `pm disable-user --user 0 <pkg>` or `am set-standby-bucket <pkg> restricted && cmd appops set <pkg> RUN_ANY_IN_BACKGROUND ignore`, then a state read-back.
- W `log.jsonl`; `applied.profile` set. All writes mirrored for the PC scripts.

**Set an override**
- Entry: Apps → app detail → Follow profile / Keep on / Deep sleep / Turn off → `MainViewModel.setOverride`.
- `DebloatEngine.setOverride` (refuses protected or disallowed) → W `overrides.json` → `planPackage` → `apply` for that one app.
- Shell: as above, or `pm enable <pkg>` / restoring the snapshot bucket and `RUN_ANY_IN_BACKGROUND default`.
- W `applied.json`, `log.jsonl` (kind `info`). Undo restores the previous override.

**Block an app's notifications**
- Entry: Apps → app detail → Notifications: Allowed / Blocked → `MainViewModel.setNotificationsBlocked`.
- `NotificationControl.block` refuses protected packages and Q2I itself (`NotificationPolicy.mayBlock`), reads `dumpsys package <pkg> | grep 'POST_NOTIFICATIONS: granted='`, and only acts when the app is allowed now and the grant isn't system-fixed.
- W `notifications.json` (the original grant and settable flags) before the change, then `pm revoke --user 0 <pkg> android.permission.POST_NOTIFICATIONS && pm set-permission-flags … user-set user-fixed`, then a read-back.
- Undo: `pm clear-permission-flags … user-set user-fixed && pm grant … && pm set-permission-flags … <original flags>`, read-back compared with the original; the entry is removed only when it matches. "Undo everything" includes it.
- W `log.jsonl` (kind `info`). `notifications.json` is mirrored for the PC scripts.

**Drift check at boot**
- Entry: `BOOT_COMPLETED` → `BootReceiver`: `UpdateCheck.settle` + `UpdatePause.sync`, `perf.forgetSession`, battery sample, connect (may set `adb_wifi_enabled=1`), `perf.reapplyAtBoot` (`setprop debug.oculus.*`), all within 40 s.
- Then `BootCheckJobService` → `BootChecks.driftAndUpdates`: `DebloatEngine.checkDrift` (batched bucket/appops reads, `pm list packages -d`).
- Drift → `reapply` only if auto re-apply is on and `mayAutoReapply(vros)`; otherwise a log line. Keep-on packages are dropped from `applied.json`, never re-applied.
- `UpdateControl.appUpdateDrift` (`dumpsys package com.oculus.ocms`) → re-disable the three components if allowed; `downloadedWhilePaused` (`dumpsys netstats --full --uid`).
- R/W: `applied.json`, `updates.json`, `perf.json`, `battery.csv`, `log.jsonl`.

**Bridge connect**
- Entry: app start (`MainViewModel` init, wireless on only on first run), Reconnect / Turn on, `BootReceiver`, `BootCheckJobService`.
- `Bridge.connect(allowTcp, enableWireless)` → optionally `settings put global adb_wifi_enabled 1` (app permission) → mDNS `_adb-tls-connect._tcp` → TLS connect with the key in `files/adb/`.
- Fallback: TCP `127.0.0.1:5555` (a pending attempt waiting for "Allow" is reused, never a second prompt).
- R: `files/adb/` key, prefs (reconnect switch in `q2i`; first-run and "Q2I switched wireless on in this boot" in `q2i_bridge`). No state files.

**Insights (Overview)**
- Entry: `MainViewModel.reload` (start, resume, after each action; one at a time).
- `DeviceRepository.loadApps` (package manager, usage stats, sizes on slow loads) in parallel with bridge reads (`ps`, drift at most every 10 minutes).
- `InsightsEngine.evaluate(apps, applied, log, drift, overrides, custom profiles, catalog, usage access)` → cards; Health data adds battery, top optimizations and alerts.
- R: `applied.json`, `overrides.json`, `profiles.json`, `log.jsonl`. W: none (drift may drop Keep-on packages from `applied.json`).

**Diagnostics (Health)**
- Entry: Health tab or Overview → `HealthViewModel.refresh` (2-minute cache).
- `HealthRepository.quick()` (BatteryManager, StatFs, usage) → `snapshot()`: each `DiagCommand` through `ChainedReader` (in-app `dumpsys` first, bridge fallback).
- Commands (read-only): `dumpsys thermalservice`, `dumpsys vrpowermanager`, `dumpsys batterystats -c`, `dumpsys activity lru`, `dumpsys diskstats`, `dumpsys deviceidle whitelist`, `dumpsys OVRRemoteService`, `dumpsys wifi | grep`, `content call … com.oculus.rc`, `du` on Android folders.
- `OptimizationEngine.evaluate` → cards. R: `optimizations.json`, `perf.json`, `battery.csv`, `controllers.csv`, `session-reports.json`. W: `controllers.csv`.

**Restore everything**
- Entry: Settings → "Undo everything Q2I did" → confirm → `MainViewModel.restoreAll`.
- `DebloatEngine.restoreAll(perf)`: for each package in `snapshot.json` / `applied.json`, `pm enable`, `am set-standby-bucket <pkg> <original>`, `cmd appops set … <original mode>` (protection re-checked; unknown modes become `default`).
- `PerfEngine.restoreGlobal` + `clearGlobal` (`setprop … ""`); props that couldn't be cleared stay in `applied.json`.
- Packages, props and quiet mode run inside `GameLauncher.restoreEverything` (the launch mutex): after `DebloatEngine.restoreAll`, `QuietMode.end` puts Do not disturb back and quiet mode is switched off (W `quiet.json`).
- `UpdateControl.restoreAll`: `pm default-state` / `pm enable` of the three ocms components, `osMode` off, plan cleared; `UpdatePause.sync` stops the VPN.
- `OptimizationEngine.revertDozeRemoval` when `doze_allowlist_ocms` is applied: `cmd deviceidle sys-whitelist +com.oculus.ocms`.
- W: `applied.json` (reset, props kept on failure), `updates.json`, `optimizations.json`, `log.jsonl`. Overrides are kept.
- PC path: `tools/q2i-restore` reads the mirrored `snapshot.json`, `applied.json`, `optimizations.json`, `updates.json`, `quiet.json`, `notifications.json` and runs the same fixed commands plus `cmd appops set dev.q2i ACTIVATE_VPN default` and `am force-stop dev.q2i`. The props listed in `applied.json` (performance and recording quality, `debug.oculus.*` names only) are cleared with `setprop <key> ''` by the PC scripts and the browser page alike.

**Update pause**
- Entry: Settings > Updates, onboarding, Overview question → `UpdatesViewModel` → VPN consent → `UpdateControl.pauseOs`.
- W `updates.json` (`osMode: paused`) and `optimizations.json` (`pause_os_updates` with baseline) → `UpdatePause.sync` → `UpdatePauseService` (`:vpn`) checks the updater uid and starts the VPN → W `update-pause-status.json`.
- Boot: `UpdatePauseStarter` (`LOCKED_BOOT_COMPLETED`) reads `updates.json` from device-protected storage and starts the service before unlock.
- Update now: W `updates.json` (`updating`), `pm list packages` → W `update-history.json`, bridge `cmd jobscheduler run -f com.oculus.updater 1`, schedules `UpdateCheckJobService`.

**Game launch and session**
- Entry: Library → Play (or Health → Play) → `LibraryViewModel` → `GameLauncher.prepare`.
- Put back pending props (R `perf.json` `session`) → `GameSessionService.start` → clean launch (`am force-stop <pkg>`, `am kill-all`, `/proc/meminfo`) → `PerfEngine.applyForGame` (W `perf.json` `session`, then `setprop debug.oculus.*`) → quiet mode (W `quiet.json`, `cmd notification set_dnd priority`) → start intent.
- W `library.json` (last launched, launch count, last clean launch), `log.jsonl`.
- End: the watcher sees the game leave → `GameLauncher.endSession` → `restoreGlobal` (`setprop`) → quiet end (`settings get global zen_mode`, `set_dnd <previous>`) → `SessionReporter` W `session-reports.json`, `controllers.csv`, `log.jsonl`.

**Sleep and downloads**
- Entry: Home cards, Settings > Sleep and downloads, Library app dialog / Game settings (45 fps notice) → `PowerGuardsViewModel`; screen off/on → `PowerGuardService`; alarms → `SleepGuardAlarmReceiver` → `SleepGuardJobService`; `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` → `PowerGuardStarter` (repair).
- Shell: `dumpsys DumpsysProxy VrRuntime 2>/dev/null | grep -E 'batterySaverModeEnabled|RefreshRate'`, `cmd power set-mode 0|1`; `am broadcast -a com.oculus.vrpowermanager.prox_close|automation_disable`, `dumpsys vrpowermanager | grep 'Virtual proximity state'`, `dumpsys package … Active install sessions` (fallback); `cmd wifi set-wifi-enabled enabled|disabled`, `cmd bluetooth_manager enable|disable`, `cat /proc/net/tcp*` (computer connected?), `svc power shutdown`.
- R/W: `power.json` (journals written before each change), `log.jsonl`. PC path: `tools/q2i-restore` / web page → `am force-stop dev.q2i` (guard on), `automation_disable`, Wi-Fi/Bluetooth enable, `cmd power set-mode 1` when `low_power` isn't 1.

**Shell mode start and return**
- Switch: Settings → Shell mode → confirm → `MainViewModel.setShellEnabled` → `ShellStarter.setEnabled`: on = enable `ShellStarterReceiver`, then W `shell.json` (`enabled`, guard cleared), then start `ShellWatchService`; off = W `shell.json`, then disable the component, stop the watcher. `restoreAll` switches it off too.
- After a restart: `ShellStarterReceiver` (`BOOT_COMPLETED`, only while enabled) → `ShellStarter.checkGuard` → start the watcher → `ShellStarter.open(BOOT)`.
- Return: `ShellWatchService` → `UsageStatsManager.sessionEvents` → `ShellWatch.onEvents` → `ShellStarter.open(RETURN, game)`.
- `open`: `checkGuard` (settle pending starts, `getHistoricalProcessExitReasons`, trip) → skip if Q2I is in front or within 3 s of the last start → W `shell.json` (pending start) → `startActivity(MainActivity, shell_start=<id>)` → if not ready in 3 s, bridge `am start -n dev.q2i/dev.q2i.MainActivity --activity-reorder-to-front --el shell_start <id>` → if that fails, W `shell.json` (failed), log `error`.
- Ready: `MainActivity.onResume` → `ShellStarter.markReady` → W `shell.json` (ready), log `info` "Opened Q2I after restart (0.4 s)" / "after you quit <game>".
- R/W: `shell.json`, `log.jsonl`. Shell: only the fallback `am start` above. PC path: `tools/q2i-restore` → `cmd package query-receivers --components -a android.intent.action.BOOT_COMPLETED -p dev.q2i` → `pm disable dev.q2i/dev.q2i.shell.ShellStarterReceiver` when listed.

**Safety rules check:** none of these flows contradicts the protected-package or reversibility rules. Protection is checked when planning, again in `apply`, and again in restore. The earlier gaps (doze allowlist and quiet mode outside in-app Restore everything, `quiet.json` ignored by the PC script, `restoreAll` outside the `GameLauncher` lock) are closed.

## 9. State files

Three places on the headset:

- **Private:** `/data/user/0/dev.q2i/files/state/` (`filesDir/state`). Q2I reads and trusts only this copy. Debug builds: `adb shell run-as dev.q2i ls files/state`.
- **Device-protected:** `/data/user_de/0/dev.q2i/files/state/`. Readable before the first unlock after a restart, so the update pause can start early.
- **Mirror:** `/sdcard/Android/data/dev.q2i/files/state/`. A copy of restore-relevant files, written after every change, for the PC scripts (`adb pull`). Q2I never reads it back, because other tools can write there. Older versions kept their only copy here; it is moved into the private folder once (marker `.migrated`).

Writes are atomic (temporary file, fsync, rename). "`.bak`" means the file's last good version is kept next to it and used when the file can't be read; if both are unreadable, Q2I refuses to overwrite the file (section 3.9). "`.bad`" means an unreadable file is renamed to `<name>.bad` and defaults are used.

| File | Location | Mirrored | Format | Written by | Damage handling |
|---|---|---|---|---|---|
| `snapshot.json` | private | yes | `{schema, takenAt, osBuild, packages: {"<pkg>": {enabled, bucket, runAnyInBackground}}}`; each package's state before Q2I first changed it | `DebloatEngine.ensureSnapshot` | `.bak`; refuses writes and changes |
| `applied.json` | private | yes | `{schema, disabled: [pkg], sleeping: [pkg], props: {"debug.oculus.<key>": "<value>"}, profile}` | `DebloatEngine.apply`, `PerfEngine`, `CaptureQualityEngine` (`debug.oculus.capture.*`, `debug.oculus.fullRateCapture`) | `.bak`; refuses writes and changes |
| `overrides.json` | private | yes | `{schema: 1, overrides: {"<pkg>": "keep_on" \| "sleep" \| "off"}}` (Follow profile = no entry) | `DebloatEngine.setOverride`, manual toggles | `.bak`; reads as empty, refuses writes and changes |
| `profiles.json` | private | yes | `{schema: 1, profiles: [{id, name, base, actions: {"<pkg>": action}}]}` | Profiles editor | `.bak`; reads as empty, refuses writes |
| `log.jsonl` (+ `log.1.jsonl`) | private | yes, line by line | One JSON object per line: `{t, kind, pkg, detail, by, ok}`; kind = disable / enable / sleep / wake / prop / restore / drift / info / error; by = user / profile / boot / drift / restore. Over 2 000 lines or 1 MB: newest 1 500 kept, older lines to `log.1.jsonl` | everything that changes the headset | bad lines skipped |
| `optimizations.json` | private | yes | `{schema, records: [{id, status, appliedAt, revertedAt, packages, settingBefore, settingAfter, freedBytes, before: {baseline}, overridesBefore}]}`, append-only history; latest record per id counts. Ids: `auto_sleep`, `proximity_warning`, `sleep_background`, `auto_update_apps`, `clear_caches`, `clean_files`, `clean_leftovers`, `perf_profile`, `doze_allowlist_ocms`, `pause_os_updates`; status `applied` / `reverted` / `done` | `OptimizationEngine`, `UpdateControl` | `.bad`; unknown ids skipped |
| `perf.json` | private | yes | `{schema, games: {"<pkg>": profile}, session: {pkg, props, startedAt} \| null}`; `session` = game props set and not put back yet; optional `tuneUndo: {at, before, after}` = what the last "Tune all my games" changed (section 3.6.1) | `PerfEngine`, `GameLauncher` | `.bad` |
| `battery.csv` | private | no | CSV `epochS,elapsedS,boot,level,ccUah,curUa,mV,dC,plugged,idle,reason`; reason = PERIODIC / LEVEL_CHANGE / PLUG_CHANGE / BOOT / APP_START. 35 days, about 400 KB at most | `BatterySampler` | bad lines skipped |
| `controllers.csv` | private | no | CSV `epochS,side,pct,status`; a line on change or every 6 h; 35 days, about 120 KB at most | `ControllerSampler`, `SessionReporter` | bad lines skipped |
| `session-reports.json` | private | no | `{schema, reports: [{pkg, startedAt, endedAt, durationS, close, exitDetail, maxThermalStatus, frames, cleanLaunch}]}`, newest 200 | `SessionReporter` | unreadable = empty |
| `quiet.json` | private | yes (for the PC script) | `{schema, enabled, journal: {sessionId, pkg, previous: "off" \| "priority" \| "none" \| "alarms", setAt} \| null}`; the journal is written before Do not disturb is changed | `QuietMode` | unreadable = defaults |
| `shell.json` | private | no (the PC script uses the starter component instead) | `{schema: 1, enabled, target: "panel" \| "vr", environment: "room" \| "passthrough" \| "dark", starts: [{id, reason: "boot" \| "return" \| "user", target, outcome: "pending" \| "ready" \| "failed", from}], guardTrippedAt}`; `id` = request time in ms, newest 10 kept; on/off counts only when the starter component agrees | `ShellStarter` (main process only, synchronized) | `.bad`; reads as off (a damaged file never keeps Shell mode on) |
| `playtime.json` | private | no | `{schema: 1, days: {"yyyy-MM-dd": {"<pkg>": seconds}}, labels: {"<pkg>": name}, syncedAt, goalMinutes \| null, remindedOn, archived: {"<pkg>": seconds}, before: {"<pkg>": seconds} \| null, beforeFrom}`; 400 days kept, older days folded into `archived` | `PlaytimeData` (page, game options, periodic job) | `.bak`; if both unreadable, set aside as `playtime.json.damaged-<ms>` and history restarts |
| `power.json` | private | yes | `{schema: 1, config: {wifiOff, bluetoothOff, powerOffHours: 0 \| 2 \| 4 \| 8 \| 12, powerOffWhenPlugged, autoKeepAwake}, keepAwake: {since, until, by: "user" \| "auto", boot} \| null, sleep: {sleepId, at, boot, wifiOffByQ2i, bluetoothOffByQ2i, adbWifiWasOn} \| null, saver: {turnedOffAt} \| null}`; journals are written before the change and cleared once it is confirmed undone | `PowerGuards` (app), `KeepAwake`, `SleepGuard`, `PowerSaving` (core) | `.bak`; unreadable = defaults (options off, nothing to undo) |
| `library.json` | private | no | `{schema, apps: {"<pkg>": {favourite, hidden, cleanLaunch, customCover, lastLaunchedAt, launchCount}}, cleanLaunch: {enabled, stopMetaApps, closeIdleApps, alsoStop}, sort, filter, lastCleanLaunch}`; preferences only | `LibraryViewModel`, `GameLauncher` | `.bad` |
| `updates.json` | device-protected | yes | `{schema, osMode: "off" \| "paused" \| "updating", pausedSince, remindAfter, updatingSince, updatingFromBuild, appUpdatesPaused, components: {"<component>": "default" \| "enabled" \| "disabled"}, plan: "stay" \| "when_supported" \| "always" \| null, untilNewBuild}` | `UpdateControl` (main process only) | `.bak`; unreadable counts as off (never blocks updates on a guess) and refuses writes |
| `update-pause-status.json` | device-protected | no | `{state: "stopped" \| "running" \| "needs_permission" \| "revoked" \| "error", since, refusedLookups, resetConnections, lastBlockedAt, error, at}` | `UpdatePauseService` only | unreadable = stopped |
| `update-history.json` | device-protected | no | `{schema, snapshot: {build, vros, takenAt, installed, disabled}, lastChanges: {fromBuild, toBuild, fromVros, toVros, snapshotAt, detectedAt, added, removed, reEnabled, turnedOff, seen}}` | `UpdateControl.trackBuild`, `updateNow` | unreadable = empty |
| Trash `index.json` | `/sdcard/Q2I/.Trash/` (shared storage) | n/a | `{format: 1, items: [{id, originalPath, name, isDir, bytes, deletedAt, pending}]}`; items live in `<id>/<name>`, kept 7 days (no purge while the clock is before 2025, and an implausible date restarts the period); an entry is written `pending` before the move, so an interrupted move out of `Android/data` still knows where it goes back; a `.nomedia` file stops gallery scans | `TrashStore` | `.bad`, rebuilt from the folders |
| `dns.json` | private | yes (for the PC scripts and the browser page) | `{schema: 1, original: {mode, specifier} \| null, set: {mode, specifier}, choice: "OFF" \| "ADS" \| "FAMILY" \| "CUSTOM", setAt}`; `original` is written before Q2I first changes Private DNS and removed when it is put back; a missing `mode`/`specifier` means "not set" (restore deletes the setting) | `PrivateDnsControl` | unreadable = Q2I hasn't changed anything (Off then does nothing) |
| Save backup `q2i-saves.json` | `/sdcard/Q2I/Saves/<label>-<pkg>-<date>/` (shared storage) | n/a | `{format: 1, pkg, label, createdAt, files, bytes, complete, failed, reason: "uninstall" \| "before_restore" \| "manual", source}`; the copied files are in `data/`, with the same paths as in `Android/data/<pkg>`; a backup is built under a `.q2ipart-<16 hex>` name and renamed when complete | `SaveBackup` | a folder without a readable manifest is not listed in Saved games (still visible in Files) |

Other files that are not state:

- `files/adb/` (private): Q2I's ADB key. Never replaced automatically.
- `files/covers/<pkg>.webp` (private): custom covers.
- `cacheDir/library/library-cache.json`: labels and kinds per app, keyed by Q2I's version and locale; any problem means "empty".
- `cacheDir/covers/`, `cacheDir/thumbs/`: image caches. `cacheDir/exports/q2i-health.txt`: the last shared health report.
- `/sdcard/Android/data/dev.q2i/cache/staging/` (older versions: `/sdcard/Q2I/.Staging/`): temporary copies for opening files from `Android/data`. A copy Q2I's viewer read is removed when the viewer closes; others (handed to another app) after 6 hours.
- `.q2ipart-<16 hex>`: a copy or cross-storage move in progress, in the destination folder; renamed when complete, removed after a day if interrupted. Copies and moves check free space (plus 200 MB) first.
- SharedPreferences `q2i` (app settings: re-apply and reconnect switches, update question, experimental switch, charging reminder), `q2i_bridge` (connection history) and `q2i_ui` (onboarding done, pinned folders).
- `*.damaged-<time>`: files set aside by "Set aside and start fresh".

The PC scripts read only the mirror: `snapshot.json`, `applied.json`, `optimizations.json` and `updates.json`. They also read `quiet.json`, `notifications.json`, `dns.json` and `power.json` when present.
