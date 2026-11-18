# Optimizations and diagnostics: what Q2I can actually do

Device: Quest 2 (`hollywood`), Horizon OS v210 (`ro.vros.build.version=210`, branch `releases-oculus-14.0-v210`),
Android 14 / SDK 34, build `UP1A.231005.007.A1`, 256 GB model. Probed read-only over ADB on 2026-11-18
(uptime about 30-40 min after a shell reboot, headset off-face and on the charger). No setting was changed.

Terms used below:

- **App** = something `dev.q2i` can do with ordinary Android APIs plus the permissions it already holds or can be
  granted once by the PC setup (`WRITE_SECURE_SETTINGS`, `GET_USAGE_STATS` app-op, `QUERY_ALL_PACKAGES`).
- **Bridge** = needs the shell (uid 2000) through Q2I's ADB bridge.
- **Dev-grant** = a `development` protection-level permission that `pm grant` can give to Q2I once from the PC
  setup or the bridge. Verified levels (from `dumpsys package android`):

| Permission | Protection level | Grantable with `pm grant` |
|---|---|---|
| `DUMP` | signature\|privileged\|development | yes |
| `BATTERY_STATS` | signature\|privileged\|development | yes |
| `READ_LOGS` | signature\|privileged\|development | yes |
| `PACKAGE_USAGE_STATS` | ...\|development\|appop | yes (app-op already used) |
| `WRITE_SECURE_SETTINGS` | ...\|development | yes (already granted) |
| `SET_PROCESS_LIMIT` | ...\|development | yes |
| `CHANGE_APP_IDLE_STATE`, `FORCE_STOP_PACKAGES`, `CLEAR_APP_CACHE`, `DEVICE_POWER` | signature\|privileged | no, bridge only |
| `KILL_BACKGROUND_PROCESSES` | normal | yes, manifest only |

Granting `DUMP` + `BATTERY_STATS` would let Q2I read battery statistics without the bridge (via
`BatteryStatsManager` / `IBinder.dump`). Not yet tested from the app process; SELinux may still block some
`dumpsys` targets for `untrusted_app`. Until tested, every `dumpsys` source below is marked **bridge**.

---

## 1. Baseline measured on 2026-11-18

### 1.1 Battery

| Item | Value | Source |
|---|---|---|
| Level / status | 76-79 %, charging (AC), 1.09 A into the battery | `dumpsys battery`, `service call batteryproperties 1 i32 2` |
| Voltage / temperature | 4.21-4.25 V, 36.7-37.0 °C | `dumpsys battery` |
| Cycle count | **21** | `android.os.extra.CYCLE_COUNT` in the sticky `ACTION_BATTERY_CHANGED` |
| Learned capacity | **3317 mAh** (min = max = last learned) | `dumpsys batterystats` "Last learned battery capacity" |
| Estimated capacity | 3221 mAh | same |
| Design capacity | 3640 mAh (Quest 2 spec, not reported by the OS) | external spec |
| Health estimate | 3317 / 3640 = **91 %** | computed |
| `BATTERY_PROPERTY_STATE_OF_HEALTH` (id 10) | 0 (not reported) | `service call batteryproperties 1 i32 10` |
| `CURRENT_AVERAGE`, `ENERGY_COUNTER` | unsupported (status -1) | ids 3 and 5 |
| Controllers | right 60 %, left 40 % (both "Searching") | `dumpsys OVRRemoteService` |

Drain since last charge (`dumpsys batterystats`, window of 25.6 h on battery, 24.6 h of it in deep doze):

| State | Time | Discharge | Average current | Rate (of 3317 mAh) |
|---|---|---|---|---|
| Deep doze (asleep) | 24.6 h | 258 mAh | **10.5 mA** | **0.32 %/h (7.6 %/day)** |
| Screen off, not dozing | 0.67 h | 245 mAh | ~366 mA | ~11 %/h |
| Screen on | 18.5 min | 505 mAh | ~1.6 A | ~49 %/h |
| Total | 25.6 h | 1008 mAh (21-34 %) | | |

Cross-check from the "Discharge step durations" history (one line per 1 % step, state-tagged): the last six
`device-idle-on` steps took 1h28, 2h50, 1h31, 4h10, 2h19, 4h09 = 16.5 h for 6 % = **0.36 %/h** asleep.

An older saved window (5.0 days, see 4.4) gives the same picture: deep doze 1832 mAh in 116 h = 15.8 mA
(0.48 %/h); screen-off-but-awake 1000 mAh in about 3.1 h (~320 mA).

Caveat: on Quest the Android "screen" state does not track the VR panel cleanly. Batterystats reported only
41 min of screen-on over 5 days, so part of real VR use is booked as "screen off, not dozing". The reliable
split is **dozing vs. not dozing**, plus Q2I's own sampling tagged with the `vrpowermanager` state.

Live sampling (off-face, on charger, 30 s interval, `BATTERY_PROPERTY_CURRENT_NOW` + `dumpsys vrpowermanager`):
see 1.6. An idle discharge rate could not be measured live today because the headset stayed on the charger.

### 1.2 Off-face behaviour (the largest battery lever found)

`dumpsys vrpowermanager`:

```
isAutosleepDisabled: false
AutoSleepTime: 14400000 ms          <- 4 hours
ActiveDonDetector: prox
State: HEADSET_UNMOUNTED
Device idle state: Idle
Event log:
  10:31:29.545 - Ignoring notifyDeviceIdle: AutosleepDisabled - false, current state - HEADSET_UNMOUNTED
```

`dumpsys power`: `mWakefulness=Awake`, `mScreenOffTimeoutSetting=86400000`, `sleep_timeout=-1`.

With the headset off-face for 5+ minutes it was still fully awake. `dumpsys cpuinfo` over the same 36 s:
`mrsystemservice` 33 %, `trackingservice` 29 %, `com.oculus.vrshell` 27 %, sensors HAL 22 %,
`vrruntimeservice` 15 %, `ocms` 9 %. Load average about 7. Tracking, the MR stack and the shell keep running
until the auto-sleep timer (4 h on this headset) fires. Asleep the headset draws about 10-16 mA; awake
off-face it draws hundreds of mA. Shortening auto-sleep is therefore the biggest battery win for a headset
that is set down rather than powered off.

