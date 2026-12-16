package mobile.racemaster.mule

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdapterResetPolicyTest {
    private val t0 = 1_000_000L
    private val window = MuleTuning.ADAPTER_RESET_ESCALATION_WINDOW.inWholeMilliseconds
    private val minInterval = MuleTuning.ADAPTER_RESET_MIN_INTERVAL.inWholeMilliseconds

    private fun decide(
        kind: WedgeKind = WedgeKind.TRANSFER,
        now: Long = t0 + 3 * 60_000,
        lastKillKind: WedgeKind? = WedgeKind.TRANSFER,
        lastKillAt: Long? = t0,
        healthy: Boolean = false,
        lastResetAt: Long? = null,
    ) = shouldResetBluetoothAdapter(kind, now, lastKillKind, lastKillAt, healthy, lastResetAt)

    @Test
    fun `first firing only restarts ble`() {
        assertFalse(decide(lastKillKind = null, lastKillAt = null))
    }

    @Test
    fun `same trigger again soon with no recovery escalates`() {
        assertTrue(decide())
    }

    @Test
    fun `recovery in between means the restart worked so no reset`() {
        assertFalse(decide(healthy = true))
    }

    @Test
    fun `a different trigger is a different incident`() {
        assertFalse(decide(kind = WedgeKind.CONNECT))
    }

    @Test
    fun `an advertise wedge escalates like the others and is a separate incident from them`() {
        assertTrue(decide(kind = WedgeKind.ADVERTISE, lastKillKind = WedgeKind.ADVERTISE))
        assertFalse(decide(kind = WedgeKind.ADVERTISE, lastKillKind = WedgeKind.TRANSFER))
    }

    @Test
    fun `scan gaps go straight to a reset without a previous restart or a repeat`() {
        assertTrue(decide(kind = WedgeKind.SCAN_GAPS, lastKillKind = null, lastKillAt = null))
        assertTrue(decide(kind = WedgeKind.SCAN_GAPS, lastKillKind = WedgeKind.TRANSFER, healthy = true))
    }

    @Test
    fun `scan gaps still respect the minimum interval between resets`() {
        val now = t0 + 3 * 60_000
        assertFalse(decide(kind = WedgeKind.SCAN_GAPS, lastKillKind = null, lastKillAt = null, now = now, lastResetAt = now - minInterval + 1))
        assertTrue(decide(kind = WedgeKind.SCAN_GAPS, lastKillKind = null, lastKillAt = null, now = now, lastResetAt = now - minInterval))
    }

    @Test
    fun `too long after the previous restart is a new incident`() {
        assertFalse(decide(now = t0 + window + 1))
        assertTrue(decide(now = t0 + window))
    }

    @Test
    fun `a recent reset blocks another until the minimum interval has passed`() {
        val now = t0 + 3 * 60_000
        assertFalse(decide(now = now, lastResetAt = now - minInterval + 1))
        assertTrue(decide(now = now, lastResetAt = now - minInterval))
    }
}
