# Q2I — Plan

Q2I is a Meta Quest 2 app that replaces the Horizon experience with a fast, clean shell. Every Meta feature (Store, social, Horizon Worlds, Link, Browser, TV) stays available, but nothing is forced on the user. Target: public release via SideQuest and GitHub.

## 1. Verified device constraints (Quest 2, Horizon OS on Android 14 / SDK 34)

Tested on a retail Quest 2 on 2026-11-17. Every change was reverted afterwards.

| Capability | Result | Consequence |
|---|---|---|
| `pm disable-user` from the ADB shell | Works on most Meta packages (Horizon Worlds, Explore, Store, Social, Assistant, promotions, metrics, ad ID) | Debloat is feasible and reversible |
| Disabling `com.oculus.vrshell` | **Allowed. That is dangerous** | Hard-coded protected list is required |
| Disabling `com.oculus.updater` | Blocked (protected package) | Update control uses a VPN that only applies to the updater (section 3.4) |
| How updates arrive (read-only, 2026-11-18) | `com.oculus.updater` (uid 10027) runs its check job every 4 h and about 15 s after boot. If it finds an update, `update_engine` (root) downloads it in the background into the inactive slot: uid 1061 received 216 MB on 11-17 and 1.1 GB on 11-07. The next restart installs it (boot reason `reboot,ota`). No setting, property or Meta key switches updates off | Q2I keeps the updater itself offline; a download that already started still installs at the next restart, and Q2I shows it |
| Host-name blocking | OS updates, the Store, login, social and casting share `graph.oculus.com` and Meta's CDNs (`*.oculuscdn.com`, `*.fbcdn.net`) | A DNS blocklist cannot stop OS updates alone; it would break the Store and login |
| `setprop debug.oculus.*`, `settings put` | Works from the shell; properties reset on reboot | Performance profiles are feasible; they must be re-applied after boot |
| Third-party HOME app | **Blocked.** Meta filters third-party HOME activities; the HOME role is locked to `com.oculus.systemux` | Q2I cannot replace Horizon Home; it runs on top of it (section 3.1) |
| Device owner (`dpm set-device-owner`) | **Refused:** "there are already some accounts on the device" (tested 2026-11-18) | Update control uses a per-app VPN (section 3.4) |
| Boot auto-start | A `BOOT_COMPLETED` receiver ran at about 37 s of uptime (after the PIN unlock) and launched the app (tested 2026-11-18) | Shell mode auto-start works |
| Deep sleep (`am set-standby-bucket <pkg> restricted` + `RUN_ANY_IN_BACKGROUND ignore`) | Works from the shell; fully reversible (tested 2026-11-18) | A softer option than disabling: the app still opens on demand but can't run in the background |
| Usage access (`GET_USAGE_STATS` appop) | An app granted it can read app-switch events and usage stats (tested 2026-11-18) | Enables the watcher and "you never use this app" insights |
| Wireless debugging (Android 11+ pairing) | Setting `adb_wifi_enabled=1` opens an "Allow wireless debugging on this network?" prompt. Until the user accepts, the setting flips back to 0. `persist.adb.tcp.port` can't be set | After the user accepted "always allow on this network", `adb_wifi_enabled=1` stuck and adbd opened a TLS port (advertised over mDNS as `_adb-tls-connect._tcp`). That port accepts any already-authorized key without a pairing code. **Reboot test passed (2026-11-18):** a boot receiver with `WRITE_SECURE_SETTINGS` set `adb_wifi_enabled=1` at about 37 s of uptime, no prompt appeared, and an ADB client connected over TLS at about 45 s. The first acceptance did not survive a reboot. The second did, once the user had approved the network again | **No PC needed after the first setup.** Q2I re-opens its own shell access on every boot |
| ADB over TCP after `adb tcpip 5555` | adbd listens on all interfaces, including localhost, until the next reboot | Q2I's bridge connects to localhost:5555 (section 3.2) |
| Watcher relaunch after an immersive app exits | Works: Horizon Home resumed, and the spike was back in front about 0.5 s later (tested 2026-11-18) | Shell mode is viable; a short flash of Home is unavoidable |
| Horizon Home while a 2D app is open | `vrshell` HomeActivity stays resumed next to 2D panel apps | The watcher only needs to act when an immersive app exits |
| VR app launch while an OS dialog is open | Blocked ("a Reprojected OS dialog is currently showing") | The launcher must surface this instead of silently failing |
| Root | Not available on retail Quest 2 | No changes to the boot logo, Meta menu, Guardian or the compositor |