`content call --uri content://com.oculus.rc --method GET_PROPERTY` (read-only) returns
`{disable_guardian=false, set_proximity_close=false, disable_dialogs=true, disable_autosleep=false}`, so
auto-sleep is not disabled by the test-automation provider; the 4 h value is the user's Settings choice
(Settings > System > Power; the menu's maximum is 4 h).

### 1.3 Background CPU, wakelocks and alarms (since last charge, 25.6 h)

From `dumpsys batterystats -c` (parsed with the format in 4.4):

| Rank | Holder (uid) | Partial wakelock, actual | Note |
|---|---|---|---|
| 1 | `com.oculus.ocms` (10009) | 924 s `TimedWifiLock::installer_lock` | store installer / auto-update |
| 2 | system (1000) | 787 s `ConnectivityService` | |
| 3 | `com.oculus.updater` (10027) | 245 s `TimedWifiLock:update_manager_wake_lock` | OS updates |
| 4 | system (1000) | 180 s `deviceidle_maint` | doze maintenance windows |
| 5 | audioserver (1041) | 43 s `AudioMix`, 19 s `MmapPlayback` | `MmapPlayback` was held for the whole 30 min uptime |

CPU time by uid (user+system): system 1724 s, kernel/root 691 s, **ocms 640 s**, vrshell 526 s,
systemdriver 226 s, **updater 144 s**, audioserver 127 s, guardian 78 s.

The older 5-day window ranks the same: ocms 3222 s CPU and 4031 s of `installer_lock`, with
`AutoUpdateJobService` running 59 times (1201 s), `appsafety` `PackageIntegritySyncJobService` 49 runs (1088 s)
and `PackagePartsUploadJobService` 55 runs (431 s), `store` `GraphQLPrefetchJobService` 57 runs,
`configuration` WorkManager 175 runs.

Wakeup alarms (25.6 h): `DhcpClient.wlan0.KICK` 27, `DeviceIdleController.deep` 17, `*job.deadline*` 14,
`WriteBufferAlarm` 13, `com.oculus.updater` WifiWaitAlarm 9 + CheckPeriodAlarm 4 + IdleAlarm 2,
`vrshell` FBNS keepalive 7, `ocms` AutoUpdateOnScreenOffAlarmReceiver 3. 25 alarms pending now.

Kernel wakelocks: `PowerManagerService.WakeLocks` 2169 s, `qcom_rx_wakelock` 927 s (Wi-Fi RX),
`sensorservice-sbhw` 476 s, `trackingservice.powermonitor` 439 s, `cms.powermonitor` 434 s, `wlan` 179 s.

Scheduled jobs by package now: ocms 12, permissioncontroller 7, horizon 6, explore 3, others 1-2.

Doze allowlist (`dumpsys deviceidle whitelist`), these are exempt from doze and standby buckets:
`com.oculus.updater`, `com.oculus.ocms`, `com.oculus.horizon`, `com.oculus.deviceauthserver`,
`com.oculus.companion.server`, providers.calendar/downloads, `com.android.shell`; "except idle" also
`vrshell`, `presence`, `preshutdowntaskservice`, `os.chargecontrol`, `pauldron`, providers.contacts.
`am get-standby-bucket com.oculus.ocms` = **5 (EXEMPTED)**, so deep sleep (restricted bucket) has no effect on
ocms. The top background consumer can only be reduced by disabling it (breaks installs and app updates) or by
removing it from the doze allowlist (see 2.3).

Batterystats' per-uid power model is weak on Quest: the itemised `pwi` entries add up to ~140 mAh of 1008 mAh
discharged (screen 55, systemux 27.5, vralertservice 14.5, Bluetooth 11.7, Wi-Fi 10.0, store 4.9). Rank apps
by CPU time and wakelock time, not by the mAh estimate.

### 1.4 Processes and memory

**Counting method used by Q2I** (`core/Parsers.metaProcessCount`): run `ps -A -o NAME` and count names that
match `^(com\.oculus|com\.meta|com\.facebook|horizonos)\.`. Each process counts once, so `:service`
sub-processes count separately. Native daemons (`vendor.oculus.*`, `trackingservice`, `mrsystemservice`,
`telemetry`) are **not** counted.

| Measurement | Uptime | Count | Notes |
|---|---|---|---|
| `spikes/home-test/baseline.txt` (`meta_procs: 27`) | **80 s** | 27 | right after boot, before lazy services and jobs started |
| `research/device-snapshot/meta-processes-idle.txt` | ~30 min idle | 36 | same regex; the file also has 10 native `vendor.oculus/meta` lines (46 total) |
| Now | 33 min | 36 | 31 if only `com.oculus.` is counted |

So 27 and 36 are not a regression: they were taken at different uptimes. The count rises during the first
minutes as jobs and cached processes appear. From `dumpsys activity lru` the 36 split into **26 active**
(persistent, services, visible, foreground) and **10 cached** (`cch`), and the cached set changes as the user
opens panels (store, socialplatform, PeopleTab, settings, library). Differences between the two 36-lists:
`explore`, `oemconfig`, `remotedesktop`, `systemutilities`, `openxr.runtimebroker` gone; `backuptransportservice`,
`horizonmediaplayer:SpatializerService`, `panelapp.library`, `socialplatform`, `socialplatform:PeopleTab` new.

Recommendation for the overview metric: count only **non-cached** Meta processes, sample at a fixed condition
(for example 3 min after boot-complete, or after the headset has been idle 2 min), and store the stock
baseline taken the same way before Q2I changes anything. Show cached processes separately, they cost memory
but no CPU unless woken.

Memory now: MemTotal 5.97 GB, MemAvailable **2.99 GB** (3.93 GB at 80 s uptime), swap (zram) 3.67 GB, 0 used.
Meta app processes: 37 by `dumpsys meminfo` PSS, **1.52 GB** total; biggest: vrshell 473 MB, store 179 MB
(cached panel), vrruntimeservice 158 MB, panelapp.library 90 MB, presence 56 MB, guardian 46 MB, ocms 41 MB.
Native: trackingservice 143 MB, mrsystemservice 62 MB, telemetry 44 MB.
`cached_apps_freezer=disabled` (global setting) and `use_freezer=false`: cached processes are not frozen
on this OS build, so a cached Meta process can still run code.

### 1.5 Boot time

From `logcat -b events` (`boot_progress_*`), uptime in ms:

| Event | ms |
|---|---|
| `boot_progress_start` (zygote) | 4578 |
| `boot_progress_system_run` | 6125 |
| `boot_progress_ams_ready` | 8181 |
| `boot_progress_enable_screen` / `sf_stop_bootanim` | **9830** |
| `uc_finish_user_unlocked` (after PIN) | ~29100 (depends on when the PIN is typed) |

Bootloader stages: `ro.boot.boottime=1BLE:3016,2BLE:380,AVB:128` (about 3.5 s before the kernel).
The PLAN baseline (Home resumed at ~9.5 s) matches. Use `enable_screen` for "system ready" and
"unlock to Home ready" (unlock event to `vrshell` resumed) as a second, PIN-independent number.

### 1.6 Live current samples

Headset off-face (`State: HEADSET_UNMOUNTED`), on the AC charger, one sample every 30 s:

```
uptime_s  CURRENT_NOW(µA)  CHARGE_COUNTER(µAh)  level  mV    0.1°C
2253.6    +1089354         2566108              79     4246  370
2283.7    +1110350         2575260              80     4246  370
2313.7    +1108397         2583396              80     4253  370
2343.8    +1115722         2591978              80     4241  372
2373.8    +1136229         2600757              80     4264  372
2403.9    +745605          2608624              81     4250  372
```

Charge counter rose 42.5 mAh in 150 s = 1.02 A average, which matches `CURRENT_NOW` (positive = into the
battery). One sample read 0 for both values (a transient failed binder read): the app must discard zero reads.
Discharge current could not be sampled because the headset stayed plugged in.

### 1.7 Storage

`df` /data: 231 GB, 94 GB used, **138 GB free**. `dumpsys diskstats` (cached by the system, refreshed by a
daily job): apps 78.6 GB, app data 34.2 GB, **app caches 4.58 GB**, videos 7.4 GB, photos 0.27 GB.

Largest caches: Roblox 1273 MB, **Explore 1176 MB**, **Browser 772 MB**, Store 265 MB, systemux 222 MB,
VRChat 161 MB, spatial_persistence_service 155 MB, socialplatform 101 MB, avatar2 65 MB, Rec Room 64 MB.

Largest OBB folders (`du -sk /sdcard/Android/obb/*`): VAIL 8.1 GB, TWD 6.9 GB, BONELAB 6.6 GB,
Blade & Sorcery 6.2 GB, Population: One 3.2 GB, gunraiders 1.9 GB, Beat Saber 1.5 GB, Rec Room 1.3 GB.

Largest `Android/data`: `com.ramenvr.zenith` **15.5 GB**, Population: One 1.0 GB, PojavLauncher 0.9 GB,
gunraiders 0.9 GB, QCXR 0.8 GB, Blade & Sorcery 0.6 GB.

Leftovers of uninstalled packages (folder present, package absent from `pm list packages -u`):
`obb/com.oculus.gamingactivity` (empty), `obb/com.oculus.shellenv` (empty), `data/com.oculus.gamingactivity`
(22 KB), `data/com.oculus.mrservice` (7 KB), `data/com.oculus.shellenv` (**87 MB**, last written 2023).
Also about 45 empty OBB folders of installed system apps (harmless, created by the OS).

Shared storage: `Oculus/VideoShots` **7.2 GB** in 93 recordings (oldest 2021-11), `Oculus/Screenshots` 20 MB,
`Download` 2.3 GB (duplicate APKs: `beat-saber.apk` + `beat-saber (1).apk` 1.3 GB, three copies of the BMBF
APK, a `.deb`), `QuestAppVersionSwitcher/Backups` 1.8 GB, `QuestPatcher` 0.2 GB.

`dumpsys obb_management` (bridge) lists every OBB folder with file counts and its storage tree, a ready
source for the OBB view.

---

## 2. Candidate optimizations

Format per item: what it does / command / bridge? / persistence / revert / risk / how to measure.

### 2.1 Battery

**B1. Shorter auto-sleep (off-face).**
- What: Horizon puts the headset to sleep `AutoSleepTime` after it is taken off. Now 4 h. 1-5 min would cut the
  awake-off-face state (hundreds of mA, tracking + MR + shell running) to minutes.
- Read: `dumpsys vrpowermanager` → `AutoSleepTime: <ms>`, `isAutosleepDisabled`, `State`. **Bridge** (dumpsys).
- Write: stored in Meta's preferences service (`dumpsys PreferencesService` → PERMISSION_DENIED). No shell
  property or `settings` key found. The only scripted control is `content://com.oculus.rc` `SET_PROPERTY
  disable_autosleep:b:<bool>`, which only switches auto-sleep fully off/on and needs the user's Store PIN.
  Q2I should therefore **recommend** the value and open Settings > Power for the user, then verify by reading
  `AutoSleepTime` again.
- Persistence: permanent (Meta setting). Revert: user picks the old value. Risk: none.
- Measure: Q2I samples `CURRENT_NOW` while `State: HEADSET_UNMOUNTED` and counts minutes from unmount to
  `mWakefulness=Asleep` (`dumpsys power`) before/after; batterystats "not dozing" discharge per day.

**B2. Do not disable or simulate the proximity sensor.** `am broadcast -a com.oculus.vrpowermanager.prox_close`
keeps the headset awake off-face (it is the opposite of a battery fix) and `automation_disable` reverts it.
The current `set_proximity_close=false`. Q2I should only *detect* this state (`Virtual proximity state` in
`dumpsys vrpowermanager`, `set_proximity_close` in the rc provider) and warn, because tools like SideQuest
leave it on and it drains the battery. Proximity props are on the never-touch list.

**B3. Meta Wi-Fi sleep.** `pm list features` includes `oculus.software.wifi.sleep`; `dumpsys deviceidle`
shows `mWifiOffDuringDozeEnable=true`; batterystats shows Wi-Fi `disconn` 82 % of the 25.6 h window and
"WiFi Sleep time" 98.5 %. Wi-Fi is already switched off in deep doze. No user-visible switch was found and no
change is needed. Measure: Wi-Fi `disconn` share and `qcom_rx_wakelock` / `wlan` kernel wakelock time.
`wifi_sleep_policy=1` (global) is the legacy AOSP key and is ignored on Android 14.

**B4. Reduce Meta background work (ocms auto-update, updater, appsafety, store prefetch).**
- Facts: ocms is the #1 non-system wakelock and CPU user; it is doze-exempt and in bucket EXEMPTED.
- Options, from soft to hard:
  1. Turn off "auto-update apps" in Meta settings (user action, keeps the installer working). Expected to
     remove most `AutoUpdateJobService` runs and `installer_lock`. Not verified yet.
  2. Remove from the doze allowlist: `dumpsys deviceidle whitelist -com.oculus.ocms` (bridge). For a system
     allowlist entry this records a "removed system app" entry in `/data/system/deviceidle.xml`, which persists
     across reboots. Revert: `cmd deviceidle sys-whitelist +com.oculus.ocms` (or `reset`). Risk: medium,
     downloads during sleep stop; installs while awake still work. Not tested on this headset.
  3. Deep sleep (`am set-standby-bucket … restricted`) has no effect on exempted packages; Q2I must not
     claim savings for ocms, updater or horizon via deep sleep. Use it for non-exempt Meta apps (explore,
     store, socialplatform, metacam, guidebook, identitymanagement …), where it is verified to work.
  4. Disable only ocms' three auto-update components (bridge): `pm disable --user 0` on
     `com.oculus.ocms/.updates.auto.AutoUpdateJobService`, `.AutoUpdateWhenChargingJobService` and
     `.AutoUpdateOnScreenOffAlarmReceiver` (all three exist in the v210 OCMS manifest). JobScheduler skips jobs
     whose component is disabled (`readyComponentEnabled: false`); ocms itself stays enabled, so manual installs
     and updates keep working. Reversible with `pm default-state --user 0 <component>`. Not tested on the device
     yet (device check D6 of the update-control task).
- Measure: per-uid partial wakelock time and CPU time per 24 h from batterystats; job counts per package
  from `dumpsys jobscheduler`; deep-doze mA from 1.1.

**B5. Updater.** `com.oculus.updater` holds ~245 s/day of Wi-Fi wakelock plus 13 `OSUpdateCheckJobService`
runs. Cannot be disabled (protected). The update pause (PLAN 3.4) puts only the updater (uid 10027) in a local
VPN that answers every lookup with "no such name" and every connection with a reset, so its checks fail at once.
The payload itself is downloaded by `update_engine` as root and tagged with uid 1061 (`AID_OTA_UPDATE`):
`dumpsys netstats --full --uid` showed 216.8 MB on 11-17 and 1.11 GB on 11-07 for uid 1061, and only a few KB a
day for uid 10027. A download that started before the pause still installs at the next restart; Q2I reports it
from the uid 1061 counter. Measure the same way as B4 (record `pause_os_updates`, packages = updater).

**B6. Brightness.** `screen_brightness=10`, `screen_brightness_for_vr=86`, `dumpsys display` Display
Brightness 0.035 (Android display state while off-face). Batterystats books all screen time as "dark". Whether
`settings put system screen_brightness[_for_vr]` changes the VR panel was not tested; the Meta brightness slider
lives in the quick settings. Recommendation: no automatic change, show the advice only. Measure: `CURRENT_NOW`
on-face at two slider positions in the same app.

**B7. Battery Saver (Meta).** Exists in Settings > Power on current Horizon OS (72 Hz cap, foveation, 50 %
brightness according to Meta and press reports). `low_power=0` now. Setting the AOSP `low_power` key directly
is not equivalent and is not recommended. Q2I can deep-link the user to it.

**B8. Bluetooth.** `bluetooth_on=1`, 11.7 mAh/day and `hal_bluetooth_lock` kernel wakelock. Only useful to
switch off when no Bluetooth audio/gamepad is used (controllers do not use Android Bluetooth). Low value.

**B9. Telemetry upload.** Native `telemetry`, `crashtelemetry`, `vendor.oculus.hardware.telemetry@1.0-service`
run always (44 MB PSS, ~4.5 % CPU while active). `persist.ovr.enable_wakelock_telemetry=false`,
`persist.ovr.mic_policy_event_telemetry.enabled=true`, `persist.ovr.bodyapi.iobt_fbs_telemetry_enable=1`.
`init.svc.wifitelemetry` is a periodic one-shot (seen `restarting`). These are native services and vendor
`persist.ovr.*` props; shell cannot stop init services and very likely cannot set `persist.ovr.*` (vendor
property context, not tested). Achievable: disable Java-side metrics packages that are in the catalog
(`com.oculus.ovrmonitormetricsservice`, `com.oculus.statscollector`, `bugreportuploader`). Measure: CPU time of
those uids and process count.

### 2.2 Performance and smoothness (`debug.oculus.*`)

All are `setprop` from the shell (**bridge**), reset on reboot, revert with `setprop <name> ""` (empty) or reboot.
Quest 2 values from Meta's "System properties" page; on this device all of them are **unset** (= app/OS
default). Only `debug.oculus.forceChroma=1` is set.

