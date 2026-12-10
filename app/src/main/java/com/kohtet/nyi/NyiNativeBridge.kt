package com.kohtet.nyi

import android.app.Activity
import android.os.Handler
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
    private val updateManager: UpdateManager
) {

    private val mainHandler = Handler(Looper.getMainLooper())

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

    @JavascriptInterface
    fun installUpdate() {
        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            updateManager.installCachedOrRecheck()
        }
    }
}