## 2. What the user experiences

1. **One-time setup on a PC.** Plug in the headset and run `q2i-setup` (Windows/macOS/Linux). It installs Q2I, grants its permissions, and runs a health check. The PC is not needed after that.
2. **First launch.** Q2I shows a short setup screen:
   - Choose a debloat profile: Minimal, Balanced or Stock.
   - Choose whether to turn on *Shell mode*.
   - Choose whether to pause OS updates.
3. **Shell mode on.** After boot and unlock, Q2I opens automatically in its own VR environment. Quitting a game returns you to Q2I, not to Horizon Home. Turning Shell mode off returns the headset to normal.
4. **Inside Q2I:**
   - A single library of every app, including sideloaded ones, with search, favourites and sorting. No store rows, ads or Horizon promotions.
   - One-tap launch. Q2I applies that game's performance profile and closes background services first.
   - Settings: debloat toggles, performance profiles, update control, Shell mode, and shortcuts into Meta's own settings pages.
   - An "Update now" button: lifts the update pause, lets the OS update, then pauses again.
   - "Restore everything": returns every package and setting to how it was before Q2I.

## 3. Components

### 3.1 Shell mode ("runs like an OS")
- Q2I's VR app is an immersive Godot 4 OpenXR app, so it owns the full view in the same way a game does.
- A `BOOT_COMPLETED` receiver starts a foreground watcher service, which launches Q2I.
- The watcher reads app-switch events (UsageStats). When the user leaves an app and lands in Horizon Home, the watcher relaunches Q2I.
- Horizon Home stays installed underneath as the system fallback. It is never disabled.
- Crash guard: if Q2I fails to start 3 times within 2 minutes, Shell mode turns itself off.
- Limits we cannot change:
  - The Meta button still opens Meta's menu.
  - The boot logo, the lock screen, Guardian and system prompts stay Meta's.
  - Horizon Home briefly appears before Q2I opens.

### 3.2 Privileged bridge (shell access on the headset)
- At setup, the PC runs `adb tcpip 5555`. adbd then listens on localhost:5555 until the next reboot.
- Q2I connects to localhost:5555 with an embedded ADB client (dadb). The user accepts a one-time "Allow USB debugging?" prompt for Q2I's key. Q2I can then disable packages, put apps into deep sleep, set performance properties and stop processes.
- After a reboot, Q2I turns wireless debugging back on itself (`adb_wifi_enabled=1`, using `WRITE_SECURE_SETTINGS` from setup). It finds the TLS port over mDNS and connects with the same key. The key is already authorized, so no pairing code is needed. This needs the user to have accepted "always allow wireless debugging on this network" once. On a new Wi-Fi network, the prompt appears again.
- Fallback when that fails (new network, prompt dismissed): `q2i-setup --reconnect-only` from a PC.
- Without the bridge, Q2I still works read-only: disabled packages and deep-sleep buckets survive reboots. Only `debug.oculus.*` performance properties are lost, and Q2I tells the user plainly.
- Verified 2026-11-18: after a reboot the TLS route reconnected with no PC and no prompt. Over the TLS link, `tcpip:5555` can be re-enabled as well.

### 3.3 Debloat engine
- A package catalog (JSON, versioned by OS build). For each package:
  - Category: Horizon content, promotions, telemetry, social, store, media, system.
  - A plain description and what stops working when it is disabled.
  - A risk level and a `protected` flag.
