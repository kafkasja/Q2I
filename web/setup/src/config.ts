// Where the page gets Q2I from. Tried in order; if none works, the page asks for a local file.
//
// 1. A copy published next to this page (same site). The web-setup workflow puts the latest
//    release's Q2I.apk here when it deploys to GitHub Pages.
// 2. The GitHub release itself. GitHub doesn't allow web pages to download release files directly
//    (no CORS headers), so this only helps if the page is served from somewhere that proxies it;
//    it's kept so the release URL stays in one place.
export const RELEASES_PAGE = "https://github.com/kafkasja/Q2I/releases/latest";
export const APK_SOURCES: readonly string[] = [
    "./Q2I.apk",
    "https://github.com/kafkasja/Q2I/releases/latest/download/Q2I.apk",
];
