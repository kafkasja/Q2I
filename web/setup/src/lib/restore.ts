// "Undo everything": a port of tools/q2i-restore.sh (and .ps1). Builds the list of commands that put
// the headset back the way it was before Q2I changed it, from Q2I's state files on the headset and
// the headset's current package state. Pure: no device access here, so every rule can be tested.
//
// Safety rules kept from the scripts:
//  * A package is only touched if the headset's own package lists say it is installed / disabled,
//    so a name from a state file never reaches a command unless Android already knows it.
//  * Only fixed modes, levels, flags and components reach a command; anything else in a file is
//    ignored with a warning.
//  * Never reboots, never touches packages the snapshot, applied.json or the catalog don't mention.

import { PKG } from "./commands";
import type { CatalogEntry } from "./catalog";
import { matchingCatalogs } from "./catalog";

export const STATE_DIR = `/sdcard/Android/data/${PKG}/files/state`;
export const STATE_FILES = [
    "snapshot.json",
    "applied.json",
    "optimizations.json",
    "updates.json",
    "quiet.json",
    "notifications.json",
    "dns.json",
    "power.json",
] as const;
export type StateFileName = (typeof STATE_FILES)[number];

/** Packages that are disabled on a stock headset. Never re-enabled from the catalog. */
export const ORIGINALLY_DISABLED: readonly string[] = ["com.meta.credentialsmanager"];

/** The only components updates.json may name. */
export const OCMS_AUTO_UPDATE_COMPONENTS: readonly string[] = [
    "com.oculus.ocms/.updates.auto.AutoUpdateJobService",
    "com.oculus.ocms/.updates.auto.AutoUpdateWhenChargingJobService",
    "com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver",
];

export const RUN_ANY_IN_BACKGROUND_MODES: readonly string[] = ["default", "allow", "ignore", "deny", "foreground"];
export const DND_LEVELS: readonly string[] = ["off", "priority", "alarms", "none"];
export const NOTIFICATION_FLAGS: Readonly<Record<string, string>> = {
    USER_SET: "user-set",
    USER_FIXED: "user-fixed",
    REVIEW_REQUIRED: "review-required",
    REVOKED_COMPAT: "revoked-compat",
    REVOKE_WHEN_REQUESTED: "revoke-when-requested",
};
/** Private DNS modes dns.json may name, and the server name rule (the app's own check). */
export const DNS_MODES: readonly string[] = ["off", "opportunistic", "hostname"];
export const DNS_HOST_RE = /^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/;
export const NOTIF_PERM ="android.permission.POST_NOTIFICATIONS";
export const SHELL_STARTER = `${PKG}/dev.q2i.shell.ShellStarterReceiver`;
export const SHELL_QUERY = `cmd package query-receivers --components -a android.intent.action.BOOT_COMPLETED -p ${PKG}`;

const BUCKET_NAMES: Readonly<Record<number, string>> = {
    10: "active",
    20: "working_set",
    30: "frequent",
    40: "rare",
    45: "restricted",
};

const PACKAGE_RE = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$/;
/** The only property names a restore clears (what Q2I sets: performance and recording-quality props). */
const PROP_RE = /^debug\.oculus\.[A-Za-z0-9_.]+$/;
export function isValidPackageName(p: string): boolean {
    return p.length <= 255 && PACKAGE_RE.test(p);
}

export type ActionKind =
    | "enable"
    | "bucket"
    | "background"
    | "wake"
    | "doze"
    | "updates"
    | "dnd"
    | "notifications"
    | "shell"
    | "dns"
    | "power"
    | "prop";

export interface RestoreAction {
    pkg: string;
    /** Short technical description, as the scripts print it. */
    what: string;
    command: string;
    kind: ActionKind;
}

export interface StateFiles {
    snapshot?: unknown;
    applied?: unknown;
    optimizations?: unknown;
    updates?: unknown;
    quiet?: unknown;
    notifications?: unknown;
    dns?: unknown;
    power?: unknown;
}

