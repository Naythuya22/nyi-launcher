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

   Then it polls once a second for up to 180 seconds.
3. When the server answers, the web UI loads fullscreen in a WebView
   (JavaScript, DOM storage and cookies persist, so the UI login sticks;
   file picker and mic/camera permission bridges are wired).
4. Every failure — Termux missing, permission denied, wake timeout,
   server died mid-use — shows a Burmese explanation with a retry/wake
   button. Never a blank white screen. Returning to the app re-probes
   the server, so a HyperOS kill is caught and offered a re-wake.

Cleartext HTTP is allowed **only** to `127.0.0.1`/`localhost`
(`network_security_config.xml`); everything else must be HTTPS.

## Voice routine alarm (v0.2, freshness/wake fixes v0.3)

ညီ wakes/reminds by voice (wake 06:30, breakfast 07:30, lunch 12:00,
dinner 18:30, bedtime 22:30 by default; the owner edits times by
chatting with ညီ). HyperOS suspends Termux with the screen off
(device-proven: wake-lock and notifications defer until screen-on), so
**this app owns the clock and the speaker**:

1. The app fetches `GET /api/routines` (auth token copied from the web
   UI login into app-private storage), caches the schedule, and arms
   one exact alarm for the next firing — `setAlarmClock` for wake,
   `setExactAndAllowWhileIdle` for the rest — plus a 2-minute refresh chain (v0.4; v0.3 was 15 minutes, before that 6 hours — chat edits minutes ahead never fired twice, device 2026-12-10) so
   chat-made schedule edits land without opening the app. Boot,
   app-open, foreground (30 s throttle) and app-pause also refresh. Server unreachable at refresh → cached
   schedule keeps alarms armed.
2. On firing, a `mediaPlayback` foreground service wakes the Termux
   server if needed, `POST /api/routines/trigger {kind}` (120 s
   timeout, one retry on 502), and plays the returned WAV loud —
   alarm stream for wake (volume raised to ≥80% if near-silent),
   media stream otherwise. Wake repeats every 5 minutes, 3 plays max,
   until the owner opens the app or taps ရပ်မည် on the notification.
3. Failure is honest: Burmese failure notification with the server's
   reason + `routine-log.txt` in app-private storage. No template
   fallback voice, by the owner's decision.

One-time grants on first v0.2 open: notifications (Android 13+) and
the exact-alarm toggle (the app opens that settings page if missing;
wake still works via `setAlarmClock`, meals/bedtime degrade to inexact
until granted). Also set **Battery: Unrestricted** and **Autostart**
for this app itself, or HyperOS may delay its alarms.

## Read-only screen vision (v0.7)

ညီ can look at the screen when asked ("မျက်နှာပြင်မှာ ဘာရှိလဲ") — read
only, never tap/type:

1. The owner enables **ညီ — မျက်နှာပြင် ဖတ်ရန်** once in
   Settings → Accessibility. The service declares
   `canRetrieveWindowContent` + `canTakeScreenshot` and explicitly
   `canPerformGestures=false`; the code has no gesture/action path.
2. On connect it long-polls `GET /api/screen/next` (same
   `X-Agent-Token` as the routines). `204` = nobody asked;
   `200 {"id":...}` = capture now.
3. Capture = UI tree from `rootInActiveWindow` (max 80 useful
   elements: text/desc/class/bounds/clickable/editable/checked;
   password nodes send `text=null, password=true` — their text is
   never read) + a screenshot downscaled to longest side 1280,
   JPEG q80, base64. Posted to `POST /api/screen/result`, or
   `{"id":..., "error":...}` if capture fails. A failed screenshot
   alone still sends the tree with `image_b64: null`.
4. Server down / not yet updated → 5 s backoff, keeps polling, so
   Termux restarts need no re-enable. Events are ignored; capture is
   driven only by a server request id.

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
- In-app updater (POS-style, manual only): check from the web UI's
  hamburger menu (v0.5 — the native ⬆ overlay button covered the
  chat and was removed), download with %, system installer
  confirms. Needs the one-time "install unknown apps" grant for
  this app. The menu talks to native through the `NyiNative` JS
  bridge (`checkUpdate()` → `window.__nyiUpdateInfo({current,
  latest, notes, available, error})`, `installUpdate()`,
  `currentVersion()`); release notes come from `release-notes.txt`
  at the repo root, embedded into CI's `version.json` as `notes`.

## Layout

```
app/src/main/java/com/kohtet/nyi/
  MainActivity.kt   Android glue: probe → wake → poll → WebView, errors
  LaunchFlow.kt     Pure decision logic + server/wake constants (tested)
  ServerHealth.kt   HTTP liveness probe
  TermuxWake.kt     RUN_COMMAND wake intent, shared UI + alarm service
  RoutineSchedule.kt Schedule model + next-firing + repeat policy (tested)
  MiniJson.kt       Dependency-free JSON parser (JVM-testable)
  RoutineApi.kt     GET /api/routines, POST trigger → WAV
  RoutineStore.kt   Cached schedule, token, wake bookkeeping, log
  AlarmScheduler.kt Exact alarms + 2-minute refresh chain
  Updater.kt        Update decisions: parse/compare/percent (tested)
  UpdateManager.kt  Update dialogs, APK download, installer intent
  NyiNativeBridge.kt JS bridge (NyiNative) for the web UI menu
  RoutineReceiver.kt Alarm / refresh / boot / dismiss entry points
  RoutineService.kt Foreground service: wake server, trigger, play WAV
  ScreenCaptureService.kt Read-only accessibility: poll, tree+screenshot, POST
  ScreenSnapshot.kt  Capture payload model + JSON (tested)
app/src/test/       JVM unit tests (run in CI)
.github/workflows/  test → assembleRelease → GitHub Release (no artifacts)
```
