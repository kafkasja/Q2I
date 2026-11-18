// Turns what goes wrong into a message with the real cause and the simplest fix.

export type Platform = "windows" | "mac" | "linux" | "chromeos" | "android" | "ios" | "other";

export function detectPlatform(userAgent: string): Platform {
    const ua = userAgent;
    if (/iPhone|iPad|iPod/.test(ua)) return "ios";
    if (/Android/.test(ua)) return "android";
    if (/CrOS/.test(ua)) return "chromeos";
    if (/Windows/.test(ua)) return "windows";
    if (/Macintosh|Mac OS X/.test(ua)) return "mac";
    if (/Linux/.test(ua)) return "linux";
    return "other";
}

export interface Problem {
    title: string;
    /** What actually happened, in plain words. */
    cause: string;
    /** What to do, in order. */
    fixes: string[];
    /** The raw error, for the "Technical details" line. */
    technical: string;
}

/** Thrown by the page's own code with a ready-made explanation. */
export class FriendlyError extends Error {
    constructor(readonly problem: Problem) {
        super(problem.title);
    }
}

export const OCULUS_ADB_DRIVER_URL = "https://developers.meta.com/horizon/downloads/package/oculus-adb-drivers/";

export function browserProblem(opts: {
    hasWebUsb: boolean;
    secure: boolean;
    userAgent: string;
}): Problem | null {
    if (opts.hasWebUsb && opts.secure) return null;
    const ua = opts.userAgent;
    const platform = detectPlatform(ua);
    if (!opts.secure)
        return {
            title: "This page must be opened over https",
            cause: "Browsers only allow USB access on secure (https) pages or on this computer (localhost).",
            fixes: ["Open the page from its https:// address."],
            technical: `isSecureContext=false (${(globalThis as { location?: Location }).location?.protocol ?? "?"})`,
        };
    let which = "This browser";
    if (/Firefox\//.test(ua)) which = "Firefox";
    else if (/Edg\//.test(ua)) which = "This version of Edge";
    else if (/OPR\//.test(ua)) which = "Opera";
    else if (/Chrome\//.test(ua)) which = "This version of Chrome";
    else if (/Safari\//.test(ua)) which = "Safari";
    const fixes =
        platform === "ios"
            ? ["iPhones and iPads can't do this (no browser there can use USB).", "Use a Windows PC, a Mac, a Chromebook or an Android phone with Chrome."]
            : [
                  "Open this page in Google Chrome or Microsoft Edge (both free).",
                  "Works on Windows, Mac, Linux, Chromebooks and Android phones with Chrome. Not on iPhone or iPad.",
              ];
    return {
        title: `${which} can't talk to USB devices`,
        cause: `${which} doesn't support WebUSB, the browser feature this page uses to reach your headset. Firefox and Safari don't have it.`,
        fixes,
        technical: `navigator.usb is missing (${ua})`,
    };
}

/** When the headset isn't in the browser's list, or the person closed the list. */
export function notInListProblem(platform: Platform): Problem {
    const fixes = [
        "Make sure the headset is switched on and awake (press the power button once).",
        "Use a USB cable that carries data. Many charging cables don't: if the headset never shows up, try another cable, ideally the one that came with the headset or a Quest Link cable.",
        "Check that Developer Mode is on (see \"Before you start\"). Without it the headset doesn't show up here.",
        "Unplug the cable and plug it back in, then click Connect again.",
    ];
    if (platform === "windows")
        fixes.push(
            `Still not listed on Windows? Install Meta's \"Oculus ADB Drivers\" (free): download from ${OCULUS_ADB_DRIVER_URL}, unzip, right-click android_winusb.inf and choose Install (on Windows 11: Show more options, then Install). Then unplug and replug the headset.`,
        );
    if (platform === "linux")
        fixes.push("On Linux your user may need permission to use the device: install your distribution's android-udev-rules (or android-sdk-platform-tools-common) package, then replug.");
    return {
        title: "No headset was chosen",
        cause: "The list closed without a headset being picked. If the Quest wasn't in the list, the computer can't see it as a developer device yet.",
        fixes,
        technical: "requestDevice: no device selected",
    };
}

function errName(e: unknown): string {
    if (e && typeof e === "object" && "name" in e) return String((e as { name: unknown }).name);
    return "";
}
function errMessage(e: unknown): string {
    if (e instanceof Error) return e.message;
    return String(e);
}
function causeOf(e: unknown): unknown {
    return e && typeof e === "object" && "cause" in e ? (e as { cause: unknown }).cause : undefined;
}

function busyFixes(platform: Platform): string[] {
    const fixes = [
        "Close SideQuest, Meta Quest Developer Hub, Android Studio, scrcpy or any other program that talks to the headset.",
        "Those programs leave a helper (adb) running in the background even after you close them. The easiest way to stop it: restart the computer, then open only this page.",
        "Close any other tab with this page or another web tool for Android devices.",
    ];
    if (platform === "windows") {
        fixes.splice(2, 0, "Or, without restarting: open Task Manager, find \"adb.exe\" under Details, and choose End task.");
        fixes.push(
            `If nothing else is running and it still fails, Windows may be using the wrong driver for the headset. Install Meta's "Oculus ADB Drivers": download from ${OCULUS_ADB_DRIVER_URL}, unzip, right-click android_winusb.inf and choose Install (Windows 11: Show more options, then Install). Unplug and replug the headset, then click Connect again.`,
        );
    } else if (platform === "mac" || platform === "linux") {
        fixes.splice(2, 0, "Or, without restarting: in a terminal run  adb kill-server  (if you have adb).");
    }
    return fixes;
}

/** Explains an error from connecting, authorising or running a step. */
export function explainError(e: unknown, platform: Platform, during: string): Problem {
    if (e instanceof FriendlyError) return e.problem;
    const name = errName(e);
    const msg = errMessage(e);
    const inner = causeOf(e);
    const technical = [name, msg, inner ? `cause: ${errName(inner)} ${errMessage(inner)}` : ""].filter(Boolean).join(": ");

    if (name === "DeviceBusyError" || /already in used by another program/.test(msg))
        return {
            title: "Another program is using the headset",
            cause: "Only one program at a time can talk to the headset over USB, and something else on this computer already has it.",
            fixes: busyFixes(platform),
            technical,
        };
    if (name === "SecurityError" || /Access denied/i.test(msg)) {
        const fixes =
            platform === "windows"
                ? busyFixes(platform)
                : platform === "linux"
                  ? [
                        "Your user isn't allowed to use this USB device. Install your distribution's android-udev-rules (or android-sdk-platform-tools-common) package, add yourself to the plugdev group if asked, then unplug and replug.",
                        ...busyFixes(platform),
                    ]
                  : busyFixes(platform);
        return {
            title: "The computer didn't let the browser open the headset",
            cause:
                platform === "windows"
                    ? "Windows said \"access denied\". Usually another program has the headset open; sometimes Windows is using a driver the browser can't use."
                    : "The system said \"access denied\". Usually another program has the headset open.",
            fixes,
            technical,
        };
    }
    if (name === "NotFoundError" || /disconnected|The device was disconnected|No device selected/i.test(msg))
        return {
            title: "The headset disconnected",
            cause: `The USB connection dropped ${during}. The cable may have moved, or the headset went to sleep.`,
            fixes: [
                "Check the cable is firmly in at both ends.",
                "Wake the headset (press the power button once) and keep it awake: put it on, or cover the sensor between the lenses.",
                "Click Connect again, then retry.",
            ],
            technical,
        };
    if (name === "NetworkError" || /transfer error|LIBUSB|stall/i.test(msg))
        return {
            title: "The USB connection had an error",
            cause: `The data between the computer and the headset was interrupted ${during}.`,
            fixes: [
                "Unplug the cable and plug it back in.",
                "Try a different USB port, ideally one directly on the computer (not a hub or the front of a desktop case).",
                "Try a different cable.",
                ...busyFixes(platform).slice(0, 1),
            ],
            technical,
        };
    return {
        title: "Something went wrong",
        cause: `Unexpected error ${during}.`,
        fixes: ["Unplug and replug the headset, reload this page and try again.", "If it keeps happening, restart the computer and the headset."],
        technical: technical || "unknown error",
    };
}