| Property | Values (Quest 2) | Default | Effect | Risk |
|---|---|---|---|---|
| `debug.oculus.refreshRate` | 60, 72, 80, 90, 120 | 72 (app may request more) | display rate; higher = smoother, more power and heat | low; app may ignore |
| `debug.oculus.cpuLevel` / `gpuLevel` | small integers (0-4 on Quest 2 per community reports; Meta documents no range) | set by app / dynamic | override clock levels; higher = fewer drops, more heat | medium (thermal throttle) |
| `debug.oculus.textureWidth` / `textureHeight` | any | 1440 x 1584 | eye-buffer resolution (sharpness vs GPU cost) | medium (GPU-bound games drop frames) |
| `debug.oculus.foveation.level` | 0-4 | app | fixed foveated rendering strength | low |
| `debug.oculus.foveation.dynamic` | 0/1 | 1 in apps with dynamic FFR | 0 = fixed level | low |
| `debug.oculus.swapInterval`, `phaseSync`, `adaclocks.force`, `guardian_pause` | community-only | - | undocumented; do not ship | unknown |

Current system rate: `dumpsys SurfaceFlinger` → `VSYNC period: 11111111 ns` = **90 Hz** in Home
(`ro.surface_flinger.disable_refresh_rate_update=true`; the panel mode table lists 60-120 Hz modes).
`feature:oculus.software.settings.refresh_rate` is present (user setting in Meta Settings).

