package com.kohtet.nyi

import android.content.ActivityNotFoundException
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import java.io.File

/**
 * v0.10.0 wake setup + log screen. One place for the owner to grant
 * battery exemption / autostart / exact alarm and to read the wake
 * log on the phone (no Termux needed to diagnose).
 * NOTE: Termux also needs allow-external-apps=true in
 * ~/.termux/termux.properties for RUN_COMMAND to work at all.
 */
class WakeSetupActivity : ComponentActivity() {

    private lateinit var status: TextView
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply { textSize = 16f }
        column.addView(status)
        column.addView(button("Battery ကန့်သတ်မှု ဖယ်ရန်") {
            startSafely(WakeSetup.batteryExemptionIntent(this)) {
                startSafely(WakeSetup.batterySettingsIntent()) { }
            }
        })
        column.addView(button("Autostart ဖွင့်ရန် (HyperOS)") {
            var opened = false
            for (intent in WakeSetup.autostartIntents()) {
                if (startSafely(intent) { }) { opened = true; break }
            }
            if (!opened) startSafely(WakeSetup.appDetailsIntent(this)) { }
        })
        column.addView(button("Exact alarm ခွင့်ပြုရန်") {
            startSafely(WakeSetup.exactAlarmIntent(this)) { }
        })
        column.addView(button("App settings ဖွင့်ရန်") {
            startSafely(WakeSetup.appDetailsIntent(this)) { }
        })
        column.addView(button("Log ပြန်ဖတ်ရန်") { refresh() })
        logView = TextView(this).apply { textSize = 12f }
        column.addView(logView)
        setContentView(ScrollView(this).apply {
            addView(
                column,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }

    private fun startSafely(intent: android.content.Intent, fallback: () -> Unit): Boolean =
        try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            fallback()
            false
        } catch (_: SecurityException) {
            fallback()
            false
        }

    private fun refresh() {
        val battery = WakeSetup.isIgnoringBatteryOptimizations(this)
        val exact = AlarmScheduler.canScheduleExact(this)
        val perm = TermuxWake.hasPermission(this)
        status.text = "နှိုးစနစ် အခြေအနေ\n" +
            "Battery ကန့်သတ်မှု ဖယ်ပြီး: " + yesNo(battery) + "\n" +
            "Exact alarm: " + yesNo(exact) + "\n" +
            "Termux RUN_COMMAND: " + yesNo(perm) + "\n" +
            "Termux မှာ allow-external-apps=true လိုတယ်\n"
        val file = File(filesDir, "routine-log.txt")
        logView.text = if (file.exists()) {
            file.readText().takeLast(12_000)
        } else {
            "log မရှိသေးဘူး"
        }
    }

    private fun yesNo(value: Boolean): String = if (value) "ရပြီ" else "မရသေး"
}
