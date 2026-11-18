import { readdirSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import type { Plugin } from "vite";
import { defineConfig } from "vitest/config";

const CATALOG_DIR = resolve(dirname(fileURLToPath(import.meta.url)), "../../catalog");
const VIRTUAL_ID = "virtual:q2i-catalogs";

// Only what the setup page needs from each catalog: the build it was made on and its package ids.
// The full files stay out of the bundle.
function catalogIndex(): Plugin {
    return {
        name: "q2i-catalog-index",
        resolveId(id) {
            return id === VIRTUAL_ID ? "\0" + VIRTUAL_ID : undefined;
        },
        load(id) {
            if (id !== "\0" + VIRTUAL_ID) return undefined;
            const entries = [];
            for (const name of readdirSync(CATALOG_DIR).filter((f: string) => f.endsWith(".json")).sort()) {
                const file = join(CATALOG_DIR, name);
                this.addWatchFile(file);
                const d = JSON.parse(readFileSync(file, "utf8"));
                if (!d || typeof d !== "object" || !("packages" in d)) continue;
                entries.push({
                    file: name,
                    osBuild: d.osBuild == null ? "" : String(d.osBuild),
                    device: d.device == null ? "" : String(d.device),
                    vrosBuild: d.vrosBuild == null ? "" : String(d.vrosBuild),
                    ids: (Array.isArray(d.packages) ? d.packages : [])
                        .map((p: { id?: unknown }) => p?.id)
                        .filter((x: unknown) => !!x)
                        .map(String),
                });
            }
            return `export default ${JSON.stringify(entries)};`;
        },
    };
}

export default defineConfig({
    // Relative paths, so the site works from any folder (GitHub Pages serves it under /<repo>/).
    base: "./",
    plugins: [catalogIndex()],
    build: { target: "es2022", outDir: "dist", emptyOutDir: true },
    test: { include: ["test/**/*.test.ts"], environment: "node" },
});
