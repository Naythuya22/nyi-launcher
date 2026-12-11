package com.kohtet.nyi

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Read-only screen vision (v0.7).
 *
 * The owner enables this in Settings -> Accessibility. It can READ the
 * active window (UI tree + screenshot) and nothing else:
 * canPerformGestures is false in the config, and this class never calls
 * performAction / dispatchGesture — there is no tap, type, or scroll
 * path in the code at all.
 *
 * Flow: on connect, a background thread long-polls the local ညီ server
 * (127.0.0.1 only, same X-Agent-Token as RoutineApi):
 *
 *   GET  /api/screen/next   204 = nobody asked, poll again
 *                           200 {"id":"..."} = capture now
 *   POST /api/screen/result {"id":..., "package":..., "width":...,
 *                            "height":..., "elements":[...],
 *                            "image_b64": "..." | null}
 *                           or {"id":..., "error":"..."} on failure
 *
 * Capture happens ONLY when the server hands over a request id (the
 * owner asked ညီ about the screen). Password nodes are sent as
 * text=null + password=true; their text is never read into a payload.
 */
class ScreenCaptureService : AccessibilityService() {

    @Volatile
    private var running = false

    // Bumped on every stop so a poll thread from a previous bind can
    // never revive alongside a new one after a quick off/on toggle.
    @Volatile
    private var generation = 0
    private var pollThread: Thread? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (running) return
        running = true
        RoutineStore.log(this, "screen: accessibility service connected, polling")
        val gen = generation
        pollThread = Thread({ pollLoop(gen) }, "nyi-screen-poll").apply {
            isDaemon = true
            start()
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopPolling()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopPolling()
        super.onDestroy()
    }

    private fun stopPolling() {
        running = false
        generation++
        pollThread?.interrupt()
        pollThread = null
    }

    // Read-only: events are not acted on. The config only subscribes to
    // window-state changes, and even those are ignored here — capture is
    // driven solely by the server's request id.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    // ---- long-poll loop (background thread) ----

