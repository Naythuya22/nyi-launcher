package com.kohtet.nyi

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.Executors

/**
 * ညီ Launcher — one job: get the owner into ညီ's web UI without
 * babysitting Termux.
 *
 * The flow, top to bottom:
 *   1. Probe http://127.0.0.1:8080/ — if the server answers, load the UI.
 *   2. If it is down, ask Termux (RUN_COMMAND intent) to start the server
 *      in the background, then poll once a second for up to 180 seconds
 *      (v0.8.1 — cold engine load alone measured 88 s on device).
 *      Opening the launcher auto-runs ညီ; the owner never has to open
 *      Termux by hand.
 *   3. Show the UI fullscreen in a WebView.
 *   4. Every failure lands on a Burmese status screen with a retry button.
 *      The owner never sees a blank white page.
 *
 * The decision logic itself lives in [LaunchFlow] (unit-tested);
 * this activity only does Android things: intents, permissions, WebView.
 */
class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var statusPanel: View
    private lateinit var spinner: ProgressBar
    private lateinit var statusTitle: TextView
    private lateinit var statusMessage: TextView
    private lateinit var retryButton: Button

    private val flow = LaunchFlow()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    /**
     * Bumped every time a new launch attempt starts (or the activity dies),
     * so a slow probe/poll from an older attempt can never overwrite the
     * screen state of a newer one.
     */
    @Volatile
    private var generation = 0

    private var uiLoadedOnce = false

    /** Last failure screen shown, if any (drives retry behaviour). */
    private var lastFailure: LaunchFailure? = null

    /** True while the owner is over in Termux after a timeout retry. */
    private var awaitingReturnFromTermux = false

    /** In-app updater; created in onCreate, closed in onDestroy. */
    private var updateManager: UpdateManager? = null

    /** JS bridge (update + voice input); closed in onDestroy. */
    private var nativeBridge: NyiNativeBridge? = null

    /** Pending RECORD_AUDIO answer for the voice-input bridge. */
    private var micPermissionCallback: ((Boolean) -> Unit)? = null
    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            micPermissionCallback?.invoke(granted)
            micPermissionCallback = null
        }

    // ---- Activity-result launchers (registered before onCreate returns) ----

    /** Runtime permission for waking Termux. */
    private val runCommandPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) wakeTermuxAndPoll(generation)
            else showFailure(LaunchFailure.PERMISSION_DENIED)
        }

    /** Notification permission for the routine alarm (Android 13+). */
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** File picker for the chat UI's attach button. */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris = WebChromeClient.FileChooserParams.parseResult(
                result.resultCode, result.data
            )
            fileChooserCallback?.onReceiveValue(uris)
            fileChooserCallback = null
        }

    /** Mic/camera permission bridge for the WebView. */
    private var pendingWebPermission: PermissionRequest? = null
    private val webMediaPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { grants ->
            val request = pendingWebPermission
            pendingWebPermission = null
            if (request == null) return@registerForActivityResult
            if (grants.values.all { it }) request.grant(request.resources)
            else request.deny()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        statusPanel = findViewById(R.id.statusPanel)
        spinner = findViewById(R.id.spinner)
        statusTitle = findViewById(R.id.statusTitle)
        statusMessage = findViewById(R.id.statusMessage)
        retryButton = findViewById(R.id.retryButton)

        retryButton.setOnClickListener { onRetryTapped() }
        WatchdogWorker.schedule(applicationContext)
        findViewById<Button>(R.id.setupButton).setOnClickListener {
            startActivity(Intent(this, WakeSetupActivity::class.java))
        }

        // In-app updater: manual POS-style check only, reached from
        // the web UI's hamburger menu via the NyiNative bridge
        // (v0.5 — the overlay button covered the chat, removed).
        updateManager = UpdateManager(this)

        // targetSdk 35 draws edge-to-edge: pad the root by the system bars
        // (and the keyboard, when open) so the chat composer is never
        // hidden behind the navigation bar or the IME.
        val root = findViewById<View>(R.id.rootLayout)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                bars.left, bars.top, bars.right,
                maxOf(bars.bottom, ime.bottom)
            )
            insets
        }

        setUpWebView()

        // Back goes through chat history first, like a browser.
        onBackPressedDispatcher.addCallback(this) {
            if (webView.visibility == View.VISIBLE && webView.canGoBack()) {
                webView.goBack()
            } else {
                finish()
            }
        }

        // Opening the app means the owner is awake: stop wake repeats.
        RoutineStore.dismissWake(this)
        setUpRoutineAlarm()
        startLaunchFlow()
    }

    /**
     * Voice routine alarm setup (v0.2): notification permission, exact
     * alarm permission, and a schedule refresh so alarms are armed even
     * if this is the first open after install/update.
     */
    private fun setUpRoutineAlarm() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (!AlarmScheduler.canScheduleExact(this)) {
            // One trip to the system toggle; meal/bedtime alarms fall
            // back to inexact until granted, wake uses setAlarmClock.
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: ActivityNotFoundException) {
            }
        }
        ioExecutor.execute {
            try {
                AlarmScheduler.refreshAndArm(applicationContext)
            } catch (e: Exception) {
                RoutineStore.log(applicationContext, "open-refresh failed: ${e.message}")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        // v0.8.1: returning from Termux (timeout retry opened it to
        // flush a queued/frozen wake) or simply re-opening the
        // launcher onto a timeout/died screen auto-runs ညီ again —
        // no extra tap. Permission/Termux-missing failures are not
        // auto-retried (they would loop dialogs).
        if (awaitingReturnFromTermux ||
            (statusPanel.visibility == View.VISIBLE &&
                (lastFailure == LaunchFailure.WAKE_TIMEOUT ||
                    lastFailure == LaunchFailure.SERVER_DIED))
        ) {
            awaitingReturnFromTermux = false
            startLaunchFlow()
        }
        // Foregrounding refreshes the alarm schedule (30 s throttle,
        // v0.4), so a chat edit made in this session re-arms without
        // waiting for the 2-minute refresh chain.
        if (RefreshPolicy.shouldRefreshOnForeground(
                RoutineStore.lastRefreshMs(this), System.currentTimeMillis()
            )
        ) {
            ioExecutor.execute {
                try {
                    AlarmScheduler.refreshAndArm(applicationContext)
                } catch (e: Exception) {
                    RoutineStore.log(
                        applicationContext,
                        "foreground-refresh failed: ${e.message}"
                    )
                }
            }
        }
        // If HyperOS killed the server while we were in the background,
        // find out now and offer the wake button instead of a dead page.
        if (uiLoadedOnce && webView.visibility == View.VISIBLE) {
            val gen = generation
            probeAsync { result ->
                if (gen == generation && result == ProbeResult.DOWN &&
                    webView.visibility == View.VISIBLE
                ) {
                    showFailure(LaunchFailure.SERVER_DIED)
                }
            }
        }
    }

    override fun onPause() {
        // Persist cookies (the UI login token) before Android can kill us.
        CookieManager.getInstance().flush()
        webView.onPause()
        // v0.4: leaving the app (screen off, switch away) refreshes
        // the alarm schedule right now. A chat edit like "dinner in
        // 4 minutes" is made inside this app and the screen goes off
        // straight after — device-proven 2026-12-10 that waiting for
        // the refresh chain missed it entirely. One localhost GET.
        ioExecutor.execute {
            try {
                AlarmScheduler.refreshAndArm(applicationContext)
            } catch (e: Exception) {
                RoutineStore.log(
                    applicationContext,
                    "pause-refresh failed: ${e.message}"
                )
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        generation++
        mainHandler.removeCallbacksAndMessages(null)
        nativeBridge?.close()
        updateManager?.close()
        ioExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Launch flow
    // ------------------------------------------------------------------

    private fun startLaunchFlow() {
        lastFailure = null
        val gen = ++generation
        showStatus(
            title = getString(R.string.waking_title),
            message = getString(R.string.waking_message),
            busy = true,
            retryLabel = null
        )
        probeAsync { result ->
            if (gen != generation) return@probeAsync
            when (flow.onFirstProbe(result)) {
                LaunchDecision.LoadUi -> loadUi()
                LaunchDecision.WakeTermux -> ensureWakePermissionThenWake(gen)
                else -> Unit // KeepWaiting / ShowFailure never come from probe 1
            }
        }
    }

    /** Health check on a background thread; callback on the main thread. */
    private fun probeAsync(callback: (ProbeResult) -> Unit) {
        ioExecutor.execute {
            val result = ServerHealth.probe()
            mainHandler.post { callback(result) }
        }
    }

    private fun ensureWakePermissionThenWake(gen: Int) {
        if (!TermuxWake.isInstalled(this)) {
            showFailure(LaunchFailure.TERMUX_MISSING)
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this, TermuxWake.PERMISSION
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            wakeTermuxAndPoll(gen)
        } else {
            // Dangerous-level permission: Android shows its own dialog.
            runCommandPermissionLauncher.launch(TermuxWake.PERMISSION)
        }
    }

    /**
     * Ask Termux to start the server, then poll until it answers.
     * The intent itself lives in [TermuxWake], shared with the routine
     * alarm service.
     */
    private fun wakeTermuxAndPoll(gen: Int) {
        showStatus(
            title = getString(R.string.waking_title),
            message = getString(R.string.starting_message),
            busy = true,
            retryLabel = null
        )

        when (TermuxWake.sendWakeCommand(this)) {
            TermuxWake.Result.SENT -> pollUntilUp(gen, attempt = 1)
            TermuxWake.Result.PERMISSION_DENIED ->
                showFailure(LaunchFailure.PERMISSION_DENIED)
            TermuxWake.Result.TERMUX_MISSING ->
                showFailure(LaunchFailure.TERMUX_MISSING)
            TermuxWake.Result.REFUSED ->
                // Android refused a background start; the setup hints on
                // the timeout screen (battery unrestricted) are the fix.
                showFailure(LaunchFailure.WAKE_TIMEOUT)
        }
    }

    private fun pollUntilUp(gen: Int, attempt: Int) {
        mainHandler.postDelayed({
            if (gen != generation) return@postDelayed
            probeAsync { result ->
                if (gen != generation) return@probeAsync
                when (val decision = flow.onPoll(result, attempt)) {
                    LaunchDecision.LoadUi -> loadUi()
                    LaunchDecision.KeepWaiting -> {
                        // v0.8.1: re-send the wake at 30 s / 90 s in
                        // case the first intent was dropped while
                        // Termux was frozen. The server lock makes
                        // a re-send a safe no-op once a starter runs.
                        if (attempt in LaunchFlow.RESEND_AT_ATTEMPTS) {
                            TermuxWake.sendWakeCommand(this)
                        }
                        pollUntilUp(gen, attempt + 1)
                    }
                    is LaunchDecision.ShowFailure -> showFailure(decision.failure)
                    LaunchDecision.WakeTermux -> Unit // never from polling
                }
            }
        }, POLL_INTERVAL_MS)
    }

    // ------------------------------------------------------------------
    // WebView
    // ------------------------------------------------------------------

    private fun loadUi() {
        lastFailure = null
        awaitingReturnFromTermux = false
        statusPanel.visibility = View.GONE
        webView.visibility = View.VISIBLE
        if (uiLoadedOnce) webView.reload() else webView.loadUrl(NyiServer.URL)
        uiLoadedOnce = true
    }

    private fun setUpWebView() {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            // v0.8.1: the UI is first-party localhost only; third-party
            // cookies are never needed and stay off.
            setAcceptThirdPartyCookies(webView, false)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            // Voice replies should play without an extra tap.
            mediaPlaybackRequiresUserGesture = false
            // The UI is served from localhost; it never needs file:// access.
            allowFileAccess = false
            allowContentAccess = true
        }

        // Update check/install for the web UI's hamburger menu
        // (v0.5). Safe to expose: this WebView only loads the
        // 127.0.0.1 UI — external links are punted to the real
        // browser in shouldOverrideUrlLoading below, so no remote
        // page ever sees this interface. See NyiNativeBridge.
        updateManager?.let { manager ->
            val bridge = NyiNativeBridge(this, webView, manager) { callback ->
                micPermissionCallback = callback
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            nativeBridge = bridge
            webView.addJavascriptInterface(bridge, "NyiNative")
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val host = request.url.host
                if (host == NyiServer.HOST || host == "localhost") return false
                // External links open in the real browser, not trapped here.
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    true
                } catch (_: ActivityNotFoundException) {
                    true
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                captureServerToken()
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                // Only main-frame failures mean "server died". A failed
                // image or script must not tear down the whole chat.
                if (request.isForMainFrame) {
                    showFailure(LaunchFailure.SERVER_DIED)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null) // cancel any stale picker
                fileChooserCallback = callback
                return try {
                    fileChooserLauncher.launch(params.createIntent())
                    true
                } catch (_: ActivityNotFoundException) {
                    fileChooserCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                // The page asked for mic/camera. Only grant after the
                // matching Android runtime permission is in hand.
                val needed = mutableListOf<String>()
                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources) {
                    needed += Manifest.permission.RECORD_AUDIO
                }
                if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources) {
                    needed += Manifest.permission.CAMERA
                }
                val missing = needed.filter {
                    ContextCompat.checkSelfPermission(this@MainActivity, it) !=
                        PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) {
                    request.grant(request.resources)
                } else {
                    pendingWebPermission?.deny()
                    pendingWebPermission = request
                    webMediaPermissionLauncher.launch(missing.toTypedArray())
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebPermission == request) pendingWebPermission = null
            }
        }
    }

    /**
     * The routine alarm calls the server API directly, so it needs the
     * same auth token the web UI keeps in localStorage. Copy it into
     * app-private storage after the UI loads (and after the owner enters
     * it once), then refresh the alarm schedule with it.
     */
    private fun captureServerToken() {
        webView.evaluateJavascript(
            "try{localStorage.getItem('ai-agent-token')||''}catch(e){''}"
        ) { raw ->
            val token = raw?.trim()?.trim('"')?.trim().orEmpty()
            if (token.isNotEmpty() && token != "null") {
                RoutineStore.saveToken(this, token)
                ioExecutor.execute {
                    try {
                        AlarmScheduler.refreshAndArm(applicationContext)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Status / error screen
    // ------------------------------------------------------------------

    private fun showStatus(
        title: String,
        message: String,
        busy: Boolean,
        retryLabel: String?
    ) {
        webView.visibility = View.GONE
        statusPanel.visibility = View.VISIBLE
        statusTitle.text = title
        statusMessage.text = message
        spinner.visibility = if (busy) View.VISIBLE else View.GONE
        retryButton.visibility = if (retryLabel == null) View.GONE else View.VISIBLE
        if (retryLabel != null) retryButton.text = retryLabel
    }

    /**
     * Retry tap. After a wake timeout / server death, first bring
     * Termux to the foreground — that flushes any wake intent HyperOS
     * queued while Termux was frozen and unfreezes the process —
     * then re-run the launch flow. Coming back to this app
     * auto-retries too (see onResume).
     */
    private fun onRetryTapped() {
        if (lastFailure == LaunchFailure.WAKE_TIMEOUT ||
            lastFailure == LaunchFailure.SERVER_DIED
        ) {
            openTermuxForeground()
        }
        startLaunchFlow()
    }

    private fun openTermuxForeground() {
        val launch = packageManager.getLaunchIntentForPackage(TermuxWake.PACKAGE)
            ?: return
        awaitingReturnFromTermux = true
        try {
            startActivity(launch)
        } catch (_: ActivityNotFoundException) {
            awaitingReturnFromTermux = false
        }
    }

    private fun showFailure(failure: LaunchFailure) {
        lastFailure = failure
        val (title, message, retry) = when (failure) {
            LaunchFailure.TERMUX_MISSING -> Triple(
                R.string.termux_missing_title,
                R.string.termux_missing_message,
                R.string.retry
            )
            LaunchFailure.PERMISSION_DENIED -> Triple(
                R.string.permission_title,
                R.string.permission_message,
                R.string.retry
            )
            LaunchFailure.WAKE_TIMEOUT -> Triple(
                R.string.timeout_title,
                R.string.timeout_message,
                R.string.wake_again_termux
            )
            LaunchFailure.SERVER_DIED -> Triple(
                R.string.server_died_title,
                R.string.server_died_message,
                R.string.wake_again_termux
            )
        }
        showStatus(getString(title), getString(message), busy = false, retryLabel = getString(retry))
    }

    private companion object {
        const val POLL_INTERVAL_MS = 1_000L
    }
}
