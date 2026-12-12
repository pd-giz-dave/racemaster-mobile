package mobile.racemaster.localserver

import mobile.racemaster.mule.ProgressPayload
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalProgressRoutingTest {
    private val me = "device-me"

    @Test fun `an envelope with no target is plain delivery to this phone's own race`() {
        assertEquals(LocalProgressRoute.Own(null), routeProgressPayload(ProgressPayload(), me, "race-a"))
    }

    @Test fun `an envelope addressed at another device is forwarded, not applied`() {
        val p = ProgressPayload(targetDeviceId = "device-other", targetRaceLabel = "race-b")
        assertEquals(LocalProgressRoute.Forward("device-other"), routeProgressPayload(p, me, "race-a"))
    }

    @Test fun `an envelope naming this device and a different race is an adoption`() {
        val p = ProgressPayload(targetDeviceId = me, targetRaceLabel = "race-b")
        assertEquals(LocalProgressRoute.Own("race-b"), routeProgressPayload(p, me, "race-a"))
    }

    @Test fun `an envelope naming this device and the race it is already on is not an adoption`() {
        val p = ProgressPayload(targetDeviceId = me, targetRaceLabel = "race-a")
        assertEquals(LocalProgressRoute.Own(null), routeProgressPayload(p, me, "race-a"))
    }

    @Test fun `a target race label with no target device is ignored`() {
        val p = ProgressPayload(targetRaceLabel = "race-b")
        assertEquals(LocalProgressRoute.Own(null), routeProgressPayload(p, me, "race-a"))
    }
}
