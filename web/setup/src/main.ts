import "./style.css";
import { APK_SOURCES, RELEASES_PAGE } from "./config";
import { AbortedError, Headset, usbManager } from "./device";
import {
    closePort,
    enableBridge,
    grantPermissions,
    healthCheck,
    identify,
    install,
    previewUndo,
    reportBuild,
    runUndo,
    type Reporter,
    type UndoPreview,
} from "./flows";
import { BRIDGE_PORT, GRANTS } from "./lib/commands";
import {
    FriendlyError,
    browserProblem,
    detectPlatform,
    explainError,
    notInListProblem,
    type Problem,
} from "./lib/errors";
import { describeAction } from "./lib/restore";
import { apkFromFile } from "./lib/zip";

const $ = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T;
const platform = detectPlatform(navigator.userAgent);

let headset: Headset | null = null;
let busy = false;
let step = 1;
let connectAbort: AbortController | null = null;
let undoPreview: UndoPreview | null = null;

// ---------------------------------------------------------------- small DOM helpers

function el<K extends keyof HTMLElementTagNameMap>(tag: K, cls?: string, text?: string): HTMLElementTagNameMap[K] {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
}

function log(line: string): void {
    const pre = $("log");
    const t = new Date().toLocaleTimeString();
    pre.textContent += `[${t}] ${line}\n`;
}

function setStep(n: number): void {
    step = n;
    document.querySelectorAll<HTMLElement>("#progress li").forEach((li) => {
        const s = Number(li.dataset.step);
        li.classList.toggle("done", s < n);
        li.classList.toggle("current", s === n);
        if (s === n) li.setAttribute("aria-current", "step");
        else li.removeAttribute("aria-current");
    });
    document.querySelectorAll<HTMLElement>("section.step").forEach((c) => {
        const s = Number(c.dataset.step);
        c.classList.toggle("done", s < n);
        c.classList.toggle("current", s === n);
        c.classList.toggle("upcoming", s > n);
    });
}

function scrollToStep(n: number): void {
    const card = $(`step${n}`);
    card.scrollIntoView({ behavior: matchMedia("(prefers-reduced-motion: reduce)").matches ? "auto" : "smooth", block: "start" });
}

function setBusy(b: boolean): void {
    busy = b;
    for (const id of ["connect", "fix", "undo-preview", "undo-run", "close-port", "plugged"]) {
        const btn = $(id) as HTMLButtonElement;
        if (btn) btn.disabled = b;
    }
    ($("setup") as HTMLButtonElement).disabled = b || !headset;
    document.body.classList.toggle("busy", b);
    if (!b) updateUndoButton();
}

function renderProblem(p: Problem, anchor: HTMLElement): HTMLElement {
    const box = el("div", "problem");
    box.setAttribute("role", "alert");
    box.append(el("h3", undefined, p.title));
    box.append(el("p", "cause", p.cause));
    if (p.fixes.length) {
        box.append(el("p", "fix-head", p.fixes.length === 1 ? "What to do:" : "Try these, in order:"));
        const ol = el("ol");
        for (const f of p.fixes) ol.append(linkify(f));
        box.append(ol);
    }
    const d = el("details", "tech");
    d.append(el("summary", undefined, "Technical details"));
    d.append(el("code", undefined, p.technical));
    box.append(d);
    clearProblem();
    box.id = "problem-box";
    anchor.append(box);
    box.scrollIntoView({ behavior: "smooth", block: "nearest" });
    log(`PROBLEM: ${p.title} | ${p.technical}`);
    return box;
}

/** A list item with any https:// address turned into a link. */
function linkify(text: string): HTMLLIElement {
    const li = el("li");
    const parts = text.split(/(https:\/\/[^\s)]+[^\s).,])/);
    for (const part of parts) {
        if (/^https:\/\//.test(part)) {
            const a = el("a", undefined, part);
            a.href = part;
            a.target = "_blank";
            a.rel = "noopener";
            li.append(a);
        } else li.append(part);
    }
    return li;
}

function clearProblem(): void {
    document.getElementById("problem-box")?.remove();
}

// ---------------------------------------------------------------- reporters