export interface DeviceState {
    /** `pm list packages --user 0`, names only. */
    installed: readonly string[];
    /** `pm list packages -d --user 0`, names only. */
    disabled: readonly string[];
    /** Raw output of `am get-standby-bucket` (only read in snapshot mode). */
    bucketsOutput: string;
    /** Raw output of `cmd appops query-op RUN_ANY_IN_BACKGROUND ignore` (snapshot mode). */
    ignoredOutput: string;
    /** Current RUN_ANY_IN_BACKGROUND mode per package, for the packages {@link backgroundChecks} names. */
    background: Readonly<Record<string, string>>;
    /** `settings get global zen_mode`, or null if it wasn't read. */
    zenMode: string | null;
    /** Output of {@link SHELL_QUERY}, or null if the command failed. */
    shellReceivers: string | null;
    /** `settings get global low_power` (read only when power.json is present), or null/absent. */
    lowPower?: string | null;
    osBuild: string;
    device: string;
}

export type RestoreMode = "snapshot" | "applied" | "catalog";

export interface RestorePlan {
    mode: RestoreMode | null;
    /** Set when there is nothing to go on at all (the scripts stop with this message). */
    error: string | null;
    takenAt: string;
    actions: RestoreAction[];
    warnings: string[];
    notes: string[];
}

// ---------------------------------------------------------------- JSON helpers (as the scripts read them)

type Obj = Record<string, unknown>;
function isObj(v: unknown): v is Obj {
    return typeof v === "object" && v !== null && !Array.isArray(v);
}
/** Python's `"" if v is None else str(v)`, close enough for the values Q2I writes. */
function s(v: unknown): string {
    if (v === null || v === undefined) return "";
    if (typeof v === "boolean") return v ? "True" : "False";
    if (typeof v === "object") return JSON.stringify(v);
    return String(v);
}
function oneLine(v: string): string {
    return v.replace(/\n/g, " ").replace(/\t/g, " ");
}

/** A state file is usable only if it parsed to a JSON object (the scripts fail on anything else). */
export function parseStateFile(text: string): Obj | null {
    try {
        const d: unknown = JSON.parse(text);
        return isObj(d) ? d : null;
    } catch {
        return null;
    }
}

function listOf(d: unknown, key: string): string[] {
    if (!isObj(d)) return [];
    const v = d[key];
    if (!Array.isArray(v)) return [];
    return v.filter((x) => !!x).map(s);
}

interface SnapshotRow {
    pkg: string;
    enabled: boolean;
    bucket: string;
    runAnyInBackground: string;
}
function snapshotRows(d: Obj): SnapshotRow[] {
    const pk = isObj(d.packages) ? d.packages : {};
    return Object.keys(pk)
        .sort()
        .map((k) => {
            const v = isObj(pk[k]) ? (pk[k] as Obj) : {};
            return {
                pkg: k,
                enabled: v.enabled !== false,
                bucket: s(v.bucket),
                runAnyInBackground: s(v.runAnyInBackground),
            };
        });
}

// ---------------------------------------------------------------- device output parsers

/** Package names from `pm list packages` output. */
export function parsePackageList(output: string): string[] {
    const out: string[] = [];
    for (const line of output.split("\n")) {
        const m = /^package:([^ \r]*)/.exec(line);
        if (m) out.push(m[1]);
    }
    return out;
}

/** `pkg: 10` lines from `am get-standby-bucket`. */
export function parseBuckets(output: string): Map<string, number> {
    const map = new Map<string, number>();
    for (const raw of output.split("\n")) {
        const parts = raw.replace(/\r$/, "").split(": ");
        if (parts.length === 2 && /^[0-9]+$/.test(parts[1])) map.set(parts[0], Number(parts[1]));
    }
    return map;
}

