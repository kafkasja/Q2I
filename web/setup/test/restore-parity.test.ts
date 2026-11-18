// Runs tools/q2i-restore.sh --dry-run against a fake adb and checks that the web page plans the
// same commands for the same headset state. Skipped where bash or python3/jq isn't available.

import { spawnSync } from "node:child_process";
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { afterAll, describe, expect, it } from "vitest";
import catalogs from "virtual:q2i-catalogs";
import {
    backgroundChecks,
    buildRestorePlan,
    needsSnapshotReads,
    parseRunAnyInBackground,
    type DeviceState,
    type StateFiles,
} from "../src/lib/restore";

const here = dirname(fileURLToPath(import.meta.url));
const repo = resolve(here, "../../..");
const script = join(repo, "tools/q2i-restore.sh");
const fakeAdb = join(here, "fixtures/fake-adb").replace(/\\/g, "/");

function haveBash(): boolean {
    const r = spawnSync("bash", ["-c", "(command -v python3 >/dev/null && python3 -I -c 'import json') || command -v jq"], {
        encoding: "utf8",
    });
    return r.status === 0;
}
const canRun = haveBash();

interface Scenario {
    files: Partial<Record<"snapshot" | "applied" | "optimizations" | "updates" | "quiet" | "notifications" | "dns" | "power", unknown>>;
    installed: string[];
    disabled: string[];
    buckets?: Record<string, number>;
    ignored?: string[];
    background?: Record<string, string>;
    zen?: string;
    lowPower?: string;
    receivers?: string | null;
    osBuild?: string;
    device?: string;
}

const temps: string[] = [];
afterAll(() => temps.forEach((t) => rmSync(t, { recursive: true, force: true })));

function runScript(s: Scenario): { commands: string[]; stdout: string } {
    const root = mkdtempSync(join(tmpdir(), "q2i-parity-"));
    temps.push(root);
    const state = join(root, "state");
    const dev = join(root, "dev");
    mkdirSync(state);
    mkdirSync(dev);
    for (const [k, v] of Object.entries(s.files)) writeFileSync(join(state, `${k}.json`), JSON.stringify(v));
    const w = (name: string, text: string) => writeFileSync(join(dev, name), text);
    w("installed.txt", s.installed.map((p) => `package:${p}\n`).join(""));
    w("disabled.txt", s.disabled.map((p) => `package:${p}\n`).join(""));
    w("buckets.txt", Object.entries(s.buckets ?? {}).map(([p, b]) => `${p}: ${b}\n`).join(""));
    w("ignored.txt", (s.ignored ?? []).map((p) => `${p}\n`).join(""));
    for (const [p, m] of Object.entries(s.background ?? {})) w(`bg_${p}`, m);
    w("zen.txt", s.zen ?? "0");
    w("lowpower.txt", s.lowPower ?? "0");
    if (s.receivers === null) w("receivers_fail", "");
    else w("receivers.txt", s.receivers ?? "");
    w("prop_ro.product.manufacturer", "Oculus");
    w("prop_ro.product.model", "Quest 2");
    w("prop_ro.build.display.id", s.osBuild ?? "UP1A.231005.007.A1");
    w("prop_ro.product.device", s.device ?? "hollywood");
    w("prop_ro.serialno", "FAKE123");
    const r = spawnSync(
        "bash",
        [script.replace(/\\/g, "/"), "--dry-run", "--state-from", state.replace(/\\/g, "/"), "--adb", fakeAdb],
        { encoding: "utf8", env: { ...process.env, FAKE_ADB_DIR: dev.replace(/\\/g, "/"), NO_COLOR: "1" }, timeout: 120000 },
    );
    if (r.status !== 0) throw new Error(`restore.sh exited ${r.status}\n${r.stdout}\n${r.stderr}`);
    const commands: string[] = [];
    for (const line of r.stdout.split(/\r?\n/)) {
        const m = /\[dry-run\] adb shell '(.*)'\s*$/.exec(line);
        if (m) commands.push(m[1]);
    }
    return { commands, stdout: r.stdout + r.stderr };
}

function runWeb(s: Scenario): { commands: string[]; notes: string[]; warnings: string[] } {
    const files = s.files as StateFiles;
    const dev: DeviceState = {
        installed: s.installed,
        disabled: s.disabled,
        bucketsOutput: Object.entries(s.buckets ?? {}).map(([p, b]) => `${p}: ${b}`).join("\n"),
        ignoredOutput: (s.ignored ?? []).join("\n"),
        background: {},
        zenMode: s.zen ?? "0",
        lowPower: s.lowPower ?? "0",
        shellReceivers: s.receivers === undefined ? "" : s.receivers,
        osBuild: s.osBuild ?? "UP1A.231005.007.A1",
        device: s.device ?? "hollywood",
    };
    if (needsSnapshotReads(files)) {
        const bg: Record<string, string> = {};
        for (const p of backgroundChecks(files, dev)) {
            const m = s.background?.[p];
            bg[p] = parseRunAnyInBackground(m ? `Uid mode: RUN_ANY_IN_BACKGROUND: ${m}` : "No operations.");
        }
        dev.background = bg;
    }
    const plan = buildRestorePlan(files, dev, catalogs);
    return { commands: plan.actions.map((a) => a.command), notes: plan.notes, warnings: plan.warnings };
}

