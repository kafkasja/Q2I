// The steps the page runs on the headset, in the same order and with the same checks as
// tools/q2i-setup.sh and tools/q2i-restore.sh.

import catalogs from "virtual:q2i-catalogs";
import { matchingCatalogs } from "./lib/catalog";
import {
    BRIDGE_PORT,
    GRANTS,
    PKG,
    REMOTE_APK,
    appOpAllowed,
    classifyGrant,
    classifyInstall,
    explainInstallFailure,
    firstLine,
    grantedPermission,
    isQuest,
    parseVersionName,
    parseWlanIp,
    permissionState,
} from "./lib/commands";
import { FriendlyError } from "./lib/errors";
import { looksLikeApk } from "./lib/zip";
import {
    SHELL_QUERY,
    STATE_DIR,
    STATE_FILES,
    backgroundChecks,
    buildRestorePlan,
    needsSnapshotReads,
    parsePackageList,
    parseRunAnyInBackground,
    parseStateFile,
    restoreCommandFailed,
    type DeviceState,
    type RestorePlan,
    type StateFiles,
} from "./lib/restore";
import { Headset, reopen } from "./device";

export interface Reporter {
    ok(text: string, detail?: string): void;
    warn(text: string, detail?: string): void;
    fail(text: string, detail?: string): void;
    info(text: string, detail?: string): void;
    /** A command that changes the headset, shown under "What this does". */
    command(cmd: string): void;
    progress(fraction: number | null): void;
}

export interface HeadsetInfo {
    manufacturer: string;
    model: string;
    osBuild: string;
    device: string;
    vros: string;
    catalogFile: string | null;
    catalogVros: string | null;
}

export async function identify(h: Headset): Promise<HeadsetInfo> {
    const manufacturer = await h.getProp("ro.product.manufacturer");
    const model = await h.getProp("ro.product.model");
    if (!isQuest(manufacturer, model))
        throw new FriendlyError({
            title: "This isn't a Meta Quest",
            cause: `The device you picked is "${manufacturer} ${model}". This page only sets up Meta Quest headsets.`,
            fixes: ["Unplug other phones or tablets, click Connect again and pick the Quest in the list."],
            technical: `ro.product.manufacturer=${manufacturer} ro.product.model=${model} serial=${h.serial}`,
        });
    const osBuild = await h.getProp("ro.build.display.id");
    const device = await h.getProp("ro.product.device");
    const vros = await h.getProp("ro.vros.build.version");
    const match = matchingCatalogs(catalogs, osBuild, device)[0];
    return {
        manufacturer,
        model,
        osBuild,
        device,
        vros,
        catalogFile: match ? match.file : null,
        catalogVros: match ? match.vrosBuild : null,
    };
}

export function reportBuild(info: HeadsetInfo, r: Reporter): void {
    r.ok(`${info.manufacturer} ${info.model}`, `System build ${info.osBuild} (device ${info.device}, vros ${info.vros})`);
    if (info.catalogFile) {
        r.ok("Q2I knows this system version", `Catalog: ${info.catalogFile}`);
        if (info.catalogVros && info.vros && info.catalogVros !== info.vros)
            r.warn(
                "Q2I's app list was made on a slightly different system version",
                `The catalog was made on vros ${info.catalogVros}; this headset runs vros ${info.vros}. Q2I tells you about it and asks before changing anything.`,
            );
    } else {
        r.warn(
            "Q2I doesn't know this system version yet",
            `No catalog for build ${info.osBuild}. Q2I will install and work, but it won't switch any apps off on this build.`,
        );
    }
}

// ---------------------------------------------------------------- install

