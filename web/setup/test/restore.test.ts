import { describe, expect, it } from "vitest";
import {
    backgroundChecks,
    buildRestorePlan,
    describeAction,
    isValidPackageName,
    parseBuckets,
    parseIgnored,
    parsePackageList,
    parseRunAnyInBackground,
    parseStateFile,
    restoreCommandFailed,
    type DeviceState,
} from "../src/lib/restore";
import type { CatalogEntry } from "../src/lib/catalog";

const dev = (over: Partial<DeviceState> = {}): DeviceState => ({
    installed: [],
    disabled: [],
    bucketsOutput: "",
    ignoredOutput: "",
    background: {},
    zenMode: "0",
    shellReceivers: "",
    osBuild: "B1",
    device: "hollywood",
    ...over,
});
const CATS: CatalogEntry[] = [
    { file: "a.json", osBuild: "B1", device: "hollywood", vrosBuild: "209", ids: ["com.x", "com.y", "com.meta.credentialsmanager"] },
    { file: "b.json", osBuild: "B2", device: "hollywood", vrosBuild: "210", ids: ["com.z"] },
];

describe("parsers", () => {
    it("package lists", () => {
        expect(parsePackageList("package:com.a\npackage:com.b\r\nnoise\n")).toEqual(["com.a", "com.b"]);
    });
    it("buckets", () => {
        const m = parseBuckets("com.a: 10\ncom.b: 45\r\nbad line\ncom.c: x\n");
        expect([...m]).toEqual([["com.a", 10], ["com.b", 45]]);
    });
    it("ignore list", () => {
        expect([...parseIgnored("com.a\n  com.b extra\n\n")]).toEqual(["com.a", "com.b"]);
    });
    it("RUN_ANY_IN_BACKGROUND", () => {
        expect(parseRunAnyInBackground("Uid mode: RUN_ANY_IN_BACKGROUND: ignore; time=+3h")).toBe("ignore");
        expect(parseRunAnyInBackground("No operations.")).toBe("default");
        expect(parseRunAnyInBackground("garbage")).toBe("");
    });
    it("state files must be JSON objects", () => {
        expect(parseStateFile("{\"a\":1}")).toEqual({ a: 1 });
        expect(parseStateFile("[1,2]")).toBeNull();
        expect(parseStateFile("not json")).toBeNull();
        expect(parseStateFile("")).toBeNull();
    });
    it("package names", () => {
        expect(isValidPackageName("com.oculus.ocms")).toBe(true);
        expect(isValidPackageName("com.x;reboot")).toBe(false);
        expect(isValidPackageName("nodot")).toBe(false);
        expect(isValidPackageName("a." + "b".repeat(300))).toBe(false);
    });
    it("failure rule", () => {
        expect(restoreCommandFailed(0, "")).toBe(false);
        expect(restoreCommandFailed(0, "Error: unknown package")).toBe(true);
        expect(restoreCommandFailed(0, "java.lang.IllegalArgumentException")).toBe(true);
        expect(restoreCommandFailed(1, "")).toBe(true);
    });
});

describe("modes", () => {
    it("snapshot wins when it has packages", () => {
        const p = buildRestorePlan(
            { snapshot: { packages: { "com.a": { enabled: true } } }, applied: { disabled: ["com.b"] } },
            dev({ installed: ["com.a", "com.b"], disabled: ["com.a", "com.b"] }),
            CATS,
        );
        expect(p.mode).toBe("snapshot");
        expect(p.actions.map((a) => a.command)).toEqual(["pm enable --user 0 com.a", "pm enable --user 0 com.b"]);
    });
    it("a snapshot without packages falls back to applied.json", () => {
        const p = buildRestorePlan({ snapshot: { takenAt: "x" }, applied: { disabled: ["com.b"] } }, dev({ disabled: ["com.b"] }), CATS);
        expect(p.mode).toBe("applied");
    });
    it("catalog mode never re-enables stock-disabled packages or packages outside the catalog", () => {
        const p = buildRestorePlan({}, dev({ disabled: ["com.x", "com.meta.credentialsmanager", "com.other"] }), CATS);
        expect(p.mode).toBe("catalog");
        expect(p.actions.map((a) => a.command)).toEqual(["pm enable --user 0 com.x"]);
        expect(p.notes[0]).toMatch(/Leaving com.meta.credentialsmanager disabled/);
    });
    it("catalog mode uses all catalogs when none match the build", () => {
        const p = buildRestorePlan({}, dev({ osBuild: "B9", disabled: ["com.x", "com.z"] }), CATS);
        expect(p.actions.map((a) => a.pkg)).toEqual(["com.x", "com.z"]);
        expect(p.warnings.some((w) => w.includes("using all 2 catalog file(s)"))).toBe(true);
    });
    it("no catalogs at all: nothing to go on", () => {
        const p = buildRestorePlan({}, dev(), []);
        expect(p.error).toMatch(/nothing to go on/);
        expect(p.actions).toEqual([]);
    });
});

