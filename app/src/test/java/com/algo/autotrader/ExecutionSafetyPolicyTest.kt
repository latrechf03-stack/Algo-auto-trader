package com.algo.autotrader

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExecutionSafetyPolicyTest {
    @Test
    fun malformedJson_isNotParsedAsFreshState() {
        assertNull(ExecutionSafetyPolicy.parseState("{broken-json"))
        assertTrue(ExecutionSafetyPolicy.isReservedRecord("{broken-json"))
    }

    @Test
    fun unknownState_isManualReviewAndReservesCapacity() {
        val record = """{"signalId":"signal-unknown","state":"FUTURE_STATE"}"""
        assertNull(ExecutionSafetyPolicy.parseState(record))
        assertTrue(ExecutionSafetyPolicy.isReservedRecord(record))
    }

    @Test
    fun activeAndUnresolvedStates_reserveCapacity() {
        val states = listOf(
            "BUY_SUBMITTING", "BUY_UNKNOWN", "OCO_SUBMITTING", "OCO_UNKNOWN",
            "BOUGHT_UNPROTECTED", "PROTECTED"
        )
        states.forEach { state ->
            assertTrue(state, ExecutionSafetyPolicy.isReservedRecord("""{"state":"$state"}"""))
        }
    }

    @Test
    fun onlyExplicitTerminalStates_releaseReservedCapacity() {
        assertFalse(ExecutionSafetyPolicy.isReservedRecord("""{"state":"CLOSED"}"""))
        assertFalse(ExecutionSafetyPolicy.isReservedRecord("""{"state":"BUY_REJECTED"}"""))
    }

    @Test
    fun nonStringPreferenceValue_isReservedFailClosed() {
        assertTrue(ExecutionSafetyPolicy.isReservedRecord(123))
        assertTrue(ExecutionSafetyPolicy.isReservedRecord(null))
    }

    @Test
    fun validState_isParsed() {
        val parsed = ExecutionSafetyPolicy.parseState("""{"state":"BUY_UNKNOWN"}""")
        assertEquals(BinanceExecutionEngine.TradeState.BUY_UNKNOWN, parsed)
    }
}