const sorted = (a: string[]) => [...a].sort();

const FULL: Scenario = {
    files: {
        snapshot: {
            takenAt: "2026-11-01T10:00:00Z",
            packages: {
                "com.a": { enabled: true, bucket: 10, runAnyInBackground: "allow" },
                "com.b": { enabled: false, bucket: 10 },
                "com.c": { enabled: true, bucket: 20, runAnyInBackground: "allow" },
                "com.d": { enabled: true, bucket: 50, runAnyInBackground: "default" },
                "com.e": { enabled: true, bucket: 10 },
                "com.f": { enabled: true, bucket: 10, runAnyInBackground: "evil; reboot" },
                "com.g2": { enabled: true, bucket: 30, runAnyInBackground: "default" },
            },
        },
        applied: {
            disabled: ["com.a", "com.g"],
            sleeping: ["com.c", "com.h", "com.f"],
            props: { "debug.oculus.cpuLevel": "1", "debug.oculus.gpuLevel": "1", "debug.oculus.capture.bitrate": "20000000", "debug.evil; reboot": "1" },
        },
        optimizations: {
            records: [
                { id: "doze_allowlist_ocms", status: "reverted" },
                { id: "doze_allowlist_ocms", status: "applied" },
                { id: "auto_sleep", status: "applied", settingBefore: "900000" },
                { id: "something_new", status: "applied" },
            ],
        },
        updates: {
            osMode: "paused",
            components: {
                "com.oculus.ocms/.updates.auto.AutoUpdateJobService": "default",
                "com.oculus.ocms/.updates.auto.AutoUpdateWhenChargingJobService": "enabled",
                "com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver": "disabled",
                "com.evil/.X; reboot": "enabled",
            },
        },
        quiet: { journal: { previous: "priority" } },
        dns: { schema: 1, original: { mode: "opportunistic" }, set: { mode: "hostname", specifier: "dns.adguard-dns.com" } },
        notifications: {
            blocked: {
                "com.good": { original: { granted: true, flags: ["USER_SET", "REVIEW_REQUIRED"] } },
                "com.plain": { original: { granted: true, flags: [] } },
                "com.gone": { original: { granted: true, flags: [] } },
                "bad name;reboot": { original: { granted: true, flags: [] } },
                "com.ungranted": { original: { granted: false, flags: [] } },
                "com.badflag": { original: { granted: true, flags: ["EVIL"] } },
            },
        },
    },
    installed: ["com.a", "com.b", "com.c", "com.d", "com.f", "com.g", "com.g2", "com.h", "com.good", "com.plain", "com.ungranted", "com.badflag", "dev.q2i", "com.oculus.ocms"],
    disabled: ["com.a", "com.b", "com.g"],
    buckets: { "com.a": 10, "com.c": 45, "com.d": 45, "com.f": 45, "com.g2": 30, "com.h": 45 },
    ignored: ["com.c", "com.d", "com.h", "com.g2"],
    background: { "com.c": "ignore", "com.d": "ignore", "com.h": "ignore", "com.g2": "default" },
    zen: "1",
    receivers: "dev.q2i/.BootReceiver\ndev.q2i/.shell.ShellStarterReceiver\n",
};