describe("snapshot details", () => {
    const snap = {
        packages: {
            "com.s": { enabled: true, bucket: 50, runAnyInBackground: "allow" },
            "com.t": { enabled: true, bucket: 20, runAnyInBackground: "default" },
        },
    };
    it("only packages that look put to sleep get bucket/background checks", () => {
        const d = dev({ installed: ["com.s", "com.t"], bucketsOutput: "com.s: 45\ncom.t: 40" });
        expect(backgroundChecks({ snapshot: snap }, d)).toEqual(["com.s"]);
        const p = buildRestorePlan({ snapshot: snap }, { ...d, background: { "com.s": "ignore" } }, CATS);
        expect(p.actions.map((a) => a.command)).toEqual([
            "am set-standby-bucket com.s rare",
            "cmd appops set com.s RUN_ANY_IN_BACKGROUND allow",
        ]);
    });
    it("unknown background value from the file is never run", () => {
        const s = { packages: { "com.s": { enabled: true, bucket: 10, runAnyInBackground: "allow; reboot" } } };
        const d = dev({ installed: ["com.s"], ignoredOutput: "com.s" });
        expect(backgroundChecks({ snapshot: s }, d)).toEqual([]);
        const p = buildRestorePlan({ snapshot: s }, d, CATS);
        expect(p.actions).toEqual([]);
        expect(p.warnings.some((w) => w.includes("unknown background setting"))).toBe(true);
    });
    it("background already right: no action", () => {
        const d = dev({ installed: ["com.s"], ignoredOutput: "com.s", background: { "com.s": "allow" } });
        expect(buildRestorePlan({ snapshot: { packages: { "com.s": { runAnyInBackground: "allow" } } } }, d, CATS).actions).toEqual([]);
    });
});