/** Lines under a heading in a task list, each with an icon and an optional "details" line. */
function lineReporter(list: HTMLElement, bar?: HTMLElement): Reporter {
    const line = (kind: "ok" | "warn" | "fail" | "info", text: string, detail?: string) => {
        const li = el("li", `line ${kind}`);
        li.append(el("span", "icon"));
        const body = el("span", "text", text);
        if (detail) body.append(el("span", "detail", detail));
        li.append(body);
        list.append(li);
        log(`${kind.toUpperCase()}: ${text}${detail ? ` (${detail})` : ""}`);
    };
    return {
        ok: (t, d) => line("ok", t, d),
        warn: (t, d) => line("warn", t, d),
        fail: (t, d) => line("fail", t, d),
        info: (t, d) => line("info", t, d),
        command: (c) => log(`$ ${c}`),
        progress: (f) => {
            if (!bar) return;
            bar.hidden = f === null;
            (bar.firstElementChild as HTMLElement).style.width = `${Math.round((f ?? 0) * 100)}%`;
        },
    };
}

interface Task {
    li: HTMLLIElement;
    lines: HTMLUListElement;
    reporter: Reporter;
}

function addTask(list: HTMLElement, title: string, bar?: HTMLElement): Task {
    const li = el("li", "task running");
    li.append(el("span", "task-icon"));
    const body = el("div", "task-body");
    body.append(el("span", "task-title", title));
    const lines = el("ul", "lines");
    body.append(lines);
    li.append(body);
    list.append(li);
    log(`== ${title}`);
    return { li, lines, reporter: lineReporter(lines, bar) };
}

function finishTask(t: Task, state: "ok" | "warn" | "fail"): void {
    t.li.classList.remove("running");
    t.li.classList.add(state);
}

// ---------------------------------------------------------------- connection

async function ensureConnected(statusBox: HTMLElement): Promise<Headset> {
    if (headset) return headset;
    const manager = usbManager();
    if (!manager) throw new FriendlyError(browserProblem({ hasWebUsb: false, secure: isSecureContext, userAgent: navigator.userAgent })!);
    statusBox.replaceChildren(statusLine("info", "Pick your headset in the list at the top of the browser…"));
    const device = await manager.requestDevice();
    if (!device) throw new FriendlyError(notInListProblem(platform));
    log(`Picked USB device ${device.name} (serial ${device.serial})`);

    connectAbort = new AbortController();
    $("cancel-connect").hidden = false;
    statusBox.replaceChildren(statusLine("info", "Connecting…"));
    let waitingTimer: number | undefined;
    try {
        const h = await Headset.open(
            device,
            () => {
                statusBox.replaceChildren(
                    statusLine(
                        "wait",
                        "Now put on your headset. Tick \"Always allow from this computer\", then press Allow.",
                        "This page continues by itself as soon as you press Allow.",
                    ),
                );
                waitingTimer = window.setTimeout(() => {
                    statusBox.append(
                        statusLine(
                            "warn",
                            "Still waiting for Allow.",
                            "If you pressed Deny, or no box appeared: click Cancel, unplug the cable, plug it back in and click Connect again. If no box ever appears, Developer Mode may be off.",
                        ),
                    );
                }, 60000);
            },
            connectAbort.signal,
        );
        headset = h;
        log(`Connected to ${h.serial}`);
        void h.disconnected.then(() => {
            if (headset === h) {
                headset = null;
                log("Headset disconnected");
                updateConnectedUi();
            }
        });
        const info = await identify(h);
        statusBox.replaceChildren();
        reportBuild(info, lineReporter(statusBox));
        updateConnectedUi();
        return h;
    } catch (e) {
        statusBox.replaceChildren();
        throw e;
    } finally {
        clearTimeout(waitingTimer);
        $("cancel-connect").hidden = true;
        connectAbort = null;
    }
}

function statusLine(kind: "ok" | "info" | "warn" | "wait", text: string, detail?: string): HTMLElement {
    const div = el("div", `line ${kind}`);
    div.append(el("span", "icon"));
    const body = el("span", "text", text);
    if (detail) body.append(el("span", "detail", detail));
    div.append(body);
    return div;
}

function updateConnectedUi(): void {
    ($("setup") as HTMLButtonElement).disabled = busy || !headset;
    $("connect").textContent = headset ? "Connected" : "Connect";
    $("connect").classList.toggle("connected", !!headset);
    if (!headset && step === 3 && !busy) {
        // Lost the headset before setup: go back to Connect.
        const s = $("connect-status");
        s.replaceChildren(statusLine("warn", "The headset disconnected. Click Connect again."));
        setStep(2);
    }
}

