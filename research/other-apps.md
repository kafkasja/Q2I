# Q2I competitor and inspiration research

Date: 2026-11-18. Scope: Quest tweakers, launchers and debloat tools, plus Android ADB/Shizuku optimizers. Piracy tools (Rookie/VRP and similar) are left out on purpose.

Legend: **[V]** = verified in a cited source. **[U]** = unverified (community claim, my inference, or not found in a primary source). **[GK]** = general knowledge about the tool that I did not re-verify this session.
Effort: S = about a day or less, M = a few days, L = a week or more.

Note on OS numbering: QGO's changelog now refers to Horizon OS builds as "HzOS 203 to 207" (2026), so Q2I's "v210" fits that scheme. Many community posts about `debug.oculus.*` properties date from 2021 to 2023 and say nothing about v2xx builds. **Anything not listed in Meta's current docs needs testing on the device before we ship it.**

---

## 1. Quest system properties people tweak: what still works

Meta's current docs page (Android/Unity/Unreal "ts-systemproperties") still lists these properties [V] ([Meta docs](https://developers.meta.com/horizon/documentation/native/android/ts-systemproperties/)):

| Property | Values (Quest 2) | Notes |
|---|---|---|
| `debug.oculus.refreshRate` | 60, 72, 80, 90, 120 | Documented. The higher modes QGO added in 2026 (96/144/160/180/200 Hz) are **Quest 3 only and need HzOS ≥ 207** [V] ([QGO changelog](https://anagan79.itch.io/quest-games-optimizer/devlog/360224/changelog)) |
| `debug.oculus.textureWidth` / `textureHeight` | default 1440 x 1584 | Global, not per-app. Per-app behaviour requires watching which app is in front and swapping values (this is how QGO/QGT work) [V] ([itch thread](https://anagan79.itch.io/quest-games-optimizer/devlog/884904/v1223-is-available-and-fixes-among-other-things-the-problems-caused-by-v74)) |
| `debug.oculus.cpuLevel` / `gpuLevel` | "set by app" | Docs give no range. The community reports 0-4 normally, and sometimes 5 [U] ([gamedev.net](https://www.gamedev.net/tutorials/programming/general-and-gameplay-programming/the-little-known-secrets-of-unity-oculus-cpugpu-performance-levels-r5344/), [Meta forum](https://communityforums.atmeta.com/discussions/dev-quest/setting-gpu-level-on-quest-2/833188)). QGT 1.9 says fixed levels are "obsolete" because the OS adapts clocks itself, and its overclocker pushes above the stock max of 4-5 for about 1.2x [V] ([QGT 1.9.0](https://threethan.itch.io/quest-game-tuner/devlog/927196/190-adaptive-overclocking-new-settings-more)) |
| `debug.oculus.foveation.dynamic` | 0/1 | Documented. Must be 0 before `foveation.level` takes effect [V] |
| `debug.oculus.foveation.level` | 0 Off, 1 Low, 2 Med, 3 High (4 HighTop) | In Meta's FFR docs [V] ([Meta FFR](https://developers.meta.com/horizon/documentation/native/android/os-fixed-foveated-rendering/)) |
| `debug.oculus.fullRateCapture`, `enableVideoCapture`, `capture.width/height/bitrate` | | Documented [V]. Also used by community: `capture.fps` [U] ([gist](https://gist.github.com/cvan/54535a41db8a67d0370971f6e393675d)) |
| `debug.oculus.adaclocks.force`, `debug.oculus.phaseSync`, `debug.oculus.swapInterval`, `debug.oculus.eyeFov*` | | Community only [U] ([realmofespionage wiki](https://wiki.realmofespionage.xyz/devices:oculus_quest_2), [gist](https://gist.github.com/cvan/54535a41db8a67d0370971f6e393675d)) |
| `debug.oculus.forceChroma` (chromatic aberration) | | Community only (web-adb-menu) [U]. SideQuest exposes a chromatic aberration toggle [V] ([MIXED](https://mixed-news.com/en/sidequest-web-installer/)) |
| `debug.oculus.guardian_pause` | 0/1 | Community only. It also kills passthrough [U] ([Meta forum](https://communityforums.atmeta.com/discussions/dev-quest/disable-guardian-option-when-using-passthrough/1044260)) |
| ASW on/off | ? | QGT has "Block/Allow ASW" [V], but I found **no public property name** [U] |
| Sharpening (FidelityFX CAS / Meta Quest Super Resolution), color space | ? | QGO 14.0 (June 2026) on HzOS ≥ 204, applied per app [V]. Mechanism not public. On v206+ it causes color artifacts in 2D video players, which QGO now works around by auto-disabling it during video [V] ([QGO changelog](https://anagan79.itch.io/quest-games-optimizer/devlog/360224/changelog), [QGO known issues](https://anagan79.itch.io/quest-games-optimizer/devlog/668007/known-issues)) |

**Persistence:** `setprop` values are lost on reboot [V] (Meta docs). Every tweaker therefore re-applies them after boot.

**Officially documented "testing" controls** (these are the most likely to keep working):
- Keep the headset awake / ignore the proximity sensor: `am broadcast -a com.oculus.vrpowermanager.prox_close`. Undo: `... automation_disable` [V] ([Meta XR Operator doc, updated Sep 2026](https://developers.meta.com/horizon/documentation/unity/meta-xr-operator/quest/))
- `content call --uri content://com.oculus.rc --method SET_PROPERTY` with `disable_guardian`, `disable_dialogs`, `disable_autosleep` [V] ([Scriptable testing](https://developers.meta.com/horizon/documentation/native/android/ts-scriptable-testing/)). A v74 report says a "Switch to controllers" dialog still appears [V] ([forum](https://communityforums.atmeta.com/discussions/dev-quest/switch-to-controllers-prompt---scriptable-testing-services-for-e2e-testing/1303700))

**Battery Saver gotcha:** since v76, Power Saving Mode forces 90 Hz with a 45 fps cap in apps, and Meta's CTO promised a fix [V] ([Road to VR](https://roadtovr.com/meta-cto-quest-3-battery-horizon-os-v76-update/)). Many "my game got choppy" complaints trace back to this.

**OS updates:** QGO removed its "Toggle OS updates" button in v13.0.2 (Nov 2025) because "Meta blocked the feature", and lists "since v81 you can no longer disable Meta OS updates" [V] ([changelog](https://anagan79.itch.io/quest-games-optimizer/devlog/360224/changelog), [known issues](https://anagan79.itch.io/quest-games-optimizer/devlog/668007/known-issues)). The Q2I VPN-blackhole pause is therefore a rare differentiator, but Meta has shown it will actively close these paths.

---

## 2. Quest-specific tools

### Quest Games Optimizer (QGO), paid, by Anagan79
- **Praised features** [V] ([MIXED FAQ](https://mixed-news.com/en/quest-games-optimizer-faq-infos/), [MIXED v11](https://mixed-news.com/en/quest-games-optimizer-v11-update/), [changelog](https://anagan79.itch.io/quest-games-optimizer/devlog/360224/changelog)):
  - Per-app profiles in four types (Performance, HD, HD+, Battery saving) covering resolution, Hz, CPU/GPU level and FFR. A tested database had about 800 apps in 2024.
  - Multi-select to apply settings to many apps at once.
  - "Performance boost" that renders a square per-eye resolution (up to +5% GPU).
  - Adaptive refresh rate.
  - Video capture controls: up to 100 Mbps, stereoscopic, black-bar crop, stabilization, horizon stabilization.
  - 2D/3D color filters, plus sharpening (CAS/MQSR) and color space per app.
  - "Restore old UI" (Meta removed this in v206; QGO partly brought it back for v206/207).
  - RAM booster with "Free RAM on game start".
  - Energy saving via Content Adaptive Brightness Control, and battery alerts.
  - Alarm and FOV reducer.
  - Boundary and proximity toggles.
  - Built-in OVR Metrics, file manager and APK install.
  - Disable double-tap-to-passthrough.
  - Virtual Display tile.
  - v14.0.1 claims it "doesn't require developer mode anymore". The mechanism is not explained [U].
- **How it works:** applies settings over ADB and uses an Accessibility service to detect which app is in front so per-app values can be swapped [V]. Exact property names for the newer features are not public [U].
- **Complaints:** more heat and battery drain on some profiles; not every game benefits; Quest 2 has fewer profiles than Quest 3; Meta OS updates repeatedly break it (v56, v74, v206); privacy concerns about the broad permissions and the account requirement; works only on the admin account [V] (MIXED FAQ).
- **Idea for Q2I:**
  - (a) **One-tap "Smooth / Balanced / Sharp / Long battery" presets per game.** Each preset uses only curated, tested Quest 2 values, never free-form numbers. A gamer understands "smoother" versus "sharper". Effort M.
  - (b) **Free memory before game start.** Run `am kill-all`, plus force-stop the user-visible background apps Q2I knows are safe, when a game launches. Gamers feel less stutter on load. Effort S.
  - (c) **Battery Saver detector.** Read `settings get global low_power` [U on Quest]. If it is on, show "Power Saving is capping your games at 45 fps. Turn it off?" Effort S.
  - (d) Disable double-tap passthrough and sharpening are later candidates. The mechanism is unknown, so first diff `getprop` / `settings list` on device while toggling the official setting. Effort M.

### Quest Game Tuner (QGT), by threethan (also makes Lightning Launcher)
- **Praised features** [V] ([itch page](https://threethan.itch.io/quest-game-tuner), [2.0](https://threethan.itch.io/quest-game-tuner/devlog/1129421/quest-game-tuner-20), [1.8.0](https://threethan.itch.io/quest-game-tuner/devlog/907101/180-auto-tuning-v5-extra-dim-v76-more), [1.9.0](https://threethan.itch.io/quest-game-tuner/devlog/927196/190-adaptive-overclocking-new-settings-more)):
  - **Auto-tuning** that applies a profile to every app automatically. It uses an on-device model fed with store metadata from "MetaMetadata", served over the GitHub CDN, and falls back to estimates from package info.
  - App **collections** with one profile per collection.
  - Adaptive overclocking: raises CPU/GPU levels only under load.
  - Filtered fixed foveation, which bilinear-filters FFR edges.
  - Block or allow ASW.
  - **Extra Dim**: about 5% below minimum brightness on Quest 2.
  - **Turn off Wi-Fi and Bluetooth while the headset sleeps.**
  - **Auto power-off after 15, 30, 45 or 60 minutes.**
  - **Playtime charts** (daily and monthly) from Android usage stats.
  - Installs and configures OVR Metrics Tool.
  - Hidden toggles for on-head detection, Guardian and ADB.
  - System-wide ad-blocking.
  - Auto-close of startup apps.
  - Auto-dismisses the Wireless Debugging prompt when its background service is on.
  - Multi-user install.
  - Shizuku-based on-device shell.
  - 12 themes.
  - Browser-based guided installer at threethan.github.io/get-tuner.
- **Limits and complaints:** no custom resolution entry and no 60 Hz (both on purpose, for safety); heat, battery and fan noise; the v79 update broke on-device setup until Meta fixed it [V].
- **Idea for Q2I:**
  - (a) **Sleep guard:** turn off Wi-Fi and Bluetooth while asleep (`svc wifi disable` / `cmd bluetooth_manager disable`, re-enabled on wake), plus auto power-off after N minutes idle (`am broadcast` or `input keyevent 26`, or `svc power shutdown` [U]). Kids leave headsets on and find them dead. Effort S-M.
  - (b) **Playtime per game, per day.** Use UsageStatsManager or `dumpsys usagestats`; check whether the Q2I activity log already covers this. Parents and kids both like it. Effort S.
  - (c) **"Tune everything for me" first-run button** that applies Balanced to every installed game from a bundled table of known-safe values, with a "not sure, kept default" label for unknown games. Effort M.
  - (d) **Extra Dim** for dark-room play. Mechanism unknown: try `settings put system screen_brightness` below the UI minimum [U]. Effort S to test.
  - (e) Auto-dismiss the wireless-debugging prompt after reboot. QGT does this, and it removes the most confusing step for zero-skill users. Effort M, since it needs an Accessibility service. **Note:** the Accessibility service is a privacy and approval concern.

### SideQuest (desktop app plus in-headset app)
- **Features** [V] ([MIXED](https://mixed-news.com/en/sidequest-web-installer/)): device-settings tools for chromatic aberration, CPU/GPU level, FFR, Guardian and proximity on/off, texture resolution, frame rate, full-rate capture and hand-tracking frequency. These used to need a PC and can now be changed in the headset. A web installer over WebUSB means there is no desktop app to install.
- **How it works:** the same `debug.oculus.*` props over ADB, lost on reboot [V].
- **Complaints:** settings "not changing" threads [V] ([SideQuest community](https://sidequestvr.com/community/142/p/107989/resolutionrefresh-rate-wont-change)); setup still needs a cable plus a second device; Chromium browsers only [V].
- **Idea for Q2I:** Q2I already has a WebUSB setup page, matching SideQuest's best onboarding idea.
  - **"Settings still applied?" badge** that re-reads `getprop` after reboot and on app focus and shows a green check or "re-applying...". This kills the "it didn't change" confusion. Effort S.

### Meta Quest Developer Hub (MQDH / ODH)
- **Features** [V] ([Meta docs](https://developers.meta.com/horizon/documentation/unity/ts-mqdh/)): cast to PC, screenshots and video, device logs, proximity sensor and boundary disable for testing, a performance page with GPU/runtime metrics (Perfetto), and file management [U for the current version].
- **Idea for Q2I:**
  - **"Save a clip / screenshot" helper** using the documented capture props (resolution, bitrate, full-rate) with "Good for YouTube / TikTok vertical" presets. Kids record gameplay a lot. Effort S.
  - **"Report a problem" bundle**: one button saves `dumpsys battery`, `getprop | grep oculus`, recent logcat and Q2I's activity log to a file in Downloads to share with whoever helps them. Effort S.

### Lightning Launcher (threethan), free and open source
- **Praised features** [V] ([itch](https://threethan.itch.io/lightning-launcher), [GitHub](https://github.com/threethan/LightningLauncher), [Store devlog](https://threethan.itch.io/lightning-launcher/devlog/1129464/lightning-launcher-becomes-first-third-party-launcher-on-meta-quest-store)):
  - One library for official apps, sideloaded apps and websites.
  - Hide, rename or re-icon apps.
  - Up to 20 groups.
  - Playtime shown via usage access.
  - Hides system apps.
  - No ads or Horizon promos.
  - **"Shortcuts" that make the launcher open when you hover a dock icon** (App Library, Store and others).
  - First third-party launcher on the official Meta Store (Dec 2025), so no developer mode is needed.
- **Complaints:** v74 broke custom window sizes [V]; Meta's Navigator UI (2026) now has folders and re-ordering, which shrinks the gap [V] ([UploadVR](https://www.uploadvr.com/meta-horizon-os-navigator-ui-finally-rolled-out-to-all-quest-headsets/)).
- **Idea for Q2I:**
  - (a) **Dock-hover shortcut into the Q2I library.** Study LL's "Shortcut Options.md" ([link](https://www.github.com/threethan/LightningLauncher/blob/main/Shortcut%20Options.md)). It complements "shell mode". Effort M.
  - (b) Custom icons and renaming in the Q2I library. Effort S.
  - (c) Websites as library tiles (open the Quest Browser via an `am start` VIEW intent). Effort S.
  - "DockDoor": I found no Quest product by this name (there is a macOS app called DockDoor) [U].

### QuestAppVersionSwitcher (QAVS), by ComputerElite, open source
- **Features** [V] ([SideQuest listing](https://sidequestvr.com/app/5333), [Codeberg](https://codeberg.org/kaiya/QuestAppVersionSwitcher), [speedrun guide](https://www.speedrun.com/id-ID/re4vr/guides/c9tox)): per-app backup and restore of APK, OBB and app data (with a "game progress only" checkbox), downgrade to an older owned version, and in-headset modding.
- **Complaints:** 2.9 rating on SideQuest; downgrades can break saves; it is mostly used for modding.
- **Idea for Q2I:**
  - **"Back up my saves before uninstall/cleanup."** Before the unused-app uninstall, copy `/sdcard/Android/data/<pkg>` (and OBB if wanted) to `/sdcard/Q2I-backups/` and offer restore on reinstall. The shell user can read and write `/sdcard/Android/data` [U on HzOS 2xx, test]. Internal `/data/data` saves are not reachable without root, so be honest that cloud-saved games are fine and some others may not be. Kids lose progress when they free space. Effort M.
  - **Downgrade: skip.** It needs the APK from somewhere and gets close to entitlement and piracy territory.

### Battery tools on Quest
- I found no dedicated Quest battery-health app [V, negative result]. Controller battery data may be in `dumpsys OVRRemoteService | grep Battery` [U] ([Home Assistant thread](https://community.home-assistant.io/t/oculus-quest-remote-levels/514044)).
- **Idea for Q2I:** show **controller battery levels** next to the headset level (dumpsys parse), with a low-battery warning before starting a long game. Effort S if the dumpsys output is present on v210.

### QuestCraft-adjacent and modding tools (ModsBeforeFriday, QuestPatcher, BMBF)
- MBF is a browser WebUSB Beat Saber modder that auto-downgrades to the moddable version [V] ([BSMG wiki](https://bsmg.wiki/quest/modding-with-mbf.html)). **Modding disables official multiplayer and leaderboard uploads** [V].
- **Idea for Q2I:** none to build. At most, a "Modded game" badge in the library (detect a non-store installer or signature mismatch) so kids understand why multiplayer is gone. Effort S. **Risk: Meta's Platform Abuse Policy names "illicit modding" and cheating as ban reasons** [V] ([UploadVR](https://uploadvr.com/facebook-quest-sideload-section/)). Do not ship modding.

---

## 3. Android ADB/Shizuku optimizers

### Canta (Shizuku debloater), open source
- **Features** [V] ([GitHub](https://github.com/samolego/Canta)): uninstall system or user apps via Shizuku with no root; remembers previously uninstalled apps (an "uninstalled" tab) for re-install; **per-app descriptions and safety recommendations from the Universal Android Debloat lists**; a WebUSB web version.
- **Complaints:** bootloop risk if critical apps are removed, which means a factory reset (not a permanent brick) [V].
- **Idea for Q2I:** **plain-language "what is this?" text and a safety badge (Safe / Careful / Don't touch) on every Meta package** in the debloat screen. Keep "Don't touch" hidden behind an expert switch. Zero-skill users decide from the badge. Effort S-M (writing the descriptions is the work).

### Universal Android Debloater (UAD-ng)
- **Features** [V] ([wiki](https://github.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation/wiki)): community lists with per-package documentation and safety levels (Recommended / Advanced / Expert / Unsafe [GK]); OEM and carrier lists; **snapshot of package states, with restore after an OTA**; export and import of selections; local action log; multi-user; multi-device.
- **Warnings:** removing boot-critical packages causes a bootloop, then recovery and a factory reset [V].
- **Idea for Q2I:**
  - **"After a Meta update" check:** on boot, compare the current enabled/disabled state with the saved profile snapshot. If an OTA re-enabled things, show "Meta's update turned 6 things back on. Put them back to sleep?" Effort S.
  - **Share or import a profile as a short code or file**, so a friend's or creator's tuned setup can be imported. Effort S.

### App Manager (MuntashirAkon)
- **Features** [V] ([GitHub](https://github.com/MuntashirAkon/AppManager)): over ADB it can change app ops, revoke permissions, kill and force-stop, clear data and cache, set net policy and battery optimization, and freeze or unfreeze. It also has a tracker scanner, batch operations, profiles and a logcat viewer. Component blocking and full data backup need root.
- **Idea for Q2I:**
  - **"Privacy check" per app:** list sensitive permissions (mic, camera, location, `android.permission.*`) and offer one-tap revoke via `pm revoke` / `appops set`. Effort M.
  - **Net policy:** "this app can't use the internet" via `cmd netpolicy add restrict-background-blacklist <uid>`. This only covers background data [U on Quest]. Effort S-M.

### Hail / Ice Box (freezers)
- **Hail** [V] ([GitHub](https://github.com/aistra0528/Hail)): freezes apps by disable, hide or suspend. Under Shizuku-adb everything except hide works. It has auto-freeze, freezing by **tag**, `hail://freeze?package=` links and adb intents.
- **Ice Box** [V] ([APKMirror notes](https://www.apkmirror.com/apk/ruoxin-he/ice-box-apps-freezer-root/ice-box-apps-freezer-root-3-4-0-g-release/)): auto-freezes apps on screen lock or when you return to the launcher; "Defrost All"; Tasker plugin. Its no-root mode uses device-owner, which Q2I cannot use.
- **Idea for Q2I:**
  - **Suspend instead of disable for "maybe" apps** (`pm suspend`): the icon goes gray, but the app is restored instantly and keeps everything. It is a gentler first step for kids who are scared to break things. Effort S.
  - **Auto-refreeze:** if the user opens a sleeping app from the Q2I library, wake it, then put it back to sleep when they leave (Ice Box pattern). Effort M.

### Greenify / Brevent / Thanox (background killers)
- **Brevent** [V] ([APKMirror](https://www.apkmirror.com/?p=1000849)): over ADB, puts listed apps into App Standby after they leave the foreground and force-stops them after a timeout or when swiped from recents. It never touches unlisted apps. "Allow sync" exempts apps.
- **Thanox** [V] ([docs](https://tornaco.github.io/Thanox-Docs/en/guide/bg_restrict)): cleans blocked apps on screen-off and with "one-tap speed up"; rules for which app may start which app in the background. Mostly needs root.
- **Greenify** [GK]: hibernation plus "aggressive doze". Its ADB mode uses `WRITE_SECURE_SETTINGS` and `dumpsys deviceidle`.
- **Idea for Q2I:** Q2I's deep sleep already covers standby buckets. Add:
  - **Clean-up when the headset sleeps**: force-stop a user-chosen list on screen-off, Thanox/Brevent style. Effort S.
  - **Block background auto-start** for chosen apps via `appops set <pkg> RUN_ANY_IN_BACKGROUND ignore`. Effort S. **Risk:** never apply to `com.oculus.*` / `com.meta.*` system services; tracking, guardian and auth live there.

### Battery Guru / AccuBattery
- **AccuBattery** [V] ([AccuBattery guide](https://accubattery.zendesk.com/hc/en-us/articles/210224685-Getting-started-guide), [listing](https://apkcombo.com/accubattery/com.digibites.accubattery/)): **charge alarm at 80% (adjustable)**, wear per charge session, measured capacity in mAh, discharge speed with screen on and off, time-to-full and time-left estimates, per-app usage.
- **Battery Guru** [V] ([APKMirror](https://www.apkmirror.com/apk/paget96/battery-guru-health-saver/battery-guru-health-saver-2-1-8-7-release)): estimated health from charge history, low/high/full alarms, capacity over time.
- **Idea for Q2I** (Q2I already has health, current and charge time):
  - (a) **"Unplug me" alarm** at 80% or 100% as a sound plus notification, and **"Left on charger at 100% for 3 h" nudge**. Effort S.
  - (b) **Health trend chart over weeks** (capacity estimate per full charge). Effort S-M.
  - (c) **"Battery drain while asleep" report**: % lost overnight, plus which app woke the headset (`dumpsys batterystats` / `dumpsys alarm` [U on Quest]). This answers "why is my Quest dead in the morning?" Effort M.

### SD Maid SE
- **Features** [V] ([site](https://sdmse.darken.eu/), [F-Droid](https://f-droid.org/repository/browse/?fdid=eu.darken.sdmse)): CorpseFinder (leftovers of uninstalled apps, showing the owner app), AppCleaner (caches), SystemCleaner (filters), Deduplicator (including similar images), optional Shizuku.
- **Idea for Q2I** (leftover cleanup exists):
  - **"Free up space" one-tap**: `pm trim-caches 999G` (clears every app's cache), plus duplicate videos and screenshots in `/sdcard/Oculus/VideoShots` and `/sdcard/Oculus/Screenshots`, plus old APKs in Download. Show "You can get back 3.2 GB". A 64 GB Quest 2 fills fast. Effort S-M.

### DNS / ad-blocking (RethinkDNS, Private DNS, AdGuard)
- **RethinkDNS** [V] ([GitHub](https://Github.com/celzero/rethink-app)): local-VPN DNS with 190+ blocklists, a per-app firewall and connection logs.
- **Private DNS on Quest 2 via ADB**: `settings put global private_dns_mode hostname` plus `private_dns_specifier <host>`. Users report it working, and a NextDNS thread shows DoT active on a Quest 2 [V] ([Lemmy](https://lemmy.world/post/819707), [NextDNS](https://help.nextdns.io/t/g9hkmjs/this-device-is-using-nextdns-with-no-configuration?r=q6h5kdw)). QGT ships "system-wide ad-blocking" [V], mechanism not documented [U]. A Pi-hole list for Quest telemetry and updates exists [V] ([GitHub](https://github.com/ibrah3m/pihole-meta-quest-blocklist)).
- **Idea for Q2I:** **"Block ads and trackers" toggle** that sets Private DNS to a kid-safe or ad-blocking resolver (AdGuard / Cloudflare Family), with one-tap undo. It does not fight with the update-pause VPN slot, because Private DNS is a separate mechanism. However, an active VPN's DNS may take priority; test that. Parents value the family filter. Effort S. **Risks:** blocking Meta domains can break login, entitlement checks (games refuse to start), multiplayer and the Store. Use a generic ad list only, never Meta telemetry lists by default.

### Tasker / MacroDroid-style automation [GK]
- Trigger then action: on charger, on app open, at a time, on Wi-Fi.
- **Idea for Q2I:** a small set of **ready-made automations** (no editor):
  - "When I start a game: free RAM + quiet mode"
  - "When charging: Wi-Fi off + unplug alarm"
  - "Bedtime 22:00: show a wind-down warning, then sleep"
  - "When battery < 15%: switch to Long battery preset"

  Effort M.

---

## 4. Risk flags (Quest specifics)

1. **Guardian/boundary off: physical injury risk.** A 13-year-old walking into walls or TVs is the biggest real-world danger. If shipped at all, it should be stationary-only, auto-revert on reboot or app exit, and carry a huge warning. Recommendation: **do not ship guardian off**. The proximity "keep awake" toggle (documented `prox_close`) is low risk.
2. **Overclocking / CPU-GPU above stock**: heat, fan and battery wear on an aging Quest 2 battery. Keep levels within the stock range, or off by default.
3. **Disabling the wrong `com.oculus.*` package** can lead to bootloop and factory reset, which loses non-cloud saves. It is not a permanent brick (Canta/UAD notes). Keep the allowlist approach.
4. **Blocking OS updates**: Meta actively closed this (QGO v13.0.2, "since v81"). It misses security patches, and online games may require the latest OS. Keep it time-limited with a reminder.
5. **Ad/DNS blocking of Meta domains**: risks broken login, entitlement and store. **ToS**: Meta's Platform Abuse Policy covers "illicit modding, cheating, unauthorized usage" [V]. Settings tweaks are not known to have caused bans [U, no source found either way]. Modding and piracy are the documented ban triggers.
6. **Accessibility service** (used by QGO/QGT for per-app switching): privacy concern and a Meta review issue. Prefer polling `dumpsys activity activities | grep mResumedActivity` from the shell.
7. **Unknown props**: setting undocumented `debug.oculus.*` values is mostly harmless (cleared on reboot), but render glitches confuse kids. Always offer a "Reset all tweaks" button, which is also simply a reboot.

---

## 5. Ranked top 15 ideas (user value / effort, de-duplicated)

| # | Idea | Borrowed from | Why a zero-skill gamer cares | Effort |
|---|---|---|---|---|
| 1 | **One-tap game presets** (Smooth / Balanced / Sharp / Long battery) using curated Quest 2 values only, plus "tune all my games" | QGO, QGT | No numbers, just "smoother" or "sharper" | M |
| 2 | **Battery Saver 45 fps detector**: "Power Saving is capping your games, turn off?" | Road to VR v76 report | Explains sudden choppiness in one tap | S |
| 3 | **Charge alarm (80%/100%) + "left on charger" nudge** | AccuBattery, Battery Guru | Longer battery life on an old Quest 2 | S |
| 4 | **Sleep guard**: Wi-Fi/BT off while asleep, auto power-off after N min idle | QGT | "My Quest is dead every morning" | S-M |
| 5 | **After-Meta-update check**: re-apply the debloat snapshot when an OTA re-enabled apps | UAD-ng snapshots | Tweaks silently undone otherwise | S |
| 6 | **"Settings still applied" badge + auto re-apply after reboot** | SideQuest complaints, Meta docs | Removes "it didn't work" confusion | S |
| 7 | **Free up space one-tap** (trim caches, old clips/screenshots, duplicates, old APKs) with GB estimate | SD Maid SE | Space for new games | S-M |
| 8 | **Safety badges + plain descriptions on each package** in debloat | Canta, UAD-ng | Decide without knowing package names | S-M |
| 9 | **Free RAM on game start** (force-stop safe background apps) | QGO RAM booster, Brevent | Fewer load stutters | S |
| 10 | **Playtime per game with daily/weekly chart** (if not already in the activity log) | QGT, Lightning Launcher | Kids and parents like seeing it | S |
| 11 | **Back up saves before uninstall** (`/sdcard/Android/data` + OBB), restore on reinstall | QAVS | Do not lose progress when freeing space | M |
| 12 | **Recording presets** (YouTube 1080p, vertical, high bitrate, full-rate) via documented capture props | QGO, QGT, MQDH | Better clips for sharing | S |
| 13 | **Ad/family-filter Private DNS toggle** with undo (generic list, never Meta domains) | RethinkDNS, AdGuard, QGT | Fewer ads in the browser, parental comfort | S |
| 14 | **Controller + headset battery panel and overnight drain report** | Quest community dumpsys, AccuBattery | "Which battery is low and why" | M |
| 15 | **Dock-hover shortcut into the Q2I library, plus custom icons/renames** | Lightning Launcher | Q2I opens where kids already click | M |

Honourable mentions:
- "Report a problem" diagnostics bundle (S)
- Ready-made automations (M)
- `pm suspend` as a gentle sleep mode (S)
- Extra Dim (S, mechanism to test)
- Privacy permission check (M)
- Per-app sharpening/ASW once the property names are found on device (M, research first)

Explicitly not recommended:
- Guardian off
- Overclocking above stock
- Modding/downgrading
- Blocking Meta telemetry domains
- Any piracy-adjacent install source

### First on-device research task to unlock more ideas
On v210, run `getprop | grep -i oculus` and `settings list global/secure/system` before and after toggling the official settings (Power Saving, double-tap passthrough, brightness minimum, sharpening if exposed). Diff the outputs to find the real property names behind the QGO/QGT features whose mechanisms are not public.
