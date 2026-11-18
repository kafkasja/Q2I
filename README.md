# Q2I

Q2I is an unofficial control panel for the Meta Quest 2. It runs on the headset as a 2D app and gives you a
clean library of your games and apps, lets you switch off or put to sleep the Meta apps you don't use, shows
what is draining your battery, and lets you decide when system updates install. Every Meta feature (Store,
social, Horizon Worlds, Link, Browser, TV) can stay available; nothing is removed, and every change can be
undone. It needs a PC once, for setup. After that it works on its own, without root.

> **Status: beta.** The app runs on a retail Quest 2, and its logic is covered by unit tests. Several features
> still need checks by someone wearing the headset; they are listed in
> [docs/device-test-plan.md](docs/device-test-plan.md). Use it knowing that.

## Features

### Library
- Every launchable app in one list, including sideloaded ones, with no store rows, ads or promotions.
- Search (typing "bs" finds Beat Saber), filters, sorting by name, last played or size, favourites, hidden
  apps, a "Continue playing" row and custom covers.
- One-tap launch. Optionally closes background apps first ("clean launch") and shows how much memory that
  freed.
- Per-game performance settings (refresh rate, CPU/GPU level, eye-texture size, foveation), applied when the
  game starts and put back when it ends.
- Quiet mode: turns on Do not disturb for games started from Q2I and puts it back afterwards. Meta's own
  pop-ups may ignore it.

### Debloat profiles and per-app control
- Profiles: **Minimal** (everything optional off), **Balanced** (promotions, Explore, Horizon Worlds,
  telemetry and ads off; Store, social, Browser and TV stay on), **Stock** (nothing changed), and your own
  custom profiles built from Minimal or Balanced.
- Per app: Follow profile, Keep on, Deep sleep (the app still opens when you start it, but can't run in the
  background) or Turn off. Your per-app choice always wins over the profile.
- Every change is shown as a preview first. You can untick any line before applying.
- Per-app notification blocking.
- If a Meta update switches something back on, Q2I tells you and lets you choose: re-apply or keep it on.

### Health, battery diagnostics and measured optimizations
- Battery: level, live current draw, drain per hour when idle and in use, estimated time left, temperature,
  charge cycles and health, and a history chart.
- Heat and throttling, free memory, Meta processes running, and which apps use the most power in the
  background.
- Storage: categories, caches, old recordings, duplicate APKs, leftover folders of uninstalled apps.
- Reports: overnight drain while the headset was put away, controller battery history, why a game closed
  (and, with the bridge, its frame rate), and a Wi-Fi check for Air Link and Virtual Desktop.
- Optimizations are recorded with a baseline and show their measured effect on your headset after at least
  6 hours each side. Q2I does not show an effect it hasn't measured. Examples: deep sleep for background
  apps, turning off Meta's automatic app updates, clearing caches, and a shorter auto-sleep time (you change
  it in Meta's settings; Q2I opens the page and checks the result).
- An exportable plain-text health report. It contains no network names or addresses, serial numbers,
  account names or package names.
- Optional charging reminder at 80 % (Q2I can't stop charging).

### Update control
- Pause system updates: a local VPN that applies to Meta's updater app only. No other app, including the
  Store, login, casting and Air Link, goes through it. If Q2I stops, updates are allowed again.
- "Update now": lifts the pause for one update, then pauses again.
- A final-update planner for Quest 2's end of support (stay on this version, update when Q2I supports the
  new version, or always allow), with reminders that updates include security fixes.
- After an update, a list of what Meta added, removed or switched back on.

### Files
- A file manager for the headset's storage: list and grid views, search, copy, move, rename, new folder.
  Copies and moves never overwrite; deleted files go to a 7-day trash with Undo.
- Picture, video and text viewers, APK install (with OBB files), captures grouped by month and app, and
  storage used per app.
- Access to `Android/data` and `Android/obb` through the bridge, since Android 14 blocks apps from reading
  them directly.

### Device controls
- Restart and Power off buttons.
- Shortcuts to Meta's own settings pages, for settings Q2I can't change itself.

## Screenshots

Screenshots will be added before the first public release.

## Requirements

- A Meta Quest 2 on Horizon OS (Android 14). Tested on Horizon OS v210. The bundled package catalog is for
  v209; Q2I warns about the difference and never re-applies changes automatically on a version it hasn't
  been checked on.
- Developer mode switched on for the headset (in the Meta Horizon phone app).
- A PC (Windows, macOS or Linux) with `adb` (Android platform-tools) and a USB cable, once, for setup.
- The headset on Wi-Fi.

Quest 3, Quest Pro and other headsets are not tested.

## Install and set up

