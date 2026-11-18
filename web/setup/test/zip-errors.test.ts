import { deflateRawSync } from "node:zlib";
import { describe, expect, it } from "vitest";
import { apkFromFile, findApkEntry, isZip, listZip, looksLikeApk } from "../src/lib/zip";
import { AdbDaemonWebUsbDevice } from "@yume-chan/adb-daemon-webusb";
const DeviceBusyError = AdbDaemonWebUsbDevice.DeviceBusyError;
import { browserProblem, detectPlatform, explainError, notInListProblem, OCULUS_ADB_DRIVER_URL } from "../src/lib/errors";

// A tiny zip writer for the tests (stored or deflated entries).
function makeZip(entries: { name: string; data: Uint8Array; deflate?: boolean }[]): Uint8Array {
    const enc = new TextEncoder();
    const parts: Uint8Array[] = [];
    const central: Uint8Array[] = [];
    let offset = 0;
    for (const e of entries) {
        const name = enc.encode(e.name);
        const body = e.deflate ? new Uint8Array(deflateRawSync(e.data)) : e.data;
        const lh = new DataView(new ArrayBuffer(30));
        lh.setUint32(0, 0x04034b50, true);
        lh.setUint16(8, e.deflate ? 8 : 0, true);
        lh.setUint32(18, body.length, true);
        lh.setUint32(22, e.data.length, true);
        lh.setUint16(26, name.length, true);
        parts.push(new Uint8Array(lh.buffer), name, body);
        const ch = new DataView(new ArrayBuffer(46));
        ch.setUint32(0, 0x02014b50, true);
        ch.setUint16(10, e.deflate ? 8 : 0, true);
        ch.setUint32(20, body.length, true);
        ch.setUint32(24, e.data.length, true);
        ch.setUint16(28, name.length, true);
        ch.setUint32(42, offset, true);
        central.push(new Uint8Array(ch.buffer), name);
        offset += 30 + name.length + body.length;
    }
    const cdSize = central.reduce((n, p) => n + p.length, 0);
    const end = new DataView(new ArrayBuffer(22));
    end.setUint32(0, 0x06054b50, true);
    end.setUint16(8, entries.length, true);
    end.setUint16(10, entries.length, true);
    end.setUint32(12, cdSize, true);
    end.setUint32(16, offset, true);
    const all = [...parts, ...central, new Uint8Array(end.buffer)];
    const out = new Uint8Array(all.reduce((n, p) => n + p.length, 0));
    let o = 0;
    for (const p of all) {
        out.set(p, o);
        o += p.length;
    }
    return out;
}

const apk = makeZip([
    { name: "AndroidManifest.xml", data: new Uint8Array([1, 2, 3]) },
    { name: "classes.dex", data: new Uint8Array(1000).fill(7), deflate: true },
]);

describe("zip", () => {
    it("recognises an APK", () => {
        expect(isZip(apk)).toBe(true);
        expect(looksLikeApk(apk)).toBe(true);
        expect(listZip(apk).map((e) => e.name)).toEqual(["AndroidManifest.xml", "classes.dex"]);
    });
    it("an APK file is used as it is", async () => {
        const r = await apkFromFile(apk);
        expect(r?.from).toBe("apk");
        expect(r?.apk).toBe(apk);
    });
    it("takes Q2I.apk out of the release zip (deflated)", async () => {
        const release = makeZip([
            { name: "Q2I-1.0/tools/q2i-setup.sh", data: new TextEncoder().encode("#!/bin/sh"), deflate: true },
            { name: "Q2I-1.0/Q2I.apk", data: apk, deflate: true },
        ]);
        expect(looksLikeApk(release)).toBe(false);
        const r = await apkFromFile(release);
        expect(r?.from).toBe("zip");
        expect(r?.name).toBe("Q2I-1.0/Q2I.apk");
        expect(Array.from(r!.apk)).toEqual(Array.from(apk));
    });
    it("prefers Q2I.apk and ignores APKs deep in folders", () => {
        const e = (name: string) => ({ name, method: 0, compressedSize: 0, size: 0, localHeaderOffset: 0 });
        expect(findApkEntry([e("Q2I-1.2.apk"), e("Q2I.apk")])?.name).toBe("Q2I.apk");
        expect(findApkEntry([e("a/b/Q2I.apk")])).toBeUndefined();
        expect(findApkEntry([e("other.apk")])).toBeUndefined();
    });
    it("rejects things that aren't Q2I", async () => {
        expect(await apkFromFile(new TextEncoder().encode("<!doctype html>"))).toBeNull();
        expect(await apkFromFile(makeZip([{ name: "readme.txt", data: new Uint8Array([1]) }]))).toBeNull();
    });
});

