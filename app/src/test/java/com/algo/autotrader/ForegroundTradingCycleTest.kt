
package com.algo.autotrader

import android.app.Service
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Lifecycle tests for MonitoringForegroundService.
 *
 * A valid saved CSV list is prepared before starting the service,
 * because the real service refuses to start without one.
 *
 * No real Binance requests or trades are performed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class MonitoringForegroundServiceTest {

    private fun prepareValidCsv(service: MonitoringForegroundService) {
        service.getSharedPreferences(
            "monitoring_state",
            Context.MODE_PRIVATE
        ).edit()
            .putString("csv_symbols", """["BTCUSDT"]""")
            .putBoolean("monitoring_wanted", false)
            .commit()
    }

    private fun clearTestPreferences(service: MonitoringForegroundService) {
        service.getSharedPreferences(
            "monitoring_state",
            Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

    @Test
    fun startAction_entersStickyForegroundService() {
        val controller =
            Robolectric.buildService(MonitoringForegroundService::class.java)
                .create()

        val service = controller.get()

        prepareValidCsv(service)

        val result = service.onStartCommand(
            Intent().setAction(
                MonitoringForegroundService.ACTION_START
            ),
            0,
            1
        )

        assertEquals(
            Service.START_STICKY,
            result
        )

        clearTestPreferences(service)
        controller.destroy()
    }

    @Test
    fun updateAction_keepsServiceStickyAfterStart() {
        val controller =
            Robolectric.buildService(MonitoringForegroundService::class.java)
                .create()

        val service = controller.get()

        prepareValidCsv(service)

        val startResult = service.onStartCommand(
            Intent().setAction(
                MonitoringForegroundService.ACTION_START
            ),
            0,
            1
        )

        assertEquals(
            Service.START_STICKY,
            startResult
        )

        val update = Intent()
            .setAction(
                MonitoringForegroundService.ACTION_UPDATE
            )
            .putExtra(
                MonitoringForegroundService.EXTRA_STATS,
                """{
                    "timeframe":"4H",
                    "qualified":"3",
                    "countdown":"00:10:00",
                    "oco":"2"
                }"""
            )

        val result = service.onStartCommand(
            update,
            0,
            2
        )

        assertEquals(
            Service.START_STICKY,
            result
        )

        clearTestPreferences(service)
        controller.destroy()
    }

    @Test
    fun explicitStopAction_isNotSticky() {
        val controller =
            Robolectric.buildService(MonitoringForegroundService::class.java)
                .create()

        val service = controller.get()

        prepareValidCsv(service)

        val startResult = service.onStartCommand(
            Intent().setAction(
                MonitoringForegroundService.ACTION_START
            ),
            0,
            1
        )

        assertEquals(
            Service.START_STICKY,
            startResult
        )

        val result = service.onStartCommand(
            Intent().setAction(
                MonitoringForegroundService.ACTION_STOP
            ),
            0,
            2
        )

        assertEquals(
            Service.START_NOT_STICKY,
            result
        )

        clearTestPreferences(service)
        controller.destroy()
    }

    @Test
    fun taskRemoved_doesNotThrowOrExplicitlyStopService() {
        val controller =
            Robolectric.buildService(MonitoringForegroundService::class.java)
                .create()

        val service = controller.get()

        prepareValidCsv(service)

        val startResult = service.onStartCommand(
            Intent().setAction(
                MonitoringForegroundService.ACTION_START
            ),
            0,
            1
        )

        assertEquals(
            Service.START_STICKY,
            startResult
        )

        // Removing the app task should not explicitly stop
        // the user-started foreground monitoring service.
        service.onTaskRemoved(null)

        val updateResult = service.onStartCommand(
            Intent().setAction(
                MonitoringForegroundService.ACTION_UPDATE
            ),
            0,
            2
        )

        assertEquals(
            Service.START_STICKY,
            updateResult
        )

        clearTestPreferences(service)
        controller.destroy()
    }
}
