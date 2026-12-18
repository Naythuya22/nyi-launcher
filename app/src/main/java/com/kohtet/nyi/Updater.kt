package com.kohtet.nyi

/**
 * In-app updater logic (v0.4), pure so it is unit-tested.
 *
 * The owner asked for POS-style updating: check from inside the app,
 * download with a percentage, hand the APK to the system installer.
 * Manual check only — nothing downloads or installs on its own.
 *
 * CI publishes `version.json` next to every release APK:
 * `{"version":"0.5.0","apkUrl":"https://github.com/.../nyi-launcher.apk","notes":"..."}`
 * and `releases/latest/download/version.json` always points at the
 * newest one. The Android side (network, dialogs, installer intent)
 * lives in [UpdateManager]; this file only decides.
 *
 * v0.5: the check entry point moved from a native overlay button
 * (it covered the chat — owner feedback 2026-12-10) into the web
 * UI's hamburger menu, reached through [NyiNativeBridge]. The
 * `notes` field carries the release notes the menu renders.
 */
data class UpdateInfo(
    val version: String,
    val apkUrl: String,
    /** Release notes for the web UI menu; "" when CI sent none. */
    val notes: String = ""
)

object Updater {

    const val VERSION_JSON_URL =
        "https://github.com/Naythuya22/nyi-launcher/releases/latest/download/version.json"

    /**
     * v0.8.1: the APK URL is pinned to this repo, not just github.com,
     * so a tampered version.json cannot point the installer at
     * another account's release.
     */
    const val APK_URL_PREFIX =
        "https://github.com/Naythuya22/nyi-launcher/"

    /** Notes are menu text, not a document; cap what we carry/render. */
    const val MAX_NOTES_LENGTH = 2000

    /**
     * Parse CI's version.json. Returns null on anything unexpected —
     * a malformed payload must read as "check failed", never as a
     * phantom update. The APK URL must be HTTPS under this repo
     * ([APK_URL_PREFIX]), the only place our releases live.
     */
    fun parseVersionJson(json: String): UpdateInfo? {
        val root = MiniJson.parse(json) as? Map<*, *> ?: return null
        val version = (root["version"] as? String)?.trim()?.removePrefix("v")
            ?: return null
        val apkUrl = (root["apkUrl"] as? String)?.trim() ?: return null
        if (parseVersion(version) == null) return null
        if (!apkUrl.startsWith(APK_URL_PREFIX)) return null
        // Notes are optional display text: absent or non-string reads
        // as "", never as a failed check. Oversized notes truncate.
        val notes = (root["notes"] as? String)?.take(MAX_NOTES_LENGTH) ?: ""
        return UpdateInfo(version, apkUrl, notes)
    }

    /** "0.4.0" -> [0, 4, 0]; null if any part is not a plain number. */
    fun parseVersion(version: String): List<Int>? {
        val parts = version.trim().removePrefix("v").split(".")
        if (parts.isEmpty() || parts.size > 4) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        if (numbers.any { it < 0 }) return null
        return numbers
    }

    /**
     * Compare two dotted versions: negative if [a] is older, 0 if
     * equal, positive if [a] is newer. Missing parts count as 0, so
     * "0.4" equals "0.4.0". Unparseable input compares equal — never
     * offer an update we cannot reason about.
     */
    fun compareVersions(a: String, b: String): Int {
        val left = parseVersion(a) ?: return 0
        val right = parseVersion(b) ?: return 0
        val length = maxOf(left.size, right.size)
        for (i in 0 until length) {
            val diff = left.getOrElse(i) { 0 } - right.getOrElse(i) { 0 }
            if (diff != 0) return diff
        }
        return 0
    }

    fun isUpdateAvailable(currentVersion: String, latest: UpdateInfo): Boolean =
        compareVersions(latest.version, currentVersion) > 0

    /**
     * Download percentage 0..100, or null when the server did not
     * send a content length (show bytes instead of a fake percent).
     */
    fun downloadPercent(downloadedBytes: Long, totalBytes: Long): Int? {
        if (totalBytes <= 0) return null
        val percent = downloadedBytes * 100 / totalBytes
        return percent.coerceIn(0, 100).toInt()
    }

    /** Cache file name for a downloaded release; version is pre-validated. */
    fun apkFileName(version: String): String =
        "nyi-launcher-${version.filter { it.isDigit() || it == '.' }}.apk"
}
