package com.kohtet.nyi

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Voice input recording + STT upload (v0.6, server Release 39).
 *
 * The web UI's floating mic calls NyiNative.startRecording() /
 * stopRecording(). Native records 16 kHz mono 16-bit PCM with
 * AudioRecord (exactly what the freococo model eats), wraps it in a
 * WAV, POSTs it to ညီ's /api/stt with the captured auth token, and
 * reports back via window.__nyiSttResult({text,error}). The
 * transcript only fills the composer — never auto-sent.
 *
 * Caps mirror the server contract: 60 s max (auto-stop), so a
 * forgotten recording cannot grow unbounded or be rejected whole.
 */
object WavEncoder {

    const val SAMPLE_RATE = 16000
    const val MAX_SECONDS = 60
    const val MAX_SAMPLES = SAMPLE_RATE * MAX_SECONDS

    /** 16-bit mono PCM samples -> complete WAV file bytes. */
    fun encode(samples: ShortArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val dataBytes = samples.size * 2
        val buffer = ByteBuffer.allocate(44 + dataBytes)
            .order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + dataBytes)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)                 // fmt chunk size
        buffer.putShort(1)                // PCM
        buffer.putShort(1)                // mono
        buffer.putInt(sampleRate)
        buffer.putInt(sampleRate * 2)     // byte rate
        buffer.putShort(2)                // block align
        buffer.putShort(16)               // bits per sample
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataBytes)
        for (s in samples) buffer.putShort(s)
        return buffer.array()
    }

    /** True when a recording has hit the 60 s cap and must stop. */
    fun atCap(sampleCount: Int): Boolean = sampleCount >= MAX_SAMPLES
}

/** HTTP client for POST /api/stt. Blocking; call off the main thread. */
object SttApi {

    private const val STT_URL = "http://127.0.0.1:8080/api/stt"

    sealed interface Result {
        data class Text(val text: String) : Result
        data class Failure(val status: Int, val reason: String) : Result
    }

    fun transcribe(wav: ByteArray, token: String?): Result {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(STT_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 60_000   // first model load ~1 s, inference <1 s
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "audio/wav")
                if (!token.isNullOrBlank()) {
                    setRequestProperty("X-Agent-Token", token.trim())
                }
            }
            connection.outputStream.use { it.write(wav) }
            val status = connection.responseCode
            val body = try {
                (if (status == 200) connection.inputStream
                 else connection.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            } catch (_: IOException) {
                ""
            }
            val fields = MiniJson.parse(body) as? Map<*, *>
            if (status == 200) {
                val text = fields?.get("text") as? String
                if (text != null) Result.Text(text)
                else Result.Failure(status, "bad STT response")
            } else {
                Result.Failure(
                    status,
                    (fields?.get("error") as? String) ?: "HTTP $status"
                )
            }
        } catch (e: IOException) {
            Result.Failure(-1, "server unreachable: ${e.message}")
        } finally {
            connection?.disconnect()
        }
    }
}


/**
 * Voice-activity detector for Live mode (v0.9): pure logic, no
 * Android — fed one RMS value per audio chunk with its duration.
 * Speech starts when RMS crosses [RMS_THRESHOLD]; the turn ends
 * after [SILENCE_MS] of quiet following at least [MIN_SPEECH_MS]
 * of speech. Hard cap [MAX_MS]; if nobody speaks within
 * [NO_SPEECH_MS] the turn ends empty so the UI can re-listen/idle
 * instead of hanging forever.
 */
class VadDetector {
    enum class Event { NONE, END_SPEECH, END_EMPTY, END_CAP }

    private var elapsedMs = 0L
    private var speechStartMs = -1L
    private var lastLoudMs = 0L

    val heardSpeech: Boolean get() = speechStartMs >= 0

    fun feed(rms: Double, chunkMs: Long): Event {
        elapsedMs += chunkMs
        if (rms > RMS_THRESHOLD) {
            if (speechStartMs < 0) speechStartMs = elapsedMs
            lastLoudMs = elapsedMs
        }
        if (elapsedMs >= MAX_MS) return Event.END_CAP
        if (speechStartMs < 0) {
            return if (elapsedMs >= NO_SPEECH_MS) Event.END_EMPTY
                   else Event.NONE
        }
        val speechSpan = lastLoudMs - speechStartMs
        if (speechSpan >= MIN_SPEECH_MS &&
            elapsedMs - lastLoudMs >= SILENCE_MS) {
            return Event.END_SPEECH
        }
        return Event.NONE
    }

