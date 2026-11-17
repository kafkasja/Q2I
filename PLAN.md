# Q2I — Plan

Q2I is a Meta Quest 2 app that replaces the Horizon experience with a fast, clean shell. Every Meta feature (Store, social, Horizon Worlds, Link, Browser, TV) stays available, but nothing is forced on the user. Target: public release via SideQuest and GitHub.

## 1. Verified device constraints (Quest 2, Horizon OS on Android 14 / SDK 34)

Tested on a retail Quest 2 on 2026-11-17. Every change was reverted afterwards.

| Capability | Result | Consequence |
|---|---|---|
| `pm disable-user` from the ADB shell | Works on most Meta packages (Horizon Worlds, Explore, Store, Social, Assistant, promotions, metrics, ad ID) | Debloat is feasible and reversible |
| Disabling `com.oculus.vrshell` | **Allowed. That is dangerous** | Hard-coded protected list is required |
| Disabling `com.oculus.updater` | Blocked (protected package) | Update control needs another route (section 3.4) |
| `setprop debug.oculus.*`, `settings put` | Works from the shell; properties reset on reboot | Performance profiles are feasible; they must be re-applied after boot |
| Third-party HOME app | **Blocked.** Meta filters third-party HOME activities; the HOME role is locked to `com.oculus.systemux` | Q2I cannot replace Horizon Home; it runs on top of it (section 3.1) |
| Device owner (`dpm set-device-owner`) | Not tested yet (headset was locked); 6 Meta accounts on the device may block it | Open question |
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

### 3.2 Privileged bridge (shell access without a PC)
- At setup, the PC grants `WRITE_SECURE_SETTINGS`.
- Q2I can then switch on wireless debugging itself, pair with the headset's own `adbd` over localhost, and run shell commands. This uses an embedded ADB client library such as libadb-android.
- This is what lets Q2I disable packages, set performance properties and stop processes at any time, including after a reboot.
- Fallback: support Shizuku if the self-pairing route fails on a given OS build.
- **To verify first.** Whether Horizon OS keeps wireless debugging available and whether localhost pairing works.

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
- **Route A:** Q2I as device owner, applying Android's `SystemUpdatePolicy` (postpone/freeze). "Update now" clears the policy. This only works if `set-device-owner` succeeds despite the Meta accounts on the device and Meta's updater honours the policy. **To test.**
- **Route B (fallback):** block the update download servers with a local DNS filter (VpnService) while updates are paused. "Update now" lifts the block.
- Updates are paused by default, and Q2I shows a notice when an update is available.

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
| Update pause | Device-owner policy is stored by Android. With the DNS fallback, a lightweight background VPN service keeps the block in place. |
| Performance defaults (`debug.oculus.*`) | Reset on reboot. A background boot receiver re-applies them through the bridge without opening the UI. |
| Per-game profiles, Shell mode watcher | A foreground background service applies profiles on game launch. It runs independently of the UI and has a minimal notification. |

- The UI is only needed to change settings.
- A background "drift check" runs after boot and after OS updates. If Meta re-enabled anything Q2I had disabled (for example after an OTA), Q2I disables it again and tells the user.

### 3.8 File manager (based on KFM)
A built-in file manager modelled on KFM, the user's existing file manager for mobile and PC. The feature set and UI will be ported from KFM; details come from the KFM source and design.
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
- A PC rescue script (`q2i-restore`) that re-enables every package, clears Q2I's update policy and device-owner status, and uninstalls Q2I, without needing the headset's UI.
- A factory reset always fully reverts everything Q2I does.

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
