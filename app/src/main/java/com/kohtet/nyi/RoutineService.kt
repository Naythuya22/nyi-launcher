package com.kohtet.nyi

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.concurrent.Executors

/**
 * Plays one routine line with the screen off.
 *
 * Flow: foreground notification up -> make sure the ညီ server is awake
 * (Termux RUN_COMMAND, same as a launcher tap) -> POST trigger, ညီ
 * composes its own Burmese line and returns WAV -> play it loud on the
 * alarm stream (wake) or media stream (meals/bedtime) -> wake repeats
 * every 5 minutes up to 3 plays unless dismissed/opened.
 *
 * Failure is honest: a Burmese failure notification + local log, never
 * a substitute template voice (owner's decision).
 */
class RoutineService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val kind = RoutineKind.fromWire(intent?.getStringExtra(AlarmScheduler.EXTRA_KIND))
        if (kind == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startForegroundWith(kind, getString(R.string.routine_preparing))
        executor.execute {
            try {
                runRoutine(kind)
            } catch (e: Exception) {
                RoutineStore.log(this, "routine ${kind.wire} crashed: ${e.message}")
                showFailure(kind, e.message ?: "unknown error")
            } finally {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        player?.release()
        player = null
        releaseWakeLock()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun runRoutine(kind: RoutineKind) {
        acquireWakeLock()
        RoutineStore.log(this, "routine ${kind.wire}: starting, ensuring server")
        when (val outcome = TermuxWake.ensureServerUpDetailed(this)) {
            TermuxWake.WakeOutcome.ALREADY_UP,
            TermuxWake.WakeOutcome.WOKE ->
                RoutineStore.log(this, "routine ${kind.wire}: server ready ($outcome)")
            else -> {
                RoutineStore.log(
                    this, "routine ${kind.wire}: server wake failed: $outcome")
                showFailure(kind, getString(when (outcome) {
                    TermuxWake.WakeOutcome.PERMISSION_DENIED ->
                        R.string.routine_fail_permission
                    TermuxWake.WakeOutcome.TERMUX_MISSING ->
                        R.string.routine_fail_termux_missing
                    TermuxWake.WakeOutcome.REFUSED ->
                        R.string.routine_fail_refused
                    else -> R.string.routine_fail_timeout
                }))
                return
            }
        }
        RoutineStore.log(this, "routine ${kind.wire}: requesting trigger")
        when (val result = RoutineApi.trigger(kind, RoutineStore.token(this))) {
            is RoutineApi.TriggerResult.Audio -> {
                val played = playWav(kind, result.wav)
                if (!played) {
                    // One retry play of the same audio, then honest failure.
                    RoutineStore.log(this, "routine ${kind.wire}: playback failed, retrying once")
                    if (!playWav(kind, result.wav)) {
                        showFailure(kind, getString(R.string.routine_fail_playback))
                        return
                    }
                }
                RoutineStore.log(this, "routine ${kind.wire}: played")
                if (kind == RoutineKind.WAKE) {
                    val plays = RoutineStore.recordWakePlay(this)
                    if (RepeatPolicy.shouldRepeat(kind, plays, RoutineStore.wakeDismissed(this))) {
                        AlarmScheduler.armWakeRepeat(this)
                    }
                }
            }
            is RoutineApi.TriggerResult.Failure -> {
                RoutineStore.log(
                    this,
                    "routine ${kind.wire}: trigger failed ${result.status} ${result.reason}"
                )
                showFailure(kind, result.reason)
            }
        }
    }

    /** Play WAV bytes to completion. Returns true only if it finished. */
    private fun playWav(kind: RoutineKind, wav: ByteArray): Boolean {
        val file = File(cacheDir, "routine-${kind.wire}.wav")
        return try {
            file.writeBytes(wav)
            ensureAudible(kind)
            val done = Object()
            var completed = false
            var failed = false
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(
                        if (kind == RoutineKind.WAKE) AudioAttributes.USAGE_ALARM
                        else AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                synchronized(done) { completed = true; done.notifyAll() }
            }
            mp.setOnErrorListener { _, what, extra ->
                RoutineStore.log(this, "MediaPlayer error what=$what extra=$extra")
                synchronized(done) { failed = true; done.notifyAll() }
                true
            }
            mp.prepare()
            mp.start()
            synchronized(done) {
                // A spoken line is seconds; 3 minutes means something hung.
                done.wait(180_000)
            }
            mp.release()
            if (player === mp) player = null
            completed && !failed
        } catch (e: Exception) {
            RoutineStore.log(this, "playback exception: ${e.message}")
            false
        }
    }

    /**
     * A wake line nobody hears is a failed alarm. If the relevant stream
     * is near-silent, raise it — the owner's volume setting is respected
     * whenever it is already audible.
     */
    private fun ensureAudible(kind: RoutineKind) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = if (kind == RoutineKind.WAKE) {
            AudioManager.STREAM_ALARM
        } else {
            AudioManager.STREAM_MUSIC
        }
        val max = audio.getStreamMaxVolume(stream)
        val current = audio.getStreamVolume(stream)
        val floor = (max * if (kind == RoutineKind.WAKE) 0.8 else 0.5).toInt()
        if (current < floor) {
            audio.setStreamVolume(stream, floor, 0)
            RoutineStore.log(this, "raised stream $stream volume $current -> $floor")
        }
    }

    // ---- notifications ----

    private fun startForegroundWith(kind: RoutineKind, text: String) {
        ensureChannel()
        val notification = baseNotification(kind, text).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showFailure(kind: RoutineKind, reason: String) {
        ensureChannel()
        val builder = baseNotification(
            kind,
            getString(R.string.routine_failed, kind.labelMy, reason.take(160))
        ).setOngoing(false)
        if (kind == RoutineKind.WAKE) {
            // v0.8: a silent failure notification does not wake anyone.
            // Wake failures ride the alarm-sound channel AND play the
            // system alarm tone directly (channel sound alone can be
            // muted per-channel by the OS/user).
            ensureAlarmFailChannel()
            builder.setChannelId(ALARM_FAIL_CHANNEL_ID)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(FAILURE_NOTIFICATION_ID, builder.build())
        if (kind == RoutineKind.WAKE) playFailAlarm()
    }

    /** Play the system alarm tone ~15 s on the alarm stream. */
    private fun playFailAlarm() {
        try {
            ensureAudible(RoutineKind.WAKE)
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: return
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            mp.setDataSource(this, uri)
            mp.isLooping = true
            mp.prepare()
            mp.start()
            RoutineStore.log(this, "wake failure: playing alarm tone")
            Thread.sleep(FAIL_ALARM_MS)
            try { mp.stop() } catch (_: Exception) {}
            mp.release()
            if (player === mp) player = null
        } catch (e: Exception) {
            RoutineStore.log(this, "wake failure alarm tone failed: ${e.message}")
        }
    }

    private fun ensureAlarmFailChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(ALARM_FAIL_CHANNEL_ID) == null) {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            manager.createNotificationChannel(
                NotificationChannel(
                    ALARM_FAIL_CHANNEL_ID,
                    getString(R.string.routine_alarm_fail_channel_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = getString(R.string.routine_channel_description)
                    if (uri != null) {
                        setSound(
                            uri,
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                    }
                }
            )
        }
    }

    private fun baseNotification(kind: RoutineKind, text: String): NotificationCompat.Builder {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(getString(R.string.routine_notification_title, kind.labelMy))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
        if (kind == RoutineKind.WAKE) {
            val dismissIntent = PendingIntent.getBroadcast(
                this, 1,
                Intent(this, RoutineReceiver::class.java)
                    .setAction(AlarmScheduler.ACTION_DISMISS),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.routine_dismiss),
                dismissIntent
            )
        }
        return builder
    }

    private fun ensureChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.routine_channel_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = getString(R.string.routine_channel_description)
                    setSound(null, null) // the WAV itself is the sound
                }
            )
        }
    }

    private fun acquireWakeLock() {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "nyi:routine"
        ).apply { acquire(10 * 60 * 1000L) }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private companion object {
        const val CHANNEL_ID = "nyi_routines"
        const val NOTIFICATION_ID = 2001
        const val FAILURE_NOTIFICATION_ID = 2002
        const val ALARM_FAIL_CHANNEL_ID = "nyi_wake_fail_alarm"
        const val FAIL_ALARM_MS = 15_000L
    }
}