/** First word of each line of `cmd appops query-op RUN_ANY_IN_BACKGROUND ignore`. */
export function parseIgnored(output: string): Set<string> {
    const set = new Set<string>();
    for (const line of output.split("\n")) {
        const w = line.trim().split(/\s+/)[0];
        if (w) set.add(w);
    }
    return set;
}

/** The mode from `cmd appops get <pkg> RUN_ANY_IN_BACKGROUND`; "default" when no op is set; "" if unknown. */
export function parseRunAnyInBackground(output: string): string {
    const m = /RUN_ANY_IN_BACKGROUND: ([A-Za-z_]*)/.exec(output);
    if (m && m[1]) return m[1];
    if (output.includes("No operations")) return "default";
    return "";
}

// ---------------------------------------------------------------- plan

function usesSnapshot(files: StateFiles): files is StateFiles & { snapshot: Obj } {
    return isObj(files.snapshot) && "packages" in files.snapshot;
}

type SnapItem =
    | { kind: "A"; action: RestoreAction }
    | { kind: "R"; pkg: string; wanted: string }
    | { kind: "W"; pkg: string };

function snapshotPass(snapshot: Obj, applied: unknown, dev: DeviceState): SnapItem[] {
    const inst = new Set(dev.installed);
    const dis = new Set(dev.disabled);
    const bucket = parseBuckets(dev.bucketsOutput);
    const ign = parseIgnored(dev.ignoredOutput);
    const sleeping = listOf(applied, "sleeping");
    const slp = new Set(sleeping);
    const snap = new Set<string>();
    const items: SnapItem[] = [];
    const act = (pkg: string, what: string, command: string, kind: ActionKind) =>
        items.push({ kind: "A", action: { pkg, what, command, kind } });

    for (const row of snapshotRows(snapshot)) {
        const p = row.pkg;
        snap.add(p);
        if (!inst.has(p) || !isValidPackageName(p)) continue;
        if (row.enabled && dis.has(p)) act(p, "enable", `pm enable --user 0 ${p}`, "enable");
        // Only packages that look put to sleep are checked; buckets drift on their own.
        if (!(slp.has(p) || ign.has(p) || bucket.get(p) === 45)) continue;
        if (/^[0-9]+$/.test(row.bucket)) {
            let want = Number(row.bucket);
            if (want === 50) want = 40; // "never" cannot be set; rare is the closest
            const now = bucket.get(p);
            if (BUCKET_NAMES[want] && now !== undefined && now !== want)
                act(p, `bucket ${now} -> ${want}`, `am set-standby-bucket ${p} ${BUCKET_NAMES[want]}`, "bucket");
        }
        // The snapshot is a file on shared storage: only a known mode may reach a device command.
        if (RUN_ANY_IN_BACKGROUND_MODES.includes(row.runAnyInBackground))
            items.push({ kind: "R", pkg: p, wanted: row.runAnyInBackground });
        else if (row.runAnyInBackground !== "") items.push({ kind: "W", pkg: p });
    }
    for (const p of listOf(applied, "disabled")) {
        if (!snap.has(p) && dis.has(p) && isValidPackageName(p))
            act(p, "enable", `pm enable --user 0 ${p}`, "enable");
    }
    for (const p of sleeping) {
        if (snap.has(p) || !inst.has(p) || !isValidPackageName(p)) continue;
        act(p, "wake: bucket -> active", `am set-standby-bucket ${p} active`, "wake");
        act(p, "wake: background -> default", `cmd appops set ${p} RUN_ANY_IN_BACKGROUND default`, "wake");
    }
    return items;
}

/** Packages whose current background setting has to be read before {@link buildRestorePlan} (snapshot mode). */
export function backgroundChecks(files: StateFiles, dev: DeviceState): string[] {
    if (!usesSnapshot(files)) return [];
    return snapshotPass(files.snapshot, files.applied, dev)
        .filter((i): i is { kind: "R"; pkg: string; wanted: string } => i.kind === "R")
        .map((i) => i.pkg);
}

