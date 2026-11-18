// Just enough of the zip format to take Q2I.apk out of the release download (Q2I-<version>.zip),
// so people can pick either file. An APK is itself a zip; it is told apart by its manifest.

export interface ZipEntry {
    name: string;
    method: number;
    compressedSize: number;
    size: number;
    localHeaderOffset: number;
}

function u16(b: Uint8Array, o: number): number {
    return b[o] | (b[o + 1] << 8);
}
function u32(b: Uint8Array, o: number): number {
    return (b[o] | (b[o + 1] << 8) | (b[o + 2] << 16) | (b[o + 3] << 24)) >>> 0;
}

export function isZip(b: Uint8Array): boolean {
    return b.length >= 4 && b[0] === 0x50 && b[1] === 0x4b && b[2] === 0x03 && b[3] === 0x04;
}

/** The entries of a zip file, from its central directory. Empty if it can't be read. */
export function listZip(b: Uint8Array): ZipEntry[] {
    // End of central directory: signature 0x06054b50, within the last 64 KiB + 22 bytes.
    let eocd = -1;
    for (let i = b.length - 22; i >= Math.max(0, b.length - 65557); i--) {
        if (u32(b, i) === 0x06054b50) {
            eocd = i;
            break;
        }
    }
    if (eocd < 0) return [];
    const count = u16(b, eocd + 10);
    let p = u32(b, eocd + 16);
    const entries: ZipEntry[] = [];
    const decoder = new TextDecoder();
    for (let n = 0; n < count && p + 46 <= b.length; n++) {
        if (u32(b, p) !== 0x02014b50) break;
        const nameLen = u16(b, p + 28);
        const extraLen = u16(b, p + 30);
        const commentLen = u16(b, p + 32);
        entries.push({
            method: u16(b, p + 10),
            compressedSize: u32(b, p + 20),
            size: u32(b, p + 24),
            localHeaderOffset: u32(b, p + 42),
            name: decoder.decode(b.subarray(p + 46, p + 46 + nameLen)),
        });
        p += 46 + nameLen + extraLen + commentLen;
    }
    return entries;
}

/** An APK has AndroidManifest.xml at its root. */
export function looksLikeApk(b: Uint8Array): boolean {
    return isZip(b) && listZip(b).some((e) => e.name === "AndroidManifest.xml");
}

/** The Q2I APK inside a release zip: Q2I.apk (or Q2I-<version>.apk), at the root or one folder down. */
export function findApkEntry(entries: readonly ZipEntry[]): ZipEntry | undefined {
    const apks = entries.filter((e) => /(^|\/)q2i[^/]*\.apk$/i.test(e.name) && e.name.split("/").length <= 2);
    return apks.find((e) => /(^|\/)Q2I\.apk$/i.test(e.name)) ?? apks[0];
}

export async function extractEntry(b: Uint8Array, e: ZipEntry): Promise<Uint8Array> {
    const h = e.localHeaderOffset;
    if (u32(b, h) !== 0x04034b50) throw new Error(`bad local header for ${e.name}`);
    const start = h + 30 + u16(b, h + 26) + u16(b, h + 28);
    const data = b.subarray(start, start + e.compressedSize);
    if (e.method === 0) return data.slice();
    if (e.method !== 8) throw new Error(`unsupported compression ${e.method} for ${e.name}`);
    const stream = new Blob([data as BlobPart]).stream().pipeThrough(new DecompressionStream("deflate-raw"));
    const out = new Uint8Array(await new Response(stream).arrayBuffer());
    if (out.length !== e.size) throw new Error(`${e.name}: expected ${e.size} bytes, got ${out.length}`);
    return out;
}

/**
 * Returns the APK to install from a file someone picked: the file itself if it is an APK, or
 * Q2I.apk from inside a release zip. Null if neither.
 */
export async function apkFromFile(b: Uint8Array): Promise<{ apk: Uint8Array; from: "apk" | "zip"; name?: string } | null> {
    if (!isZip(b)) return null;
    const entries = listZip(b);
    if (entries.some((e) => e.name === "AndroidManifest.xml")) return { apk: b, from: "apk" };
    const entry = findApkEntry(entries);
    if (!entry) return null;
    const apk = await extractEntry(b, entry);
    return looksLikeApk(apk) ? { apk, from: "zip", name: entry.name } : null;
}