How to measure smoothness: the app cannot read the compositor directly. Options: `dumpsys SurfaceFlinger`
VSYNC period (bridge) to confirm the active rate; `logcat -s VrApi` lines (bridge or `READ_LOGS` dev-grant)
which print once per second `FPS=<n>/<target>, Prd=…, Tear=…, Early=…, Stale=…, CPU4/GPU=<lvl>/<lvl>,
<cpu MHz>/<gpu MHz>, …, Temp=…` for VrApi/OpenXR apps; stale-frame counts per minute are the smoothness metric.
Thermal state from `PowerManager.getCurrentThermalStatus()` (app, no permission) and
`dumpsys thermalservice` temperatures (bridge).

**P1. Clean launch.** Before a game: `am kill-all` (shell; kills cached/background processes) or
`ActivityManager.killBackgroundProcesses(pkg)` (app, `KILL_BACKGROUND_PROCESSES`, normal permission; only
affects cached processes). Measure MemAvailable and Meta process count before/after and the VrApi stale count.
Expected effect small on Quest 2 (2.9-3.9 GB free already); useful for heavy games (VAIL, BONELAB).

**P2. Persist props `persist.ovr.enable_downclock_cpu_and_ram=0`, `enable_downclock_gpu=0`,
`enable_energy_aware_schedule=0`, `enable_mglru=0`, `lazy_gpumem=0`, `foreground.cpus=0-3`.** Interesting
for battery/perf but vendor-owned; not writable by shell as far as known, persist across reboot if they were.
Do not touch; listed for completeness.

