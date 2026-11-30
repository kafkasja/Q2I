# Q2I

Q2I is an unofficial control panel for the Meta Quest 2. It runs on the headset as a 2D app and gives you a
clean library of your games and apps, lets you switch off or put to sleep the Meta apps you don't use, shows
what is draining your battery, and lets you decide when system updates install. Every Meta feature (Store,
social, Horizon Worlds, Link, Browser, TV) can stay available; nothing is removed, and every change can be
undone. Setup happens in the headset, no computer needed. After that it works on its own, without root.

> **On hold.** This project is paused for a while, maybe for good. There are no plans for new features, fixes or
> updates for new Horizon OS versions, and questions and bug reports may not get an answer. What's here works on
> the headset it was built and tested on; take it as it is.

> **Status: beta.** The app runs on a retail Quest 2, and its logic is covered by unit tests. Several features
> still need checks by someone wearing the headset; they are listed in
> [docs/device-test-plan.md](docs/device-test-plan.md). Use it knowing that.

**Contents:**
[Set up Q2I](#set-up-q2i) ·
[Popups you will see](#popups-you-will-see) ·
[Reconnecting](#reconnecting) ·
[Troubleshooting](#troubleshooting) ·
[How to undo everything](#how-to-undo-everything) ·
[Questions](#questions) ·
[Other ways to set up (advanced)](#other-ways-to-set-up-advanced) ·
[Features](#features) ·
[Requirements in detail](#requirements-in-detail) ·
[How the bridge works](#how-the-bridge-works) ·
[Safety and undo in detail](#safety-and-undo-in-detail) ·
[Known limits](#known-limits) ·
[Privacy](#privacy) ·
[For developers](#for-developers)

## Set up Q2I

Setup takes about 15 minutes the first time. Most of that is step 1, which you only do once. You don't need a
computer.

### What you need

- Your **Meta Quest 2**, charged to at least half, on **Wi-Fi**.
- Your **phone with the Meta Horizon app**, signed in with the account your headset uses.
- A way to install Q2I: an **APK installer app** from the Meta Horizon Store (no computer), or a **computer**
  with Chrome or Edge and a USB-C cable that carries data. See step 2.

### Step 1: Turn on developer mode (one time)

Developer mode is a switch from Meta that lets you install apps from outside the Store and lets Q2I do its work.
Q2I needs it.

**What Meta requires.** Meta requires a verified developer account to turn on developer mode (checked
November 2026):

- Your Meta account must be **registered as a developer** and **verified**. You verify once, with either a
  phone number that can get text messages (SMS) or a payment card. Nothing is charged; PayPal is not accepted.
- You must be **in a developer "team"** (Meta also calls it an organization). You can make your own; it is
  free and the name can be anything.

Do this:

1. On your phone, go to
   [developers.meta.com/horizon/manage/organizations/create](https://developers.meta.com/horizon/manage/organizations/create/)
   and log in with the same Meta account as your headset. Type any name (for example your name plus "Q2I")
   and create the team.
2. Go to [developers.meta.com/horizon/manage/verify](https://developers.meta.com/horizon/manage/verify/)
   and verify your account (text message or payment card).
3. On your phone, open the **Meta Horizon** app.
4. Tap the **headset icon** in the bar at the bottom.
5. Tap your **Quest 2** at the top of the screen.
6. Tap **Headset settings**.
7. Tap **Developer mode** and switch it **on**.
8. Restart the headset: hold its power button, then choose **Restart**.

If the switch says "Unexpected error" or isn't there, see [Troubleshooting](#troubleshooting).

### Step 2: Install Q2I

Pick one.

**A. In the headset, no computer.** The Quest can't install a downloaded app by itself, so you need a free
APK installer app from the Meta Horizon Store first.

1. In the headset, open the **Store** and search for an **APK installer** or **file manager that installs
   APKs**. Install one. (Meta sometimes makes these apps remove their install button, so read the reviews
   first. Q2I isn't connected to any of them.)
2. Open the headset's **Browser** and go to **https://github.com/kafkasja/Q2I/releases/latest**. Download
   **Q2I.apk**.
3. Open the installer app, find **Q2I.apk** in the **Download** folder and install it. If the headset asks,
   allow installing from that app.

**B. With a computer.** On a computer, open **Chrome** or **Edge**, go to
**https://kafkasja.github.io/Q2I/setup/**, plug the headset in with a USB-C data cable and follow the page.
It installs Q2I and does step 3 for you, so you can skip it. If the page doesn't work for you, see
[Set up with a PC or Mac](#set-up-with-a-pc-or-mac).

### Step 3: Set up Q2I in the headset

1. Open the **App Library** (the button with nine dots on the menu bar). At the top right is a menu that says
   **All**. Open it and choose **Unknown Sources**, then open **Q2I**.
2. Q2I shows a short introduction. On **Check access**, press **Set up in the headset**. (Later you find the
   same button in Q2I's **Settings**, under **Connection**.)
3. Do the steps on the screen. Q2I opens the headset's settings in a window next to it and ticks off each step
   by itself:
   1. **Wi-Fi** on.
   2. **Developer options**: on the "About" page, tap **Build number** 7 times.
   3. **Wireless debugging**: in Developer options, switch it **on**. If the headset asks, tick **"Always
      allow on this network"** and press **Allow**.
   4. **Pairing code**: tap the words **Wireless debugging**, then **Pair device with pairing code**. Keep the
      window with the 6 numbers open and type the numbers into Q2I. Press **Connect**.
   5. Q2I gives itself its permissions and shows a list of what worked.
4. Press **Done**. You can pick a profile now, or change nothing at all.

That's it. After a restart, Q2I reconnects by itself.

## Popups you will see

The headset shows these messages during setup and later. All of them are safe to accept for Q2I.

| What the popup says | When | What to press |
|---|---|---|
| **"Allow USB debugging?"** with **"Always allow from this computer"** | Only with the computer setup: when the computer connects, and once when Q2I first opens | Tick "Always allow from this computer", press **Allow** |
| **"Allow wireless debugging on this network?"** with **"Always allow on this network"** | The first time Q2I connects on a Wi-Fi network | Tick "Always allow on this network", press **Allow** |
| **"Connection request"**: "Q2I wants to set up a VPN connection that allows it to monitor network traffic. Only accept if you trust the source." | Only if you pause system updates and setup could not give this permission already | Press **OK**. Q2I's VPN only covers Meta's update app; see [Update control](#update-control) |
| Android's **"All files access"** page with **"Allow access to manage all files"** | Only if setup could not give file access and you use Files or storage cleanup | Switch it on, then go back |
| **"Allow Q2I to send you notifications?"** | Only when you turn on the charging reminder | Press **Allow** |

**Tip:** while one of these popups is open, games and other VR apps won't start. Answer the popup first.

## Reconnecting

Q2I talks to the headset through a "system connection" (see [How the bridge works](#how-the-bridge-works)).

- **After a restart:** Q2I reconnects by itself. You don't need to do anything.
- **On a new Wi-Fi network:** the headset asks **"Allow wireless debugging on this network?"**. Tick
  **"Always allow on this network"** and press **Allow**.
- **If Q2I says "Not connected" or "Wireless debugging is off":** open Q2I's **Settings**. Under
  **Connection**, press **Reconnect** (or **Turn on**). Make sure Wi-Fi is on.
- **If that still doesn't work:** in Q2I's **Settings**, under **Connection**, press **Set up in the headset** and
  do the steps again (you don't need to reinstall). With a computer, the browser page or Q2I-Setup
  (**2. Reconnect only**) also works.

Anything you already changed stays in place while Q2I is not connected. Q2I just can't make new changes.

## Troubleshooting

**Setting up in the headset**

- **Q2I says it can't see the pairing window.** In Developer options, tap the words **Wireless debugging**
  (not the switch), then **Pair device with pairing code**. Keep that window open while you type the code in
  Q2I.
- **"That code didn't work".** Check the 6 numbers. Each code works once; if the window closed, open it again
  for a new one.
- **Developer options or Wireless debugging isn't there.** Developer mode must be on first (step 1). Restart
  the headset after switching it on. Wireless debugging needs Wi-Fi.
- **The settings window opens on top of Q2I.** Move it to the side, or switch between the two windows; the
  code window must stay open.

**Setting up with a computer**

1. **The computer doesn't find the headset.**
   Switch the headset on and wake it up (press the power button once). Use the cable that came with the
   Quest 2, or another cable that carries data. Plug it straight into the computer, not into a USB hub or
   keyboard. Try another USB port. Check that developer mode is on (step 1), then restart the headset.
2. **"Allow USB debugging?" never shows up.**
   Unplug the cable, put the headset on, and plug the cable back in while you look. If it still doesn't come,
   switch developer mode off and on again in the phone app and restart the headset.
3. **I pressed Cancel (or forgot to tick "Always allow").**
   Unplug the cable and plug it back in. The question comes again.
4. **Developer mode is missing, or it says "Unexpected error".**
   Check that your developer account is verified and that you created a team (step 1). Update the Meta
   Horizon app, close it fully and open it again. Make sure the headset is on and on the same Wi-Fi as the
   phone. Meta's own server sometimes fails; try again later.
5. **Windows does not find the headset** (the other fixes didn't help).
   On Windows 10 and 11, Windows normally sets the headset up by itself. If it doesn't, install Meta's free
   **Oculus ADB Drivers** from
   [developers.meta.com/horizon/downloads/package/oculus-adb-drivers](https://developers.meta.com/horizon/downloads/package/oculus-adb-drivers/):
   unzip it, right-click the `.inf` file and choose **Install**. This needs an administrator account. Then
   unplug the headset and plug it back in.
6. **The browser page says "Another program is using the headset".**
   Close other tabs with the setup page and other Android tools (for example SideQuest or Meta Quest
   Developer Hub). Close any Q2I-Setup window. If it still happens, restart the computer.
7. **I can't find Q2I in the headset.**
   Apps that don't come from the Meta Store are in the App Library under **Unknown Sources**. If it isn't there, the
   install didn't finish: run the setup again and wait until it says it's done. If the headset is full,
   delete a game you don't play first.
8. **Q2I says "Read-only" or "Not connected".**
   See [Reconnecting](#reconnecting). In short: Settings, then **Reconnect**. If that fails, run the setup
   again and choose reconnect.
9. **Windows or macOS won't open Q2I-Setup.**
   Windows: on "Windows protected your PC", click **More info**, then **Run anyway**. On "The publisher
   could not be verified", click **Run**. macOS: if it says Apple could not verify the file, click **Done**,
   open **System Settings > Privacy & Security**, scroll down and click **Open Anyway**. Or see
   [macOS without the double-click](#macos).
10. **Setup says "No catalog for build ..."** (for example after a Meta update).
    Q2I still installs and works, but it won't switch Meta apps off on a system version it hasn't been
    checked on. Wait for a Q2I update, then install it the same way.

Still stuck? Open an issue on GitHub (the project is on hold, so it may not get an answer). Attach Q2I's health report (Health, then export) and say what the
setup showed. The report contains no network names, serial numbers or account names.

## How to undo everything

**In the headset (easiest):** open Q2I, go to **Settings**, then **Undo everything Q2I did**, and press
**Restore everything**. This switches every app back on, puts back sleep, performance, Do not disturb and
notification settings, stops the update pause, turns Meta's automatic app updates back on, turns the internet
filter off, switches Shell mode and the sleep guard off, and puts back Wi-Fi, Bluetooth, battery saver and normal
sleep. Then you can uninstall Q2I like any app: App Library, Unknown Sources, the three dots next to
Q2I, **Uninstall**.

**From a computer** (if the headset's screen is hard to use, or Q2I won't open): plug the headset in and use
the browser page's **Undo everything**, or double-click **Q2I-Restore** in the `tools` folder
(`Q2I-Restore.cmd` on Windows, `Q2I-Restore.command` on a Mac). It shows a menu:

1. Undo everything Q2I changed and keep Q2I installed.
2. Undo everything Q2I changed, then uninstall Q2I.
3. Only show what would be undone (changes nothing).
4. Quit.

It lists every change and asks **"Go ahead? [y/N]"** before it changes anything. It never restarts the
headset. Details: [Safety and undo in detail](#safety-and-undo-in-detail).

**Also:** a factory reset of the headset undoes everything Q2I did. To switch developer mode off, use the
same switch in the Meta Horizon app; do that after uninstalling Q2I, because Q2I needs developer mode.

## Questions

**Is it safe?**
Q2I refuses to touch the parts of the headset that make it work: the home screen, tracking, Guardian, the
controllers, the VR system and the permission system, plus every system app it doesn't know. It shows every
change before applying it, takes a snapshot first, and every change can be undone (see above). It deletes
nothing except files you delete yourself, and those go to a trash for 7 days. It is still beta software from
an independent project, so the [disclaimer](#disclaimer) applies.

**Does it void my warranty?**
Q2I doesn't root, unlock or modify the headset's system files. It uses developer mode, which Meta offers
to every owner, and Android's own settings. We can't promise how Meta support handles a particular case. If
you send the headset in for repair, undo everything and uninstall Q2I first, or do a factory reset.

**Do I need a computer?**
No. You can install Q2I with an APK installer app from the Store and set it up in the headset (see
[Set up Q2I](#set-up-q2i)). A computer is one option for installing, and a rescue if the headset's screen is
hard to use (see [How to undo everything](#how-to-undo-everything)). After setup, Q2I reconnects by itself
after restarts.

**What does it change on my headset?**
Only what you choose: which Meta apps are switched off or asleep, per-game performance settings, Do not
disturb during games, notification blocking per app, the update pause, and Meta's automatic app updates.
Setup itself installs Q2I, gives it the permissions listed under [Requirements in detail](#requirements-in-detail),
and switches on its system connection. Nothing is uninstalled.

**Does it phone home?**
No. Q2I has no telemetry, analytics, ads or accounts, and makes no internet connections. It uses the
network only to talk to the headset itself. Logs, battery history and reports stay on the headset unless you
export them. The browser setup page is a normal web page; GitHub, which hosts it, sees the visit like any
website. The PC setup downloads one thing only if you say yes: Google's adb tool, from Google.

**Can I still use the Store, Link, Air Link and my games?**
Yes. The Balanced profile keeps them on, and the update pause only affects Meta's system update app.

**Does it work on Quest 3 or Quest Pro?**
It isn't tested there. It is made for the Quest 2.

## Other ways to set up (advanced)

### Set up with a PC or Mac

This does the same as the browser page, with a small program you double-click. Use it if the browser page
doesn't work for you.

1. Download the newest `Q2I-<version>.zip` from the
   [Releases page](https://github.com/kafkasja/Q2I/releases). It contains `Q2I.apk`, a `tools` folder and a
   `catalog` folder.
2. **Extract** the zip. Windows: right-click it, **Extract All...**, **Extract**. Mac: double-click it.
   (Running it from inside the zip doesn't work.)
3. Plug the headset in and switch it on.
4. Open the `tools` folder and double-click **Q2I-Setup** (Windows: `Q2I-Setup.cmd`; Mac:
   `Q2I-Setup.command`).
5. A window opens and shows **"Step 1 of 7"** to **"Step 7 of 7"**. If it asks
   **"Download it now? [Y/n]"**, press Enter: it downloads Google's free adb tool (8 to 16 MB) into a
   `platform-tools` folder next to the scripts. Nothing is installed on the computer and no administrator
   rights are needed. If the headset asks "Allow USB debugging?", tick **"Always allow from this computer"**
   and press **Allow**.
6. When it says **"Setup complete."**, it tells you exactly what to do in the headset. That is
   [step 3](#step-3-open-q2i-in-the-headset) above. Press any key to close the window.

If Q2I is already installed, Q2I-Setup first asks what you want to do:
**1. Set up Q2I again** (also installs a newer Q2I.apk from the folder), **2. Reconnect only**,
**3. Close the open network port**, or **4. Quit**.

When the headset isn't found, the window says why in plain words: no headset seen, the headset waiting for
"Allow USB debugging?", developer mode off (on Windows it can tell when the headset is plugged in but
developer mode is off), a driver problem, or more than one device plugged in. After 3 minutes it asks
whether to keep waiting.

#### macOS

If double-clicking doesn't work (macOS blocks it, or it says you don't have permission): open **Terminal**
(press Cmd+Space, type Terminal, press Enter), type `bash ` (with a space after it), drag
`Q2I-Setup.command` from the `tools` folder into the Terminal window, and press Enter.

#### Linux

Open a terminal in the extracted folder and run `bash tools/Q2I-Setup.command` (or
`./tools/q2i-setup.sh --guided`). If it says adb has no permission to use the USB device, install your
distribution's `android-udev-rules` (or `android-sdk-platform-tools-common`) package, then unplug and plug
the headset back in.

### Command line

The launchers run these scripts, which you can also run yourself. Windows (PowerShell):

```
powershell -ExecutionPolicy Bypass -File tools\q2i-setup.ps1
```

macOS / Linux:

```
./tools/q2i-setup.sh
```

The setup installs an APK (in this order: `-Apk <file>` / `--apk <file>`; the release build in the
repository; `Q2I.apk` or `Q2I-<version>.apk` next to the `tools` folder or inside it, the newest if there are
several; the debug build), grants Q2I's permissions, switches on the bridge and runs a health check.

| PowerShell | bash | What it does |
|---|---|---|
| `-Apk <file>` | `--apk <file>` | Install this APK |
| `-DryRun` | `--dry-run` | Print the commands that would change the headset, change nothing |
| `-ReconnectOnly` | `--reconnect-only` | Only switch the bridge back on (new Wi-Fi network, or wireless debugging declined) |
| `-CloseTcp` | `--close-tcp` | Close port 5555 once Q2I shows "Connected" (USB only) |
| `-Address <ip[:port]>` | `--address <ip[:port]>` | Connect over Wi-Fi instead of USB |
| `-Serial <serial>` | `--serial <serial>` | Pick a device when several are connected |
| `-AdbPath <file>` | `--adb <file>` | Use this adb |
| `-Guided` | `--guided` | Introduction and menu, as when double-clicked |

Exit codes: 0 ok, 1 error, 2 not a Quest, 3 install failed (or no APK found), 4 usage access could not be
granted, 5 finished but the health check found problems.

adb is looked for on `PATH`, in `ANDROID_HOME` / `ANDROID_SDK_ROOT`, in the default Android SDK folders, in
`platform-tools` in your home and Downloads folders, and in `tools/platform-tools`. If none is found and
someone can answer, the script offers to download
`https://dl.google.com/android/repository/platform-tools-latest-{windows,darwin,linux}.zip` into
`tools/platform-tools`, checks that it unpacks and that adb runs, and uses it. It never installs anything
system-wide.

**Port 5555:** the setup leaves port 5555 open to your local network until the headset restarts. Once Q2I
shows "Connected", you can close it with the headset on USB: choose **3** in Q2I-Setup, or run
`tools\q2i-setup.ps1 -CloseTcp` / `./tools/q2i-setup.sh --close-tcp`.

**Use release builds for everyday use.** A debug build is debuggable, so anyone with USB access to the
headset can read Q2I's connection key from it. Builds made by the CI are debug builds, meant for testing only.

The restore script works the same way; see [Safety and undo in detail](#safety-and-undo-in-detail).

## Features

### Home
- Opens first. The headset at a glance: battery (level, time left or time to full, drain per hour, temperature,
  health and charge cycles), controller batteries, storage (free of total, games and apps, videos, photos), memory
  and how many Meta apps run, heat, Wi-Fi (signal, band, link speed, drops in 24 h), play time (today, this
  week, last 2 weeks, most played) and the system (Horizon OS version, update pause, security patch, time since
  the last restart, Q2I's connection). Each tile opens its details.
- What Q2I did (apps turned off or asleep, the profile), its top suggestions, each with a button, and the latest
  changes with Undo.

### Library
- Every launchable app in one list, including sideloaded ones, with no store rows, ads or promotions.
- Search (typing "bs" finds Beat Saber), filters, sorting by name, last played or size, favourites, hidden
  apps, a "Continue playing" row and custom covers.
- One-tap launch. Optionally closes background apps first ("clean launch") and shows how much memory that
  freed.
- Per-game performance settings (refresh rate, CPU/GPU level, eye-texture size, foveation), applied when the
  game starts and put back when it ends.
- Game presets: pick Smooth, Balanced, Sharp or Long battery for a game with one tap, keep Meta's default,
  or choose Custom for the detailed controls. Each preset says what it costs (for example "Smoother motion,
  uses more battery"), and the game's card shows which one it uses. "Tune all my games" in the Library gives
  every VR game a preset at once: start from Balanced, Prefer smooth or Prefer battery, check or change each
  game in the list, then apply. Games with your own custom settings keep them, and Undo puts every game back.
- Tip: to reach Q2I faster, open it once, then drag its icon from the app library onto the dock.
- Quiet mode: turns on Do not disturb for games started from Q2I and puts it back afterwards. Meta's own
  pop-ups may ignore it.
- Play time (Library > Play time): how long you played each game today, this week, in the last 2 weeks, this
  month and in all time, your best day, per day for the last 7 days or 2 weeks, per week for the last 4 weeks,
  and your most played games (this week, last 2 weeks, last 30 days, all time). All time also includes play
  from before you installed Q2I, from the headset's own records (marked "about"). Games started from Meta's
  menu count too; time with the headset off your head doesn't. Each game's options show "Played 3 h this week,
  5 h in the last 2 weeks. 20 h in all".
  The headset only keeps the details for about a week, so Q2I saves daily totals and your history keeps
  growing. Optional daily goal with a gentle reminder (off unless you set one).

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
- Recording quality (Files > Captures): **Default (Meta)**, **Sharp** (wide 1920 x 1080, best for YouTube),
  **Small files** (good for sending) or **Smooth motion** (every frame instead of every second one). Q2I sets
  it again after each restart; choose Default or Undo everything to go back.
- Access to `Android/data` and `Android/obb` through the bridge, since Android 14 blocks apps from reading
  them directly.

### Saved games
- When you uninstall a game, Q2I can keep a copy of its saves first ("Keep a copy of my saves", ticked when it
  finds some). The copy goes to `Q2I/Saves` on the headset; caches, logs and downloaded game content are left
  out, so it stays small. If the copy fails, Q2I asks before it uninstalls anything.
- After you reinstall the game, open it once, then go to **Library > Files > Saved games** and press
  **Restore**. This overwrites the game's current saves, so Q2I keeps a copy of those first and offers Undo.
- Games that use Meta's cloud backup may also have their saves online. Q2I can't see those, and some games keep
  saves where no other app can reach them.

### Internet filter
- **Settings > Internet** can block ads and trackers, or adult websites too ("Family filter"), on the whole
  headset, using AdGuard's free DNS servers. You can also type the name of your own DNS server (NextDNS,
  Control D and similar).
- After every switch Q2I checks that Meta's servers still answer, and switches back by itself if they don't.
- Ads in some free games may stop loading and a few links may not open: turn it off if something stops working.
  Off puts back exactly what the headset had before, and so do Undo everything and the restore script.

### Shell mode (optional)
- Q2I can open by itself after you unlock the headset and after you quit a game, so it works like your home
  screen. If Q2I fails to open 3 times in 2 minutes, Shell mode switches itself off. You can switch it off in
  Settings, and Restore everything (or the restore script) switches it off too.

### Device controls
- Restart and Power off buttons.
- Shortcuts to Meta's own settings pages, for settings Q2I can't change itself.

### Sleep and downloads
- **Games limited to 45 fps:** Meta's Power Saving mode makes games run at 45 frames per second. Q2I checks for
  it and shows a card on Home, in the game's details and in Game settings, with a button to Meta's Power page
  (Settings > Power > Power Saving). If Android's own battery saver is on, Q2I can switch it off for you, with
  Undo. Choose "I want battery saver on" and Q2I stops asking.
- **Keep awake while downloading:** downloads pause when the headset sleeps. When a game or app is downloading,
  Q2I offers to keep the headset awake until it is done (3 hours at most), and can do it by itself (Settings >
  Sleep and downloads). The screen stays on and uses battery, so plug in if you can.
- **Sleep guard** (all off until you switch them on): power the headset off after 2, 4, 8 or 12 hours asleep,
  and turn Wi-Fi or Bluetooth off while it sleeps. Everything is turned back on as it was when you wake the
  headset. Wi-Fi is only turned off when Q2I can turn it back on by itself (its backup connection, opened by the
  setup on a computer, is open); Bluetooth headphones and gamepads reconnect after waking.

## Screenshots

Screenshots will be added before the first public release.

## Requirements in detail

- A Meta Quest 2 on Horizon OS (Android 14). Tested on Horizon OS v210. The bundled package catalog is for
  v209; Q2I warns about the difference and never re-applies changes automatically on a version it hasn't
  been checked on.
- Developer mode switched on for the headset (in the Meta Horizon phone app); see
  [step 1](#step-1-turn-on-developer-mode-one-time).
- To install Q2I: an APK installer app from the Meta Horizon Store, or a computer with Chrome or Edge (browser
  setup), or Windows, macOS or Linux with `adb` (Android platform-tools; the PC setup can download it for you),
  and a USB data cable. Setting Q2I up after that needs no computer.
- The headset on Wi-Fi.

Permissions setup gives Q2I (only usage access is required; without an optional one, Q2I still works with
less detail):

| Permission | What it is for |
|---|---|
| Usage access (`GET_USAGE_STATS`, required) | Which apps you use |
| `WRITE_SECURE_SETTINGS` | Switching wireless debugging back on after a restart, so Q2I reconnects without a PC |
| `PACKAGE_USAGE_STATS` | Running apps in Health without the bridge |
| `DUMP` | Heat, controllers and the sleep list in Health without the bridge |
| `BATTERY_STATS` | Battery details |
| All files access (`MANAGE_EXTERNAL_STORAGE`) | Files, and finding old recordings, downloads and duplicate APKs |
| Notifications (`POST_NOTIFICATIONS`) | The charging reminder |
| VPN (`ACTIVATE_VPN`) | The system update pause, without the "Connection request" popup |

Quest 3, Quest Pro and other headsets are not tested.

## How the bridge works

Most of what Q2I does (switching apps off, reading battery statistics, restarting) needs the same shell
access that `adb` has from a PC. Q2I gets it from the headset itself: it uses Android's wireless debugging,
finds the local debugging port on the headset, and connects to it with its own key. You authorize that key
once: in the headset, by typing the 6-digit pairing code from "Pair device with pairing code" into Q2I (Q2I
finds the pairing port itself over mDNS, `_adb-tls-pairing._tcp`, and pairs the way `adb pair` does); or, with
the computer setup, with the second "Allow USB debugging?". After pairing in the headset, Q2I uses the new
connection to give itself the same permissions the computer setup gives (the table above). The connection stays on the headset (`127.0.0.1` or its
own Wi-Fi address). After a restart, Q2I switches wireless debugging back on and reconnects on its own, with
no PC and no prompt (tested on the headset), as long as you are on a network where you accepted "always
allow". You can turn that off in Settings ("Reconnect automatically after restart"); Q2I then only
reconnects when you press Reconnect. Without the bridge Q2I still works read-only, and changes already made
(apps turned off or asleep) stay in place.

The computer setup also runs `adb tcpip 5555`, so the headset's debugging service listens on port 5555 until the next
restart. Q2I can use it on `localhost` right after setup. Close it with `-CloseTcp` / `--close-tcp` (or
choice 3 in Q2I-Setup) once Q2I shows "Connected".

## Safety and undo in detail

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
- **Rescue from a PC**, without using the headset's screen: `Q2I-Restore` (double-click), or

  ```
  powershell -ExecutionPolicy Bypass -File tools\q2i-restore.ps1 -DryRun
  powershell -ExecutionPolicy Bypass -File tools\q2i-restore.ps1
  powershell -ExecutionPolicy Bypass -File tools\q2i-restore.ps1 -Uninstall
  ```

  or `./tools/q2i-restore.sh` with `--dry-run` / `--uninstall`. Other options: `-Yes` / `--yes` (don't
  ask), `-StateFrom <folder>` / `--state-from <folder>` (use state files saved by an earlier run; every run
  saves a copy and prints where), `-Address`, `-Serial`, `-AdbPath` / `--adb`, `-Guided` / `--guided`.
  It reads Q2I's state files from the headset (snapshot, applied changes, optimizations, update pause, quiet
  mode, notification blocking, internet filter) and runs only fixed commands with checked values: it re-enables packages,
  puts back standby buckets and background-run settings, allows system updates and Meta's automatic app
  updates again, lets blocked apps notify again, puts Do not disturb and Private DNS back, and switches Shell mode off. It
  never reboots the headset and never touches packages that the snapshot, the applied list or the catalog
  don't mention. Exit codes: 0 ok, 1 error, 2 not a Quest, 3 cancelled, 4 some commands failed.
- After uninstalling, Q2I's connection key stays authorized until you revoke USB debugging authorizations in
  the headset's developer settings.
- A factory reset also undoes everything Q2I did.

## Known limits

Q2I has no root access. That means:

- The Meta button still opens Meta's menu. The boot logo, lock screen, Guardian and system prompts stay
  Meta's.
- Q2I can't replace Horizon Home as the system's registered home app; Meta blocks other home apps. Shell
  mode opens Q2I on top of it instead.
- Performance settings are lost at each restart; Q2I re-applies them through the bridge after boot.
- An update that Meta already downloaded, or that starts downloading in the seconds after a restart before
  the pause is up, still installs at the next restart. Q2I tells you when this happened; it can't cancel it.
- Some settings, like auto-sleep, can only be changed in Meta's own settings. Q2I opens the right page.
- The immersive VR shell described in [PLAN.md](PLAN.md) is not built yet; today Q2I is a 2D panel.

## Performance of Q2I itself

Measured on a Quest 2: the release APK is about 5.5 MB, and it cold-starts in 0.19 to 0.23 s (0.15 to
0.16 s after the baseline profile is compiled). A debug build is about 40 MB and takes about 1.3 s.

## Privacy

Q2I makes no internet connections. Its only network use is the local debugging connection to the headset
itself. It has no telemetry, analytics, ads or accounts. Everything it records (logs, battery history,
reports) stays on the headset, unless you export a health report yourself. The PC setup scripts connect to
the internet only to download Google's platform-tools, and only after you agree.

## Disclaimer

Q2I is an unofficial project. It is not affiliated with, endorsed by or supported by Meta. "Meta", "Quest"
and "Horizon" are trademarks of Meta Platforms, Inc. Q2I changes system settings through Android's debugging
interface. It is designed to be reversible, but you use it at your own risk.

## For developers

See [BUILDING.md](BUILDING.md) for building, signing, the release zip layout and installing a build. In short,
with JDK 17 or newer and the Android SDK (platform 36):

```
./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug
```

The project's design, device research and file formats are in [PLAN.md](PLAN.md), `research/` and
`catalog/SCHEMA.md`.

## Status

On hold since November 2026: no active development, and new Horizon OS versions may stop parts of it from
working (Q2I goes read-only on a system version its catalog doesn't cover). Issues and pull requests may stay
unanswered. You're welcome to fork it.

Beta. Library, debloat, Health, update control, Files and device controls are built and run on the
headset. The checks that still need someone wearing the headset are in
[docs/device-test-plan.md](docs/device-test-plan.md), including the setup in the headset and the Home tiles,
which haven't been tried on a headset yet.

## License

To be decided. Until a license is added, no license is granted.