describe("other records", () => {
    it("auto sleep note uses the latest record and skips reverted / odd values", () => {
        const mk = (records: unknown[]) => buildRestorePlan({ applied: {}, optimizations: { records } }, dev(), CATS).notes;
        expect(mk([{ id: "auto_sleep", status: "applied", settingBefore: "60000" }])).toContain(
            "Auto sleep was 1 minute before; set it back in Settings > System > Power if you want.",
        );
        expect(mk([{ id: "auto_sleep", status: "applied", settingBefore: "7200000" }])[0]).toMatch(/2 hours/);
        expect(mk([{ id: "auto_sleep", status: "applied", settingBefore: "60000" }, { id: "auto_sleep", status: "reverted", settingBefore: "60000" }])).toEqual([]);
        expect(mk([{ id: "auto_sleep", status: "applied", settingBefore: "12345678901" }])).toEqual([]);
        expect(mk([{ id: "auto_sleep", status: "applied", settingBefore: "6e4" }])).toEqual([]);
    });
    it("doze exemption only when the latest record is applied", () => {
        const mk = (records: unknown[]) => buildRestorePlan({ applied: {}, optimizations: { records } }, dev(), CATS).actions.map((a) => a.command);
        expect(mk([{ id: "doze_allowlist_ocms", status: "applied" }])).toEqual(["cmd deviceidle sys-whitelist +com.oculus.ocms"]);
        expect(mk([{ id: "doze_allowlist_ocms", status: "applied" }, { id: "doze_allowlist_ocms", status: "reverted" }])).toEqual([]);
    });
    it("update pause stops only when paused or updating", () => {
        for (const [mode, n] of [["paused", 2], ["updating", 2], ["off", 0], [undefined, 0], ["weird", 0]] as const) {
            const p = buildRestorePlan({ applied: {}, updates: { osMode: mode } }, dev(), CATS);
            expect(p.actions.length).toBe(n);
        }
    });
    it("Do not disturb only back when Q2I's level is still on, and only known levels", () => {
        const mk = (previous: unknown, zen: string) => buildRestorePlan({ applied: {}, quiet: { journal: { previous } } }, dev({ zenMode: zen }), CATS);
        expect(mk("off", "1\n").actions.map((a) => a.command)).toEqual(["cmd notification set_dnd off"]);
        expect(mk("off", "2").actions).toEqual([]);
        expect(mk("off; reboot", "1").actions).toEqual([]);
        expect(mk("off; reboot", "1").warnings.some((w) => w.includes("unknown Do not disturb level"))).toBe(true);
        expect(mk(null, "1").actions).toEqual([]);
    });
    it("Private DNS back to the original, deleting what wasn't set, and only checked values", () => {
        const mk = (original: unknown) => buildRestorePlan({ applied: {}, dns: { original } }, dev(), CATS);
        expect(mk({}).actions.map((a) => a.command)).toEqual([
            "settings delete global private_dns_specifier",
            "settings delete global private_dns_mode",
        ]);
        expect(mk({ mode: "hostname", specifier: "dns.example.com" }).actions.map((a) => a.command)).toEqual([
            "settings put global private_dns_specifier dns.example.com",
            "settings put global private_dns_mode hostname",
        ]);
        expect(mk({ mode: "hostname; reboot" }).actions).toEqual([]);
        expect(mk({ specifier: "x.com; reboot" }).warnings.some((w) => w.includes("unknown Private DNS"))).toBe(true);
        expect(buildRestorePlan({ applied: {}, dns: { schema: 1 } }, dev(), CATS).actions).toEqual([]);
        expect(mk({}).actions.every((a) => describeAction(a).includes("Private DNS") || describeAction(a).includes("filter"))).toBe(true);
    });
    it("shell mode: off only when on (or unknown), and only if Q2I is installed", () => {
        const on = buildRestorePlan({ applied: {} }, dev({ installed: ["dev.q2i"], shellReceivers: "dev.q2i/.shell.ShellStarterReceiver" }), CATS);
        expect(on.actions.map((a) => a.kind)).toEqual(["shell"]);
        const unknown = buildRestorePlan({ applied: {} }, dev({ installed: ["dev.q2i"], shellReceivers: null }), CATS);
        expect(unknown.actions.map((a) => a.kind)).toEqual(["shell"]);
        const off = buildRestorePlan({ applied: {} }, dev({ installed: ["dev.q2i"], shellReceivers: "dev.q2i/.BootReceiver" }), CATS);
        expect(off.actions).toEqual([]);
        expect(off.notes).toContain("Shell mode is already off.");
        expect(buildRestorePlan({ applied: {} }, dev({ shellReceivers: null }), CATS).actions).toEqual([]);
    });
    it("performance and recording properties are cleared, unknown names skipped", () => {
        const p = buildRestorePlan(
            { applied: { props: { "debug.oculus.gpuLevel": "1", "debug.oculus.capture.bitrate": "20000000", "debug.b; reboot": "1" } } },
            dev(),
            CATS,
        );
        expect(p.actions.map((a) => a.command)).toEqual([
            "setprop debug.oculus.capture.bitrate ''",
            "setprop debug.oculus.gpuLevel ''",
        ]);
        expect(p.warnings).toContain("Skipping an unknown property name in applied.json");
        expect(p.notes).toContain(
            "Performance and recording-quality properties set by Q2I (debug.oculus.capture.bitrate, debug.oculus.gpuLevel) are cleared; any that can't be cleared reset at the next headset restart.",
        );
    });
    it("every action has a plain description", () => {
        const p = buildRestorePlan(
            {
                snapshot: { packages: { "com.s": { enabled: true, bucket: 20, runAnyInBackground: "allow" } } },
                applied: { sleeping: ["com.w"] },
                optimizations: { records: [{ id: "doze_allowlist_ocms", status: "applied" }] },
                updates: { osMode: "paused", components: { "com.oculus.ocms/.updates.auto.AutoUpdateJobService": "enabled" } },
                quiet: { journal: { previous: "none" } },
                notifications: { blocked: { "com.n": { original: { granted: true, flags: ["USER_FIXED"] } } } },
            },
            dev({
                installed: ["com.s", "com.w", "com.n", "dev.q2i"],
                disabled: ["com.s"],
                bucketsOutput: "com.s: 45",
                background: { "com.s": "ignore" },
                zenMode: "1",
                shellReceivers: "ShellStarterReceiver",
            }),
            CATS,
        );
        const kinds = new Set(p.actions.map((a) => a.kind));
        expect([...kinds].sort()).toEqual(["background", "bucket", "dnd", "doze", "enable", "notifications", "shell", "updates", "wake"]);
        for (const a of p.actions) expect(describeAction(a).length).toBeGreaterThan(5);
    });
});