1. Get the APK. Signed release builds will be published on the Releases page. Until then, build it yourself
   (see [Building](#building)). Builds made by the CI are debug builds, meant for testing only (see the note
   below).
2. Switch on developer mode, plug the headset into the PC, put it on and accept "Allow USB debugging".
3. Run the setup script from the `tools` folder:

   Windows (PowerShell):

   ```
   powershell -ExecutionPolicy Bypass -File tools\q2i-setup.ps1
   ```

   macOS / Linux:

   ```
   ./tools/q2i-setup.sh
   ```

   It installs the newest APK it finds in the repository (release first, then debug, then `q2i.apk` next to
   the script; pass `-Apk <file>` / `--apk <file>` to choose one), grants Q2I's permissions, switches on the
   bridge and runs a health check. Add `-DryRun` / `--dry-run` to see the commands without running them.
4. Put the headset on and open Q2I (Library > Unknown Sources). The headset asks "Allow USB debugging?":
   this is Q2I itself connecting, so tick "Always allow from this computer" and press Allow. If it asks
   "Allow wireless debugging on this network?", tick "always allow" and accept; that is what lets Q2I
   reconnect after a restart. The four-step introduction then lets you pick a profile, or change nothing.
5. The setup leaves port 5555 open to your local network until the headset restarts. Once Q2I shows
   "Connected", you can close it with the headset on USB: `tools\q2i-setup.ps1 -CloseTcp` or
   `./tools/q2i-setup.sh --close-tcp`.

You only need the PC again if you move the headset to a new Wi-Fi network or decline the wireless debugging
prompt. In that case, plug it in and run the setup script with `-ReconnectOnly` / `--reconnect-only`.

Use release builds for everyday use. A debug build is debuggable, so anyone with USB access to the headset
can read Q2I's connection key from it.

## How the bridge works

Most of what Q2I does (switching apps off, reading battery statistics, restarting) needs the same shell
access that `adb` has from a PC. Q2I gets it from the headset itself: it uses Android's wireless debugging,
finds the local debugging port on the headset, and connects to it with its own key, which you authorized
during setup. The connection stays on the headset (`127.0.0.1` or its own Wi-Fi address). After a restart,
Q2I switches wireless debugging back on and reconnects on its own, with no PC and no prompt (tested on the
headset), as long as you are on a network where you accepted "always allow". Without the bridge Q2I still
works read-only, and changes already made (apps turned off or asleep) stay in place.

## Safety and undo

- **Never touched:** the Horizon system UI, the system driver, Guardian, the VR runtime, the input, tracking
  and permission services, and anything the catalog marks protected. Q2I refuses to switch these off or put
  them to sleep. System packages that aren't in the catalog are treated as protected too.
- **Nothing is uninstalled or deleted** except files you delete yourself (and those go to the trash first)
  and cleanup you confirm in Health.
- **A snapshot first:** before its first change, Q2I records the original state of every package it might
  touch.
- **Undo:** every change can be undone from the snackbar or from Activity.
- **Restore everything** (Settings > "Undo everything Q2I did") switches every package back on, puts back
  sleep settings, performance settings, Do not disturb and notification permissions, stops the update pause
  and turns Meta's automatic app updates back on. Your per-app preferences are kept.
- **Rescue from a PC**, without using the headset's screen:

  ```
  powershell -ExecutionPolicy Bypass -File tools\q2i-restore.ps1 -DryRun
  powershell -ExecutionPolicy Bypass -File tools\q2i-restore.ps1
  powershell -ExecutionPolicy Bypass -File tools\q2i-restore.ps1 -Uninstall
  ```

  or `./tools/q2i-restore.sh` with `--dry-run` / `--uninstall`. It reads Q2I's state files from the headset
  and runs only fixed commands with checked values. It never reboots the headset.
- A factory reset also undoes everything Q2I did.

## Known limits

Q2I has no root access. That means:

- The Meta button still opens Meta's menu. The boot logo, lock screen, Guardian and system prompts stay
  Meta's.
- Q2I can't replace Horizon Home as the home screen; Meta blocks other home apps. Q2I runs on top of it.
- Performance settings are lost at each restart; Q2I re-applies them through the bridge after boot.
- An update that Meta already downloaded, or that starts downloading in the seconds after a restart before
  the pause is up, still installs at the next restart. Q2I tells you when this happened; it can't cancel it.
- Some settings, like auto-sleep, can only be changed in Meta's own settings. Q2I opens the right page.
- The immersive VR "shell" mode described in [PLAN.md](PLAN.md) is not built yet; today Q2I is a 2D panel.

## Performance of Q2I itself

Measured on a Quest 2: the release APK is about 5.5 MB, and it cold-starts in 0.19 to 0.23 s (0.15 to
0.16 s after the baseline profile is compiled). A debug build is about 40 MB and takes about 1.3 s.

## Privacy

Q2I makes no internet connections. Its only network use is the local debugging connection to the headset
itself. It has no telemetry, analytics, ads or accounts. Everything it records (logs, battery history,
reports) stays on the headset, unless you export a health report yourself.

## Disclaimer

Q2I is an unofficial project. It is not affiliated with, endorsed by or supported by Meta. "Meta", "Quest"
and "Horizon" are trademarks of Meta Platforms, Inc. Q2I changes system settings through Android's debugging
interface. It is designed to be reversible, but you use it at your own risk.

## Building

See [BUILDING.md](BUILDING.md). In short, with JDK 17 or newer and the Android SDK (platform 36):

```
./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug
```

The project's design, device research and file formats are in [PLAN.md](PLAN.md), `research/` and
`catalog/SCHEMA.md`.

## Status

Beta. Library, debloat, Health, update control, Files and device controls are built and run on the
headset. The checks that still need someone wearing the headset are in
[docs/device-test-plan.md](docs/device-test-plan.md). Bug reports with an exported health report and the
Activity log are welcome.

## License

To be decided. Until a license is added, no license is granted.
