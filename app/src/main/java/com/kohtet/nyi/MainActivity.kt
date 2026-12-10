package com.kohtet.nyi

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
 *      in the background, then poll once a second for up to 45 seconds.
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

    private val flow = LaunchFlow(maxPollAttempts = 45)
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

    // ---- Activity-result launchers (registered before onCreate returns) ----

    /** Runtime permission for waking Termux. */
    private val runCommandPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) wakeTermuxAndPoll(generation)
            else showFailure(LaunchFailure.PERMISSION_DENIED)
        }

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

        retryButton.setOnClickListener { startLaunchFlow() }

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

        startLaunchFlow()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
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
        super.onPause()
    }

    override fun onDestroy() {
        generation++
        mainHandler.removeCallbacksAndMessages(null)
        ioExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Launch flow
    // ------------------------------------------------------------------

    private fun startLaunchFlow() {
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
        if (!isTermuxInstalled()) {
            showFailure(LaunchFailure.TERMUX_MISSING)
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this, TERMUX_RUN_COMMAND_PERMISSION
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            wakeTermuxAndPoll(gen)
        } else {
            // Dangerous-level permission: Android shows its own dialog.
            runCommandPermissionLauncher.launch(TERMUX_RUN_COMMAND_PERMISSION)
        }
    }

    private fun isTermuxInstalled(): Boolean = try {
        packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * Ask Termux to start the server, then poll until it answers.
     *
     * RUN_COMMAND is Termux's official "run this for me" intent. It only
     * works when the owner has set allow-external-apps=true in
     * ~/.termux/termux.properties — the timeout screen says exactly that.
     * BACKGROUND=true means no Termux window pops up over the launcher.
     */
    private fun wakeTermuxAndPoll(gen: Int) {
        showStatus(
            title = getString(R.string.waking_title),
            message = getString(R.string.starting_message),
            busy = true,
            retryLabel = null
        )

        val intent = Intent(TERMUX_RUN_COMMAND_ACTION).apply {
            setClassName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxWakeCommand.BASH_PATH)
            putExtra(EXTRA_COMMAND_ARGUMENTS, TermuxWakeCommand.ARGUMENTS)
            putExtra(EXTRA_COMMAND_WORKDIR, TermuxWakeCommand.WORKDIR)
            putExtra(EXTRA_COMMAND_BACKGROUND, true)
            // "2" = new session, do not open the Termux window.
            putExtra(EXTRA_COMMAND_SESSION_ACTION, "2")
        }

        try {
            startService(intent)
        } catch (_: SecurityException) {
            showFailure(LaunchFailure.PERMISSION_DENIED)
            return
        } catch (_: ActivityNotFoundException) {
            showFailure(LaunchFailure.TERMUX_MISSING)
            return
        } catch (_: IllegalStateException) {
            // Android refused a background start; the setup hints on the
            // timeout screen (battery unrestricted) are the fix to show.
            showFailure(LaunchFailure.WAKE_TIMEOUT)
            return
        }

        pollUntilUp(gen, attempt = 1)
    }

    private fun pollUntilUp(gen: Int, attempt: Int) {
        mainHandler.postDelayed({
            if (gen != generation) return@postDelayed
            probeAsync { result ->
                if (gen != generation) return@probeAsync
                when (val decision = flow.onPoll(result, attempt)) {
                    LaunchDecision.LoadUi -> loadUi()
                    LaunchDecision.KeepWaiting -> pollUntilUp(gen, attempt + 1)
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
        statusPanel.visibility = View.GONE
        webView.visibility = View.VISIBLE
        if (uiLoadedOnce) webView.reload() else webView.loadUrl(NyiServer.URL)
        uiLoadedOnce = true
    }

    private fun setUpWebView() {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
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

    private fun showFailure(failure: LaunchFailure) {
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
                R.string.wake_again
            )
            LaunchFailure.SERVER_DIED -> Triple(
                R.string.server_died_title,
                R.string.server_died_message,
                R.string.wake_again
            )
        }
        showStatus(getString(title), getString(message), busy = false, retryLabel = getString(retry))
    }

    private companion object {
        const val POLL_INTERVAL_MS = 1_000L

        const val TERMUX_PACKAGE = "com.termux"
        const val TERMUX_RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"
        const val TERMUX_RUN_COMMAND_ACTION = "com.termux.RUN_COMMAND"
        const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"

        // Extra keys defined by Termux's RunCommandService.
        const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        const val EXTRA_COMMAND_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        const val EXTRA_COMMAND_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        const val EXTRA_COMMAND_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        const val EXTRA_COMMAND_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
    }
}