async function handle(e: unknown, anchor: HTMLElement, during: string): Promise<void> {
    if (e instanceof AbortedError || (e instanceof Error && e.name === "AbortError")) {
        log("Cancelled");
        return;
    }
    console.error(e);
    renderProblem(explainError(e, platform, during), anchor);
    if (headset && !(e instanceof FriendlyError)) {
        // A failed connection may be half-open; start clean next time.
        const h = headset;
        headset = null;
        await h.close();
    }
    updateConnectedUi();
}

// ---------------------------------------------------------------- the APK

async function getApk(r: Reporter, bar: HTMLElement): Promise<Uint8Array> {
    const choice = (document.querySelector<HTMLInputElement>('input[name="apk"]:checked')?.value ?? "download");
    if (choice === "file") {
        const f = ($("apk-file") as HTMLInputElement).files?.[0];
        if (!f)
            throw new FriendlyError({
                title: "No file chosen",
                cause: "You picked \"A Q2I file on this computer\" but haven't chosen the file.",
                fixes: ["Click that option again to choose the file, or switch back to \"The latest version\"."],
                technical: "no file selected",
            });
        const picked = await apkFromFile(new Uint8Array(await f.arrayBuffer())).catch(() => null);
        if (!picked)
            throw new FriendlyError({
                title: "That file isn't Q2I",
                cause: `"${f.name}" is neither an Android app (APK) nor the Q2I download (a zip with Q2I.apk inside). It may be damaged or only partly downloaded.`,
                fixes: [`Download Q2I again from ${RELEASES_PAGE} and choose that file.`],
                technical: `${f.name}: ${f.size} bytes, not an APK or a zip containing Q2I*.apk`,
            });
        r.ok(
            picked.from === "zip"
                ? `Using ${picked.name} from ${f.name} (${(picked.apk.length / 1048576).toFixed(1)} MB)`
                : `Using ${f.name} (${(f.size / 1048576).toFixed(1)} MB) from this computer`,
        );
        return picked.apk;
    }
    const reasons: string[] = [];
    for (const url of APK_SOURCES) {
        try {
            log(`Downloading ${url}`);
            const res = await fetch(url, { cache: "no-store" });
            if (!res.ok) {
                reasons.push(`${url}: HTTP ${res.status}`);
                continue;
            }
            const data = await readWithProgress(res, (f) => {
                bar.hidden = false;
                (bar.firstElementChild as HTMLElement).style.width = `${Math.round(f * 100)}%`;
            });
            bar.hidden = true;
            const picked = await apkFromFile(data).catch(() => null);
            if (!picked) {
                reasons.push(`${url}: not an APK (${data.length} bytes)`);
                continue;
            }
            r.ok(`Downloaded Q2I (${(picked.apk.length / 1048576).toFixed(1)} MB)`, url);
            return picked.apk;
        } catch (e) {
            reasons.push(`${url}: ${e instanceof Error ? e.message : String(e)}`);
        }
    }
    bar.hidden = true;
    selectFileOption();
    throw new FriendlyError({
        title: "Couldn't download Q2I",
        cause: "This page couldn't fetch the Q2I app. Either this copy of the page has no Q2I.apk next to it, or the internet connection failed. (GitHub doesn't let web pages download release files directly.)",
        fixes: [
            `Download Q2I yourself from ${RELEASES_PAGE} (Q2I.apk, or the Q2I zip: either works)`,
            "Choose \"A Q2I file on this computer\" above, pick the file you downloaded (Q2I.apk or the Q2I zip), then click Set up Q2I again.",
        ],
        technical: reasons.join(" | "),
    });
}

async function readWithProgress(res: Response, onProgress: (f: number) => void): Promise<Uint8Array> {
    const total = Number(res.headers.get("content-length")) || 0;
    if (!res.body || !total) return new Uint8Array(await res.arrayBuffer());
    const reader = res.body.getReader();
    const out = new Uint8Array(total);
    let got = 0;
    const chunks: Uint8Array[] = [];
    for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        if (got + value.length <= total) out.set(value, got);
        else chunks.push(value);
        got += value.length;
        onProgress(Math.min(got / total, 1));
    }
    if (got === total) return out;
    // Content-Length was off (compressed transfer): join what we got.
    const all = new Uint8Array(got);
    all.set(out.subarray(0, Math.min(got, total)), 0);
    let o = Math.min(got, total);
    for (const c of chunks) {
        all.set(c, o);
        o += c.length;
    }
    return all.subarray(0, got);
}

