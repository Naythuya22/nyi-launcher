package com.kohtet.nyi

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * HTTP client for ညီ's routine endpoints (Release 36 server side).
 *
 *   GET  /api/routines          -> schedule JSON
 *   POST /api/routines/trigger  -> WAV of ညီ speaking its own composed line
 *
 * Auth is the same X-Agent-Token the web UI uses. Compose + TTS can take
 * 10-60 s (LLM round trip, first ONNX load), so the trigger read timeout
 * is generous. Failures are returned honestly with the server's reason —
 * there is no substitute/template line, by the owner's decision.
 *
 * All calls block; call off the main thread.
 */
object RoutineApi {

    private const val ROUTINES_URL = "http://127.0.0.1:8080/api/routines"
    private const val TRIGGER_URL = "http://127.0.0.1:8080/api/routines/trigger"

    sealed interface TriggerResult {
        data class Audio(val wav: ByteArray) : TriggerResult
        data class Failure(val status: Int, val reason: String) : TriggerResult
    }

    /** Raw schedule JSON, or null if unreachable / unauthorized / bad. */
    fun fetchScheduleJson(token: String?): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = open(ROUTINES_URL, token, readTimeoutMs = 10_000)
            if (connection.responseCode != 200) return null
            connection.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } catch (_: IOException) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Ask ညီ to compose + speak one routine line. Retries once on 502
     * (compose/TTS failure is often a transient provider hiccup); 503
     * (voice model missing) and 400 are not retried — they will not fix
     * themselves in five seconds.
     */
    fun trigger(kind: RoutineKind, token: String?): TriggerResult {
        var last: TriggerResult.Failure =
            TriggerResult.Failure(-1, "no attempt made")
        repeat(2) { attempt ->
            when (val result = triggerOnce(kind, token)) {
                is TriggerResult.Audio -> return result
                is TriggerResult.Failure -> {
                    last = result
                    if (result.status != 502 && result.status != -1) return result
                    if (attempt == 0) Thread.sleep(5_000)
                }
            }
        }
        return last
    }

    private fun triggerOnce(kind: RoutineKind, token: String?): TriggerResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = open(TRIGGER_URL, token, readTimeoutMs = 120_000).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val body = "{\"kind\":\"${kind.wire}\"}".toByteArray(Charsets.UTF_8)
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status == 200) {
                val wav = connection.inputStream.readBytes()
                if (wav.size > 44) { // bigger than a bare WAV header
                    TriggerResult.Audio(wav)
                } else {
                    TriggerResult.Failure(status, "empty audio from server")
                }
            } else {
                val reason = try {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.readText()
                        ?.take(300) ?: "HTTP $status"
                } catch (_: IOException) {
                    "HTTP $status"
                }
                TriggerResult.Failure(status, reason)
            }
        } catch (e: IOException) {
            TriggerResult.Failure(-1, "server unreachable: ${e.message}")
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
}
