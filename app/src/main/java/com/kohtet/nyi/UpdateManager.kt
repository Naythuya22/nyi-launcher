package com.kohtet.nyi

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Android side of the in-app updater (v0.4): dialogs, the version.json
 * fetch, the APK download with percentage, and the installer intent.
 * Decisions live in [Updater] (unit-tested).
 *
 * Manual only, POS-style: the owner opens the web UI's hamburger
 * menu and taps "check" there (v0.5; the native overlay button
 * covered the chat and was removed), and only then does anything
 * touch the network. The menu reaches this class through
 * [NyiNativeBridge]; dialogs/download/install stay native.
 * The APK lands in cacheDir/updates and is handed to the system
 * installer through FileProvider — this app never installs silently.
 * If Android has not granted "install unknown apps" yet, the owner
 * is guided to that settings toggle and can tap update again after;
 * the downloaded file is kept, so nothing re-downloads.
 */
class UpdateManager(private val activity: Activity) {

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var busy = false

    @Volatile
    private var cancelDownload = false

    /**
     * Last successful version.json fetch, so the web menu's
     * install tap can go straight to the offer dialog without
     * re-checking. Only ever set from a validated parse.
     */
    @Volatile
    private var lastChecked: UpdateInfo? = null

    fun close() {
        cancelDownload = true
        ioExecutor.shutdownNow()
    }

    fun currentVersion(): String = try {
        activity.packageManager.getPackageInfo(activity.packageName, 0)
            .versionName ?: "0.0.0"
    } catch (_: Exception) {
        "0.0.0"
    }

    /**
     * Bridge entry point (web menu "check"): fetch version.json on
     * IO, cache it, deliver on the main thread. Null = fetch/parse
     * failed. While a dialog/download is busy the single IO thread
     * is occupied, so answer from cache instead of queueing behind
     * a download; no cache then reads as a failed check.
     */
    fun checkUpdateAsync(onResult: (UpdateInfo?) -> Unit) {
        if (busy) {
            val cached = lastChecked
            mainHandler.post { onResult(cached) }
            return
        }
        try {
            ioExecutor.execute {
                val info = fetchVersionInfo()
                if (info != null) lastChecked = info
                mainHandler.post { onResult(info) }
            }
        } catch (_: Exception) {
            // Executor already shut down (activity dying): report a
            // failed check instead of throwing on the binder thread.
            mainHandler.post { onResult(null) }
        }
    }

    /**
     * Bridge entry point (web menu "install"): main thread only.
     * Offers the cached check when it is a real update; otherwise
     * re-checks with the native progress dialog and offers from
     * there. Either way the owner still confirms the download in
     * a native dialog and the system installer confirms the rest.
     */
    fun installCachedOrRecheck() {
        if (busy) return
        val cached = lastChecked
        if (cached != null && Updater.isUpdateAvailable(currentVersion(), cached)) {
            offerDownload(cached)
        } else {
            checkForUpdate()
        }
    }

