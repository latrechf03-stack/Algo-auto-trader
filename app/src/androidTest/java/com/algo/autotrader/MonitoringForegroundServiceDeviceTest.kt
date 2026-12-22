package com.algo.autotrader

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs on an actual Android emulator/device (not Robolectric).
 * Verifies that Android accepts the foreground-service start and keeps the
 * service registered as a foreground service until it is explicitly stopped.
 * This does NOT claim that the WebView scanner survives process death.
 */
@RunWith(AndroidJUnit4::class)
class MonitoringForegroundServiceDeviceTest {

    @Test
    fun foregroundService_startsRemainsForegroundAndStopsExplicitly() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        context.getSharedPreferences("monitoring_state", Context.MODE_PRIVATE).edit()
            .putString("csv_symbols", "[\"BTCUSDT\",\"ETHUSDT\"]").commit()
        val startIntent = Intent(context, MonitoringForegroundService::class.java)
            .setAction(MonitoringForegroundService.ACTION_START)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(startIntent)
            } else {
                context.startService(startIntent)
            }

            assertTrue(
                "MonitoringForegroundService did not appear as a running foreground service",
                waitForService(manager, context, expectedForeground = true)
            )

            val updateIntent = Intent(context, MonitoringForegroundService::class.java)
                .setAction(MonitoringForegroundService.ACTION_UPDATE)
                .putExtra(
                    MonitoringForegroundService.EXTRA_STATS,
                    """{"timeframe":"4H","qualified":"2","countdown":"00:00:07","oco":"1"}"""
                )
            context.startService(updateIntent)

            assertTrue(
                "Service stopped being foreground after a stats update",
                waitForService(manager, context, expectedForeground = true)
            )
        } finally {
            context.startService(Intent(context, MonitoringForegroundService::class.java).setAction(MonitoringForegroundService.ACTION_STOP))
            context.getSharedPreferences("monitoring_state", Context.MODE_PRIVATE).edit()
                .remove("csv_symbols").commit()
        }

        assertTrue(
            "MonitoringForegroundService did not stop after explicit stopService",
            waitForService(manager, context, expectedForeground = false, expectAbsent = true)
        )
    }

    private fun waitForService(
        manager: ActivityManager,
        context: Context,
        expectedForeground: Boolean,
        expectAbsent: Boolean = false
    ): Boolean {
        val componentName = context.componentNameForMonitoringService()
        val deadline = SystemClock.elapsedRealtime() + 8_000L
        do {
            val service = manager.getRunningServices(Int.MAX_VALUE)
                .firstOrNull { it.service == componentName }
            if (expectAbsent && service == null) return true
            if (!expectAbsent && service != null && service.foreground == expectedForeground) return true
            SystemClock.sleep(100L)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun Context.componentNameForMonitoringService() =
        android.content.ComponentName(this, MonitoringForegroundService::class.java)
}