/** Whether {@link buildRestorePlan} needs the standby buckets and ignore list (snapshot mode only). */
export function needsSnapshotReads(files: StateFiles): boolean {
    return usesSnapshot(files);
}

export function buildRestorePlan(
    files: StateFiles,
    dev: DeviceState,
    catalogs: readonly CatalogEntry[],
): RestorePlan {
    const plan: RestorePlan = { mode: null, error: null, takenAt: "", actions: [], warnings: [], notes: [] };
    const seen = new Set<string>();
    const add = (pkg: string, what: string, command: string, kind: ActionKind) => {
        // The same command twice (a package listed twice in a file) is run once.
        if (seen.has(command)) return;
        seen.add(command);
        plan.actions.push({ pkg, what, command, kind });
    };
    const inst = new Set(dev.installed);
    const dis = new Set(dev.disabled);

    // ---- packages
    if (usesSnapshot(files)) {
        plan.mode = "snapshot";
        plan.takenAt = s(files.snapshot.takenAt);
        for (const item of snapshotPass(files.snapshot, files.applied, dev)) {
            if (item.kind === "A") add(item.action.pkg, item.action.what, item.action.command, item.action.kind);
            else if (item.kind === "W")
                plan.warnings.push(`${item.pkg}: ignoring an unknown background setting in snapshot.json`);
            else {
                const now = dev.background[item.pkg] ?? "";
                if (now !== "" && now !== item.wanted)
                    add(
                        item.pkg,
                        `background ${now} -> ${item.wanted}`,
                        `cmd appops set ${item.pkg} RUN_ANY_IN_BACKGROUND ${item.wanted}`,
                        "background",
                    );
            }
        }
    } else if (isObj(files.applied)) {
        plan.mode = "applied";
        plan.warnings.push("No snapshot.json; using applied.json instead.");
        for (const p of listOf(files.applied, "disabled")) {
            if (dis.has(p) && isValidPackageName(p)) add(p, "enable", `pm enable --user 0 ${p}`, "enable");
        }
        for (const p of listOf(files.applied, "sleeping")) {
            if (!inst.has(p) || !isValidPackageName(p)) continue;
            add(p, "wake: bucket -> active", `am set-standby-bucket ${p} active`, "wake");
            add(p, "wake: background -> default", `cmd appops set ${p} RUN_ANY_IN_BACKGROUND default`, "wake");
        }
    } else {
        plan.mode = "catalog";
        plan.warnings.push(
            "No state files from Q2I. Falling back to the catalog: re-enabling catalog packages that are disabled.",
        );
        if (catalogs.length === 0) {
            plan.error = "No catalog files found; nothing to go on.";
        } else {
            let use = matchingCatalogs(catalogs, dev.osBuild, dev.device);
            if (use.length === 0) {
                plan.warnings.push(`No catalog for build ${dev.osBuild}; using all ${catalogs.length} catalog file(s).`);
                use = [...catalogs];
            }
            const ids = [...new Set(use.flatMap((c) => c.ids))].sort();
            for (const p of ids) {
                if (!dis.has(p) || !isValidPackageName(p)) continue;
                if (ORIGINALLY_DISABLED.includes(p)) {
                    plan.notes.push(`Leaving ${p} disabled (disabled on a stock headset)`);
                    continue;
                }
                add(p, "enable", `pm enable --user 0 ${p}`, "enable");
            }
        }
    }

    // ---- optimizations.json: settings outside packages. Records are history, newest last; only the
    // latest record of each id counts. Unknown ids (a newer Q2I) are ignored.
    let autoSleepNote = "";
    if (isObj(files.optimizations)) {
        const records = Array.isArray(files.optimizations.records) ? files.optimizations.records : [];
        const last = new Map<string, { status: string; before: string }>();
        for (const r of records) {
            if (!isObj(r) || !r.id || !r.status) continue;
            last.set(oneLine(s(r.id)), { status: oneLine(s(r.status)), before: oneLine(s(r.settingBefore)) });
        }
        for (const [id, { status, before }] of last) {
            if (id === "doze_allowlist_ocms") {
                // Fixed package and command: nothing from the file reaches the shell.
                if (status === "applied")
                    add("com.oculus.ocms", "battery saver: exempt again", "cmd deviceidle sys-whitelist +com.oculus.ocms", "doze");
            } else if (id === "auto_sleep") {
                if (!/^[0-9]+$/.test(before) || before.length > 10 || status === "reverted") continue;
                const min = Math.floor((Number(before) + 30000) / 60000);
                let was: string;
                if (min >= 60 && min % 60 === 0) was = `${min / 60} hour${min === 60 ? "" : "s"}`;
                else was = `${min} minute${min === 1 ? "" : "s"}`;
                autoSleepNote = `Auto sleep was ${was} before; set it back in Settings > System > Power if you want.`;
            }
        }
    }

    // ---- updates.json: system update pause and Meta's automatic app updates. Fixed components and
    // commands: nothing from the file reaches the shell.
    let updateNotes = false;
    if (isObj(files.updates)) {
        const mode = oneLine(s(files.updates.osMode || "off"));
        if (mode === "paused" || mode === "updating") {
            add(PKG, "update pause: stop", `cmd appops set ${PKG} ACTIVATE_VPN default`, "updates");
            add(PKG, "update pause: stop", `am force-stop ${PKG}`, "updates");
            updateNotes = true;
        }
        const comps = isObj(files.updates.components) ? files.updates.components : {};
        for (const comp of Object.keys(comps).sort()) {
            const c = oneLine(comp);
            if (!c) continue;
            if (!OCMS_AUTO_UPDATE_COMPONENTS.includes(c)) {
                plan.warnings.push(`Skipping an unknown component in updates.json: ${c}`);
                continue;
            }
            const orig = oneLine(s(comps[comp]));
            if (orig === "default")
                add("com.oculus.ocms", "app auto-updates: back on", `pm default-state --user 0 ${c}`, "updates");
            else if (orig === "enabled")
                add("com.oculus.ocms", "app auto-updates: back on", `pm enable --user 0 ${c}`, "updates");
            else if (orig !== "disabled") plan.warnings.push(`Skipping ${c}: unknown original state in updates.json`);
        }
    }

    // ---- quiet.json: Do not disturb that quiet mode switched on for a game. Only the four fixed
    // levels reach the shell.
    let quietNote = "";
    if (isObj(files.quiet)) {
        const j = files.quiet.journal;
        const prev = isObj(j) && j.previous ? oneLine(s(j.previous)) : "";
        if (prev !== "") {
            if (DND_LEVELS.includes(prev)) {
                if ((dev.zenMode ?? "").replace(/[\r\n ]/g, "") === "1")
                    add("android", `Do not disturb: back to ${prev}`, `cmd notification set_dnd ${prev}`, "dnd");
                else quietNote = "Do not disturb was changed after Q2I switched it on, so it is left as it is.";
            } else plan.warnings.push("Ignoring an unknown Do not disturb level in quiet.json");
        }
    }

    // ---- dns.json: Private DNS filter. Only the three Android modes and a checked server name reach
    // the shell; a missing original value means the setting wasn't there, so it is deleted.
    if (isObj(files.dns) && isObj(files.dns.original)) {
        const o = files.dns.original;
        const mode = o.mode === undefined || o.mode === null ? null : oneLine(s(o.mode));
        const spec = o.specifier === undefined || o.specifier === null ? null : oneLine(s(o.specifier));
        const ok =
            (mode === null || DNS_MODES.includes(mode)) &&
            (spec === null || (spec.length <= 253 && DNS_HOST_RE.test(spec)));
        if (!ok) plan.warnings.push("Ignoring an unknown Private DNS setting in dns.json");
        else {
            if (spec === null)
                add("android", "Private DNS: server back to not set", "settings delete global private_dns_specifier", "dns");
            else add("android", `Private DNS: server back to ${spec}`, `settings put global private_dns_specifier ${spec}`, "dns");
            if (mode === null)
                add("android", "Private DNS: back to automatic (not set)", "settings delete global private_dns_mode", "dns");
            else add("android", `Private DNS: back to ${mode}`, `settings put global private_dns_mode ${mode}`, "dns");
        }
    }

    // ---- notifications.json: apps whose notifications Q2I blocked. Fixed permission and commands;
    // package names are checked and flags come from a fixed list.
    if (isObj(files.notifications)) {
        const blocked = isObj(files.notifications.blocked) ? files.notifications.blocked : {};
        for (const key of Object.keys(blocked).sort()) {
            const p = oneLine(key);
            if (!p) continue;
            const v = isObj(blocked[key]) ? (blocked[key] as Obj) : {};
            const o = isObj(v.original) ? v.original : {};
            const granted = o.granted === true;
            const flags = (Array.isArray(o.flags) ? o.flags : [])
                .map(s)
                .join(",")
                .split(/[,\s]+/)
                .filter((f) => f !== "");
            if (!isValidPackageName(p)) {
                plan.warnings.push("Skipping an invalid package name in notifications.json");
                continue;
            }
            if (!inst.has(p)) {
                plan.notes.push(`${p}: not installed; nothing to put back`);
                continue;
            }
            if (!granted) {
                plan.warnings.push(`${p}: notifications.json says it wasn't allowed before; left as it is`);
                continue;
            }
            if (flags.some((f) => !(f in NOTIFICATION_FLAGS))) {
                plan.warnings.push(`${p}: unknown permission flag in notifications.json; skipped`);
                continue;
            }
            add(p, "notifications: allowed again", `pm clear-permission-flags --user 0 ${p} ${NOTIF_PERM} user-set user-fixed`, "notifications");
            add(p, "notifications: allowed again", `pm grant --user 0 ${p} ${NOTIF_PERM}`, "notifications");
            if (flags.length > 0)
                add(
                    p,
                    "notifications: original flags",
                    `pm set-permission-flags --user 0 ${p} ${NOTIF_PERM} ${flags.map((f) => NOTIFICATION_FLAGS[f]).join(" ")}`,
                    "notifications",
                );
        }
    }

    // ---- power.json: keep-awake for downloads, the sleep guard, Android's battery saver. Fixed
    // commands only; the file only decides which of them run.
    let powerNote = "";
    if (isObj(files.power)) {
        const p = files.power;
        const cfg = isObj(p.config) ? p.config : {};
        const hours = cfg.powerOffHours;
        const guardOn =
            cfg.wifiOff === true ||
            cfg.bluetoothOff === true ||
            cfg.autoKeepAwake === true ||
            (typeof hours === "number" && Number.isInteger(hours) && hours > 0);
        if (guardOn && inst.has(PKG)) {
            add(PKG, "sleep guard: stop", `am force-stop ${PKG}`, "power");
            powerNote = "The sleep guard is stopped until you open Q2I. Switch its options off in Q2I > Settings > Sleep and downloads.";
        }
        if (isObj(p.keepAwake))
            add(
                "com.oculus.vrpowermanager",
                "keep awake: let the headset sleep again",
                "am broadcast -a com.oculus.vrpowermanager.automation_disable",
                "power",
            );
        const sl = isObj(p.sleep) ? p.sleep : {};
        if (sl.bluetoothOffByQ2i === true) add("android", "Bluetooth: back on", "cmd bluetooth_manager enable", "power");
        if (sl.wifiOffByQ2i === true) add("android", "Wi-Fi: back on", "cmd wifi set-wifi-enabled enabled", "power");
        // Only when the read worked (lowPower is null when it failed), as the scripts do.
        if (isObj(p.saver) && typeof dev.lowPower === "string" && dev.lowPower.replace(/[\r\n ]/g, "") !== "1")
            add("android", "battery saver: back on", "cmd power set-mode 1", "power");
    }

    // ---- Shell mode: on while Q2I's starter component is enabled (the manifest leaves it disabled).
    let shellNote = "";
    if (inst.has(PKG)) {
        // Can't tell: disabling an already disabled component is harmless.
        if (dev.shellReceivers === null || dev.shellReceivers.includes("ShellStarterReceiver"))
            add(PKG, "shell mode: off", `pm disable ${SHELL_STARTER}`, "shell");
        else shellNote = "Shell mode is already off.";
    }

    // ---- applied.json props: performance and recording-quality properties Q2I set (debug.oculus.*).
    // Cleared now instead of waiting for a restart; only debug.oculus.* names with plain characters reach the shell.
    const propNames: string[] = [];
    if (isObj(files.applied) && isObj(files.applied.props)) {
        for (const k of Object.keys(files.applied.props).filter((x) => x.trim()).sort()) {
            if (!PROP_RE.test(k) || k.length > 91) {
                plan.warnings.push("Skipping an unknown property name in applied.json");
                continue;
            }
            propNames.push(k);
            add("android", `property: clear ${k}`, `setprop ${k} ''`, "prop");
        }
    }

    // ---- notes, in the scripts' order
    if (propNames.length > 0)
        plan.notes.push(
            `Performance and recording-quality properties set by Q2I (${propNames.join(", ")}) are cleared; any that can't be cleared reset at the next headset restart.`,
        );
    if (autoSleepNote) plan.notes.push(autoSleepNote);
    if (quietNote) plan.notes.push(quietNote);
    if (shellNote) plan.notes.push(shellNote);
    if (powerNote) plan.notes.push(powerNote);
    if (updateNotes) {
        plan.notes.push("System updates are allowed again. Q2I asks again the next time you pause them.");
        plan.notes.push(
            "Open Q2I once so it runs after restarts again (Android keeps a force-stopped app from starting by itself).",
        );
    }
    return plan;
}

