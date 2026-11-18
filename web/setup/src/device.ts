// The USB connection to the headset (WebUSB + the Tango ADB library). Everything that touches the
// device goes through here.

import { Adb, AdbDaemonTransport } from "@yume-chan/adb";
import AdbWebCredentialStore from "@yume-chan/adb-credential-web";
import { AdbDaemonWebUsbDevice, AdbDaemonWebUsbDeviceManager } from "@yume-chan/adb-daemon-webusb";
import { ReadableStream } from "@yume-chan/stream-extra";

/** The key this browser uses. Shown in the headset's list of allowed computers on newer systems. */
const credentialStore = new AdbWebCredentialStore("Q2I Setup");

export function usbManager(): AdbDaemonWebUsbDeviceManager | undefined {
    return AdbDaemonWebUsbDeviceManager.BROWSER;
}

export interface ShellResult {
    exitCode: number;
    /** stdout followed by stderr, without carriage returns. */
    output: string;
}

export class Headset {
    private constructor(
        readonly device: AdbDaemonWebUsbDevice,
        readonly adb: Adb,
    ) {}

    get serial(): string {
        return this.device.serial;
    }

    /** Opens the device and does the ADB handshake. `onWaitingForAllow` fires if the headset takes a
     *  moment to answer, which is when it is showing "Allow USB debugging?". `signal` cancels the wait. */
    static async open(
        device: AdbDaemonWebUsbDevice,
        onWaitingForAllow: () => void,
        signal?: AbortSignal,
    ): Promise<Headset> {
        const connection = await device.connect();
        const timer = setTimeout(onWaitingForAllow, 1500);
        try {
            const auth = AdbDaemonTransport.authenticate({
                serial: device.serial,
                connection,
                credentialStore,
            });
            const transport = await raceAbort(auth, signal, async () => {
                // Releases the device so the next try can claim it again.
                try {
                    await device.raw.close();
                } catch {
                    /* already closed */
                }
            });
            return new Headset(device, new Adb(transport));
        } finally {
            clearTimeout(timer);
        }
    }

    /** Runs one shell command. Uses the shell protocol (real exit code) when the headset has it. */
    async shell(command: string): Promise<ShellResult> {
        const shellProtocol = this.adb.subprocess.shellProtocol;
        if (shellProtocol?.isSupported) {
            const r = await shellProtocol.spawnWaitText([command]);
            return { exitCode: r.exitCode, output: clean(r.stdout + r.stderr) };
        }
        const out = await this.adb.subprocess.noneProtocol.spawnWaitText([command]);
        return { exitCode: 0, output: clean(out) };
    }

    async getProp(name: string): Promise<string> {
        try {
            return (await this.adb.getProp(name)).trim();
        } catch {
            return "";
        }
    }

    /** Copies bytes to a file on the headset. `onProgress` gets the fraction sent (0..1). */
    async push(path: string, data: Uint8Array, onProgress: (fraction: number) => void): Promise<void> {
        const chunk = 64 * 1024;
        let offset = 0;
        const file = new ReadableStream<Uint8Array>({
            pull(controller) {
                if (offset >= data.length) {
                    controller.close();
                    return;
                }
                const end = Math.min(offset + chunk, data.length);
                controller.enqueue(data.subarray(offset, end));
                offset = end;
                onProgress(offset / data.length);
            },
        });
        const sync = await this.adb.sync();
        try {
            await sync.write({ filename: path, file, permission: 0o644 });
        } finally {
            await sync.dispose();
        }
    }

    /** `adb tcpip <port>`. adbd restarts, so this connection ends right after. */
    async tcpip(port: number): Promise<string> {
        return this.adb.tcpip.setPort(port);
    }

    /** `adb usb`: closes the TCP port. adbd restarts, so this connection ends right after. */
    async usbOnly(): Promise<string> {
        return this.adb.tcpip.disable();
    }

    async close(): Promise<void> {
        try {
            await this.adb.close();
        } catch {
            /* already gone */
        }
        try {
            await this.device.raw.close();
        } catch {
            /* already gone */
        }
    }

    get disconnected(): Promise<void> {
        return this.adb.disconnected;
    }
}

/**
 * After adbd restarts (adb tcpip), the headset leaves and comes back on USB as a new device. Finds
 * it again without asking (the browser remembers the permission) and reconnects. Returns null if it
 * doesn't come back within `timeoutMs`.
 */
export async function reopen(serial: string, timeoutMs: number, onWaitingForAllow: () => void): Promise<Headset | null> {
    const manager = usbManager();
    if (!manager) return null;
    const deadline = Date.now() + timeoutMs;
    await delay(2000);
    while (Date.now() < deadline) {
        const devices = await manager.getDevices().catch(() => []);
        const device = devices.find((d) => d.serial === serial) ?? (devices.length === 1 ? devices[0] : undefined);
        if (device) {
            const controller = new AbortController();
            const timer = setTimeout(() => controller.abort(), Math.max(1000, deadline - Date.now()));
            try {
                return await Headset.open(device, onWaitingForAllow, controller.signal);
            } catch {
                // Not ready yet (adbd still starting) or gone again: try once more.
            } finally {
                clearTimeout(timer);
            }
        }
        await delay(1500);
    }
    return null;
}

export class AbortedError extends Error {
    constructor() {
        super("Cancelled");
        this.name = "AbortError";
    }
}

async function raceAbort<T>(p: Promise<T>, signal: AbortSignal | undefined, onAbort: () => Promise<void>): Promise<T> {
    if (!signal) return p;
    if (signal.aborted) {
        await onAbort();
        throw new AbortedError();
    }
    return new Promise<T>((resolve, reject) => {
        const abort = () => {
            void onAbort().finally(() => reject(new AbortedError()));
        };
        signal.addEventListener("abort", abort, { once: true });
        p.then(
            (v) => {
                signal.removeEventListener("abort", abort);
                resolve(v);
            },
            (e) => {
                signal.removeEventListener("abort", abort);
                reject(e);
            },
        );
    });
}

function clean(s: string): string {
    return s.replace(/\r/g, "");
}

export function delay(ms: number): Promise<void> {
    return new Promise((r) => setTimeout(r, ms));
}
