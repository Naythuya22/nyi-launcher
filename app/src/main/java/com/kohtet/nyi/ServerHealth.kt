package com.kohtet.nyi

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Health check for the local ညီ server.
 *
 * Any HTTP response at all — even 401 (login needed) or a redirect —
 * proves the server process is alive. Only a connection failure or
 * timeout means "down". We never read the body and never follow
 * redirects; this is a liveness probe, not a page load.
 *
 * Must be called off the main thread.
 */
object ServerHealth {

    fun probe(url: String = NyiServer.URL, timeoutMs: Int = 1_500): ProbeResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                useCaches = false
            }
            connection.responseCode // forces the request; any status = alive
            ProbeResult.UP
        } catch (_: IOException) {
            ProbeResult.DOWN
        } finally {
            connection?.disconnect()
        }
    }
}