    companion object {
        // ~0.02 of full scale, matching the web UI's RMS gate.
        const val RMS_THRESHOLD = 0.02
        const val SILENCE_MS = 1200L
        const val MIN_SPEECH_MS = 300L
        const val MAX_MS = 30_000L
        const val NO_SPEECH_MS = 15_000L

        /** RMS of 16-bit PCM samples, normalised to 0..1. */
        fun rms(samples: ShortArray, count: Int): Double {
            if (count <= 0) return 0.0
            var sum = 0.0
            for (i in 0 until count) {
                val v = samples[i] / 32768.0
                sum += v * v
            }
            return kotlin.math.sqrt(sum / count)
        }
    }
}

/**
 * One-shot AudioRecord capture. start() spawns the read loop;
 * stop() ends it and returns the WAV (or null if nothing usable).
 * Not thread-safe by design — the bridge serializes calls.
 */
class SttRecorder {

    @Volatile
    private var recording = false
    @Volatile
    private var liveMode = false
    @Volatile
    private var onAutoStop: (() -> Unit)? = null
    private var thread: Thread? = null
    private val pcm = ByteArrayOutputStream()

    val isRecording: Boolean get() = recording

    fun start(): Boolean = startInternal(live = false, onAutoStop = null)

    /**
     * Live mode (v0.9): VAD auto-stop. [onAutoStop] fires on the
     * record thread when silence/cap/no-speech ends the turn; the
     * bridge then calls stop() + uploads. Manual stopRecording
     * semantics are untouched.
     */
    fun startLive(onAutoStop: () -> Unit): Boolean =
        startInternal(live = true, onAutoStop = onAutoStop)

    /** False if the mic could not be opened (busy/denied upstream). */
    @SuppressLint("MissingPermission") // bridge checks RECORD_AUDIO first
    private fun startInternal(
        live: Boolean,
        onAutoStop: (() -> Unit)?
    ): Boolean {
        if (recording) return true
        val minBuffer = AudioRecord.getMinBufferSize(
            WavEncoder.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                WavEncoder.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, WavEncoder.SAMPLE_RATE) // ~0.5 s of headroom
            )
        } catch (_: Exception) {
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        synchronized(pcm) { pcm.reset() }
        liveMode = live
        this.onAutoStop = onAutoStop
        recording = true
        thread = Thread {
            val chunk = ShortArray(4096)
            val vad = if (live) VadDetector() else null
            var autoStopped = false
            try {
                record.startRecording()
                while (recording) {
                    val read = record.read(chunk, 0, chunk.size)
                    if (read <= 0) continue
                    synchronized(pcm) {
                        for (i in 0 until read) {
                            val s = chunk[i].toInt()
                            pcm.write(s and 0xFF)
                            pcm.write((s shr 8) and 0xFF)
                        }
                        if (WavEncoder.atCap(pcm.size() / 2)) recording = false
                    }
                    if (vad != null && recording) {
                        val chunkMs = read * 1000L / WavEncoder.SAMPLE_RATE
                        val ev = vad.feed(VadDetector.rms(chunk, read), chunkMs)
                        if (ev != VadDetector.Event.NONE) {
                            autoStopped = true
                            recording = false
                        }
                    }
                }
            } catch (_: Exception) {
                // Mic yanked mid-record: keep what we have; stop()
                // returns it and the server judges.
            } finally {
                try { record.stop() } catch (_: Exception) { }
                record.release()
                if (autoStopped) {
                    val cb = onAutoStop
                    this@SttRecorder.onAutoStop = null
                    cb?.invoke()
                }
            }
        }.apply { isDaemon = true; start() }
        return true
    }

    /** Ends capture; WAV bytes, or null if under ~0.3 s was captured. */
    fun stop(): ByteArray? {
        recording = false
        thread?.join(2_000)
        thread = null
        val raw = synchronized(pcm) { pcm.toByteArray() }
        val count = raw.size / 2
        if (count < WavEncoder.SAMPLE_RATE * 3 / 10) return null
        val samples = ShortArray(count)
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) samples[i] = buffer.short
        return WavEncoder.encode(samples)
    }

    /** Discard without producing audio (activity teardown). */
    fun cancel() {
        onAutoStop = null
        recording = false
        thread?.join(500)
        thread = null
        synchronized(pcm) { pcm.reset() }
    }
}
