# ညီ Launcher

A small native Kotlin Android app that wakes KoHtet's Termux agent (ညီ)
and opens its web UI fullscreen — no opening Termux by hand, no keeping
it alive as a floating mini-window.

- Package: `com.kohtet.nyi` · minSdk 26 · targetSdk 35 · Kotlin, Views + WebView (no Compose)
- Two AndroidX dependencies only: `activity-ktx` (Activity Result APIs)
  and `core-ktx` (permission checks, window insets). Everything else is
  the Android platform. Fewer deps = longer life.

## How it works

1. On launch it health-checks `http://127.0.0.1:8080/` (any HTTP response,
   even 401, means the server is alive).
2. If the server is down, it asks Termux to start it via the official
   `RUN_COMMAND` intent, in the background (no Termux window pops up):

   ```
   bash -lc "cd ~/ai-agent && nohup python server.py >/dev/null 2>&1 &"
   ```

   Then it polls once a second for up to 45 seconds.
3. When the server answers, the web UI loads fullscreen in a WebView
   (JavaScript, DOM storage and cookies persist, so the UI login sticks;
   file picker and mic/camera permission bridges are wired).
4. Every failure — Termux missing, permission denied, wake timeout,
   server died mid-use — shows a Burmese explanation with a retry/wake
   button. Never a blank white screen. Returning to the app re-probes
   the server, so a HyperOS kill is caught and offered a re-wake.

Cleartext HTTP is allowed **only** to `127.0.0.1`/`localhost`
(`network_security_config.xml`); everything else must be HTTPS.

## One-time phone setup

1. **Allow external apps in Termux.** In Termux:

   ```bash
   mkdir -p ~/.termux
   echo "allow-external-apps=true" >> ~/.termux/termux.properties
   ```

   Then fully close and reopen Termux once so it picks the setting up.
   Without this line Termux silently ignores the wake intent and the
   launcher will sit on the "ညီ မနိုးသေးပါ" timeout screen.

2. **Battery: Unrestricted for Termux** (Settings → Apps → Termux →
   Battery → Unrestricted), so HyperOS kills the server less often.
   The launcher re-wakes it when it does get killed, but the first tap
   after a kill waits a few seconds for the server to start.

3. **First launch:** Android asks for the "run commands in Termux"
   permission (`com.termux.permission.RUN_COMMAND`). Allow it.
   Mic permission is asked later, only if the web UI requests the mic.

4. First time the UI opens inside the launcher you may need to enter
   the ညီ login token once; the WebView keeps the cookie afterwards.

## Build & release (GitHub Actions)

Builds run in CI; no local Android SDK needed.

1. Create the GitHub repo and push this project.
2. (Recommended before the first install) Add signing secrets so every
   release is signed with the same key and updates install in place:
   - `KEYSTORE_BASE64` — `base64 -w0 release.keystore`
   - `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`
3. Cut a release by pushing a tag:

   ```bash
   git tag v0.1.0
   git push origin v0.1.0
   ```

   The workflow runs `./gradlew test`, then `assembleRelease`, and
   publishes `nyi-launcher.apk` + `version.json`
   (`{"version":"0.1.0","apkUrl":"…/releases/download/v0.1.0/nyi-launcher.apk"}`)
   to a GitHub Release. `workflow_dispatch` does the same using the
   `versionName` from `app/build.gradle.kts`.

   **Never add `actions/upload-artifact`** — Actions artifact storage
   quota is precious; Releases storage is separate.

4. Install `nyi-launcher.apk` from the Release on the phone.

### Signing fallback — read this once

If the keystore secrets are absent, CI still builds and signs with the
**debug key** (the log says so loudly), so the first APK is installable
with zero setup. But Android refuses to update an app when the signing
key changes: when you later add real signing secrets, the first
properly-signed build will require **uninstalling the debug-signed app
once** (WebView login cookie is lost; enter the token again). Setting
the secrets before the first install avoids that entirely.

## Known limits (v0.1)

- HyperOS can still kill Termux in the background. The launcher detects
  a dead server on resume and re-wakes it, but that first tap waits.
  No foreground service in v0.1 (battery), by design.
- The UI runs in Android WebView, not Chrome. Keyboard/composer
  behaviour can differ slightly; verify on the phone.
- The wake command assumes the agent lives at `~/ai-agent` in Termux
  and starts with `python server.py` on port 8080.
- Icon is a placeholder (navy + white/amber spark vector). Final icon
  to be chosen from samples.
- No in-app updater yet; `version.json` is published so one can be
  added the same way as the POS/koncar apps.

## Layout

```
app/src/main/java/com/kohtet/nyi/
  MainActivity.kt   Android glue: probe → wake → poll → WebView, errors
  LaunchFlow.kt     Pure decision logic + server/wake constants (tested)
  ServerHealth.kt   HTTP liveness probe
app/src/test/       JVM unit tests for LaunchFlow (run in CI)
.github/workflows/  test → assembleRelease → GitHub Release (no artifacts)
```
