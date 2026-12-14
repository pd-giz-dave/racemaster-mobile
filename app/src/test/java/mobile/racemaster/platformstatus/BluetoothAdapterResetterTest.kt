package mobile.racemaster.platformstatus

import android.bluetooth.BluetoothAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An adapter that, like the real one, only changes state some time after being asked. */
private class FakeAdapter(
    private val clock: () -> Long,
    var current: Int = BluetoothAdapter.STATE_ON,
    private val offDelayMs: Long = 4_000,
    private val onDelayMs: Long = 6_000,
    private val acceptDisable: Boolean = true,
    private val ignoreFirstEnables: Int = 0,
) : AdapterControl {
    var pendingTo: Int? = null
    var pendingAt = 0L
    var disables = 0
    var enables = 0

    private fun settle() {
        val p = pendingTo ?: return
        if (clock() >= pendingAt) { current = p; pendingTo = null }
    }

    override fun state(): Int { settle(); return current }

    override fun disable(): Boolean {
        disables++
        if (!acceptDisable) return false
        current = BluetoothAdapter.STATE_TURNING_OFF
        pendingTo = BluetoothAdapter.STATE_OFF
        pendingAt = clock() + offDelayMs
        return true
    }

    override fun enable(): Boolean {
        enables++
        settle()
        if (enables <= ignoreFirstEnables || current != BluetoothAdapter.STATE_OFF) return true
        current = BluetoothAdapter.STATE_TURNING_ON
        pendingTo = BluetoothAdapter.STATE_ON
        pendingAt = clock() + onDelayMs
        return true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BluetoothAdapterResetterTest {
    @Test
    fun `waits for off then on to be confirmed`() = runTest {
        val adapter = FakeAdapter({ currentTime })
        val result = BluetoothAdapterResetter(adapter).reset()
        assertEquals(AdapterResetOutcome.RESET, result.outcome)
        assertEquals(BluetoothAdapter.STATE_ON, adapter.state())
        assertEquals(1, adapter.disables)
        assertTrue("off confirmation takes ~4s, was ${result.waitedOffMillis}", result.waitedOffMillis in 4_000..4_500)
        assertTrue("on confirmation takes ~6s, was ${result.waitedOnMillis}", result.waitedOnMillis in 6_000..6_500)
    }

    @Test
    fun `reports refusal and changes nothing`() = runTest {
        val adapter = FakeAdapter({ currentTime }, acceptDisable = false)
        val result = BluetoothAdapterResetter(adapter).reset()
        assertEquals(AdapterResetOutcome.REFUSED, result.outcome)
        assertEquals(BluetoothAdapter.STATE_ON, adapter.state())
        assertEquals(0, adapter.enables)
    }

    @Test
    fun `an enable that is dropped is repeated`() = runTest {
        val adapter = FakeAdapter({ currentTime }, ignoreFirstEnables = 1)
        val result = BluetoothAdapterResetter(adapter).reset()
        assertEquals(AdapterResetOutcome.RESET, result.outcome)
        assertTrue(adapter.enables >= 2)
    }

    @Test
    fun `never leaves bluetooth off when turn-off is never confirmed`() = runTest {
        val adapter = FakeAdapter({ currentTime }, offDelayMs = 10 * 60_000)
        val result = BluetoothAdapterResetter(adapter).reset()
        assertEquals(AdapterResetOutcome.OFF_TIMED_OUT, result.outcome)
        assertEquals("a turn-on is still requested", 1, adapter.enables)
    }

    @Test
    fun `an adapter already off is just turned on`() = runTest {
        val adapter = FakeAdapter({ currentTime }, current = BluetoothAdapter.STATE_OFF)
        val result = BluetoothAdapterResetter(adapter).reset()
        assertEquals(AdapterResetOutcome.RESET, result.outcome)
        assertEquals(0, adapter.disables)
    }

    @Test
    fun `reports when it does not come back on in time`() = runTest {
        val adapter = FakeAdapter({ currentTime }, onDelayMs = 10 * 60_000)
        val result = BluetoothAdapterResetter(adapter).reset()
        assertEquals(AdapterResetOutcome.ON_TIMED_OUT, result.outcome)
        assertTrue("enable keeps being requested while it is off", adapter.enables >= 1)
    }
}