function selectFileOption(): void {
    const radio = document.querySelector<HTMLInputElement>('input[name="apk"][value="file"]');
    if (radio) radio.checked = true;
}

// ---------------------------------------------------------------- actions

async function onConnect(): Promise<void> {
    if (busy) return;
    clearProblem();
    if (headset) {
        setStep(3);
        scrollToStep(3);
        return;
    }
    setBusy(true);
    try {
        await ensureConnected($("connect-status"));
        setStep(3);
        scrollToStep(3);
    } catch (e) {
        await handle(e, $("step2").querySelector(".card-body")!, "while connecting");
    } finally {
        setBusy(false);
    }
}

async function onSetup(): Promise<void> {
    if (busy || !headset) return;
    clearProblem();
    setBusy(true);
    const list = $("tasks");
    const bar = $("setup-bar");
    list.replaceChildren();
    let task: Task | null = null;
    let warnings = 0;
    const countWarn = (r: Reporter): Reporter => ({ ...r, warn: (t, d) => (warnings++, r.warn(t, d)) });
    try {
        const h: Headset = headset;

        task = addTask(list, "Check the headset", bar);
        reportBuild(await identify(h), countWarn(task.reporter));
        finishTask(task, "ok");

        task = addTask(list, "Get Q2I", bar);
        const apk = await getApk(task.reporter, bar);
        finishTask(task, "ok");

        task = addTask(list, "Install Q2I on the headset", bar);
        task.reporter.info("Copying the app to the headset…");
        await install(h, apk, task.reporter);
        finishTask(task, "ok");

        task = addTask(list, "Give Q2I its permissions", bar);
        const before = warnings;
        await grantPermissions(h, countWarn(task.reporter));
        finishTask(task, warnings > before ? "warn" : "ok");

        task = addTask(list, "Check everything", bar);
        const problems = await healthCheck(h, countWarn(task.reporter));
        finishTask(task, problems ? "fail" : "ok");

        task = addTask(list, "Switch on Q2I's wireless connection", bar);
        const bridge = await enableBridge(h, countWarn(task.reporter), () =>
            task?.reporter.info("The headset may ask \"Allow USB debugging?\" again: put it on, tick Always allow and press Allow."),
        );
        headset = bridge.headset;
        if (bridge.headset) {
            const again = bridge.headset;
            void again.disconnected.then(() => {
                if (headset === again) headset = null;
                updateConnectedUi();
            });
        }
        finishTask(task, bridge.confirmed === false ? "fail" : "ok");
        task = null;

        const summary = $("done-summary");
        if (problems > 0 || bridge.confirmed === false) {
            summary.className = "done-summary warn";
            summary.textContent = `Q2I is installed, but ${problems + (bridge.confirmed === false ? 1 : 0)} thing(s) didn't work (marked in red above). Click Set up Q2I again; if it keeps failing, see the red lines for what's missing.`;
        } else if (warnings > 0) {
            summary.className = "done-summary ok";
            summary.textContent = `Q2I is installed and ready. ${warnings} optional thing(s) didn't work (marked in yellow above); Q2I works without them.`;
        } else {
            summary.className = "done-summary ok";
            summary.textContent = "Q2I is installed and ready.";
        }
        setStep(4);
        scrollToStep(4);
    } catch (e) {
        if (task) finishTask(task, "fail");
        $("setup-bar").hidden = true;
        await handle(e, $("step3").querySelector(".card-body")!, "during setup");
    } finally {
        setBusy(false);
        updateConnectedUi();
    }
}

async function runTool(
    anchorId: string,
    title: string,
    during: string,
    fn: (h: Headset, r: Reporter) => Promise<void>,
): Promise<void> {
    if (busy) return;
    clearProblem();
    setBusy(true);
    const anchor = $(anchorId);
    let out = anchor.querySelector<HTMLElement>(".tool-out");
    if (!out) {
        out = el("ol", "tasks tool-out");
        anchor.querySelector("button")!.after(out);
    }
    out.replaceChildren();
    const status = el("div", "status");
    out.append(status);
    let task: Task | null = null;
    try {
        const h = await ensureConnected(status);
        task = addTask(out, title);
        await fn(h, task.reporter);
        finishTask(task, "ok");
    } catch (e) {
        if (task) finishTask(task, "fail");
        await handle(e, anchor, during);
    } finally {
        setBusy(false);
    }
}