/** A restore command failed if it exited non-zero or printed an exception or "Error:". */
export function restoreCommandFailed(exitCode: number, output: string): boolean {
    return exitCode !== 0 || /Exception|Error:/.test(output);
}

/** Plain-language line for the preview list. */
export function describeAction(a: RestoreAction): string {
    switch (a.kind) {
        case "enable":
            return "Turn back on";
        case "bucket":
            return "Put its background priority back";
        case "background":
            return "Let it run in the background as before";
        case "wake":
            return a.what.includes("bucket") ? "Wake it from deep sleep" : "Let it run in the background again";
        case "doze":
            return "Exempt it from battery saver again";
        case "updates":
            return a.what.startsWith("update pause")
                ? a.command.startsWith("am force-stop")
                    ? "Stop Q2I's update pause"
                    : "Take back Q2I's update pause permission"
                : "Turn Meta's automatic app updates back on";
        case "dnd":
            return `Set Do not disturb back to "${a.command.split(" ").pop()}"`;
        case "notifications":
            return a.what.includes("original flags")
                ? "Put its notification settings back exactly"
                : a.command.includes(" grant ")
                  ? "Allow its notifications again"
                  : "Clear the block on its notifications";
        case "shell":
            return "Switch off Shell mode (Horizon Home is the home again)";
        case "dns":
            return a.command.includes("private_dns_mode")
                ? "Put the internet filter (Private DNS) back as it was"
                : "Put the internet filter's server back as it was";
        case "prop":
            return "Clear a game or recording setting Q2I set";
        case "power":
            return a.what.startsWith("sleep guard")
                ? "Stop Q2I's sleep guard (until you open Q2I)"
                : a.what.startsWith("keep awake")
                  ? "Let the headset sleep again"
                  : a.what.startsWith("battery saver")
                    ? "Switch Android's battery saver back on"
                    : `Turn ${a.what.split(":")[0]} back on`;
    }
}
