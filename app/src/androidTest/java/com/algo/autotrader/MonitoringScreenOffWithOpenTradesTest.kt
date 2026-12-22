package com.algo.autotrader

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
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
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val executionPrefs = context.getSharedPreferences("algo_trade_execution", Context.MODE_PRIVATE)
        val monitoringPrefs = context.getSharedPreferences("monitoring_state", Context.MODE_PRIVATE)
        val serviceComponent = ComponentName(context, MonitoringForegroundService::class.java)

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(start)
            } else {
                context.startService(start)
            }

            assertTrue("Service did not enter foreground before screen-off", waitForForeground(manager, serviceComponent, true))

            // KEYCODE_SLEEP (223) requests display-off; KEYCODE_WAKEUP (224) restores it in finally.
            runShell(instrumentation, "input keyevent 223")
            assertTrue("Emulator display did not turn off", waitForScreen(power, interactive = false))

            // Keep the display off for a short interval and verify service + all four records.
            SystemClock.sleep(2500L)
            assertFalse("Display unexpectedly became interactive", power.isInteractive)
            assertTrue("Foreground monitoring service stopped while screen was off", waitForForeground(manager, serviceComponent, true))
            assertEquals("Protected trade records changed or disappeared during screen-off", 4, protectedRecordCount(executionPrefs))
            assertTrue("Monitoring intent was not retained", monitoringPrefs.getBoolean("monitoring_wanted", false))
        } finally {
            runShell(instrumentation, "input keyevent 224")
            val stop = Intent(context, MonitoringForegroundService::class.java)
                .setAction(MonitoringForegroundService.ACTION_STOP)
            context.startService(stop)
            waitForForeground(manager, serviceComponent, false)
            executionPrefs.edit().clear().commit()
        }
    }

    private fun protectedRecordCount(prefs: android.content.SharedPreferences): Int =
        prefs.all.entries.count { (key, value) ->
            key.startsWith("trade:") && value is String &&
                runCatching { JSONObject(value).optString("state") == "PROTECTED" }.getOrDefault(false)
        }

    private fun waitForForeground(
        manager: ActivityManager,
        component: ComponentName,
        expected: Boolean
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        do {
            val service = manager.getRunningServices(Int.MAX_VALUE).firstOrNull { it.service == component }
            if (expected && service?.foreground == true) return true
            if (!expected && service == null) return true
            SystemClock.sleep(100L)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun waitForScreen(power: PowerManager, interactive: Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 8_000L
        do {
            if (power.isInteractive == interactive) return true
            SystemClock.sleep(100L)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun runShell(instrumentation: android.app.Instrumentation, command: String) {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
        descriptor.close()
    }
}