    private fun pollLoop(gen: Int) {
        while (running && gen == generation) {
            val delayMs = try {
                pollOnce()
            } catch (e: Exception) {
                // Server down / not yet updated / transient network:
                // back off and keep polling; the service must survive
                // Termux restarts without being re-enabled.
                ERROR_BACKOFF_MS
            }
            if (!running || gen != generation) break
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    if (!running || gen != generation) break
                }
            }
        }
    }

    /** One poll; returns how long to wait before the next one. */
    private fun pollOnce(): Long {
        val token = RoutineStore.token(this)
        var connection: HttpURLConnection? = null
        return try {
            connection = open(NEXT_URL, token, readTimeoutMs = LONG_POLL_READ_MS)
            when (connection.responseCode) {
                204 -> IDLE_PAUSE_MS // nobody asked; poll again
                200 -> {
                    val body = connection.inputStream
                        .bufferedReader(Charsets.UTF_8).readText()
                    val id = (MiniJson.parse(body) as? Map<*, *>)
                        ?.get("id") as? String
                    if (id.isNullOrBlank()) {
                        ERROR_BACKOFF_MS
                    } else {
                        captureAndPost(id, token)
                        0L
                    }
                }
                // 401 (token not captured yet / stale) or 404 (server
                // not updated yet): wait, do not hammer.
                else -> ERROR_BACKOFF_MS
            }
        } catch (_: IOException) {
            ERROR_BACKOFF_MS
        } finally {
            connection?.disconnect()
        }
    }

    // ---- capture ----

    private fun captureAndPost(id: String, token: String?) {
        try {
            val root = rootInActiveWindow
            val pkg = root?.packageName?.toString()
            val elements = if (root != null) {
                try {
                    collectElements(root)
                } finally {
                    @Suppress("DEPRECATION")
                    root.recycle()
                }
            } else {
                emptyList()
            }
            val shot = takeScreenshotJpeg()
            if (root == null && shot == null) {
                postResult(
                    ScreenJson.errorJson(
                        id,
                        "no active window and screenshot unavailable",
                    ),
                    token,
                )
                RoutineStore.log(this, "screen: capture $id failed (no window/shot)")
                return
            }
            val metrics = resources.displayMetrics
            val width = shot?.width ?: metrics.widthPixels
            val height = shot?.height ?: metrics.heightPixels
            postResult(
                ScreenJson.resultJson(
                    id = id,
                    pkg = pkg,
                    width = width,
                    height = height,
                    elements = elements,
                    imageB64 = shot?.imageB64,
                ),
                token,
            )
            RoutineStore.log(
                this,
                "screen: capture $id ok pkg=$pkg elements=${elements.size} " +
                    "image=${if (shot != null) "yes" else "no"}",
            )
        } catch (e: Exception) {
            try {
                postResult(
                    ScreenJson.errorJson(
                        id,
                        "${e.javaClass.simpleName}: ${e.message ?: "capture failed"}",
                    ),
                    token,
                )
            } catch (_: Exception) {
                // Server vanished mid-capture; nothing more we can do.
            }
            RoutineStore.log(this, "screen: capture $id error ${e.message}")
        }
    }

    /**
     * Flatten the active window's UI tree, pre-order, capped at
     * [MAX_ELEMENTS] useful elements (and [MAX_VISITED] visited nodes so
     * a pathological tree cannot spin). Only visible nodes with text,
     * a description, or an interaction affordance are kept.
     */
    private fun collectElements(root: AccessibilityNodeInfo): List<ScreenElement> {
        val out = mutableListOf<ScreenElement>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        val bounds = Rect()
        while (stack.isNotEmpty() && out.size < MAX_ELEMENTS && visited < MAX_VISITED) {
            val node = stack.removeLast()
            visited++
            // Push children reversed so traversal stays in reading order.
            // Children are obtained fresh; the root itself is recycled by
            // the caller, every other node here.
            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
            try {
                if (!node.isVisibleToUser) continue
                node.getBoundsInScreen(bounds)
                if (bounds.width() <= 0 || bounds.height() <= 0) continue
                val password = node.isPassword
                // Password text is NEVER read into the payload.
                val text = if (password) {
                    null
                } else {
                    node.text?.toString()?.trim()
                        ?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT_CHARS)
                }
                val desc = node.contentDescription?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT_CHARS)
                val clickable = node.isClickable
                val editable = node.isEditable
                if (text == null && desc == null && !clickable &&
                    !editable && !node.isCheckable && !password
                ) {
                    continue
                }
                val cls = node.className?.toString()
                    ?.substringAfterLast('.') ?: ""
                out.add(
                    ScreenElement(
                        text = text,
                        desc = desc,
                        cls = cls,
                        x1 = bounds.left,
                        y1 = bounds.top,
                        x2 = bounds.right,
                        y2 = bounds.bottom,
                        clickable = clickable,
                        editable = editable,
                        checked = node.isChecked,
                        password = password,
                    ),
                )
            } finally {
                if (node !== root) {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }
        }
        // Recycle anything left unvisited because a cap was hit.
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (node !== root) {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
        return out
    }

    private data class Shot(val width: Int, val height: Int, val imageB64: String)

    /**
     * Screenshot via the accessibility API (Android 11+), downscaled so
     * the longest side is at most [MAX_IMAGE_SIDE], JPEG quality 80,
     * base64. Returns null on any failure — the UI tree alone is still
     * a useful answer, so a failed shot is not a failed capture.
     * Blocks the poll thread for at most [SCREENSHOT_WAIT_MS].
     */
    private fun takeScreenshotJpeg(): Shot? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        val result = AtomicReference<Shot?>(null)
        // Encode (bitmap copy + JPEG) off the main thread.
        val shotExecutor = Executor { runnable ->
            Thread(runnable, "nyi-screen-shot").start()
        }
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                shotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            result.set(encodeScreenshot(screenshot))
                        } catch (_: Exception) {
                            result.set(null)
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                },
            )
        } catch (_: Exception) {
            return null
        }
        return try {
            if (latch.await(SCREENSHOT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                result.get()
            } else {
                null
            }
        } catch (_: InterruptedException) {
            null
        }
    }

    private fun encodeScreenshot(screenshot: ScreenshotResult): Shot? {
        val buffer = screenshot.hardwareBuffer
        try {
            val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                ?: return null
            // Hardware bitmaps cannot be compressed reliably; copy to a
            // software bitmap first.
            val software = hardware.copy(Bitmap.Config.ARGB_8888, false)
                ?: return null
            val width = software.width
            val height = software.height
            val longest = max(width, height)
            val scaled = if (longest > MAX_IMAGE_SIDE) {
                val scale = MAX_IMAGE_SIDE.toFloat() / longest
                Bitmap.createScaledBitmap(
                    software,
                    (width * scale).roundToInt().coerceAtLeast(1),
                    (height * scale).roundToInt().coerceAtLeast(1),
                    true,
                )
            } else {
                software
            }
            val bytes = ByteArrayOutputStream()
            val ok = scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bytes)
            if (scaled !== software) scaled.recycle()
            software.recycle()
            if (!ok || bytes.size() == 0) return null
            return Shot(
                width = width,
                height = height,
                imageB64 = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP),
            )
        } finally {
            buffer.close()
        }
    }

    // ---- HTTP (same shape as RoutineApi: 127.0.0.1 + X-Agent-Token) ----

    private fun postResult(json: String, token: String?) {
        var connection: HttpURLConnection? = null
        try {
            connection = open(RESULT_URL, token, readTimeoutMs = 15_000).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            connection.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            // Drain so the server sees a clean close; status is not
            // actionable here (a rejected result cannot be retried
            // usefully — the request id will have timed out server-side).
            val status = connection.responseCode
            try {
                (if (status in 200..299) connection.inputStream
                else connection.errorStream)?.readBytes()
            } catch (_: IOException) {
                // ignore
            }
        } finally {
            connection?.disconnect()
        }
    }

    private fun open(url: String, token: String?, readTimeoutMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = readTimeoutMs
            instanceFollowRedirects = false
            useCaches = false
            if (!token.isNullOrBlank()) setRequestProperty("X-Agent-Token", token)
        }

    private companion object {
        const val NEXT_URL = "http://127.0.0.1:8080/api/screen/next"
        const val RESULT_URL = "http://127.0.0.1:8080/api/screen/result"

        // Server holds the poll open; allow generous headroom, then the
        // loop simply re-polls. A read timeout surfaces as IOException
        // and takes the backoff path once — acceptable.
        const val LONG_POLL_READ_MS = 40_000
        const val IDLE_PAUSE_MS = 300L
        const val ERROR_BACKOFF_MS = 5_000L

        const val MAX_ELEMENTS = 80
        const val MAX_VISITED = 2_000
        const val MAX_TEXT_CHARS = 200
        const val MAX_IMAGE_SIDE = 1280
        const val JPEG_QUALITY = 80
        const val SCREENSHOT_WAIT_MS = 5_000L
    }
}