export async function install(h: Headset, apk: Uint8Array, r: Reporter): Promise<void> {
    // An APK is a zip file. A web page saved as .apk (a failed download) is not.
    if (!looksLikeApk(apk))
        throw new FriendlyError({
            title: "That file isn't an app",
            cause: "The Q2I file doesn't look like an Android app (APK). It may be a web page saved by mistake, or damaged.",
            fixes: ["Download Q2I again from the Releases page, then choose it with \"A Q2I file on this computer\"."],
            technical: `first bytes: ${Array.from(apk.slice(0, 4)).join(",")}, size ${apk.length}`,
        });
    r.command(`adb push Q2I.apk ${REMOTE_APK}`);
    r.progress(0);
    await h.push(REMOTE_APK, apk, (f) => r.progress(f));
    r.progress(null);
    r.command(`adb shell pm install -r ${REMOTE_APK}`);
    const res = await h.shell(`pm install -r ${REMOTE_APK}`);
    await h.shell(`rm -f ${REMOTE_APK}`).catch(() => undefined);
    const verdict = classifyInstall(res.exitCode, res.output);
    if (!verdict.ok)
        throw new FriendlyError({
            title: "Q2I could not be installed",
            cause: explainInstallFailure(verdict.message),
            fixes: verdict.incompatible
                ? ["Scroll down to \"Undo everything\", tick \"Also remove Q2I\", run it, then click Set up Q2I again."]
                : ["Try again. If it fails the same way, restart the headset and try once more."],
            technical: verdict.message || firstLine(res.output),
        });
    r.ok("Q2I installed");
}

// ---------------------------------------------------------------- permissions

export async function grantPermissions(h: Headset, r: Reporter): Promise<void> {
    for (const g of GRANTS) {
        r.command(`adb shell ${g.command}`);
        const res = await h.shell(g.command);
        const outcome = classifyGrant(g, res.exitCode, res.output);
        if (outcome === "ok") r.ok(g.name, g.technical);
        else if (outcome === "skipped") r.info(`${g.name}: not used by this version of Q2I (skipped)`, g.technical);
        else if (outcome === "warning")
            r.warn(`${g.name}: not allowed (optional, setup goes on)`, `${g.without} ${g.technical}: ${firstLine(res.output)}`);
        else {
            r.fail(`${g.name}: not allowed`, `${g.without} ${g.technical}: ${firstLine(res.output)}`);
            throw new FriendlyError({
                title: "Q2I's one required permission could not be given",
                cause: `The headset refused "${g.technical}". ${g.without}`,
                fixes: [
                    "Click Set up Q2I again.",
                    "If it fails again, restart the headset, then plug in, Connect and set up again.",
                ],
                technical: `${g.command}: exit ${res.exitCode}: ${firstLine(res.output)}`,
            });
        }
    }
}

// ---------------------------------------------------------------- health check

/** Returns the number of problems (only missing install or usage access count, like the scripts). */
export async function healthCheck(h: Headset, r: Reporter): Promise<number> {
    let problems = 0;
    const path = await h.shell(`pm path ${PKG}`);
    if (!path.output.includes("package:")) {
        r.fail("Q2I is not installed");
        return 1;
    }
    const dump = (await h.shell(`dumpsys package ${PKG}`)).output;
    r.ok(`Q2I is installed (version ${parseVersionName(dump) || "?"})`);
    const usage = await h.shell(`appops get ${PKG} GET_USAGE_STATS`);
    if (appOpAllowed(usage.output, "GET_USAGE_STATS")) r.ok("Usage access is on");
    else {
        r.fail("Usage access is not on");
        problems++;
    }
    for (const g of GRANTS) {
        const perm = grantedPermission(g.command);
        if (!perm) continue;
        const state = permissionState(dump, perm);
        if (state === "granted") r.ok(`${g.name}: allowed`);
        else if (state === "denied") r.warn(`${g.name}: not allowed`, g.without);
    }
    const files = await h.shell(`appops get ${PKG} MANAGE_EXTERNAL_STORAGE`);
    if (appOpAllowed(files.output, "MANAGE_EXTERNAL_STORAGE")) r.ok("File access: allowed");
    else r.warn("File access: not allowed", "Health cannot find old recordings, downloads and duplicate APKs to clean up.");
    const vpn = await h.shell(`appops get ${PKG} ACTIVATE_VPN`);
    if (appOpAllowed(vpn.output, "ACTIVATE_VPN")) r.ok("Update pause permission: allowed");
    else r.info("Q2I asks for the update pause permission in the headset when needed");
    return problems;
}

