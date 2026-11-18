// Package catalogs (catalog/*.json in the repository), reduced at build time to the build they were
// made on and their package ids. Same rules as tools/q2i-common.sh.

export interface CatalogEntry {
    file: string;
    osBuild: string;
    device: string;
    vrosBuild: string;
    ids: string[];
}

/** Catalogs made on this build. A catalog without a device, or a headset without one, matches any device. */
export function matchingCatalogs(all: readonly CatalogEntry[], osBuild: string, device: string): CatalogEntry[] {
    return all.filter((c) => {
        if (c.osBuild !== osBuild) return false;
        if (c.device && device && c.device !== device) return false;
        return true;
    });
}
