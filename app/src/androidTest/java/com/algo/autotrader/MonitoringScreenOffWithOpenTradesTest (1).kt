package com.algo.autotrader

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream

/**
 * Emulator/device test. It turns the display off while the user-started
 * foreground monitoring service is running and four protected trade records
 * are present. No Binance credentials or network order submissions are used.
 *
 * Scope: validates service/process-side persistence during screen-off. It does
 * not simulate Binance OCO fills or prove survival after Force Stop/process kill.
 */
@RunWith(AndroidJUnit4::class)
class MonitoringScreenOffWithOpenTradesTest {

    @Test
    fun screenOff_withFourProtectedTradeRecords_keepsMonitoringServiceAndRecords() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val executionPrefs = context.getSharedPreferences("algo_trade_execution", Context.MODE_PRIVATE)
        val monitoringPrefs = context.getSharedPreferences("monitoring_state", Context.MODE_PRIVATE)
        monitoringPrefs.edit().putString("csv_symbols", "[\"BTCUSDT\",\"ETHUSDT\"]").commit()

        // Explicitly keep live execution disabled. These are local fake records only.
        executionPrefs.edit().clear().putBoolean("live_trading_enabled", false).commit()
        repeat(4) { index ->
            val id = "screen-off-test-${index + 1}"
            val record = JSONObject().apply {
                put("signalId", id)
                put("symbol", listOf("BTCUSDT", "ETHUSDT", "BNBUSDT", "SOLUSDT")[index])
                put("state", "PROTECTED")
                put("listClientOrderId", "fake-oco-client-${index + 1}")
                put("orderListId", 900001 + index)
            }
            executionPrefs.edit().putString("trade:$id", record.toString()).commit()
        }
        assertEquals(4, protectedRecordCount(executionPrefs))

        val start = Intent(context, MonitoringForegroundService::class.java)
            .setAction(MonitoringForegroundService.ACTION_START)
        try {
            context.startForegroundService(start)

            assertTrue(
                "Monitoring service did not enter foreground before screen-off. Service dump: ${serviceDump(instrumentation, context.packageName)}",
                waitForForegroundService(instrumentation, context.packageName, expected = true)
            )

            // KEYCODE_SLEEP (223) requests display-off; KEYCODE_WAKEUP (224) restores it in finally.
            runShell(instrumentation, "input keyevent 223")
            assertTrue("Emulator display did not turn off", waitForScreen(power, interactive = false))

            // Keep the display off for a short interval and verify service + all four records.
            SystemClock.sleep(2500L)
            assertFalse("Display unexpectedly became interactive", power.isInteractive)
            assertTrue(
                "Monitoring service left foreground while screen was off. Service dump: ${serviceDump(instrumentation, context.packageName)}",
                waitForForegroundService(instrumentation, context.packageName, expected = true)
            )
            assertEquals("Protected trade records changed or disappeared during screen-off", 4, protectedRecordCount(executionPrefs))
            assertTrue("Monitoring intent was not retained", monitoringPrefs.getBoolean("monitoring_wanted", false))
        } finally {
            runShell(instrumentation, "input keyevent 224")
            val stop = Intent(context, MonitoringForegroundService::class.java)
                .setAction(MonitoringForegroundService.ACTION_STOP)
            context.startService(stop)
            executionPrefs.edit().clear().commit()
            monitoringPrefs.edit().remove("csv_symbols").commit()
        }
    }

    private fun protectedRecordCount(prefs: android.content.SharedPreferences): Int =
        prefs.all.entries.count { (key, value) ->
            key.startsWith("trade:") && value is String &&
                runCatching { JSONObject(value).optString("state") == "PROTECTED" }.getOrDefault(false)
        }

    /**
     * NotificationManager.activeNotifications is not a reliable foreground-service
     * signal on API 33+ when POST_NOTIFICATIONS is denied. Inspect ActivityManager's
     * service record instead; this reports the actual foreground-service state.
     */
    private fun waitForForegroundService(
        instrumentation: android.app.Instrumentation,
        packageName: String,
        expected: Boolean
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        do {
            val dump = serviceDump(instrumentation, packageName)
            val marker = dump.indexOf("MonitoringForegroundService")
            val serviceBlock = if (marker >= 0) {
                val next = dump.indexOf("* ServiceRecord{", marker + 1)
                dump.substring(marker, if (next >= 0) next else dump.length)
            } else ""
            val foreground = serviceBlock.contains("isForeground=true") ||
                serviceBlock.contains("foregroundId=4107")
            if (foreground == expected) return true
            SystemClock.sleep(250L)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun serviceDump(
        instrumentation: android.app.Instrumentation,
        packageName: String
    ): String = runShell(instrumentation, "dumpsys activity services $packageName")

    private fun waitForScreen(power: PowerManager, interactive: Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 8_000L
        do {
            if (power.isInteractive == interactive) return true
            SystemClock.sleep(100L)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun runShell(instrumentation: android.app.Instrumentation, command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return try {
            FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
        } finally {
            descriptor.close()
        }
    }
}
