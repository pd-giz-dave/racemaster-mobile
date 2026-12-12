package mobile.racemaster.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleLinkPolicyTest {
    private val idle = 300_000L
    private val grace = 10_000L
    private val now = 10_000_000L

    private fun plan(
        stack: Set<String>,
        known: Set<String> = stack,
        activity: Map<String, Long> = emptyMap(),
        asked: Map<String, Long> = emptyMap(),
        outbound: Set<String> = emptySet(),
    ) = planStaleLinkSweep(now, stack, known, activity, asked, idle, grace, outbound)

    @Test
    fun `a busy link is left alone`() {
        val sweep = plan(setOf("A"), activity = mapOf("A" to now - 5_000))
        assertTrue(sweep.cancel.isEmpty())
        assertFalse(sweep.rebuild)
    }

    @Test
    fun `a link silent past the limit is cancelled`() {
        val sweep = plan(setOf("A", "B"), activity = mapOf("A" to now - idle, "B" to now - 1_000))
        assertEquals(listOf("A"), sweep.cancel)
    }

    @Test
    fun `a link never seen before counts as active now`() {
        assertTrue(plan(setOf("A")).cancel.isEmpty())
    }

    @Test
    fun `a link already asked to drop is not asked again`() {
        val sweep = plan(setOf("A"), activity = mapOf("A" to 0L), asked = mapOf("A" to now - 1_000))
        assertTrue(sweep.cancel.isEmpty())
        assertFalse(sweep.rebuild)
    }

    @Test
    fun `a link that survives the grace after a cancel triggers a rebuild`() {
        val sweep = plan(setOf("A"), activity = mapOf("A" to 0L), asked = mapOf("A" to now - grace))
        assertTrue(sweep.rebuild)
    }

    @Test
    fun `a link that went away after a cancel does not rebuild`() {
        val sweep = plan(emptySet(), known = emptySet(), asked = mapOf("A" to now - grace * 3))
        assertFalse(sweep.rebuild)
    }

    @Test
    fun `links we think are up but the stack does not list are lost`() {
        val sweep = plan(setOf("A"), known = setOf("A", "B", "C"))
        assertEquals(listOf("B", "C"), sweep.lost)
    }

    @Test
    fun `held connection goes stale at its max age`() {
        assertFalse(isHeldConnectionStale(now, now - 59_999, 60_000))
        assertTrue(isHeldConnectionStale(now, now - 60_000, 60_000))
    }

    // Live case: the Count Mode peer link is one this process dialed, yet the stack also lists it as a
    // server connection with no server-side traffic. It was dropped and the server rebuilt every 10 minutes.
    @Test
    fun `an outbound link is never cancelled however idle`() {
        val sweep = plan(setOf("A"), activity = mapOf("A" to now - 3_600_000), outbound = setOf("A"))
        assertTrue(sweep.cancel.isEmpty())
        assertFalse(sweep.rebuild)
    }

    @Test
    fun `an outbound link does not trigger a rebuild even if it was asked earlier`() {
        val sweep = plan(setOf("A"), asked = mapOf("A" to now - 60_000), outbound = setOf("A"))
        assertFalse(sweep.rebuild)
    }

    @Test
    fun `an idle inbound link is still cancelled next to an outbound one`() {
        val sweep = plan(
            setOf("A", "B"),
            activity = mapOf("A" to now - 3_600_000, "B" to now - 3_600_000),
            outbound = setOf("A"),
        )
        assertEquals(listOf("B"), sweep.cancel)
    }
}