describe("errors", () => {
    it("platforms", () => {
        expect(detectPlatform("Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/140")).toBe("windows");
        expect(detectPlatform("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Safari/605")).toBe("mac");
        expect(detectPlatform("Mozilla/5.0 (Linux; Android 14) Chrome/140 Mobile")).toBe("android");
        expect(detectPlatform("Mozilla/5.0 (iPhone; CPU iPhone OS 18_0) CriOS/140")).toBe("ios");
        expect(detectPlatform("Mozilla/5.0 (X11; CrOS x86_64 1) Chrome/140")).toBe("chromeos");
    });
    it("unsupported browsers get named, with Chrome/Edge as the fix", () => {
        const ff = browserProblem({ hasWebUsb: false, secure: true, userAgent: "Mozilla/5.0 (Windows NT 10.0) Gecko/20100101 Firefox/140.0" });
        expect(ff?.title).toMatch(/Firefox/);
        expect(ff?.fixes[0]).toMatch(/Chrome or Microsoft Edge/);
        const ios = browserProblem({ hasWebUsb: false, secure: true, userAgent: "Mozilla/5.0 (iPhone) Safari/605" });
        expect(ios?.fixes[0]).toMatch(/iPhones and iPads/);
        expect(browserProblem({ hasWebUsb: true, secure: true, userAgent: "Chrome/140" })).toBeNull();
        expect(browserProblem({ hasWebUsb: true, secure: false, userAgent: "Chrome/140" })?.title).toMatch(/https/);
    });
    it("device busy names the usual programs and, on Windows, the driver", () => {
        const p = explainError(new DeviceBusyError(new Error("Unable to claim interface.")), "windows", "while connecting");
        expect(p.title).toMatch(/Another program/);
        expect(p.fixes.join(" ")).toMatch(/SideQuest/);
        expect(p.fixes.join(" ")).toMatch(/restart the computer/);
        expect(p.fixes.join(" ")).toContain(OCULUS_ADB_DRIVER_URL);
        expect(p.technical).toMatch(/Unable to claim interface/);
        const mac = explainError(new DeviceBusyError(), "mac", "while connecting");
        expect(mac.fixes.join(" ")).not.toContain(OCULUS_ADB_DRIVER_URL);
    });
    it("access denied", () => {
        const e = new DOMException("Access denied.", "SecurityError");
        expect(explainError(e, "windows", "x").title).toMatch(/didn't let the browser/);
        expect(explainError(e, "linux", "x").fixes[0]).toMatch(/udev/);
    });
    it("disconnects and transfer errors", () => {
        expect(explainError(new DOMException("The device was disconnected.", "NotFoundError"), "mac", "during setup").title).toMatch(/disconnected/);
        expect(explainError(new DOMException("A transfer error has occurred.", "NetworkError"), "mac", "during setup").title).toMatch(/USB connection had an error/);
    });
    it("headset not in the list mentions data cable, developer mode and (Windows) the driver", () => {
        const w = notInListProblem("windows").fixes.join(" ");
        expect(w).toMatch(/carries data/);
        expect(w).toMatch(/Developer Mode/);
        expect(w).toContain(OCULUS_ADB_DRIVER_URL);
        expect(notInListProblem("mac").fixes.join(" ")).not.toContain(OCULUS_ADB_DRIVER_URL);
    });
});