describe.skipIf(!canRun)("same plan as tools/q2i-restore.sh", () => {
    it("snapshot mode with every kind of record, including hostile values", () => {
        const sh = runScript(FULL);
        const web = runWeb(FULL);
        expect(sorted(web.commands)).toEqual(sorted(sh.commands));
        // Spot checks that the scenario exercises what it should.
        expect(web.commands).toContain("pm enable --user 0 com.a");
        expect(web.commands).toContain("pm enable --user 0 com.g");
        expect(web.commands).not.toContain("pm enable --user 0 com.b");
        expect(web.commands).toContain("am set-standby-bucket com.c working_set");
        expect(web.commands).toContain("cmd appops set com.c RUN_ANY_IN_BACKGROUND allow");
        expect(web.commands).toContain("am set-standby-bucket com.d rare");
        expect(web.commands).toContain("am set-standby-bucket com.h active");
        expect(web.commands).toContain("cmd notification set_dnd priority");
        expect(web.commands).toContain("settings delete global private_dns_specifier");
        expect(web.commands).toContain("settings put global private_dns_mode opportunistic");
        expect(web.commands).toContain("pm set-permission-flags --user 0 com.good android.permission.POST_NOTIFICATIONS user-set review-required");
        expect(web.commands).toContain("pm disable dev.q2i/dev.q2i.shell.ShellStarterReceiver");
        expect(web.commands).toContain("setprop debug.oculus.capture.bitrate ''");
        expect(web.commands).toContain("setprop debug.oculus.cpuLevel ''");
        expect(web.commands.join("\n")).not.toMatch(/reboot|evil|EVIL/);
        expect(web.notes).toContain("Auto sleep was 15 minutes before; set it back in Settings > System > Power if you want.");
    }, 180000);

    it("applied.json only, Do not disturb changed since, shell mode query failing", () => {
        const s: Scenario = {
            files: {
                applied: { disabled: ["com.a", "com.notdisabled"], sleeping: ["com.c", "com.notinstalled"] },
                quiet: { journal: { previous: "alarms" } },
                optimizations: { records: [{ id: "auto_sleep", status: "applied", settingBefore: 3600000 }] },
                updates: { osMode: "off", components: {} },
            },
            installed: ["com.a", "com.c", "com.notdisabled", "dev.q2i"],
            disabled: ["com.a"],
            zen: "0",
            receivers: null,
        };
        const sh = runScript(s);
        const web = runWeb(s);
        expect(sorted(web.commands)).toEqual(sorted(sh.commands));
        expect(web.commands).toContain("pm disable dev.q2i/dev.q2i.shell.ShellStarterReceiver");
        expect(web.notes).toContain("Auto sleep was 1 hour before; set it back in Settings > System > Power if you want.");
        expect(web.notes).toContain("Do not disturb was changed after Q2I switched it on, so it is left as it is.");
    }, 180000);

    it("no state files: falls back to the catalog and leaves stock-disabled packages alone", () => {
        const ids: string[] = catalogs[0]?.ids ?? [];
        const some = ids.filter((p) => p.startsWith("com.oculus")).slice(0, 4);
        const s: Scenario = {
            files: {},
            installed: [...some, "com.meta.credentialsmanager", "com.unrelated", "dev.q2i"],
            disabled: [...some, "com.meta.credentialsmanager", "com.unrelated"],
            receivers: "dev.q2i/.BootReceiver\n",
            osBuild: catalogs[0]?.osBuild,
            device: catalogs[0]?.device,
        };
        const sh = runScript(s);
        const web = runWeb(s);
        expect(sorted(web.commands)).toEqual(sorted(sh.commands));
        expect(web.commands).not.toContain("pm enable --user 0 com.unrelated");
        expect(web.commands).not.toContain("pm enable --user 0 com.meta.credentialsmanager");
        expect(web.notes).toContain("Shell mode is already off.");
    }, 180000);

    it("power.json: keep-awake, radios the sleep guard turned off, battery saver, guard stopped", () => {
        const s: Scenario = {
            files: {
                power: {
                    schema: 1,
                    config: { wifiOff: true, powerOffHours: 8 },
                    keepAwake: { since: "2026-11-18T10:00:00Z", until: "2026-11-18T13:00:00Z", by: "user", boot: 3 },
                    sleep: { sleepId: 1, at: "2026-11-18T01:00:00Z", wifiOffByQ2i: true, bluetoothOffByQ2i: false },
                    saver: { turnedOffAt: "2026-11-18T09:00:00Z" },
                },
            },
            installed: ["dev.q2i"],
            disabled: [],
            lowPower: "0",
            receivers: "",
        };
        const sh = runScript(s);
        const web = runWeb(s);
        expect(sorted(web.commands)).toEqual(sorted(sh.commands));
        expect(web.commands).toContain("am force-stop dev.q2i");
        expect(web.commands).toContain("am broadcast -a com.oculus.vrpowermanager.automation_disable");
        expect(web.commands).toContain("cmd wifi set-wifi-enabled enabled");
        expect(web.commands).not.toContain("cmd bluetooth_manager enable");
        expect(web.commands).toContain("cmd power set-mode 1");
    }, 180000);

    it("no catalog for this build: uses every catalog", () => {
        const ids: string[] = catalogs[0]?.ids ?? [];
        const some = ids.filter((p) => p.startsWith("com.oculus")).slice(0, 2);
        const s: Scenario = {
            files: {},
            installed: [...some],
            disabled: [...some],
            osBuild: "SOME.OTHER.BUILD",
        };
        const sh = runScript(s);
        const web = runWeb(s);
        expect(sorted(web.commands)).toEqual(sorted(sh.commands));
        expect(web.commands.length).toBe(some.length);
    }, 180000);
});

it("the parity scenario's fixtures are readable", () => {
    expect(readFileSync(join(here, "fixtures/fake-adb"), "utf8")).toContain("FAKE_ADB_DIR");
});