function onFix(): Promise<void> {
    return runTool("fix-tool", "Switch the wireless connection back on", "while fixing the connection", async (h, r) => {
        await identify(h);
        const res = await enableBridge(h, r, () =>
            r.info("The headset may ask \"Allow USB debugging?\" again: put it on, tick Always allow and press Allow."),
        );
        headset = res.headset;
        if (res.confirmed === false) throw new FriendlyError({
            title: "The wireless connection didn't switch on",
            cause: `The headset accepted the request, but afterwards it isn't listening on port ${BRIDGE_PORT}.`,
            fixes: ["Restart the headset, plug in again and click Fix connection."],
            technical: "service.adb.tcp.port is not 5555 after adb tcpip",
        });
        r.info("Open Q2I in the headset: it reconnects by itself within a few seconds.");
    });
}

function onClosePort(): Promise<void> {
    return runTool("close-tool", "Close the network port", "while closing the port", async (h, r) => {
        await identify(h);
        await closePort(h, r);
        headset = null;
        updateConnectedUi();
    });
}

function onUndoPreview(): Promise<void> {
    $("undo-panel").hidden = true;
    undoPreview = null;
    return runTool("undo-tool", "Read Q2I's records and the headset's current state", "while reading what to undo", async (h, r) => {
        await identify(h);
        const p = await previewUndo(h, r);
        undoPreview = p;
        renderUndoPreview(p);
    });
}

function renderUndoPreview(p: UndoPreview): void {
    const plan = p.plan;
    const summary = $("undo-summary");
    summary.replaceChildren();
    if (plan.error) {
        summary.append(statusLine("warn", plan.error, "No records from Q2I and no app list to go on: there is nothing this page can safely undo."));
    } else {
        const basis =
            plan.mode === "snapshot"
                ? `Based on the snapshot Q2I took before its first change${plan.takenAt ? ` (${plan.takenAt})` : ""}.`
                : plan.mode === "applied"
                  ? "Based on Q2I's list of the changes it made (no snapshot was found)."
                  : "No records from Q2I were found, so this switches back on the disabled apps from Q2I's app list.";
        summary.append(
            statusLine(
                plan.actions.length ? "info" : "ok",
                plan.actions.length ? `${plan.actions.length} change(s) to undo` : "Nothing to undo: the headset is already as it was.",
                basis,
            ),
        );
    }
    for (const w of plan.warnings) summary.append(statusLine("warn", w));

    const list = $("undo-list");
    list.replaceChildren();
    for (const a of plan.actions) {
        const li = el("li");
        li.append(el("span", "plan-what", describeAction(a)));
        li.append(el("span", "plan-pkg", a.pkg));
        li.append(el("code", "plan-cmd", a.command));
        list.append(li);
    }
    const notes = $("undo-notes");
    notes.replaceChildren();
    for (const n of plan.notes) notes.append(statusLine("info", n));

    const uninstall = $("undo-uninstall") as HTMLInputElement;
    uninstall.disabled = !p.installed;
    uninstall.checked = false;
    uninstall.parentElement!.classList.toggle("muted", !p.installed);
    const admin = $("undo-admin");
    admin.hidden = !p.deviceAdmin;
    admin.textContent = p.deviceAdmin
        ? "Q2I is a device administrator on this headset, so removing it would fail. Turn off update control in Q2I first."
        : "";
    ($("undo-save") as HTMLButtonElement).hidden = p.found.length === 0;
    updateUndoButton();
    $("undo-panel").hidden = false;
}

function updateUndoButton(): void {
    const p = undoPreview;
    const uninstall = ($("undo-uninstall") as HTMLInputElement).checked;
    const n = (p?.plan.actions.length ?? 0) + (uninstall ? 1 : 0);
    const btn = $("undo-run") as HTMLButtonElement;
    btn.disabled = busy || !p || n === 0;
    btn.textContent = uninstall
        ? p?.plan.actions.length
            ? `Undo ${p.plan.actions.length} change(s) and remove Q2I`
            : "Remove Q2I"
        : `Undo ${p?.plan.actions.length ?? 0} change(s)`;
}