    private fun checkForUpdate() {
        if (busy) return
        busy = true
        val dialog = progressDialog(
            activity.getString(R.string.update_checking), cancelable = false
        )
        ioExecutor.execute {
            val info = fetchVersionInfo()
            if (info != null) lastChecked = info
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                dialog.dismiss()
                busy = false
                when {
                    info == null -> messageDialog(
                        activity.getString(R.string.update_check_failed)
                    )
                    Updater.isUpdateAvailable(currentVersion(), info) ->
                        offerDownload(info)
                    else -> messageDialog(
                        activity.getString(
                            R.string.update_up_to_date, currentVersion()
                        )
                    )
                }
            }
        }
    }

    private fun offerDownload(info: UpdateInfo) {
        val alreadyDownloaded = apkFile(info).let { it.exists() && it.length() > 0 }
        val headline = activity.getString(
            R.string.update_available, info.version, currentVersion()
        )
        AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setMessage(
                if (info.notes.isBlank()) headline
                else headline + "\n\n" + info.notes
            )
            .setPositiveButton(
                if (alreadyDownloaded) R.string.update_install
                else R.string.update_download
            ) { _, _ ->
                if (alreadyDownloaded) install(info) else download(info)
            }
            .setNegativeButton(R.string.update_close, null)
            .show()
    }

    private fun download(info: UpdateInfo) {
        busy = true
        cancelDownload = false
        val bar = ProgressBar(
            activity, null, android.R.attr.progressBarStyleHorizontal
        ).apply { max = 100 }
        val label = TextView(activity).apply {
            text = activity.getString(R.string.update_downloading, 0)
        }
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 32, 64, 16)
            addView(label)
            addView(bar)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setView(layout)
            .setNegativeButton(R.string.update_cancel) { _, _ ->
                cancelDownload = true
            }
            .setCancelable(false)
            .show()

        ioExecutor.execute {
            val result = downloadApk(info) { downloaded, total ->
                val percent = Updater.downloadPercent(downloaded, total)
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (percent != null) {
                        bar.progress = percent
                        label.text =
                            activity.getString(R.string.update_downloading, percent)
                    } else {
                        label.text = activity.getString(
                            R.string.update_downloading_bytes, downloaded / 1024
                        )
                    }
                }
            }
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                dialog.dismiss()
                busy = false
                when (result) {
                    DownloadResult.OK -> install(info)
                    DownloadResult.CANCELLED -> Unit // owner chose to stop
                    DownloadResult.FAILED -> messageDialog(
                        activity.getString(R.string.update_download_failed)
                    )
                }
            }
        }
    }

    private enum class DownloadResult { OK, CANCELLED, FAILED }

    private fun apkFile(info: UpdateInfo): File =
        File(File(activity.cacheDir, "updates"), Updater.apkFileName(info.version))

    /** Blocking download; progress callback on this thread. */
    private fun downloadApk(
        info: UpdateInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): DownloadResult {
        val target = apkFile(info)
        val partial = File(target.parentFile, target.name + ".part")
        var connection: HttpURLConnection? = null
        return try {
            target.parentFile?.mkdirs()
            connection = openConnection(info.apkUrl)
            if (connection.responseCode !in 200..299) return DownloadResult.FAILED
            val total = connection.contentLengthLong
            var downloaded = 0L
            connection.inputStream.use { input ->
                FileOutputStream(partial).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelDownload) {
                            partial.delete()
                            return DownloadResult.CANCELLED
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, total)
                    }
                }
            }
            // An APK is a zip: refuse anything that is not one, so an
            // error page can never reach the installer.
            val magic = ByteArray(2)
            val magicRead = partial.inputStream().use { it.read(magic) }
            if (downloaded == 0L || magicRead < 2 ||
                magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte()
            ) {
                partial.delete()
                return DownloadResult.FAILED
            }
            if (target.exists()) target.delete()
            if (!partial.renameTo(target)) {
                partial.delete()
                return DownloadResult.FAILED
            }
            DownloadResult.OK
        } catch (_: Exception) {
            partial.delete()
            DownloadResult.FAILED
        } finally {
            connection?.disconnect()
        }
    }

    private fun install(info: UpdateInfo) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            // Guide to the toggle; the downloaded APK stays cached, so
            // tapping update again afterwards goes straight to install.
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_title)
                .setMessage(R.string.update_install_permission)
                .setPositiveButton(R.string.update_open_settings) { _, _ ->
                    try {
                        activity.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${activity.packageName}")
                            )
                        )
                    } catch (_: ActivityNotFoundException) {
                    }
                }
                .setNegativeButton(R.string.update_close, null)
                .show()
            return
        }
        val file = apkFile(info)
        val uri = FileProvider.getUriForFile(
            activity, "${activity.packageName}.fileprovider", file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            messageDialog(activity.getString(R.string.update_install_failed))
        }
    }

    /** Blocking version.json fetch; null on any failure. */
    private fun fetchVersionInfo(): UpdateInfo? {
        var connection: HttpURLConnection? = null
        return try {
            connection = openConnection(Updater.VERSION_JSON_URL)
            if (connection.responseCode !in 200..299) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            Updater.parseVersionJson(body)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun openConnection(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "nyi-launcher")
        }

    private fun progressDialog(message: String, cancelable: Boolean): AlertDialog {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 32, 64, 16)
            addView(ProgressBar(activity))
            addView(TextView(activity).apply { text = message })
        }
        return AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setView(layout)
            .setCancelable(cancelable)
            .show()
    }

    private fun messageDialog(message: String) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setMessage(message)
            .setPositiveButton(R.string.update_close, null)
            .show()
    }
}
