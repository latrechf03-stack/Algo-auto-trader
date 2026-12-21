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
 * Lifecycle contract tests for the notification/wake-lock service.
 * These tests do not claim that the WebView scanner is restored after process death;
 * that scanner is still owned by MainActivity in this release.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class MonitoringForegroundServiceTest {

    @Test
    fun startAction_entersStickyForegroundService() {
        val service = Robolectric.buildService(MonitoringForegroundService::class.java)
            .create()
            .get()

        val result = service.onStartCommand(
            Intent().setAction(MonitoringForegroundService.ACTION_START),
            0,
            1
        )

        assertEquals(Service.START_STICKY, result)
        service.onDestroy()
    }

    @Test
    fun updateAction_keepsServiceStickyAfterStart() {
        val service = Robolectric.buildService(MonitoringForegroundService::class.java)
            .create()
            .get()

        service.onStartCommand(
            Intent().setAction(MonitoringForegroundService.ACTION_START),
            0,
            1
        )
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
        service.onStartCommand(
            Intent().setAction(MonitoringForegroundService.ACTION_START),
            0,
            1
        )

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
        service.onStartCommand(
            Intent().setAction(MonitoringForegroundService.ACTION_START),
            0,
            1
        )

        // Android/vendor force-stop policies may still terminate the process.
        service.onTaskRemoved(null)
        assertEquals(Service.START_STICKY, service.onStartCommand(
            Intent().setAction(MonitoringForegroundService.ACTION_UPDATE), 0, 2
        ))
        service.onDestroy()
    }
}
