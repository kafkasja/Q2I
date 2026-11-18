import { readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import {
    BRIDGE_PORT,
    GRANTS,
    PKG,
    appOpAllowed,
    classifyGrant,
    classifyInstall,
    explainInstallFailure,
    grantedPermission,
    isQuest,
    parseVersionName,
    parseWlanIp,
    permissionState,
} from "../src/lib/commands";
import {
    DND_LEVELS,
    NOTIFICATION_FLAGS,
    OCMS_AUTO_UPDATE_COMPONENTS,
    ORIGINALLY_DISABLED,
    RUN_ANY_IN_BACKGROUND_MODES,
    SHELL_QUERY,
    SHELL_STARTER,
    STATE_DIR,
    STATE_FILES,
} from "../src/lib/restore";

const tools = resolve(dirname(fileURLToPath(import.meta.url)), "../../../tools");
const read = (f: string) => readFileSync(join(tools, f), "utf8").replace(/\r/g, "");

describe("the same commands as the PC scripts", () => {
    const sh = read("q2i-setup.sh");
    const ps = read("q2i-setup.ps1");

    it("grants: same commands, order and required flag as q2i-setup.sh", () => {
        const block = /GRANTS="([\s\S]*?)"\n/.exec(sh)?.[1];
        expect(block).toBeTruthy();
        const rows = block!
            .split("\n")
            .filter((l) => l.includes("|"))
            .map((l) => l.split("|"))
            .map(([req, , cmd]) => ({ required: req === "1", command: cmd.replace(/\$PKG/g, PKG) }));
        expect(GRANTS.map((g) => ({ required: g.required, command: g.command }))).toEqual(rows);
    });

    it("grants: same commands and order as q2i-setup.ps1", () => {
        const cmds = [...ps.matchAll(/Cmd = "([^"]+)"; Name = '[^']*'; Required = \$(true|false)/g)].map((m) => ({
            command: m[1].replace(/\$Pkg/g, PKG),
            required: m[2] === "true",
        }));
        expect(GRANTS.map((g) => ({ command: g.command, required: g.required }))).toEqual(cmds);
    });

    it("bridge port, package and failure patterns", () => {
        expect(sh).toContain(`BRIDGE_PORT=${BRIDGE_PORT}`);
        expect(read("q2i-common.sh")).toContain(`Q2I_PKG=${PKG}`);
        expect(sh).toContain("grep -Eq 'Exception|Error|Security'");
        expect(sh).toContain("grep -Eq 'has not requested permission|Unknown permission'");
        expect(sh).toContain("grep -q 'Failure'");
    });

    it("restore allowlists match q2i-restore.sh", () => {
        const r = read("q2i-restore.sh");
        expect(r).toContain(`ORIGINALLY_DISABLED="${ORIGINALLY_DISABLED.join(" ")}"`);
        expect(r).toContain(`STATE_DIR="/sdcard/Android/data/$PKG/files/state"`);
        expect(STATE_DIR).toBe(`/sdcard/Android/data/${PKG}/files/state`);
        expect(r).toContain(`for name in ${STATE_FILES.join(" ")}; do`);
        for (const c of OCMS_AUTO_UPDATE_COMPONENTS) expect(r).toContain(`            ${c}) ;;`);
        const compCases = [...r.matchAll(/^\s+(com\.oculus\.ocms\/[^)]+)\) ;;$/gm)].map((m) => m[1]);
        expect(compCases).toEqual([...OCMS_AUTO_UPDATE_COMPONENTS]);
        expect(r).toContain(`${RUN_ANY_IN_BACKGROUND_MODES.join("|")}) ;;`);
        expect(r).toContain(`${DND_LEVELS.join("|")})`);
        for (const [flag, arg] of Object.entries(NOTIFICATION_FLAGS)) expect(r).toContain(`${flag}) set_flags="$set_flags ${arg}" ;;`);
        const flagCases = [...r.matchAll(/^\s+([A-Z_]+)\) set_flags=/gm)].map((m) => m[1]);
        expect(flagCases).toEqual(Object.keys(NOTIFICATION_FLAGS));
        expect(r).toContain(`SHELL_STARTER="$PKG/dev.q2i.shell.ShellStarterReceiver"`);
        expect(SHELL_STARTER).toBe("dev.q2i/dev.q2i.shell.ShellStarterReceiver");
        expect(r).toContain(SHELL_QUERY.replace(PKG, "$PKG"));
        expect(r).toContain("grep -Eq '^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$'");
        expect(r).toContain("grep -Eq 'Exception|Error:'");
    });

    it("the PowerShell restore has the same allowlists", () => {
        const r = read("q2i-restore.ps1");
        expect(r).toContain(`$OriginallyDisabled = @('${ORIGINALLY_DISABLED.join("', '")}')`);
        for (const c of OCMS_AUTO_UPDATE_COMPONENTS) expect(r).toContain(`'${c}'`);
        for (const [flag, arg] of Object.entries(NOTIFICATION_FLAGS)) expect(r).toContain(`'${flag}' = '${arg}'`);
    });
});

