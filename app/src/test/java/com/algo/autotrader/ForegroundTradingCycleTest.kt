
package com.algo.autotrader

import android.app.Service
import android.content.Intent
import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class MonitoringForegroundServiceTest {

    private lateinit var appContext: Context

    @Before
    fun setUp() {
        appContext = RuntimeEnvironment.getApplication()
        prepareValidCsv()
    }

    @After
    fun tearDown() {
        appContext.getSharedPreferences(
            "monitoring_state",
            Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

    /**
     * The production service refuses to start without a valid saved CSV list.
     * Prepare the same preference that the foreground UI normally saves.
     */
    private fun prepareValidCsv() {
        appContext.getSharedPreferences(
            "monitoring_state",
            Context.MODE_PRIVATE
        ).edit()
            .putString("csv_symbols", """["BTCUSDT"]""")
            .putBoolean("monitoring_wanted", true)
            .commit()
    }

    private fun createService():
        ServiceController<MonitoringForegroundService> {

        return Robolectric.buildService(
            MonitoringForegroundService::class.java
        ).create()
    }

    @Test
    fun startAction_entersStickyForegroundService() {
        val controller = createService()
        val service = controller.get()

        try {
            val result = service.onStartCommand(
                Intent().setAction(
                    MonitoringForegroundService.ACTION_START
                ),
                0,
                1
            )

            assertEquals(Service.START_STICKY, result)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun updateAction_keepsServiceStickyAfterStart() {
        val controller = createService()
        val service = controller.get()

        try {
            val startResult = service.onStartCommand(
                Intent().setAction(
                    MonitoringForegroundService.ACTION_START
                ),
                0,
                1
            )

            assertEquals(Service.START_STICKY, startResult)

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

            assertEquals(Service.START_STICKY, result)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun explicitStopAction_isNotSticky() {
        val controller = createService()
        val service = controller.get()

        try {
            service.onStartCommand(
                Intent().setAction(
                    MonitoringForegroundService.ACTION_START
                ),
                0,
                1
            )

            val result = service.onStartCommand(
                Intent().setAction(
                    MonitoringForegroundService.ACTION_STOP
                ),
                0,
                2
            )

            assertEquals(Service.START_NOT_STICKY, result)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun taskRemoved_doesNotThrowOrExplicitlyStopService() {
        val controller = createService()
        val service = controller.get()

        try {
            val startResult = service.onStartCommand(
                Intent().setAction(
                    MonitoringForegroundService.ACTION_START
                ),
                0,
                1
            )

            assertEquals(Service.START_STICKY, startResult)

            service.onTaskRemoved(null)

            val updateResult = service.onStartCommand(
                Intent().setAction(
                    MonitoringForegroundService.ACTION_UPDATE
                ),
                0,
                2
            )

            assertEquals(Service.START_STICKY, updateResult)
        } finally {
            controller.destroy()
        }
    }
}
