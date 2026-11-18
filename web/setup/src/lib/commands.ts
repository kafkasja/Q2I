// What the setup does on the headset. Mirrors tools/q2i-setup.sh / q2i-setup.ps1 exactly: same
// commands, same order, same rules for what counts as a failure.

export const PKG = "dev.q2i";
export const BRIDGE_PORT = 5555;
/** Where the APK is copied before `pm install` (the same place `adb install` uses). */
export const REMOTE_APK = "/data/local/tmp/q2i-setup.apk";

export interface Grant {
    /** Only usage access is required; Q2I works without the others. */
    required: boolean;
    /** Plain name shown on the page. */
    name: string;
    /** The permission or app-op, as Android calls it. */
    technical: string;
    /** Shell command run on the headset. */
    command: string;
    /** What Q2I can't do without it. */
    without: string;
}

export const GRANTS: readonly Grant[] = [
    {
        required: true,
        name: "See which apps you use",
        technical: "GET_USAGE_STATS (usage access)",
        command: `appops set ${PKG} GET_USAGE_STATS allow`,
        without: "Q2I cannot tell which apps you use.",
    },
    {
        required: false,
        name: "Reconnect by itself after a restart",
        technical: "WRITE_SECURE_SETTINGS",
        command: `pm grant ${PKG} android.permission.WRITE_SECURE_SETTINGS`,
        without:
            "Q2I cannot switch wireless debugging back on after a restart; use Fix connection on this page after each restart.",
    },
    {
        required: false,
        name: "List running apps",
        technical: "PACKAGE_USAGE_STATS",
        command: `pm grant ${PKG} android.permission.PACKAGE_USAGE_STATS`,
        without: "Health lists running apps only while the system connection is on.",
    },
    {
        required: false,
        name: "Read heat, controllers and sleep list",
        technical: "DUMP (diagnostics)",
        command: `pm grant ${PKG} android.permission.DUMP`,
        without: "Health reads heat, controllers and the sleep list only while the system connection is on.",
    },
    {
        required: false,
        name: "Battery details",
        technical: "BATTERY_STATS",
        command: `pm grant ${PKG} android.permission.BATTERY_STATS`,
        without: "Some battery details need the system connection.",
    },
    {
        required: false,
        name: "Find old files to clean up",
        technical: "MANAGE_EXTERNAL_STORAGE (all files access)",
        command: `appops set ${PKG} MANAGE_EXTERNAL_STORAGE allow`,
        without: "Health cannot find old recordings, downloads and duplicate APKs to clean up.",
    },
    {
        required: false,
        name: "Show notifications",
        technical: "POST_NOTIFICATIONS",
        command: `pm grant ${PKG} android.permission.POST_NOTIFICATIONS`,
        without: "Q2I cannot show notifications.",
    },
    {
        required: false,
        name: "Pause system updates (when you ask it to)",
        technical: "ACTIVATE_VPN",
        command: `appops set ${PKG} ACTIVATE_VPN allow`,
        without: "Q2I asks for the update pause permission in the headset when needed.",
    },
];

export type GrantOutcome = "ok" | "failed" | "skipped" | "warning";

/**
 * Same rule as the scripts: it worked if the command exited 0 and printed nothing that looks like
 * an error. A permission the installed build doesn't declare is skipped; any other failure of an
 * optional one is only a warning.
 */
export function classifyGrant(grant: Grant, exitCode: number, output: string): GrantOutcome {
    if (exitCode === 0 && !/Exception|Error|Security/.test(output)) return "ok";
    if (grant.required) return "failed";
    if (/has not requested permission|Unknown permission/.test(output)) return "skipped";
    return "warning";
}

export interface InstallResult {
    ok: boolean;
    /** The line that explains the failure, if any. */
    message: string;
    /** A signed-with-another-key Q2I is already installed. */
    incompatible: boolean;
}

export function classifyInstall(exitCode: number, output: string): InstallResult {
    const failed = exitCode !== 0 || output.includes("Failure");
    if (!failed) return { ok: true, message: "", incompatible: false };
    const line = output.split("\n").find((l) => /failure|error/i.test(l)) ?? firstLine(output);
    return {
        ok: false,
        message: line.trim(),
        incompatible: output.includes("INSTALL_FAILED_UPDATE_INCOMPATIBLE"),
    };
}

/** Plain explanation for the most common `pm install` failure codes. */
export function explainInstallFailure(message: string): string {
    if (message.includes("INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
        return "A copy of Q2I made by someone else (signed with a different key) is already on the headset. Use \"Undo everything\" below with \"Also remove Q2I\" ticked, then set up again.";
    if (message.includes("INSTALL_FAILED_VERSION_DOWNGRADE"))
        return "The headset already has a newer Q2I than this file. Use the newest Q2I.apk.";
    if (message.includes("INSTALL_FAILED_INSUFFICIENT_STORAGE"))
        return "The headset is out of space. Delete a game you don't play, then try again.";
    if (message.includes("INSTALL_PARSE_FAILED") || message.includes("INSTALL_FAILED_INVALID_APK"))
        return "This file is not a working Q2I app (it may be damaged or only partly downloaded). Download Q2I.apk again.";
    if (message.includes("INSTALL_FAILED_OLDER_SDK"))
        return "This headset's system is too old for Q2I. Let the headset update, then try again.";
    return "The headset refused to install Q2I.";
}

/** A Meta Quest, by the same test as the scripts: model contains "Quest", or the maker is Oculus/Meta. */
export function isQuest(manufacturer: string, model: string): boolean {
    if (model.includes("Quest")) return true;
    return manufacturer.startsWith("Oculus") || manufacturer.startsWith("Meta");
}

/** The headset's Wi-Fi address from `ip -4 addr show wlan0`, or "" if it has none. */
export function parseWlanIp(output: string): string {
    const m = /inet ([0-9][0-9.]*)\//.exec(output);
    return m ? m[1] : "";
}

/** `versionName=` from `dumpsys package`. */
export function parseVersionName(dump: string): string {
    const m = /versionName=([^\s]*)/.exec(dump);
    return m ? m[1] : "";
}

/** `granted=true` / `granted=false` / not listed, for one runtime or install permission in `dumpsys package`. */
export function permissionState(dump: string, permission: string): "granted" | "denied" | "absent" {
    const p = permission.replace(/\./g, "\\.");
    if (new RegExp(`android\\.permission\\.${p}: granted=true`).test(dump)) return "granted";
    if (new RegExp(`android\\.permission\\.${p}:`).test(dump)) return "denied";
    return "absent";
}

/** `appops get <pkg> <OP>` says allow. */
export function appOpAllowed(output: string, op: string): boolean {
    return output.includes(`${op}: allow`);
}

/** The permission name for a `pm grant <pkg> android.permission.X` command, or null for an app-op. */
export function grantedPermission(command: string): string | null {
    const m = new RegExp(`^pm grant ${PKG.replace(/\./g, "\\.")} android\\.permission\\.(\\S+)$`).exec(command);
    return m ? m[1] : null;
}

export function firstLine(text: string): string {
    for (const l of text.split("\n")) {
        const t = l.replace(/^[ \t]+/, "").replace(/\r$/, "");
        if (t.trim()) return t;
    }
    return "";
}