- Profiles:
  - **Minimal:** everything optional is off. Store, social, Horizon Worlds, Explore, promotions, telemetry, assistant and ads are disabled.
  - **Balanced:** promotions, Explore, Horizon Worlds, telemetry and ads are off. Store, social, browser and TV stay on.
  - **Stock:** nothing is changed.
- Any package can be toggled individually. Meta features can always be switched back on, either per item or automatically on demand. Example: opening "Store" from Q2I re-enables it first.
- Before the first change, Q2I takes a snapshot of every package's original state. "Restore everything" replays that snapshot.
- Protected list, which can never be disabled: `vrshell`, `systemux`, `systemdriver`, `guardian*`, `vrruntimeservice`, the input, tracking and permission services, plus anything the catalog marks `protected`. Packages missing from the catalog are blocked by default.

### 3.4 Update control
- **Route A (ruled out 2026-11-18):** Q2I as device owner applying Android's `SystemUpdatePolicy`. Device owner is refused while accounts exist.
- **Route B (chosen): a local VPN that only applies to `com.oculus.updater`.** Q2I's VPN service lists the updater as its only app (`addAllowedApplication`), so no other app, the Store, login, casting or Air Link goes through it. Every packet the updater sends is answered at once with a failure: lookups get "no such name", connections get a reset. Q2I refuses to start when the updater shares its uid with other apps (only its own app uid of 10000 or more qualifies). If Q2I stops, Android removes the VPN and updates are allowed again (fail-open; no always-on or lockdown mode).
- **Paused by default:** onboarding offers "Pause system updates (recommended)", switched on; existing installs get one question on Overview.
- **Update now:** stops the pause for 24 hours, asks the updater to check at once (with the system connection: `cmd jobscheduler run -f com.oculus.updater 1`) and opens Meta's Software update page. Q2I pauses again when the build fingerprint changed after a restart, or after 24 hours, and says why in Activity.
- **Reminder:** after 30 days paused, Overview reminds the user that updates include security fixes (Update now, or remind again in 30 days). The security patch date is always shown in Settings > Updates.
- **Known gap:** a download that started before the pause, or in the seconds after a restart before the VPN is up, still installs at the next restart (`update_engine` runs as root, outside any VPN). Q2I reads uid 1061's download bytes (`dumpsys netstats --full --uid`) and tells the user plainly; it can't cancel it. The VPN starts from a direct-boot `LOCKED_BOOT_COMPLETED` receiver to narrow the window. The boot race result is recorded in section 1 after device check D5.
- **App auto-updates:** with the system connection, Q2I disables exactly three components of Meta's installer (`com.oculus.ocms/.updates.auto.AutoUpdateJobService`, `.AutoUpdateWhenChargingJobService`, `.AutoUpdateOnScreenOffAlarmReceiver`) and records their original state; undo runs `pm default-state` (or `pm enable`). The installer itself stays enabled, so the Store still installs and updates apps on request. Without the connection, the guided card asks the user to switch it off in Meta's settings.
- **Measured:** both are optimization records (`pause_os_updates`, `auto_update_apps`) with a baseline; Health shows the updater's background time and the number of automatic update runs before and after.
- **Later option ("strict mode"):** a DNS-only VPN for all apps that refuses lookups by owner uid (including root), only if D5 shows that the boot window leaks in practice.

### 3.5 Library / launcher
- Indexes every launchable app, including VR, 2D and sideloaded apps.
- Uses store cover art when it is cached on the device, otherwise app icons. Users can set custom covers.
- Search, favourites, recently played, hide, and sort by name / last played / size.
- Launches through standard intents.

### 3.6 Performance profiles
- Per-app and global settings: refresh rate (72/80/90/120), CPU/GPU level, eye-texture resolution and foveation level, all set through `debug.oculus.*` properties.
- Applied just before a game launches and reset when it exits.
- Optional "clean launch": force-stop optional Meta services and background apps before starting a game.
- Bundled default presets for common games, which users can edit.

