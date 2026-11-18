# Building Q2I

## Requirements

- JDK 17 or newer. Android Studio's bundled JDK works:
  `export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"` (Git Bash) or
  `$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'` (PowerShell).
- Android SDK with platform 36. Its path goes in `local.properties` as `sdk.dir=...`
  (Android Studio writes this file for you).

## Build and test

```
./gradlew :core:test :app:testDebugUnitTest      # unit tests
./gradlew :app:lintDebug                         # lint (should report 0 errors)
./gradlew :app:assembleDebug                     # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease                   # app/build/outputs/apk/release/
```

Release builds are shrunk with R8 (`app/proguard-rules.pro`) and are about 5.5 MB; a debug build is
about 40 MB and starts several times slower. The app needs Android 14 (minSdk 34), which is what the
Quest 2 runs.

Use release builds for everyday use. A debug build is debuggable, so anyone with USB access
to the headset can read Q2I's connection key from it.

## Release signing

Without signing settings, `assembleRelease` builds `app-release-unsigned.apk`, which can't be
installed. With them it builds a signed `app-release.apk`, which `tools/q2i-setup` installs.

Q2I reads four values, from environment variables first and then from `local.properties`:

| Environment variable    | `local.properties` key  | Value                                   |
|-------------------------|-------------------------|-----------------------------------------|
| `Q2I_KEYSTORE`          | `q2i.keystore`          | Path to the keystore (relative paths start at the repository root) |
| `Q2I_KEYSTORE_PASSWORD` | `q2i.keystore.password` | Keystore password                       |
| `Q2I_KEY_ALIAS`         | `q2i.key.alias`         | Key alias                               |
| `Q2I_KEY_PASSWORD`      | `q2i.key.password`      | Key password                            |

If the keystore is set but another value is missing, or the file doesn't exist, the build stops
with a message saying what is missing.

Create a keystore once and keep it (and a backup) outside the repository:

```
keytool -genkeypair -keystore ~/keys/q2i-release.jks -alias q2i -keyalg RSA -keysize 4096 -validity 10000
```

Then, for example in `local.properties`:

```
q2i.keystore=C:/Users/you/keys/q2i-release.jks
q2i.keystore.password=...
q2i.key.alias=q2i
q2i.key.password=...
```

Never commit a keystore or its passwords. `local.properties`, `*.jks` and `*.keystore` are in
`.gitignore`. Every update must be signed with the same key: Android refuses to install an
update signed with a different key (run `tools/q2i-restore -Uninstall` first in that case,
which also removes Q2I's settings).

## Release zip

The PC setup for end users expects this layout (the README tells them to extract the whole zip and
double-click `tools/Q2I-Setup`):

```
Q2I-<version>.zip
  Q2I.apk            the signed release APK (app-release.apk, renamed)
  README.md          a copy of README.md
  catalog/           a copy of catalog/ (the setup checks the headset's build against it)
  tools/             a copy of tools/: Q2I-Setup.cmd/.command, Q2I-Restore.cmd/.command,
                     q2i-*.ps1, q2i-*.sh
```

Make the zip with a tool that keeps Unix file modes (for example `zip -r` on macOS or Linux), so
`Q2I-Setup.command` and `Q2I-Restore.command` stay executable for a double-click on macOS. In git,
the `.command` and `.sh` files must have mode 100755 (`git add --chmod=+x`). `.cmd` files are kept
with CRLF line endings (`.gitattributes`). Don't ship `tools/platform-tools/`: the setup downloads
Google's platform-tools there on the user's computer when adb is missing (it is in `.gitignore`).

Without `-Apk` / `--apk`, the setup installs, in this order: `app/build/outputs/apk/release/app-release.apk`,
then `Q2I*.apk` next to the `tools` folder or inside it (the newest), then the debug build.

The release workflow (`.github/workflows/release.yml`) builds this zip for you; see the next section.

## Publishing a release

Pushing a tag such as `v0.1.0` runs `.github/workflows/release.yml`. It runs the tests, builds the
signed APK, checks its signature, builds `Q2I-<version>.zip` and publishes a GitHub Release with
`Q2I.apk` and the zip. Then it redeploys the web setup page, which serves the new `Q2I.apk`. Without
the signing secrets it stops and publishes nothing.

One time:

1. Create a keystore (see "Release signing" above) and keep it and a backup outside the repository:
   `keytool -genkeypair -keystore q2i-release.jks -alias q2i -keyalg RSA -keysize 4096 -validity 10000`
2. Encode it as base64 on one line:
   `base64 -w0 q2i-release.jks > q2i-release.b64` (Linux, Git Bash), `base64 -i q2i-release.jks -o q2i-release.b64`
   (macOS) or `[Convert]::ToBase64String([IO.File]::ReadAllBytes("q2i-release.jks")) > q2i-release.b64`
   (PowerShell). Delete the `.b64` file once the secret is saved.
3. On GitHub, Settings > Secrets and variables > Actions > New repository secret, add:

   | Secret                  | Value                                   |
   |-------------------------|-----------------------------------------|
   | `Q2I_KEYSTORE_BASE64`   | Contents of `q2i-release.b64`           |
   | `Q2I_KEYSTORE_PASSWORD` | Keystore password                       |
   | `Q2I_KEY_ALIAS`         | Key alias (`q2i` above)                 |
   | `Q2I_KEY_PASSWORD`      | Key password                            |

4. Settings > Pages > Build and deployment > Source: **GitHub Actions**.

Each release:

1. Raise `versionCode` and set `versionName` in `app/build.gradle.kts`, then commit and push. The tag
   must match `versionName` (tag `v0.1.0` for `versionName = "0.1.0"`), or the workflow stops.
2. Tag and push the tag:

   ```
   git tag v0.1.0 && git push origin v0.1.0
   ```

A tag with a hyphen (`v0.2.0-beta1`) makes a pre-release; the web setup page keeps serving the latest
full release. To rerun a release, use Actions > Release > Run workflow with the tag.

## Install on the headset

First time, with the headset on USB: double-click `tools/Q2I-Setup.cmd` (Windows) or
`tools/Q2I-Setup.command` (macOS), or run `tools/q2i-setup.ps1` / `tools/q2i-setup.sh`.
It installs the APK described above, grants Q2I's permissions and switches on the bridge; all
options are listed in the README ("Command line"). `-DryRun` / `--dry-run` prints the commands
without changing the headset. For a quick reinstall of a build: `adb install -r <apk>`.

Checks that need someone wearing the headset (applying profiles, game sessions, the update pause,
restarts) are listed in `docs/device-test-plan.md`. The state files Q2I writes are described in
PLAN.md section 9.
