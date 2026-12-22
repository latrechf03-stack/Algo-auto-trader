package com.algo.autotrader

import android.app.Service
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Lifecycle contract tests. CSV is mandatory in production, so tests that
 * expect the service to start must seed a valid saved CSV symbol list first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class MonitoringForegroundServiceTest {

    private fun saveValidCsv(service: MonitoringForegroundService) {
        service.getSharedPreferences("monitoring_state", Service.MODE_PRIVATE)
            .edit()
            .putString("csv_symbols", """["BTCUSDT","ETHUSDT"]""")
            .commit()
    }

    private fun startService(service: MonitoringForegroundService) {
        saveValidCsv(service)
        service.onStartCommand(
            Intent().setAction(MonitoringForegroundService.ACTION_START),
            0,
            1
        )
    }

    @Test
    fun startAction_entersStickyForegroundService() {
        val service = Robolectric.buildService(MonitoringForegroundService::class.java)
            .create()
            .get()

        saveValidCsv(service)
        val result = service.onStartCommand(
            Intent().setAction(MonitoringForegroundService.ACTION_START),
            0,
            1
        )

        assertEquals(Service.START_STICKY, result)
        service.onDestroy()
    }

    @Test
    fun startAction_withoutCsv_isRejected() {
        val service = Robolectric.buildService(MonitoringForegroundService::class.java)
            .create()
            .get()

        service.getSharedPreferences("monitoring_state", Service.MODE_PRIVATE)
            .edit().clear().commit()

        val result = service.onStartCommand(
            Intent().setAction(MonitoringForegroundService.ACTION_START),
            0,
            1
        )

        assertEquals(Service.START_NOT_STICKY, result)
        service.onDestroy()
    }

    @Test
    fun updateAction_keepsServiceStickyAfterStart() {
        val service = Robolectric.buildService(MonitoringForegroundService::class.java)
            .create()
            .get()

        startService(service)
        val update = Intent()
            .setAction(MonitoringForegroundService.ACTION_UPDATE)
            .putExtra(
                MonitoringForegroundService.EXTRA_STATS,
                """{"timeframe":"4H","qualified":"3","countdown":"00:10:00","oco":"2"}"""
            )

        val result = service.onStartCommand(update, 0, 2)

        assertEquals(Service.START_STICKY, result)
        service.onDestroy()
    }

    @Test
    fun explicitStopAction_isNotSticky() {
        val controller = Robolectric.buildService(MonitoringForegroundService::class.java)
            .create()
        val service = controller.get()
        startService(service)

        val result = service.onStartCommand(
            Intent().setAction(MonitoringForegroundService.ACTION_STOP),
            0,
            2
        )

        assertEquals(Service.START_NOT_STICKY, result)
        controller.destroy()
    }

    @Test
    fun taskRemoved_doesNotThrowOrExplicitlyStopService() {
        val service = Robolectric.buildService(MonitoringForegroundService::class.java)
            .create()
            .get()
        startService(service)

        // Android/vendor force-stop policies may still terminate the process.
        service.onTaskRemoved(null)
        assertEquals(
            Service.START_STICKY,
            service.onStartCommand(
                Intent().setAction(MonitoringForegroundService.ACTION_UPDATE),
                0,
                2
            )
        )
        service.onDestroy()
    }
}