// ---------------------------------------------------------------- bridge

export interface BridgeResult {
    ip: string;
    /** true: port confirmed; false: confirmed NOT open; null: couldn't reconnect to check. */
    confirmed: boolean | null;
    /** The reconnected headset, if it came back. */
    headset: Headset | null;
}

/** `adb tcpip 5555`: adbd listens on port 5555 until the next reboot. Q2I connects to it on the
 *  headset itself; that is its privileged bridge. */
export async function enableBridge(h: Headset, r: Reporter, onWaitingForAllow: () => void): Promise<BridgeResult> {
    const ip = parseWlanIp((await h.shell("ip -4 addr show wlan0").catch(() => ({ output: "" }))).output);
    r.command(`adb tcpip ${BRIDGE_PORT}`);
    const serial = h.serial;
    try {
        await h.tcpip(BRIDGE_PORT);
    } catch (e) {
        throw new FriendlyError({
            title: "The wireless connection could not be switched on",
            cause: "The headset didn't accept the request to listen on the network.",
            fixes: ["Click Fix connection to try again.", "If it keeps failing, restart the headset and try again."],
            technical: `adb tcpip ${BRIDGE_PORT}: ${e instanceof Error ? e.message : String(e)}`,
        });
    }
    await h.close();
    // adbd restarts and the USB connection drops for a moment. Reconnect to confirm the port.
    r.info("The headset's connection restarts for a moment…");
    const again = await reopen(serial, 25000, onWaitingForAllow);
    let confirmed: boolean | null = null;
    if (again) {
        const port = await again.getProp("service.adb.tcp.port");
        confirmed = port === String(BRIDGE_PORT);
        if (confirmed) r.ok(`Wireless connection is on (port ${BRIDGE_PORT})`);
        else r.fail("The wireless connection is not on", `service.adb.tcp.port='${port}'`);
    } else {
        r.ok(
            `Wireless connection switched on (port ${BRIDGE_PORT})`,
            "The headset accepted it. This page couldn't reconnect afterwards to double-check, which is fine if you unplugged the cable.",
        );
    }
    if (ip) r.ok(`Headset's Wi-Fi address: ${ip}`, `From a computer with adb you can also use: adb connect ${ip}:${BRIDGE_PORT}`);
    else r.warn("Couldn't read the headset's Wi-Fi address", "Is Wi-Fi on in the headset? Q2I needs the headset on Wi-Fi.");
    return { ip, confirmed, headset: again };
}

/** `adb usb`: closes port 5555 once Q2I is connected (it keeps working over wireless debugging). */
export async function closePort(h: Headset, r: Reporter): Promise<void> {
    r.command("adb usb");
    await h.usbOnly();
    await h.close();
    r.ok(`Port ${BRIDGE_PORT} is closed`, "Q2I's connection drops for a moment and comes back over wireless debugging.");
}

// ---------------------------------------------------------------- undo everything

export interface UndoPreview {
    plan: RestorePlan;
    /** Raw text of each state file found, for the "save a copy" button. */
    copies: Record<string, string>;
    found: string[];
    installed: boolean;
    /** Q2I is a device admin/owner: uninstalling it would fail. */
    deviceAdmin: boolean;
}

async function readStateFiles(h: Headset, r: Reporter): Promise<{ files: StateFiles; copies: Record<string, string>; found: string[] }> {
    const files: StateFiles = {};
    const copies: Record<string, string> = {};
    const found: string[] = [];
    for (const name of STATE_FILES) {
        const res = await h.shell(`cat ${STATE_DIR}/${name}`);
        if (res.exitCode !== 0 || /No such file|Permission denied/.test(res.output)) {
            r.info(`${name}: not found`);
            continue;
        }
        const parsed = parseStateFile(res.output);
        if (!parsed) {
            r.warn(`Could not read ${name} (damaged)`);
            continue;
        }
        copies[name] = res.output;
        found.push(name);
        r.ok(`Read ${name}`);
        const key = name.replace(".json", "") as keyof StateFiles;
        files[key] = parsed;
    }
    return { files, copies, found };
}