### 3.7 Works while closed
Q2I does not need to stay open. Once a change is applied it stays in effect:

| Change | How it persists |
|---|---|
| Disabled packages | Stored by Android's package manager. Survives closing Q2I and rebooting. |
| Update pause | A small VPN service (its own process) keeps the updater offline; it starts before unlock after a restart. If Q2I stops, updates are allowed again. The disabled app auto-update components are stored by the package manager. |
| Performance defaults (`debug.oculus.*`) | Reset on reboot. A background boot receiver re-applies them through the bridge without opening the UI. |
| Per-game profiles, Shell mode watcher | A foreground background service applies profiles on game launch. It runs independently of the UI and has a minimal notification. |

- The UI is only needed to change settings.
- A background "drift check" runs after boot and after OS updates. If Meta re-enabled anything Q2I had disabled (for example after an OTA), Q2I disables it again and tells the user.

### 3.8 File manager (based on KFM)
A built-in file manager modelled on KFM, the user's existing file manager for mobile and PC. Built (essentials): a Files tab (also its own launcher entry, "Q2I Files") with places, breadcrumb, list/grid, type filter, sort, name search, KFM's selection rules (Select only adds, Edit selection removes), copy/move/rename/new folder/duplicate that never overwrite (` (1)` names), a 7-day trash in `/sdcard/Q2I/.Trash` with last-operation Undo, picture/video/text viewers, Details with a Quest-specific "what is this", APK install with OBB copy, captures by month and app, and storage per app. Shared storage is read with java.io; `Android/data` and `Android/obb` only through the bridge, as text commands (`FilePaths` holds the rules). Health's cleanup stays the only permanent delete outside Trash. Not built yet: game save backup/restore, mod folders, Wi-Fi transfer.
- Storage access:
  - Shared storage through `MANAGE_EXTERNAL_STORAGE`, granted at setup.
  - `Android/data` and `Android/obb` (needed for mods, saves and OBB files) through the shell bridge, since Android 14 blocks direct app access to them.
- Quest-specific features:
  - Install APKs (with OBB) directly.
  - Browse and share screenshots and recordings.
  - Back up and restore game saves.
  - Manage mod folders.
  - Show per-app storage usage.
- Transfer from a PC or phone over Wi-Fi (local web or SMB share) and over USB.
- Lives in the Q2I shell as a panel. It can also be opened on its own as a 2D app.

