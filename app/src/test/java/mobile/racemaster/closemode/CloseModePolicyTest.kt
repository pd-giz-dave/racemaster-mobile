package mobile.racemaster.closemode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClosedBeaconGateTest {
    @Test
    fun `a beacon never closed is never ignored`() {
        assertFalse(ClosedBeaconGate(15_000).shouldIgnore(7, 1_000))
    }

    @Test
    fun `a closed beacon is ignored for the gap and heard again after it`() {
        val gate = ClosedBeaconGate(15_000)
        gate.beaconClosed(7, nowMillis = 1_000)
        assertTrue(gate.shouldIgnore(7, 1_001))
        assertTrue(gate.shouldIgnore(7, 15_999))
        assertFalse(gate.shouldIgnore(7, 16_000))
        assertFalse(gate.shouldIgnore(7, 16_001))
    }

    @Test
    fun `the gap only covers the beacon that was closed`() {
        val gate = ClosedBeaconGate(15_000)
        gate.beaconClosed(7, nowMillis = 1_000)
        assertFalse(gate.shouldIgnore(8, 2_000))
    }

    @Test
    fun `closing again restarts the gap`() {
        val gate = ClosedBeaconGate(15_000)
        gate.beaconClosed(7, nowMillis = 1_000)
        assertFalse(gate.shouldIgnore(7, 20_000))
        gate.beaconClosed(7, nowMillis = 30_000)
        assertTrue(gate.shouldIgnore(7, 40_000))
    }
}

class ClosedBeaconGateReleaseTest {
    @Test
    fun `releasing a beacon hears it again at once and leaves the others gated`() {
        val gate = ClosedBeaconGate(15_000)
        gate.beaconClosed(7, nowMillis = 1_000)
        gate.beaconClosed(8, nowMillis = 1_000)
        gate.release(7)
        assertFalse(gate.shouldIgnore(7, 2_000))
        assertTrue(gate.shouldIgnore(8, 2_000))
    }
}

class WebAppWifiConnectedTest {
    @Test
    fun `never seen is not connected`() {
        assertFalse(isWebAppWifiConnected(null, 1_000_000, 120_000))
    }

    @Test
    fun `seen within the window is connected, past it is not`() {
        assertTrue(isWebAppWifiConnected(1_000_000, 1_120_000, 120_000))
        assertFalse(isWebAppWifiConnected(1_000_000, 1_120_001, 120_000))
    }
}