export async function previewUndo(h: Headset, r: Reporter): Promise<UndoPreview> {
    const info = { osBuild: await h.getProp("ro.build.display.id"), device: await h.getProp("ro.product.device") };
    const { files, copies, found } = await readStateFiles(h, r);

    const list = await h.shell("pm list packages --user 0");
    const dlist = await h.shell("pm list packages -d --user 0");
    if (list.exitCode !== 0 || dlist.exitCode !== 0 || !list.output.includes("package:"))
        throw new FriendlyError({
            title: "Couldn't read the headset's app list",
            cause: "The headset didn't answer the request for its list of apps.",
            fixes: ["Unplug and replug, Connect again and retry."],
            technical: firstLine(list.output) || firstLine(dlist.output),
        });
    const installed = parsePackageList(list.output);
    const disabled = parsePackageList(dlist.output);
    r.ok(`${installed.length} apps on the headset, ${disabled.length} switched off`);

    const dev: DeviceState = {
        installed,
        disabled,
        bucketsOutput: "",
        ignoredOutput: "",
        background: {},
        zenMode: null,
        shellReceivers: null,
        osBuild: info.osBuild,
        device: info.device,
    };
    if (needsSnapshotReads(files)) {
        dev.bucketsOutput = (await h.shell("am get-standby-bucket")).output;
        dev.ignoredOutput = (await h.shell("cmd appops query-op RUN_ANY_IN_BACKGROUND ignore")).output;
        const background: Record<string, string> = {};
        for (const p of backgroundChecks(files, dev))
            background[p] = parseRunAnyInBackground((await h.shell(`cmd appops get ${p} RUN_ANY_IN_BACKGROUND`)).output);
        dev.background = background;
    }
    if (files.quiet) dev.zenMode = (await h.shell("settings get global zen_mode")).output;
    if (files.power) {
        const lp = await h.shell("settings get global low_power");
        dev.lowPower = lp.exitCode === 0 ? lp.output : null;
    }
    const isInstalled = installed.includes(PKG);
    if (isInstalled) {
        const q = await h.shell(SHELL_QUERY);
        dev.shellReceivers = q.exitCode === 0 ? q.output : null;
    }
    let deviceAdmin = false;
    if (isInstalled) deviceAdmin = (await h.shell("dumpsys device_policy")).output.includes(PKG);

    const plan = buildRestorePlan(files, dev, catalogs);
    return { plan, copies, found, installed: isInstalled, deviceAdmin };
}

/** Runs the previewed plan. Returns the number of failed commands. */
export async function runUndo(h: Headset, preview: UndoPreview, uninstall: boolean, r: Reporter): Promise<number> {
    let failed = 0;
    const total = preview.plan.actions.length + (uninstall ? 1 : 0);
    let done = 0;
    for (const a of preview.plan.actions) {
        r.command(`adb shell ${a.command}`);
        const res = await h.shell(a.command);
        if (restoreCommandFailed(res.exitCode, res.output)) {
            failed++;
            r.fail(`${a.pkg}: ${a.what}`, firstLine(res.output) || `exit ${res.exitCode}`);
        } else r.ok(`${a.pkg}: ${a.what}`);
        r.progress(++done / Math.max(total, 1));
    }
    if (uninstall) {
        const path = await h.shell(`pm path ${PKG}`);
        if (!path.output.includes("package:")) r.ok("Q2I is not installed");
        else {
            r.command(`adb uninstall ${PKG}`);
            const res = await h.shell(`pm uninstall ${PKG}`);
            if (res.exitCode !== 0 || res.output.includes("Failure")) {
                failed++;
                r.fail("Q2I could not be removed", firstLine(res.output));
            } else
                r.ok(
                    "Q2I removed",
                    "Q2I's connection key stays allowed until you revoke USB debugging authorisations in the headset's developer settings.",
                );
        }
        r.progress(1);
    }
    r.progress(null);
    return failed;
}
