# What Quest 2 owners complain about, and what Q2I can do about it

Scope: recurring complaints from Quest 2 (and, where the cause is the same OS, Quest 3/Pro) owners, 2024-2026,
mainly Horizon OS v60 to v2.10. Sources: Meta Community Forums, Reddit (r/OculusQuest, r/OculusQuest2, r/QuestPro,
via mirrors), UploadVR, Road to VR, Android Central, TechRadar, PiunikaWeb, BSMG wiki. Collected 2026-11-18.

Feasibility notes refer to PLAN.md section 1 and `research/optimizations.md`. Read-only checks on the headset were
run the same day (Quest 2, `ro.vros.build.version=210`, Android 14). Nothing was changed on the device.

Verdicts:

- **Fix**: Q2I can remove the problem.
- **Mitigate**: Q2I can reduce it, detect it, or guide the user to Meta's own control.
- **Can't**: needs root, Meta's servers or Meta's code. Q2I says so plainly and does not pretend.

Effort: S = days, M = about a week, L = several weeks.

Evidence weight is a rough guide: **high** = many threads or press coverage, Meta acknowledged it, or both;
**medium** = several independent threads; **low** = scattered reports.

---

## 0. Context that changes priorities

1. **Quest 2 has an end date.** On 2026-11-02 Meta announced that Horizon OS **v2.13** is the last feature
   release for Quest 2 and Quest Pro. It rolls out January to March 2027. After that there are quarterly security
   and critical fixes through December 2027, then nothing. Meta will not test new OS releases on Quest 2
   ([vr.org](https://vr.org/articles/quest-2-quest-pro-v2-13-final-update-march-2027-store-stays-open),
   [UploadVR](https://uploadvr.com/meta-is-winding-down-quest-2-quest-pro-support-next-year),
   [Android Authority](https://www.androidauthority.com/meta-quest-2-software-support-ending-3730955/)).
   The test headset is on v210 (2.10), so three more feature updates are due. Each one can re-enable packages,
   rename them or close the self-ADB route (PLAN section 6). After 2027, Q2I's catalog is effectively final.
2. **Horizon Worlds is mostly gone from VR.** Meta pulled Worlds from the Quest Store (2026-03-31) and announced
   that the VR app would be removed after 2026-06-15, then partly reversed course for existing worlds
   ([Road to VR 1](https://roadtovr.com/meta-shutters-vr-horizon-worlds-june/),
   [Road to VR 2](https://roadtovr.com/meta-keeps-horizon-worlds-vr-open/)). On the headset,
   `com.facebook.horizon` is still installed but reports `versionName=0.0.0.0.0` (a stub). Navigator replaced the
   Horizon Feed from v85 ([UploadVR](https://uploadvr.com/quest-navigator-ui-becoming-default-horizon-feed-being-removed)).
   The "forced Horizon Worlds" complaint is therefore smaller than in 2024-2025. Meta's background services,
   promotions and the 4 h auto-sleep default are still there.
3. **Update anger is the strongest theme of 2025-2026.** v74, v76, v77, v79 and v81 each have their own threads
   about regressions, and r/QuestPro ran a PSA to switch off system updates after v76. Q2I's update pause already
   addresses this (PLAN 3.4). With v2.13 coming, users need to make a deliberate "take the final update or stay"
   decision.

---

## 1. Complaint table

| # | Complaint | Evidence (weight) | Q2I verdict | Mechanism | Effort | Already in Q2I? |
|---|---|---|---|---|---|---|
| 1 | **Forced OS updates break things** (boot loops, Link stutter, 45 fps Battery Saver cap, power-off hang, low-memory crashes) and can't be rolled back | **high**: [r/QuestPro PSA after v76](https://redlib.ssps.io/r/QuestPro/comments/1koqgzf/psa_quest_users_disable_your_system_updates_for); [Road to VR: v76 Battery Saver, Meta CTO response](https://roadtovr.com/meta-cto-quest-3-battery-horizon-os-v76-update/); [UploadVR: monthly releases cause regressions](https://www.uploadvr.com/meta-quest-developers-performance-issues-bugs-regressions/); [boot loop after v79](https://communityforums.atmeta.com/discussions/OtherTroubleshooting/stuck-at-boot-loop-after-update-v79-quest-2/1343104); [v72 bricked](https://communityforums.atmeta.com/discussions/OtherTroubleshooting/updating-the-system-to-version-72-0-has-caused-my-quest-2-to-be-unable-to-turn-o/1270892); [updated to v81 with auto-updates off](https://communityforums.atmeta.com/discussions/OtherTroubleshooting/new-v74-update-issues/1288440) | **Fix (pause), can't (rollback)** | Per-app VPN on `com.oculus.updater`, Update now, uid 1061 download detection. Downgrade needs signed Meta images: not possible | done | **Yes** (PLAN 3.4), including the final-update planner (section 2, #1) |
| 2 | **Apps auto-update and break mods / change games** (Beat Saber, Gorilla Tag mods; v60 background auto-update slowing games) | **high**: [BSMG wiki: updates break mods, BMBF dead on Quest 2 since v63](https://bsmg.wiki/quest-modding.html); [Android Central: v60 background auto-update slowdown](https://androidcentral.com/gaming/virtual-reality/meta-quest-v60-slowdown-bug); [forum: bring back manual app updates](https://communityforums.atmeta.com/discussions/dev-quest/please-bring-back-manual-app-updates/1080507) | **Fix (global), mitigate (per app)** | Disabling the three `ocms` auto-update components (done). New: per-game APK + OBB + data backup before an update, restore as uninstall + install + copy data (shell can't downgrade with `pm install -d` on a non-debuggable build) | M | Global switch **yes**; per-game backup **no** |
| 3 | **Headset drains overnight in sleep**, "never survives 3 days" | **high**: [forum, 26 replies, Quest 2 confirmed](https://communityforums.atmeta.com/other-troubleshooting-14/high-battery-drain-in-sleep-175164); [PiunikaWeb roundup](https://piunikaweb.com/2023/03/07/oculus-quest-battery-draining-when-in-use-while-powered-off/); [Quest 3: 100 to 70 % in 7 h while off](https://communityforums.atmeta.com/discussions/OtherTroubleshooting/quest-3-battery-goes-from-100-to-70-in-7-hours-while-off/1341448); [TechRadar: power off instead of sleep](https://www.techradar.com/how-to/how-to-extend-battery-life-on-your-oculus-quest-2) | **Mitigate (strong)** | Measured: asleep is 10-16 mA (0.3-0.5 %/h), awake off-face is 320-366 mA. The main cause is the 4 h `AutoSleepTime` plus Meta wakeups. Guided auto-sleep, ocms doze-allowlist removal and deep sleep exist. New: a sleep report that explains last night's drain and an optional "power off after N hours asleep" (section 2, #2) | S-M | **Yes**: sleep guard "While put away" (PLAN 3.11), auto-sleep guide, idle-drain metric |
| 4 | **Headset wakes by itself in a bag / case** (proximity, bumped buttons, battery strap), arrives dead | **medium**: [Quest 3: self-restart in closed bag, 96 to 2 % in 5 h](https://communityforums.atmeta.com/other-troubleshooting-14/quest-3-battery-drain-self-restart-leaves-display-on-but-blank-96-to-2-in-5h-178597); [fans running while off](https://communityforums.atmeta.com/other-troubleshooting-14/fans-running-when-headset-is-off-174806); [Pocket-lint: auto-sleep problems](https://www.pocket-lint.com/sv-se/ar-vr/nyheter/oculus/154300-oculus-quest-2-agare-rapporterar-problem-med-automatisk-somn); [TechRadar: Auto Wake](https://www.techradar.com/how-to/how-to-extend-battery-life-on-your-oculus-quest-2) | **Mitigate** | `dumpsys vrpowermanager` event log has timestamped `HEADSET_UNMOUNTED`/`MOUNTED` transitions and activity-monitor events. Q2I can show "woke at 02:13 while unplugged, stayed awake 3 h 40 min" and recommend Auto Wake off and a short auto-sleep. It can't change the proximity sensor (never-touch list) | M | Detected: sleep guard lists wakes while put away (PLAN 3.11); no automatic power off |
| 5 | **Controllers drain while stored**, controllers stuck "Searching" | **medium**: [r/OculusQuest 3S controllers drain while headset off](https://reddit.birdcat.cafe/r/OculusQuest/comments/1jdm1vw/meta_quest_3s_controller_batteries_drain_while); [r/OculusQuest controllers discharging when headset is...](https://reddit.birdcat.cafe/r/OculusQuest/comments/1jcottc/quest_3_controllers_discharging_when_headset_is); [controller stuck in SOS mode](https://communityforums.atmeta.com/discussions/PairingConnection/right-quest-2-controller-stuck-in-sos-mode/1361335) | **Mitigate (detect only)** | `dumpsys OVRRemoteService` battery % per controller (parser exists). Log it per boot and per session so drain while stored becomes visible, and warn at about 15 %. The controller radio can't be changed | S | **Yes**: read, history chart and alerts (PLAN 3.11) |
| 6 | **Short battery life in play** (about 2 h) and battery wear from always being on the charger | **high**: [forum thread above](https://communityforums.atmeta.com/other-troubleshooting-14/high-battery-drain-in-sleep-175164); [request for an 80 % charge cap](https://communityforums.atmeta.com/discussions/dev-quest/background-application-to-control-charging/955937); [r/OculusQuest overnight charging](https://lr.eu.psf.lt/r/OculusQuest/comments/13b5mvf/i_never_had_problems_with_overnight_charging_and/jjaikh6/?context=3) | **Mitigate** | Per-game refresh/CPU/GPU/foveation (done), health from cycle count and learned capacity (done). Charging can't be capped: sysfs is denied even to the shell and `os.chargecontrol` is Meta's. New: "unplug now" reminder at a chosen level from `ACTION_BATTERY_CHANGED` | S | Profiles and health **yes**; charge reminder **yes** (PLAN 3.11) |
| 7 | **Slow, laggy, buggy menus** after Navigator (grey tiles, menu won't open, memory leak) | **medium-high**: [Navigator rollout thread: grey unresponsive tiles, menu opens 1-3 in 10 tries](https://communityforums.atmeta.com/announcements-11/navigator-now-rolling-out-to-all-quest-users-176159/index2.html); [v2.1 Navigator broken on boot](https://communityforums.atmeta.com/other-troubleshooting-14/v2-1-navigator-broken-on-boot-176835); [forum: "Horizon OS noticeably unoptimized"](https://communityforums.atmeta.com/discussions/Questions_Discussions/quest-issues/1373832); [menu stuck behind update pop-up](https://communityforums.atmeta.com/games-apps-13/meta-quest-is-stuck-in-an-update-pop-up-and-the-menu-won-t-open-no-matter-what-174519) | **Mitigate** | Q2I's library avoids Navigator for launching games. Debloat reduces background Meta processes and cached PSS. Navigator itself (`vrshell`/`systemux`) is protected and can't be replaced (HOME role locked) | done / L (Shell mode) | Library **yes**; Shell mode planned |
| 8 | **"Not enough memory" / games crash** (v76 to v83, blamed on seamless multitasking) | **high**: [Android Central](https://www.androidcentral.com/gaming/virtual-reality/meta-quest-low-memory-bug-possibly-fixed-v83); [v81 Quest 2 RAM issue](https://communityforums.atmeta.com/discussions/GamesApps/v81-quest-2-ram-issue-/1349168); [Arizona Sunshine 2 low-memory crash](https://communityforums.atmeta.com/discussions/GamesApps/arizona-sunshine-2-low-memory-error-/1341462) | **Mitigate** | Clean launch (done) frees cached processes. New: read `dumpsys activity exit-info` after a game ends. On this headset it holds 999 `LOW_MEMORY` exits, mostly cached Meta processes (procState 19), but also Meta services at foreground-service level. Q2I can say "your game was closed for low memory" and switch clean launch on for that game | S | Clean launch **yes**; crash explanation **yes** (session report, PLAN 3.11) |
| 9 | **Performance regressions and stutter in games** (45 fps cap, 72 Hz stuck, thermal) | **medium-high**: [UploadVR: CTO on Battery Saver regression](https://uploadvr.com/meta-cto-responds-to-quest-performance-regression-battery-saver-issue); [v81 severe regression](https://communityforums.atmeta.com/discussions/link-v81-troubleshooting/severe-performance-regression-after-v81-update-%E2%80%93-virtual-desktop--tracking-broke/1355308); [Unity: Quest 2 low fps after upgrade](https://communityforums.atmeta.com/discussions/dev-unity/unity-vr-game-encountering-low-fps-and-jitters-in-quest-2-latest-upgrade/1115386) | **Mitigate** | Per-game `debug.oculus.*` props (done). New: session report from `logcat -s VrApi` (FPS/target, stale frames, CPU/GPU level, temperature) plus `getCurrentThermalStatus()`, so the user sees "dropped frames, throttled at 41 °C" | M | Props **yes**; frame report **yes** with the bridge (session report, PLAN 3.11) |
| 10 | **120 Hz / refresh options hidden or per-app only** | **low-medium**: [Android Central: enable 120 Hz](https://www.androidcentral.com/how-enable-120hz-all-games-oculus-quest-2); [UploadVR: refresh set per app](https://uploadvr.com/quest-2-120hz-no-longer-experimental/); [OpenXR only returns 60/72 Hz](https://communityforums.atmeta.com/discussions/dev-quest/openxrs-xr-fb-display-refresh-rate-extension-only-returns-60hz-and-72hz-for-ques/1237082) | **Fix** | `debug.oculus.refreshRate` per game, verified with `dumpsys SurfaceFlinger` VSYNC period | done | **Yes** |
| 11 | **Horizon Worlds / Feed / promos forced into the UI; can't uninstall** | **high in 2024-25, falling in 2026**: [forum: "forced to have Horizons, Facebook, WhatsApp, Instagram"](https://communityforums.atmeta.com/off-topic-15/forced-to-have-horizons-facebook-whatsapp-and-instagram-intolerable-168374); [forum: Remove Horizon Worlds](https://communityforums.atmeta.com/discussions/GamesApps/remove-horizon-worlds/1335935); [Horizon Worlds in my library](https://communityforums.atmeta.com/games-apps-13/why-are-there-a-bunch-of-horizons-worlds-showing-in-my-library-159927); [TechRadar: "no one wants Horizon integration"](https://www.techradar.com/computing/virtual-reality-augmented-reality/they-are-starting-to-realize-no-one-wants-horizon-integration-meta-announces-a-major-quest-3-change-but-is-it-a-blessing-or-a-curse-in-disguise) | **Fix** | `pm disable-user` on `com.facebook.horizon`, `explore`, `quickpromotionservice`, `horizonadidservice`, `guidebook` (all in the catalog) | done | **Yes** |
| 12 | **Notification and promo spam in the headset** (store promos, friend/party pings, ads in apps) | **medium**: [TechRadar: VR ads backlash](https://www.techradar.com/news/oculus-quest-vr-headsets-are-now-blighted-by-facebook-ads); [forum: ad shown during Skyrim VR](https://communityforums.atmeta.com/discussions/GamesApps/question-about-in-game-ads/1337407); [Meta: ads must not mimic OS notifications](https://developers.meta.com/vr/resources/vrc-quest-ads-7/) | **Mitigate** | Promo packages disabled (done). New, needs a device check: Android DND from the shell (`cmd notification set_dnd priority`) during game sessions, and `pm revoke <pkg> android.permission.POST_NOTIFICATIONS` for chatty third-party apps. Whether Meta's notification center (`notification_proxy`, protected) honours Android DND is **unverified**. In-app ads inside games: can't | S + check | Promos **yes** |
| 13 | **Unwanted Meta AI / voice commands**, floating icon, can't fully turn off | **low-medium**: [forum: voice controls unable to turn off](https://communityforums.atmeta.com/other-troubleshooting-14/voice-controls-unable-to-turn-off-176672); [Meta help: Meta AI replaces Voice Commands](https://www.meta.com/help/quest/486179404363222/) | **Mitigate** | `com.oculus.assistant` disable/sleep (catalog, Minimal). `com.oculus.systemintelligence` (ASR, `voice_recognition_service`) is protected for good reason: it may back system dictation. Keep guidance only | done | **Yes** (assistant) |
| 14 | **Power-off hangs (1-3 min grey screen) / restart button broken** since v77; power-off hard to find | **medium**: [forum: Quest 2 taking forever to power off, Meta CM says "most Quest 2 users"](https://communityforums.atmeta.com/other-troubleshooting-14/meta-quest-2-is-taking-forever-to-power-off-168291); [powering off sometimes a hard task](https://communityforums.atmeta.com/other-troubleshooting-14/powering-off-quest-2-sometimes-a-hard-task-170735); [won't turn off](https://communityforums.atmeta.com/discussions/OtherTroubleshooting/my-meta-quest-2-wont-turn-off-/1336275) | **Mitigate** | Power off / restart buttons in Q2I through the bridge: `svc power shutdown` and `svc power reboot` (both present in `svc power` usage on v210, not executed). Restart is safe for Q2I because the bridge reconnects after reboot (PLAN 3.2). Must warn about the PIN after a restart | S | **Yes**: Restart and Power off (PLAN 3.12); device check open |
| 15 | **Wi-Fi drops, slow downloads, Wi-Fi 6/7 router incompatibility** | **medium-high**: [Meta help: Wi-Fi issue on Quest 2](https://www.meta.com/de-de/help/quest/169558728376200/); [v76 remediation for Wi-Fi 7 routers](https://communityforums.atmeta.com/discussions/PairingConnection/remediation-steps-for-users-blocked-in-v76-with-wi-fi-7-routers/1313238/replies/1325064); [v76 download capped at 200 Mbps](https://communityforums.atmeta.com/discussions/PairingConnection/after-v76-release-quest-pros-download-speed-is-capped-to-200mbps/1312502); [Quest 2 keeps disconnecting](https://communityforums.atmeta.com/discussions/PairingConnection/quest-2-keeps-disconnecting-from-wifi/1100977); [DCS: drops since v64](https://forum.dcs.world/topic/356440-quest-2-dropping-wifi-constantly) | **Mitigate (diagnose)** | `WifiManager` (app) and `cmd wifi status` / `dumpsys wifi` (bridge) give band, RSSI, link speed, Wi-Fi standard, retry rate and the connection event log (verified: 5180 MHz, Wi-Fi 5, -39 dBm, 866 Mbps). Q2I can count disconnects per day and advise (5 GHz, separate SSID, turn off Wi-Fi 6/7 features). It can't fix the driver | M | Wi-Fi check **yes** (PLAN 3.11) |
| 16 | **Air Link / Link / Virtual Desktop stutter after updates** | **high**: [v41 Air Link stutter acknowledged](https://piunikaweb.com/2022/07/05/oculus-quest-air-link-stuttering-every-60-seconds-after-v41-update/); [v54 network stutter in VD](https://communityforums.atmeta.com/discussions/dev-quest/v54-is-giving-many-of-us-network-lag--stutter-especially-in-virtual-desktop/1055310); [v74 stuck at 72 Hz, stutters](https://communityforums.atmeta.com/discussions/OtherTroubleshooting/new-v74-update-issues/1288440); [v81 Link lag](https://communityforums.atmeta.com/discussions/link-v81-troubleshooting/laggy-v81--ptc-v83-via-link/1355735); [known-issue megathread](https://communityforums.atmeta.com/pairing-connection-12/not-resolved-known-issue-quest-pcvr-streaming-micro-lags-and-stutter-esp-when-moving-head-139489/index14.html) | **Mitigate** | Update pause keeps a known-good build. Clean launch before streaming apps (VD, Steam Link) and the Wi-Fi check from #15. Link runtime and encoder are Meta's: can't | S (reuse) | Pause **yes** |
| 17 | **Storage full; can't see what uses space** (OBBs, caches, recordings not shown properly) | **medium**: [PhoneArena: 128 vs 256 GB, how fast storage fills](https://www.phonearena.com/news/oculus-quest-2-128-vs-256-gb--how-much-storage-will-you-need_id145835); [TechRadar: storage about to feel smaller](https://www.techradar.com/computing/virtual-reality-augmented-reality/oculus-quest-2-owners-beware-the-meta-quest-3-launch-is-bad-news-for-your-storage); ["memory full but it is not" known issue](https://communityforums.atmeta.com/other-troubleshooting-14/known-issue-headset-says-memory-full-but-it-is-not-126814) | **Fix** | Per-app app+data+cache+OBB sizes, `pm trim-caches`, leftovers, duplicate APKs, old recordings (done; 4.6 GB caches and 7.2 GB recordings found on the test headset) | done | **Yes** |
| 18 | **Getting screenshots and recordings off the headset** (MTP flaky, no prompt, Mac pain) | **medium-high**: [forum: no MTP notification](https://communityforums.atmeta.com/other-troubleshooting-14/no-mtp-notification-even-when-enabled-133203); [Quest 2 not shown in Explorer](https://communityforums.atmeta.com/discussions/dev-quest/quest-2-not-shown-in-windows-explorer-adb-works-fine/839414); [MacRumors: copying from Quest 2 to Mac](https://forums.macrumors.com/threads/how-can-i-copy-files-from-my-oculus-quest-2-to-mac.2431742); [SideQuest: problem copying media](https://sidequestvr.com/community/142/p/58208/problem-copying-media-files-to-my-oculus-quest-2) | **Fix** | Captures view (in progress). New: Wi-Fi transfer (small HTTP server on the LAN, QR code with URL and one-time token, browse/download captures, upload APKs/files) so no cable or MTP driver is needed. Optional one-tap USB file mode: `svc usb setFunctions mtp` (bridge; on the device now `sys.usb.config=adb`) | M | Captures view **yes** (PLAN 3.8); Wi-Fi transfer planned, not built |
| 19 | **Sideloading friction** (developer mode needs a verified org, phone/card, Horizon phone app; toggle disappears) | **medium-high**: [UploadVR: verification enforced](https://uploadvr.com/facebook-enforcing-oculus-developer-verification/); [forum: SMS verification broken](https://communityforums.atmeta.com/discussions/dev-quest/developer-verification-doesnt-work---two-step-sms-issue/1051286); [toggle missing on Quest 3](https://communityforums.atmeta.com/discussions/Questions_Discussions/developer-mode-toggle-still-missing-on-quest-3-even-after-account--org-both-show/1322016) | **Can't (gate) / fix (after)** | Q2I itself needs developer mode once, so it can't remove the gate. After setup Q2I installs APK+OBB on the headset (`pm install -r`, OBB copy) with no PC | done | APK install **yes** (ApkInstall.kt) |
| 20 | **Casting to TV/phone fails or disappears** | **medium**: [forum: cast option gone for Chromecast TV](https://communityforums.atmeta.com/pairing-connection-12/casting-from-quest-2-to-tv-172255); [r/OculusQuest casting issue](https://red.ks32.dev/r/OculusQuest/comments/1jrhebv/quest_2_casting_issue); [Chrome Unboxed: casting returns](https://chromeunboxed.com/chromecast-meta-brings-back-casting-support-to-quest-2-and-3/) | **Can't (mostly)** | Casting is `magicislandcastingservice` plus Meta servers (catalog: keep, high risk). Q2I must never disable it by profile (already "keep") and can include it in the Wi-Fi check. A local scrcpy-style mirror is out of scope | - | Kept on **yes** |
| 21 | **Facebook/Meta account bans or login loops make the headset unusable** | **medium**: [PC Gamer: account issues brick Quest 2](https://pcgamer.com/facebook-account-issues-are-rendering-some-oculus-quest-2-headsets-unusable); [forum 2026: banned, Quest unusable](https://communityforums.atmeta.com/other-troubleshooting-14/please-help-facebook-account-permanently-banned-and-now-my-meta-quest-3s-is-completely-unusable-180142); [Tom's Guide: fake Oculus accounts get users suspended](https://www.tomsguide.com/computing/online-security/hackers-are-using-fake-oculus-meta-accounts-to-get-facebook-users-suspended-everything-you-need-to-know); [UploadVR: logged out, apps missing](https://uploadvr.com/quest-users-log-out-missing-apps/) | **Can't** | Entitlements are server-side. Q2I's library still launches installed apps, but purchased apps check entitlement themselves. Advice only: keep the Meta account unlinked from Facebook/Instagram | - | - |
| 22 | **Guardian/boundary lost on every wake, "boundary not found"** | **medium**: [forum Aug 2025 Quest 2: boundary not found every time](https://communityforums.atmeta.com/other-troubleshooting-14/boundaries-always-not-found-when-putting-on-quest2-171212); [my boundary cannot be saved](https://communityforums.atmeta.com/other-troubleshooting-14/my-boundary-cannot-be-saved-171022); [Android Central: fixing boundary problems](https://www.androidcentral.com/gaming/virtual-reality/meta-quest-guardian-boundary-issues-fixed) | **Can't** | Guardian packages and `disable_guardian` are on the never-touch list. Possible later: tip to clear boundary history and keep the room lit | - | - |
| 23 | **Tracking loss, hand tracking switching on by itself** | **medium**: [forum: automatic hand tracking never disabled](https://communityforums.atmeta.com/other-troubleshooting-14/automatic-hand-tracking-either-never-disabled-or-tapping-controllers-is-hallucinating-170911); [controller tracking issues after 2.7](https://communityforums.atmeta.com/pairing-connection-12/controller-tracking-issues-after-2-7-update-178252); [r/OculusQuest2 hand tracking switching back](https://reddit.birdcat.cafe/r/OculusQuest2/comments/15vww79/hand_tracking_not_staying_and_switching_back_to) | **Can't (tracking) / guide (setting)** | The switch is stored in Meta's preferences service. No `settings` key was found on v210. Q2I can only point to Quick Settings > Movement tracking | S (guide) | No |
| 24 | **Black screen / stuck passthrough after wake; Quest 2 black after logo** | **medium**: [stuck on passthrough on wake](https://communityforums.atmeta.com/other-troubleshooting-14/quest-2-stuck-on-passthrough-on-wake-up-176694); [boots, logo, then black](https://communityforums.atmeta.com/other-troubleshooting-14/meta-quest-2-boots-shows-meta-logo-then-screen-goes-black-controllers-work-no-headset-tracking-174715); [Unity tracker: black on resume](https://issuetracker.unity3d.com/issues/oculus-black-screen-when-resume-from-sleeping-mode-on-quest?page=2) | **Can't (cause) / mitigate** | Compositor and runtime are Meta's. The Q2I restart button (#14) is a faster way out than the hold-the-button reboot. Never kill `vrshell` | S (reuse #14) | No |
| 25 | **Background bloat: Meta services always running** (store prefetch, ocms installer, telemetry) | **medium** (tech press + forum; measured on the device: ocms 640 s CPU/day, 924 s Wi-Fi wakelock/day) | **Fix (partly)** | Debloat profiles, deep sleep, ocms doze removal, auto-update components (done). Native telemetry daemons can't be stopped | done | **Yes** |
| 26 | **Quest 2 abandoned: final update, features missing vs Quest 3** | **high** (announcement + forum "after 2026" threads): [UploadVR](https://uploadvr.com/meta-is-winding-down-quest-2-quest-pro-support-next-year); [forum: after 2026](https://communityforums.atmeta.com/discussions/GamesApps/after-2026/1355440) | **Mitigate** | Q2I becomes more valuable after Meta stops: a stable, catalog-verified final build, and the update pause after v2.13 only blocks security patches (user choice, shown plainly) | S-M | Partly |

Complaints left out because no recurring pattern was found or they are pure hardware: lens scratches, facial-interface
rash, IPD, strap comfort, display blur (hardware); in-game ads in third-party titles (can't).

---

## 2. Prioritized new features

Build status (2026-11-18): #1, #2, #3, #4, #7, #8, #9 (quiet mode; per-app notification blocking not built),
#10 and #11 are built and described in PLAN.md sections 3.4, 3.11 and 3.12. #5 and #6 are not built. The on-device
checks still open for them are in `docs/device-test-plan.md`.

Ranked by (how many users hit it) x (how much Q2I can actually do) / effort. Every item keeps the existing rules:
reversible, logged, measured, never-touch list respected.

### 1. Final-update planner (v2.11 to v2.13 and the end of support) — S-M
- Overview card: "Meta's last feature update for Quest 2 is v2.13 (Jan-Mar 2027). Security fixes until Dec 2027."
  Shows the installed `ro.vros.build.version`, the security patch date and whether Q2I's catalog covers it.
- Three choices: *Stay on this version* (pause on, no reminder until the next security release),
  *Take updates when Q2I has checked them* (pause until the catalog for that build ships, then Update now),
  *Always take updates*.
- Before Update now: write a pre-update snapshot (package states, app versions from `dumpsys package`, props),
  and after the build fingerprint changes, run the drift check and show a "what Meta changed" diff: re-enabled
  packages, new packages, removed packages.
- Catalog: plan catalogs for vros211-213. After v2.13, the catalog is frozen and marked final.

### 2. Sleep guard: explain overnight drain and stop it — M
- **Sleep report** (morning card): drain while asleep vs awake off-face, from the batterystats step list
  (`device-idle-on` flags) plus `vrpowermanager` event log transitions. Example: "Lost 18 % overnight: awake
  off-face for 3 h 40 min (auto-sleep is 4 h). Asleep the rest of the time at 0.4 %/h, which is normal."
- **Bag-wake detection:** a `HEADSET_MOUNTED` or "Not idle" burst while unplugged and between 00:00 and 07:00, or
  repeated mount/unmount with no app launch, shows "your headset woke up by itself N times", with fixes:
  Auto Wake off (guided), short auto-sleep (guided), power off for transport.
- **Optional "Power off after N hours asleep and unplugged"** (off by default): an `AlarmManager`
  `setExactAndAllowWhileIdle` alarm wakes Q2I and runs `svc power shutdown` through the bridge. Open device check:
  whether the bridge is reachable from a doze maintenance wake (Wi-Fi is off in doze, see B3; the localhost:5555
  listener may survive), and whether the user accepts "the next start needs the PIN". Ship only if verified.

### 3. Power menu that works — S
- "Restart" and "Power off" in Q2I (bridge: `svc power reboot`, `svc power shutdown`). A confirm dialog says that
  the PIN is needed after a restart and that a running download installs on restart (uid 1061 check, already
  built). This works around the v77+ hang, the hard-to-find power off and black screens after wake.
- Device check with the user present: time from tap to power-off vs Meta's menu (the complaint is 1-3 min).

### 4. Wi-Fi and streaming check — M
- App: `WifiManager.getConnectionInfo()` (band, RSSI, link speed, Wi-Fi standard). Bridge: `cmd wifi status`
  (retry/lost TX rates) and the connection-event log in `dumpsys wifi` (disconnects and failure codes per day).
- Plain verdicts: "2.4 GHz: Air Link and Virtual Desktop will stutter", "17 disconnects today, most with reason X:
  try a separate 5 GHz network or switch off Wi-Fi 6/7 features". Also a check before launching VD, Steam Link or
  Air Link.
- Metric: disconnects per day and median link speed before and after the user's change.

### 5. Wi-Fi file transfer and capture sharing — M (planned in PLAN 3.8, not built)
- A local HTTP server, started on demand from the Files panel, bound to the Wi-Fi interface only. A random
  one-time token goes in the URL and the QR code. It stops when the panel closes or after 15 minutes idle. It
  offers captures (newest first, with thumbnails), any folder under shared storage, and uploads (APK and OBB go
  straight to the installer flow).
- One-tap "USB file transfer mode" (`svc usb setFunctions mtp`, bridge) for people who do use a cable.
- This solves the MTP/Mac pain and the "how do I get my recordings off" problem without SideQuest.

### 6. Game version safety for mods — M
- Before Q2I's Update now or a manual Store update: copy `pm path <pkg>` APKs, the OBB folder and (bridge) the
  `Android/data/<pkg>` folder into `/sdcard/Q2I/backups/<pkg>/<versionCode>/`. Show size first.
- "Go back to version X": uninstall (with confirmation) then `pm install` of the saved APKs, restore OBB and data.
  Shell can't downgrade in place on a retail build, so the data copy is what keeps saves.
- Pairs with the existing global auto-update switch. Mod users (Beat Saber, Gorilla Tag) currently use QAVS or
  ModsBeforeFriday for this.

### 7. "Why did my game close or stutter" session report — M
- After a game session (the watcher already knows start and end): `dumpsys activity exit-info <pkg>` reason
  (LOW_MEMORY, ANR, crash, killed by user), thermal status during the session, and, if `READ_LOGS` or the bridge is
  available, `logcat -s VrApi` FPS/stale-frame summary.
- If closed for low memory: offer "always clean launch this game" with one tap. Measure stale frames and MemAvailable
  per session before and after.
- Device fact: exit-info is readable through the bridge and already holds 999 LOW_MEMORY records on the test headset.

### 8. Controller battery tracking — S
- Sample `dumpsys OVRRemoteService` at boot, at game start and end, and every few hours while awake. Show both
  controllers on Overview, warn at 15 %, and flag drain while stored ("left controller lost 20 % in 3 days while
  unused: take the battery out or check for a stuck button").

### 9. Quiet mode during games — S + device check
- During a game session: Android DND (`cmd notification set_dnd priority`, bridge; revert with `set_dnd off`
  when the session ends or if Q2I crashes, using the session journal that already exists).
- Per-app notification block for third-party apps (`pm revoke <pkg> android.permission.POST_NOTIFICATIONS`, undo with
  `pm grant`).
- Open check: whether Meta's in-VR notification toasts (`notification_proxy`, `vrshell`) respect Android DND.
  If they don't, ship only the per-app block and say so.

### 10. Charging reminder — S
- Optional notification "Battery at 80 %: unplug to reduce wear" from `ACTION_BATTERY_CHANGED`, plus a
  learned-capacity trend in Health (already parsed). Q2I can't stop charging and must say so.

### 11. Settings shortcuts for what Q2I can't change — S
- One page with direct links to Meta's own controls: Software update (`com.oculus.action.SOFTWARE_UPDATE_SETTINGS`),
  Storage (`com.oculus.action.STORAGE_SETTINGS`), Wi-Fi (`com.oculus.action.WIFI_SETTINGS`), Bluetooth,
  Quick settings (`com.oculus.action.QUICK_SETTINGS`), Settings (`com.oculus.action.SETTINGS`). All found as intent
  filters of `com.oculus.panelapp.settings` on v210. Add a short "how to" line for Auto Wake, Battery Saver,
  hand-tracking auto-switch and refresh rate, which have no deep link.
- Verify each action still resolves after every OS update (`cmd package resolve-activity -a <action>`) and hide
  dead ones.

---

## 3. Read-only checks done on 2026-11-18 (v210)

| Check | Result |
|---|---|
| `getprop ro.vros.build.version` | 210 (catalog file is vros209) |
| `settings list secure/global/system` (filtered) | no keys for auto-wake, hand-tracking switch, Meta AI, guardian or refresh. Meta keeps them in its preferences service (not readable). `double_tap_to_wake=1`, `wake_gesture_enabled=1` are AOSP keys with no known effect on Quest (untested) |
| `dumpsys vrpowermanager` | AutoSleepTime 4 h; event log has timestamped activity/idle transitions usable for bag-wake detection |
| `dumpsys notification` | Android notifications come mainly from `metacam`, `android`, `vrshell`, `systemdriver`, `guardian`. Promo traffic does not show up as Android notifications |
| `cmd notification help`, `svc power` | `set_dnd`, `snooze`, `svc power shutdown/reboot/forcesuspend` are available to the shell (none executed) |
| `pm list packages` | `com.facebook.horizon` installed as a stub (`versionName=0.0.0.0.0`); `quickpromotionservice`, `horizonadidservice`, `guidebook`, `assistant`, `systemintelligence` present; `magicislandcastingservice` at default state |
| `cmd wifi status`, `dumpsys wifi` | band, Wi-Fi standard, RSSI, link speeds, retry/lost TX rates and connection events readable |
| `getprop sys.usb.config` | `adb` (no MTP by default) |
| `dumpsys package com.oculus.panelapp.settings` | deep-link actions listed in feature 11 |
| `dumpsys activity exit-info` | 999 LOW_MEMORY exits in history, mostly cached Meta processes; some Meta services killed at foreground-service level |
| `/sdcard/Oculus/` | `Screenshots` 135 files, `VideoShots` 93 files, `Avatars` |

Open device checks (user present): bridge reachability from a doze alarm (feature 2), shutdown timing (3), DND vs Meta
toasts (9), MTP switch and revert (5).