describe("classifyGrant", () => {
    const req = GRANTS[0];
    const opt = GRANTS[1];
    it("ok on exit 0 and quiet output", () => {
        expect(classifyGrant(req, 0, "")).toBe("ok");
        expect(classifyGrant(opt, 0, "")).toBe("ok");
    });
    it("an error message counts as failure even with exit 0", () => {
        expect(classifyGrant(req, 0, "Security exception: ...")).toBe("failed");
        expect(classifyGrant(opt, 0, "java.lang.SecurityException: nope")).toBe("warning");
    });
    it("required failures fail; optional ones the build doesn't declare are skipped", () => {
        expect(classifyGrant(req, 1, "boom")).toBe("failed");
        expect(classifyGrant(opt, 255, "Exception occurred while executing 'grant': java.lang.SecurityException: Package dev.q2i has not requested permission android.permission.X")).toBe("skipped");
        expect(classifyGrant(opt, 255, "Unknown permission: android.permission.X")).toBe("skipped");
        expect(classifyGrant(opt, 1, "something else")).toBe("warning");
    });
    it("only usage access is required", () => {
        expect(GRANTS.filter((g) => g.required).map((g) => g.command)).toEqual([`appops set ${PKG} GET_USAGE_STATS allow`]);
    });
});

describe("classifyInstall", () => {
    it("Success", () => expect(classifyInstall(0, "Success\n").ok).toBe(true));
    it("Failure line wins even with exit 0", () => {
        const r = classifyInstall(0, "Performing Streamed Install\nFailure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Package dev.q2i signatures do not match]\n");
        expect(r.ok).toBe(false);
        expect(r.incompatible).toBe(true);
        expect(r.message).toMatch(/^Failure \[INSTALL_FAILED_UPDATE_INCOMPATIBLE/);
        expect(explainInstallFailure(r.message)).toMatch(/Undo everything/);
    });
    it("non-zero exit fails", () => {
        const r = classifyInstall(1, "Error: something\n");
        expect(r.ok).toBe(false);
        expect(r.message).toBe("Error: something");
    });
    it("explains common codes in plain words", () => {
        expect(explainInstallFailure("Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]")).toMatch(/out of space/);
        expect(explainInstallFailure("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]")).toMatch(/newer Q2I/);
        expect(explainInstallFailure("Failure [INSTALL_PARSE_FAILED_NOT_APK]")).toMatch(/not a working/);
    });
});

describe("parsers", () => {
    it("isQuest", () => {
        expect(isQuest("Oculus", "Quest 2")).toBe(true);
        expect(isQuest("Meta", "Something")).toBe(true);
        expect(isQuest("Google", "Pixel 8")).toBe(false);
        expect(isQuest("samsung", "Quest-like")).toBe(true); // same rule as the scripts: model contains Quest
    });
    it("parseWlanIp", () => {
        const out = "30: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500\n    inet 192.168.0.31/24 brd 192.168.0.255 scope global wlan0\n";
        expect(parseWlanIp(out)).toBe("192.168.0.31");
        expect(parseWlanIp("Device \"wlan0\" does not exist.")).toBe("");
    });
    it("versionName and permission states from dumpsys", () => {
        const dump = "    versionCode=12 minSdk=32 targetSdk=34\n    versionName=0.9.1\n      android.permission.DUMP: granted=true\n      android.permission.BATTERY_STATS: granted=false\n";
        expect(parseVersionName(dump)).toBe("0.9.1");
        expect(permissionState(dump, "DUMP")).toBe("granted");
        expect(permissionState(dump, "BATTERY_STATS")).toBe("denied");
        expect(permissionState(dump, "POST_NOTIFICATIONS")).toBe("absent");
    });
    it("appops", () => {
        expect(appOpAllowed("GET_USAGE_STATS: allow; time=+1h", "GET_USAGE_STATS")).toBe(true);
        expect(appOpAllowed("GET_USAGE_STATS: default", "GET_USAGE_STATS")).toBe(false);
    });
    it("grantedPermission only for pm grant commands", () => {
        expect(grantedPermission(`pm grant ${PKG} android.permission.DUMP`)).toBe("DUMP");
        expect(grantedPermission(`appops set ${PKG} ACTIVATE_VPN allow`)).toBeNull();
        expect(GRANTS.map((g) => grantedPermission(g.command)).filter(Boolean)).toEqual([
            "WRITE_SECURE_SETTINGS",
            "PACKAGE_USAGE_STATS",
            "DUMP",
            "BATTERY_STATS",
            "POST_NOTIFICATIONS",
        ]);
    });
});
