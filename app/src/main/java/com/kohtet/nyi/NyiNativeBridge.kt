package com.kohtet.nyi

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Handler
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * JS bridge for the web UI's hamburger menu (v0.5), registered on
 * the WebView as `NyiNative`. It replaces the native overlay update
 * button, which covered the chat (owner feedback 2026-12-10).
 *
 * Contract with the web side:
 *  - `NyiNative.currentVersion()` -> "0.5.0" (synchronous).
 *  - `NyiNative.checkUpdate()` -> asynchronous. When the
 *    version.json fetch settles, native calls back into the page:
 *    `window.__nyiUpdateInfo(<json>)` where the JSON is
 *    `{"current":"0.5.0","latest":"0.6.0","notes":"...",
 *      "available":true,"error":false}`.
 *    On fetch/parse failure: `latest` is null, `available` is
 *    false, `error` is true, and `notes` carries the Burmese
 *    check-failed text, so the menu can render `notes` either way.
 *    When no update exists, `notes` is still the latest release's
 *    notes ("" if CI sent none) and `available` is false.
 *  - `NyiNative.installUpdate()` -> native download/install flow
 *    (offer dialog, % progress, FileProvider installer,
 *    unknown-apps guidance). Manual gates all stay: the owner
 *    confirms the download in a native dialog and the system
 *    installer confirms the install. Nothing is silent.
 *
 * Threading: @JavascriptInterface methods run on a binder thread,
 * never the main thread. Dialogs and evaluateJavascript are posted
 * to the main handler; the network fetch runs on UpdateManager's
 * IO executor.
 *
 * Security: a JavascriptInterface is exposed to every page loaded
 * in this WebView. That is acceptable here because the WebView
 * only ever loads the local UI (http://127.0.0.1:8080/);
 * MainActivity punts every non-localhost navigation to the real
 * browser. Even a script running in the local page could only
 * trigger a check or raise the native offer dialog — downloading
 * still needs the owner's tap, the APK URL is pinned to HTTPS
 * github.com by [Updater.parseVersionJson], and installing still
 * needs the system installer's confirmation.
 */
class NyiNativeBridge(
    private val activity: Activity,
    private val webView: WebView,
    private val updateManager: UpdateManager,
    /** Ask Android for RECORD_AUDIO; callback gets granted?. */
    private val requestMicPermission: ((Boolean) -> Unit) -> Unit = { it(false) }
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sttExecutor = Executors.newSingleThreadExecutor()
    private val recorder = SttRecorder()

    @JavascriptInterface
    fun currentVersion(): String = updateManager.currentVersion()

    @JavascriptInterface
    fun checkUpdate() {
        updateManager.checkUpdateAsync { info ->
            // Delivered on the main thread by UpdateManager.
            if (activity.isFinishing || activity.isDestroyed) return@checkUpdateAsync
            val current = updateManager.currentVersion()
            val payload = JSONObject()
                .put("current", current)
                .put("latest", info?.version ?: JSONObject.NULL)
                .put(
                    "notes",
                    info?.notes
                        ?: activity.getString(R.string.update_check_failed)
                )
                .put(
                    "available",
                    info != null && Updater.isUpdateAvailable(current, info)
                )
                .put("error", info == null)
            // JSONObject.toString() escapes quotes/newlines/Burmese
            // safely; the payload is a JS object literal as-is.
            webView.evaluateJavascript(
                "window.__nyiUpdateInfo && window.__nyiUpdateInfo($payload)",
                null
            )
        }
    }

    // ---- Voice input (v0.6): floating mic in the web UI ----
    // startRecording() begins native 16 kHz capture (permission
    // first); stopRecording() ends it, POSTs the WAV to /api/stt,
    // and reports window.__nyiSttResult({text,error}). The web side
    // only fills the composer — never auto-sends.

    @JavascriptInterface
    fun startRecording() {
        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            val granted = ContextCompat.checkSelfPermission(
                activity, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) beginRecording()
            else requestMicPermission { ok ->
                if (ok) beginRecording()
                else deliverStt(null, activity.getString(R.string.stt_mic_denied))
            }
        }
    }

    private fun beginRecording() {
        if (!recorder.start()) {
            deliverStt(null, activity.getString(R.string.stt_mic_failed))
        }
    }

    @JavascriptInterface
    fun stopRecording() {
        sttExecutor.execute {
            val wav = recorder.stop()
            if (wav == null) {
                deliverStt(null, activity.getString(R.string.stt_too_short))
                return@execute
            }
            when (val result = SttApi.transcribe(
                wav, RoutineStore.token(activity)
            )) {
                is SttApi.Result.Text -> deliverStt(result.text, null)
                is SttApi.Result.Failure -> deliverStt(
                    null,
                    // Web side turns this sentinel into the one-time
                    // 78 MB model download offer.
                    if (result.status == 503) "STT_MODEL_MISSING"
                    else result.reason
                )
            }
        }
    }

    private fun deliverStt(text: String?, error: String?) {
        val payload = JSONObject()
            .put("text", text ?: JSONObject.NULL)
            .put("error", error ?: JSONObject.NULL)
        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            webView.evaluateJavascript(
                "window.__nyiSttResult && window.__nyiSttResult($payload)",
                null
            )
        }
    }


    // ---- Live voice (v0.9): VAD auto-stop, auto-send in web UI ----
    // startLiveRecording() begins capture; native VAD ends the turn
    // on ~1.2 s silence (30 s cap, 15 s no-speech), uploads to
    // /api/stt, reports window.__nyiLiveResult({text,error}).
    // stopLiveRecording() discards without delivering (owner Stop).

    @JavascriptInterface
    fun startLiveRecording() {
        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            val granted = ContextCompat.checkSelfPermission(
                activity, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) beginLiveRecording()
            else requestMicPermission { ok ->
                if (ok) beginLiveRecording()
                else deliverLive(null, activity.getString(R.string.stt_mic_denied))
            }
        }
    }

    private fun beginLiveRecording() {
        val started = recorder.startLive {
            // Record thread: hand off to the STT executor.
            sttExecutor.execute { finishLiveRecording() }
        }
        if (!started) {
            deliverLive(null, activity.getString(R.string.stt_mic_failed))
        }
    }

    private fun finishLiveRecording() {
        val wav = recorder.stop()
        if (wav == null) {
            // Too short / nobody spoke: empty text, UI re-listens.
            deliverLive("", null)
            return
        }
        when (val result = SttApi.transcribe(
            wav, RoutineStore.token(activity)
        )) {
            is SttApi.Result.Text -> deliverLive(result.text, null)
            is SttApi.Result.Failure -> deliverLive(null, result.reason)
        }
    }

    @JavascriptInterface
    fun stopLiveRecording() {
        recorder.cancel()
    }

    private fun deliverLive(text: String?, error: String?) {
        val payload = JSONObject()
            .put("text", text ?: JSONObject.NULL)
            .put("error", error ?: JSONObject.NULL)
        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            webView.evaluateJavascript(
                "window.__nyiLiveResult && window.__nyiLiveResult($payload)",
                null
            )
        }
    }

    /** Activity teardown: drop any in-flight capture. */
    fun close() {
        recorder.cancel()
        sttExecutor.shutdownNow()
    }

    @JavascriptInterface
    fun installUpdate() {
        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            updateManager.installCachedOrRecheck()
        }
    }
}