async function onUndoRun(): Promise<void> {
    const p = undoPreview;
    if (!p || busy) return;
    const uninstall = ($("undo-uninstall") as HTMLInputElement).checked;
    const what = uninstall ? "undo these changes and remove Q2I" : "undo these changes";
    if (!confirm(`Really ${what}? The headset doesn't restart.`)) return;
    await runTool("undo-tool", uninstall ? "Undo Q2I's changes and remove Q2I" : "Undo Q2I's changes", "while undoing", async (h, r) => {
        const failed = await runUndo(h, p, uninstall, r);
        undoPreview = null;
        $("undo-panel").hidden = true;
        if (failed > 0)
            throw new FriendlyError({
                title: `${failed} change(s) could not be undone`,
                cause: "The headset refused some of the commands (marked in red above).",
                fixes: ["Click \"Show what would be undone\" again to see what is left, and run it once more.", "If the same ones keep failing, restart the headset and try again."],
                technical: `${failed} failed command(s); see the technical log`,
            });
        r.ok(uninstall ? "Done. Q2I's changes are undone and Q2I is removed." : "Done. Q2I's changes are undone. No restart needed.");
    });
}

function onUndoSave(): void {
    const p = undoPreview;
    if (!p) return;
    const bundle = { savedAt: new Date().toISOString(), note: "Q2I's records, as read from the headset", files: p.copies };
    const blob = new Blob([JSON.stringify(bundle, null, 2)], { type: "application/json" });
    const a = el("a");
    a.href = URL.createObjectURL(blob);
    a.download = `q2i-records-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, "-")}.json`;
    document.body.append(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 10000);
}

// ---------------------------------------------------------------- start

function init(): void {
    const grantList = $("grant-list");
    for (const g of GRANTS) {
        const li = el("li");
        li.append(el("strong", undefined, g.name));
        li.append(` (${g.technical})${g.required ? ", required" : ""}: `);
        li.append(el("code", undefined, g.command));
        grantList.append(li);
    }

    // Wrap each tool so its output and problems appear next to it.
    const tools = document.querySelectorAll<HTMLElement>("#tools .tool");
    ["fix-tool", "undo-tool", "close-tool"].forEach((id, i) => tools[i] && (tools[i].id = id));

    const problem = browserProblem({ hasWebUsb: !!usbManager(), secure: isSecureContext, userAgent: navigator.userAgent });
    if (problem) {
        const box = $("browser-problem");
        box.hidden = false;
        box.className = "card blocked";
        renderProblem(problem, box);
        box.querySelector(".problem")!.id = "browser-problem-box";
        for (const id of ["connect", "fix", "undo-preview", "close-port", "setup", "plugged"])
            ($(id) as HTMLButtonElement).disabled = true;
        busy = true;
    }

    $("plugged").addEventListener("click", () => {
        setStep(2);
        scrollToStep(2);
    });
    $("connect").addEventListener("click", () => void onConnect());
    $("cancel-connect").addEventListener("click", () => connectAbort?.abort());
    $("setup").addEventListener("click", () => void onSetup());
    $("fix").addEventListener("click", () => void onFix());
    $("close-port").addEventListener("click", () => void onClosePort());
    $("undo-preview").addEventListener("click", () => void onUndoPreview());
    $("undo-run").addEventListener("click", () => void onUndoRun());
    $("undo-save").addEventListener("click", onUndoSave);
    $("undo-uninstall").addEventListener("change", updateUndoButton);
    $("copy-log").addEventListener("click", () => void navigator.clipboard?.writeText($("log").textContent ?? ""));

    const file = $("apk-file") as HTMLInputElement;
    document.querySelectorAll<HTMLInputElement>('input[name="apk"]').forEach((r) =>
        r.addEventListener("click", () => {
            if (r.value === "file") file.click();
        }),
    );
    file.addEventListener("change", () => {
        const f = file.files?.[0];
        const label = $("apk-file-name");
        label.hidden = !f;
        label.textContent = f ? `Chosen: ${f.name} (${(f.size / 1048576).toFixed(1)} MB)` : "";
        if (f) selectFileOption();
    });

    // The browser forgets nothing between visits except its key; a plugged-in, already-allowed
    // headset still needs Connect (WebUSB needs a click).
    setStep(1);
    log(`Page loaded. ${navigator.userAgent}`);
}

init();