**P3. Cached-apps freezer.** `settings put global cached_apps_freezer enabled` + reboot would freeze cached
processes (Android 11+ feature). Meta ships it disabled; its own resource orchestrator (`IContainerService`,
`IResourceEnforcementService`, `crcs`) may conflict. Experimental only, needs a reboot, user present.

### 2.3 Background and memory

| Item | Command | Bridge | Persists | Revert | Risk |
|---|---|---|---|---|---|
| Disable package | `pm disable-user --user 0 <pkg>` | yes | yes | `pm enable` | per catalog |
| Deep sleep | `am set-standby-bucket <pkg> restricted` + `cmd appops set <pkg> RUN_ANY_IN_BACKGROUND ignore` | yes | bucket: until the system re-evaluates (usage can promote it); app-op: yes | old bucket + `default` | low; no effect on EXEMPTED (bucket 5) packages |
| Remove from doze allowlist | `dumpsys deviceidle whitelist -<pkg>` | yes | yes | `cmd deviceidle sys-whitelist +<pkg>` | medium |
| Background data restriction | `cmd netpolicy add restrict-background-blacklist <uid>` | yes | yes | `remove …` | low-medium; untested on Horizon |
| Force-stop | `am force-stop <pkg>` | yes | until restarted | none | low; persistent/bound services restart |
| Kill cached | `killBackgroundProcesses` | no (app) | no | none | none |
| Process limit | `SET_PROCESS_LIMIT` dev-grant, `ActivityManager.setProcessLimit` hidden API | dev-grant | no | reset to -1 | medium, untested |

Measure: non-cached Meta process count (1.4), MemAvailable (`ActivityManager.getMemoryInfo`, app), Meta PSS
total (`dumpsys meminfo`, bridge), per-uid CPU and wakelock time per day (batterystats).

### 2.4 Storage cleanup

| Item | Command | Bridge | Safe? |
|---|---|---|---|
| All app caches | `pm trim-caches 999G` (frees caches until the requested free space is reached; with a huge value it clears all) | yes (`CLEAR_APP_CACHE` is privileged) | yes; apps rebuild caches. Explore + Browser + Roblox alone = 3.2 GB |
| One app's cache | no per-app shell command without root; `pm trim-caches` is global | - | - |
| Leftover folders of uninstalled apps | `rm -r /sdcard/Android/{data,obb}/<pkg>` after checking `pm list packages -u` | yes (Android 14 blocks app access to `Android/data` and `obb`) | yes, with a dry-run list; found 87 MB here |
| Unused OBBs | OBB of an installed but long-unused game: offer uninstall instead (`GET_USAGE_STATS` last-used + `StorageStatsManager`) | app for sizes, bridge or `REQUEST_DELETE_PACKAGES` for uninstall | user choice |
| Duplicate downloads | hash/size match in `/sdcard/Download` | app (`MANAGE_EXTERNAL_STORAGE`) | user confirms |
| Screen recordings | `/sdcard/Oculus/VideoShots` (7.2 GB, oldest 2021) | app | user confirms, offer export first |
| QuestAppVersionSwitcher backups | `/sdcard/QuestAppVersionSwitcher/Backups` 1.8 GB | app | user confirms |