### 3.9 Safety and recovery
- A dry-run preview before any change is applied.
- A full action log, exportable for bug reports.
- A PC rescue script (`q2i-restore`) that re-enables every package, stops the update pause (removes Q2I's VPN permission and stops Q2I), turns Meta's automatic app updates back on, and uninstalls Q2I, without needing the headset's UI.
- A factory reset always fully reverts everything Q2I does.

### 3.10 Overview page ("what Q2I did for you")
The first screen of the control panel. Clean and readable at a glance:
- **Status header:** bridge connected, active profile, the number of disabled apps and apps in deep sleep, storage that could be freed, and Meta background processes now versus stock (27).
- **Suggestions:** cards with one-tap actions. For example:
  - "You haven't opened X in 45 days. It uses 3.2 GB." Uninstall.
  - "X runs in the background but you never open it." Put it to deep sleep.
  - "Meta switched Y back on after the update." Re-apply.
  - "Catalog verified on v209, you're on v210."
- **Recent changes** in plain language with Undo, for example "Put Horizon Worlds into deep sleep · 2 min ago · Undo".
- Built from the action log, the usage stats (`GET_USAGE_STATS`), storage stats and the drift check, by a deterministic, unit-tested insights engine in `core`.

## 4. Technology

- **Shell UI and environment:** Godot 4 (OpenXR + Meta vendor plugin). Small APK and fast startup.
- **System layer:** a Kotlin Android plugin inside the same APK, containing the bridge, debloat engine, watcher, updates, profiles and app index. Godot calls into it.
- **Setup and rescue tools:** cross-platform scripts first (PowerShell + bash), with a small GUI later if needed.
- **Repository layout:**
  ```
  Q2I/
    shell/        Godot project (VR environment + UI)
    core/         Kotlin Android plugin (system layer)
    catalog/      package catalog JSON per OS build
    tools/        setup / restore scripts
    spikes/       throwaway feasibility tests
  ```

## 5. Milestones

1. **Feasibility (remaining).**
   - Self-ADB bridge on the headset.
   - Device owner and update policy.
   - Boot auto-start and the watcher (prototype written, not yet run on the headset).
2. **Core without VR UI.** Kotlin layer + setup/restore scripts + a basic 2D control panel: debloat profiles, snapshot/restore, performance properties. Measure boot time and memory against the baseline (Horizon Home resumed at ~9.5 s of uptime; 27 Meta processes; ~3.9 GB free memory).
3. **Library + performance profiles** with game launch handling, plus background persistence (boot re-apply and drift check).
4. **File manager** (port from KFM).
5. **Shell mode:** the Godot VR environment, auto-start, watcher, crash guard.
6. **Update control** (Route A or B).
7. **Public release.**
   - Test across OS versions.
   - Catalog review.
   - Onboarding and documentation.
   - SideQuest listing.
   - Disclaimer: unofficial, reversible, not affiliated with Meta.

## 6. Risks

- Meta OS updates can add packages to the protected list, change package names or close the self-ADB route. The catalog is versioned by OS build, and Q2I refuses to apply changes on an untested build until the catalog covers it.
- Disabling the wrong package could break the headset's UI. This is mitigated by the protected list, the snapshot and the PC rescue script.
- Shell mode depends on relaunching after Horizon Home appears, so there is a short visible switch. This cannot be removed without root.
- Boot gets faster mainly from Horizon content, services and promotions no longer loading. Horizon Home itself still starts. Real gains will be measured, not promised.

## 7. Roadmap v2 (from first hands-on feedback, 2026-11-18)

Goal: Q2I should feel professional, be easy to use, and be clearly better than a stock Quest 2.

### 7.1 Full user control
- **Per-app overrides** that always win over profiles:
  - **Keep on:** for example, keep the Browser even in Minimal.
  - **Deep sleep**, **Turn off**, or **Follow profile** (the default).
- **Custom profile:** start from Minimal or Balanced and adjust it app by app. It's saved and can be renamed.
- Every plan shows each change, so the user can untick a line before applying.
- Overrides survive drift checks and updates. Q2I never re-applies something the user switched back on.

### 7.2 Optimizations (each one measured, never just claimed)
- **Background:** deep sleep for apps that wake the headset in the background, and stop Meta services that aren't needed.
- **Battery:** shorter auto-sleep when the headset is off your face, the Wi-Fi sleep feature, lower brightness where it helps, background sync limits, and fewer wakelocks and alarms from Meta services.
- **Performance:** per-game refresh rate, CPU/GPU level, foveation and texture size, plus a "clean launch" that closes background apps first.
- **Storage:** unused apps, caches, and large leftover OBB and data folders.
- Every optimization shows its measured effect: before/after battery drain per hour, background process count, free memory and boot time.

### 7.3 Diagnostics
- **Battery:**
  - current drain (mA and %/h)
  - estimated time left
  - temperature, charge cycles and battery health
  - a history chart
  - which apps used the most power, from batterystats, with the top wakelock holders
- **Thermals and performance:** CPU/GPU temperature and throttling state, and memory pressure.
- **Health report:** one-tap summary that can be exported.

### 7.4 Quality
- One design system: typography, spacing, states for loading, empty, error and read-only, plus confirmations and undo everywhere.
- Onboarding on first run.
- Clear plain-language text, with no jargon in the main UI.
- Unit tests for all logic in `core`, and on-device checks for the bridge and every command parser.