Never delete: `Android/data` of installed apps (saves, mods; Zenith's 15.5 GB is game content), anything under
`/data`. `pm clear` is on the never list.

Measure: `StatFs(/data).availableBytes` before/after (app), `StorageStatsManager.queryStatsForPackage` cache
bytes (app with usage access).

---

## 3. Prioritized table

| # | Optimization | Expected effect | Evidence | Bridge | Persistence | Risk |
|---|---|---|---|---|---|---|
| 1 | Auto-sleep from 4 h to 1-5 min (user changes it; Q2I recommends, deep-links and verifies) | Removes the awake-off-face state: hundreds of mA → ~10-16 mA after the timeout. Largest saving for a headset set down without pressing power | `AutoSleepTime: 14400000`, off-face awake with ~1.3 cores busy, 320-366 mA non-doze vs 10.5 mA doze | read: yes; write: user | permanent | none |
| 2 | Clear app caches (`pm trim-caches`) | 4.6 GB now (Roblox 1.3, Explore 1.2, Browser 0.8 GB) | `dumpsys diskstats` | yes | until caches regrow | low |
| 3 | Clean shared storage: old recordings, duplicate APKs, version-switcher backups | 7.2 + 1.4 + 1.8 GB here | `du` | no (app) | permanent | user decides |
| 4 | Reduce ocms auto-update work (auto-update off, optionally drop from doze allowlist) | ocms is #1 Meta CPU (640 s/day) and Wi-Fi wakelock (924 s/day) user; lower deep-doze mA | batterystats | setting: user; allowlist: yes | permanent | low / medium |
| 5 | Deep sleep for non-exempt Meta apps (store, explore, socialplatform, metacam, guidebook…) | fewer jobs and cached processes; store GraphQL prefetch 57 runs/5 days | jobscheduler, batterystats | yes | yes | low |
| 6 | Pause OS updates (per-app VPN) | removes updater Wi-Fi wakelocks (245 s/day) and check alarms | batterystats | no (VPN) | while active | medium |
| 7 | Per-game refresh / CPU / GPU / texture / foveation | smoother heavy games or longer play time | Meta docs; current props unset | yes | until reboot (re-applied) | low-medium |
| 8 | Leftover folders of uninstalled apps | 87 MB here | `pm list packages -u` vs folders | yes | permanent | low |
| 9 | Warn on virtual proximity / disabled auto-sleep left on by other tools | prevents all-night drain | rc provider, vrpowermanager | yes (read) | - | none |
| 10 | Clean launch (kill cached before a game) | 0.2-0.5 GB more free memory, fewer background wakeups | meminfo (cached PSS 237 MB) | partly | no | low |
| 11 | Disable Java telemetry/metrics packages from the catalog | small CPU/RAM | catalog | yes | yes | low |
| 12 | Cached-apps freezer | unknown | disabled by Meta | yes + reboot | yes | high (experimental) |

---

## 4. Diagnostics data sources

### 4.1 Without the bridge (app APIs)

| Data | API | Notes / verified value |
|---|---|---|
| Current | `BatteryManager.getIntProperty(BATTERY_PROPERTY_CURRENT_NOW)` | µA, **positive while charging** on this device (+1 090 819 µA at 78 %). Sign while discharging still to be confirmed (Android allows either convention). |
| Charge counter | `BATTERY_PROPERTY_CHARGE_COUNTER` | µAh (2 511 490 at 78 %; divide by level for capacity estimate: ~3.22 Ah) |
| Capacity % | `BATTERY_PROPERTY_CAPACITY` | 78 |
| Status | `BATTERY_PROPERTY_STATUS` | 2 = charging |
| Current average, energy counter | ids 3, 5 | unsupported (`Long.MIN_VALUE`) |
| State of health (id 10), manufacturing date (7), first use (8) | SystemApi, return 0 | not reported on Quest 2 |
| Voltage, temperature, health, plugged, level, cycle count | sticky `Intent.ACTION_BATTERY_CHANGED` extras: `voltage` (mV), `temperature` (0.1 °C), `health` (2 = good), `plugged`, `level`/`scale`, `android.os.extra.CYCLE_COUNT` (API 34) | sample below |
| Thermal | `PowerManager.getCurrentThermalStatus()`, `getThermalHeadroom(10)` | status 0 now |
| Memory | `ActivityManager.getMemoryInfo()` (`availMem`, `lowMemory`, `threshold`) | no permission |
| App usage | `UsageStatsManager` (usage access app-op) | last used, foreground time |
| Per-app storage | `StorageStatsManager.queryStatsForPackage` (usage access) | app/data/cache bytes |
| Free space | `StatFs` | |

Sticky intent sample:

```
extras: Bundle[{technology=Li-ion, max_charging_voltage=5000000, health=2, max_charging_current=2250000,
status=2, plugged=1, present=true, android.os.extra.CHARGING_STATUS=0, charge_counter=2515474, level=78,
scale=100, temperature=370, voltage=4237, android.os.extra.CYCLE_COUNT=21, invalid_charger=0, battery_low=false}]
```

`/sys/class/power_supply/*` (battery, bms, bq27z561-0) and `/sys/class/thermal/*` are **Permission denied
even for the shell** (SELinux). Do not plan on sysfs. CPU frequencies
`/sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq` are readable by the shell
(cpu0-3 1804800, cpu4-6 1478400, cpu7 1075200 kHz at the time).

Drain rate computation in the app: sample `CHARGE_COUNTER` (µAh) and `CURRENT_NOW` every 60 s while
unplugged, tag each sample with the headset state, then
`%/h = (Δcharge_counter / learned_capacity) / Δt_h × 100`; use the charge counter rather than `level`
(1 % resolution). Discard windows with a plug/unplug event. `CURRENT_NOW` gives the instant mA for the live
display; average it over ≥5 min for the "time left" estimate.

### 4.2 `dumpsys battery` (bridge)

```
  AC powered: true
  Max charging current: 2300000
  Charge counter: 2446040
  status: 2
  health: 2
  level: 76
  voltage: 4212
  temperature: 367
  technology: Li-ion
```

Format: `^\s+(.+?): (.+)$`. Units: µA, µV, µAh, mV, 0.1 °C. Same data as the sticky intent, no cycle count.

### 4.3 `service call batteryproperties 1 i32 <id>` (bridge)

`IBatteryPropertiesRegistrar.getProperty(int id, out BatteryProperty)`, transaction 1. Reply:

```
Result: Parcel(
0x00000000: 00000000 00000000 00000001 0010a503 '................'
0x00000010: 00000000                            '....            ')
```

Words: [0] exception code (0), [1] return status (0 = ok, `ffffffff` = unsupported), [2] parcelable present
flag (1), [3]+[4] the 64-bit value, little-endian low word first (`0x000000000010a503` = 1 090 819 µA).
ids: 1 charge counter, 2 current now, 3 current average, 4 capacity, 5 energy counter, 6 status.

### 4.4 `dumpsys batterystats` (bridge, or `BATTERY_STATS`/`DUMP` dev-grant)

**Use `dumpsys batterystats -c` for the CSV ("checkin") format.** `--checkin` also prints CSV but first
prints and then **deletes** the saved previous window (`/data/system/batterystats-checkin.bin`) if one exists,
so it changes state and returns an older window. (`--checkin` was run once during this probe; it consumed a
saved 5-day window from an earlier charge cycle. No setting was affected.)

Line format: `9,<uid>,<category>,<type>,<fields…>`; `9` = format version prefix, header line
`9,0,i,vers,36,212,UP1A…` (checkin version 36). Category `i` = info, `l` = since last charge (use this).
`9,0,i,uid,<uid>,<package>` maps uids to packages (several packages can share one uid, e.g. 1000).

| Type | Fields after the type | Example |
|---|---|---|
| `bt` | startCount, batteryRealtime ms, batteryUptime ms, totalRealtime ms, totalUptime ms, startClockTime ms, screenOffRealtime ms, screenOffUptime ms, estimatedCapacity mAh, minLearnedCapacity µAh, maxLearnedCapacity µAh, screenDozeTime ms | `9,0,l,bt,20,91990423,3686173,127016615,38712366,1787440061406,90878988,2574738,3221,3317000,3317000,0` |
| `dc` | lowDischarge %, highDischarge %, screenOn %, screenOff %, discharge mAh, screenOff mAh, screenDoze %, screenDoze mAh, lightDoze mAh, deepDoze mAh | `9,0,l,dc,21,34,41,14,1008,503,0,0,0,258` |
| `m` | screenOn ms, phoneOn, fullWakelock, partialWakelockTotal ms, mobileActive, mobileActiveAdj, interactive ms, powerSave ms, connChanges, deepIdle ms, deepIdleCount, deepIdling ms, deepIdlingCount, mobileActiveCount, mobileUnknown, lightIdle ms, lightIdleCount, lightIdling ms, lightIdlingCount, maxLightIdle ms, maxDeepIdle ms | `9,0,l,m,1111435,0,0,2190591,0,0,1166344,0,812,88469709,14,88650115,2,0,0,0,0,0,0,0,7201999` |
| `pws` | capacity mAh, consumed mAh, dischargedLow mAh, dischargedHigh mAh | `9,0,l,pws,3317,1008,697,1128` |
| `pwi` | label (`uid`, `scrn`, `wifi`, `blue`, `cpu`, `idle`, `sensors`…), mAh, hidden flag, screen-attributed mAh, proportional-smear mAh | `9,10009,l,pwi,uid,0.39,0,0,0.39` |
| `wl` | name, then four groups `<ms>,<f\|p\|bp\|w>,<count>,<current ms>,<max ms>,<totalDuration ms>`: full, partial, background-partial, window. Partial `ms` is the pooled (shared) time; `totalDuration` is the actual held time; `current` > 0 means held right now | `9,10009,l,wl,TimedWifiLock::installer_lock,0,f,0,0,0,0,906890,p,0,0,596605,924435,113,bp,0,0,73,113,0,w,0,0,0,0` |
| `awl` | partial ms, background partial ms (per uid aggregate) | `9,10009,l,awl,924653,113` |
| `cpu` | user ms, system ms, 0 | `9,10009,l,cpu,396540,243557,0` |
| `pr` | process name (quoted), user ms, system ms, foreground ms, starts, ANRs, crashes | `9,0,l,pr,"kworker/u16:3-kverityd",0,920,0,0,0,0` |
| `kwl` | kernel wakelock name (quoted), ms, count, -1, -1 | `9,0,l,kwl,"qcom_rx_wakelock",926714,731,-1,-1` |
| `wua` | wakeup alarm name, count | `9,10009,l,wua,*walarm*:com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver,3` |
| `jb` | job name (quoted), total ms, count, background ms, background count | `9,1000,l,jb,"com.oculus.companion.server/.RemoteWipeJobService",1867,60,1867,60` |

Parse with a CSV reader (names are quoted when they contain commas). Rank wakelocks by `totalDuration` of the
`p` group; rank CPU by `cpu` user+system; ignore `pwi` mAh for ranking on Quest (see 1.3).

Useful text-format blocks (same command without `-c`):

```
Statistics since last charge:
  Estimated battery capacity: 3221 mAh
  Last learned battery capacity: 3317 mAh
  Time on battery: 1d 1h 33m 10s 423ms (72.6%) realtime, 1h 1m 26s 173ms (4.0%) uptime
  Discharge: 1008 mAh
  Screen off discharge: 504 mAh
  Device deep doze discharge: 259 mAh
  Idle mode full time: 1d 0h 34m 29s 709ms (96.2%) 14x -- longest 2h 0m 1s 999ms
Discharge step durations:
  #12: +1h27m53s451ms to 71 (screen-off, power-save-off, device-idle-on)
```

The step list (`#n: +<duration> to <level> (<state flags>)`) is the simplest per-state %/h source: each line
is one 1 % step, so `%/h = 1 / duration_h`, grouped by the `device-idle-on` / `screen-on` flags.

`dumpsys batterystats --reset` (bridge) starts a clean window for a before/after test; it is a state change,
ask first.

### 4.5 `dumpsys vrpowermanager` (bridge)

```
Virtual proximity state: DISABLED
isAutosleepDisabled: false
AutoSleepTime: 14400000 ms
State: HEADSET_UNMOUNTED
Device idle state: Idle
ProxDonDetector:
  Enabled: true
  LastEvent: PROX_OFF
Event log:
  10:29:48.165 (274.61s ago) - transition from HEADSET_MOUNTED to HEADSET_UNMOUNTED
```

Parse `^(\w[\w ]*): (.+)$` for the header; event log lines `^\s+(\d\d:\d\d:\d\d\.\d+) \(([\d.]+)s ago\) - (.+)$`.
States: `HEADSET_MOUNTED`, `HEADSET_UNMOUNTED`, sleep states. Use it to tag battery samples and to time
"off-face → asleep".

### 4.6 `content call --uri content://com.oculus.rc --method GET_PROPERTY` (bridge, read-only)

`Result: Bundle[{disable_guardian=false, set_proximity_close=false, disable_dialogs=true, disable_autosleep=false}]`.
`SET_PROPERTY` needs the Store PIN and persists across reboots (only a factory reset restores it).

### 4.7 `dumpsys thermalservice` (bridge)

```
Thermal Status: 0
Current temperatures from HAL:
	Temperature{mValue=37.4, mType=2, mName=batt-usr, mStatus=0}
	Temperature{mValue=58.614002, mType=0, mName=cpu-1-7-usr, mStatus=0}
	Temperature{mValue=56.358, mType=1, mName=gpuss-0-usr, mStatus=0}
	Temperature{mValue=38.202003, mType=3, mName=vrapi-front-panel, mStatus=0}
```

Regex `Temperature\{mValue=([\d.]+), mType=(\d+), mName=([^,]+), mStatus=(\d+)\}`; take the
"Current temperatures from HAL" block (the "Cached" block is older). mType 0 CPU, 1 GPU, 2 battery, 3 skin.
Sensors present: cpu-0-0..3, cpu-1-0..7, cpuss-0/1, gpuss-0/1, batt-usr, batt-virt, pcb1-3, cam0-3,
imu-usr, display-virt, rfpa-usr, soc-iio-usr, vrapi-front-panel, vrapi-pmem, apc-1-max-step.
Off-face but awake and charging: CPU 56-70 °C, GPU 50-57 °C, battery 33-37 °C, PCB 46-54 °C.

### 4.8 Processes, memory, CPU (bridge unless noted)

- `ps -A -o NAME` → names, one per line (Q2I's Meta count, see 1.4).
- `dumpsys activity lru` → `#<n>: <adj> <procstate> <flags> <pid>:<process>/<uid> …`;
  `adj` starting with `cch` = cached; `pers`/`psvc`/`fg`/`vis`/`prc*`/`svc` = active.
  Regex `^\s+#\s*\d+: (\S+)\s+(?:\+?\d+\s+)?(\S+)\s+\S+\s+(\d+):([^/]+)/(\S+)`.
- `dumpsys meminfo` → `Total PSS by process:` lines `^\s+([\d,]+)K: (\S+) \(pid (\d+)`; `Total RAM`,
  `Free RAM`, `Used RAM` summary lines.
- `/proc/meminfo` (readable by the app too) → `MemAvailable`.
- `dumpsys cpuinfo` → `^\s+([\d.]+)% (\d+)/(\S+): ([\d.]+)% user \+ ([\d.]+)% kernel`; first line `Load: a / b / c`.
- `/proc/pressure/*` is not readable.

### 4.9 Storage (bridge)

- `dumpsys diskstats` → `App Size: …`, `App Cache Size: …`, and three JSON arrays `Package Names`,
  `App Sizes`, `App Data Sizes`, `Cache Sizes` (index-aligned). Values are cached by the system; the app can
  get fresh values per package with `StorageStatsManager`.
- `du -sk /sdcard/Android/obb/* /sdcard/Android/data/*` → `<KiB>\t<path>`.
- `dumpsys obb_management` → per-package OBB folders with file counts and install tree.
- `pm list packages -u` vs folder names → leftovers.

### 4.10 Boot time (bridge, or `READ_LOGS` dev-grant)

`logcat -b events -d | grep -E "boot_progress_|sf_stop_bootanim|uc_finish_user_unlocked"` →
`I boot_progress_enable_screen: 9830` (ms since boot). The event buffer rotates; read it within ~1 h of boot
(Q2I's boot receiver can capture it).

### 4.11 Controllers (bridge)

`dumpsys OVRRemoteService` → `Paired device: <id>, Type:  Right, Model: JEDI, … Battery:  60%, … Status: Searching`.
Regex `Type:\s+(\w+), Model: (\w+).*?Battery:\s+(\d+)%.*?Status: (\w+)`. `dumpsys externalbattery` was empty.

### 4.12 Wakelocks right now (bridge)

`dumpsys power` → `Wake Locks: size=1` then
`PARTIAL_WAKE_LOCK 'MmapPlayback' ACQ=-30m37s216ms LONG (uid=1041 ws=WorkSource{1041})`, plus
`mWakefulness=`, `mScreenOffTimeoutSetting=`, `mIsPowered=`.

---

## 5. Open items

Items 1, 3, 4 and the clean-launch number in section 3 (#10) are scheduled in `docs/device-test-plan.md`.

1. Confirm the sign of `CURRENT_NOW` while discharging and measure live off-face drain before and after a
   shorter auto-sleep (needs the headset off the charger; user present to change the setting).
2. Answered 2026-11-18 (see PLAN.md section 1.3): with `DUMP` + `BATTERY_STATS` the app reads thermal,
   controllers, the idle allowlist, Wi-Fi events and exit info itself, and the LRU list once
   `PACKAGE_USAGE_STATS` is also granted. `vrpowermanager`, `diskstats` and `batterystats -c` still need the
   bridge; `READ_LOGS` was not granted, so logcat (VrApi frame rates) needs the bridge too.
3. Test whether "auto-update apps" off removes the ocms `AutoUpdateJobService` runs and `installer_lock`.
4. Test `dumpsys deviceidle whitelist -com.oculus.ocms` and its revert, user present.
5. Check whether `settings put system screen_brightness_for_vr` moves the panel brightness.

## 6. External references

- Meta, "Use system properties" (native/Unity/Unreal "ts-systemproperties" pages): `debug.oculus.refreshRate`,
  `textureWidth/Height` defaults for Quest 2 (1440 x 1584), `cpuLevel`, `gpuLevel`, `foveation.dynamic`,
  capture properties; "changes to system properties do not persist over reboots".
  https://developers.meta.com/horizon/documentation/native/android/ts-systemproperties/
- Meta, "Scriptable Testing": `content://com.oculus.rc` `GET_PROPERTY` / `SET_PROPERTY`
  (`disable_guardian`, `disable_dialogs`, `disable_autosleep`, Store PIN required, survives reboot) and the
  `com.oculus.vrpowermanager.prox_close` / `prox_far` broadcasts.
  https://developers.meta.com/horizon/documentation/unity/ts-scriptable-testing/
- Meta, Battery Saver mode: https://developers.meta.com/horizon/essentials/battery-saver-mode/
- AOSP `BatteryStats.dumpCheckinLocked` (checkin CSV layout, version 36) and `BatteryStatsService`
  (`--checkin` consumes the saved checkin file, `-c` does not).
