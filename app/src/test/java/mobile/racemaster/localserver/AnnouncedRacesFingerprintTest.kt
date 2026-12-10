package mobile.racemaster.localserver

import mobile.racemaster.serversync.AvailableRace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AnnouncedRacesFingerprintTest {
    private val a = AvailableRace("race-a", "Race A", "2026-12-01", "t1")
    private val b = AvailableRace("race-b", "Race B", "2026-12-02", "t1")

    @Test fun `nothing announced has the empty fingerprint`() =
        assertEquals("", announcedRacesFingerprint(emptyList()))

    @Test fun `order does not matter`() =
        assertEquals(announcedRacesFingerprint(listOf(a, b)), announcedRacesFingerprint(listOf(b, a)))

    @Test fun `generatedAt moving does not change it`() =
        assertEquals(announcedRacesFingerprint(listOf(a)), announcedRacesFingerprint(listOf(a.copy(generatedAt = "t2"))))

    @Test fun `a different race, name or date does`() {
        val base = announcedRacesFingerprint(listOf(a))
        assertNotEquals(base, announcedRacesFingerprint(listOf(b)))
        assertNotEquals(base, announcedRacesFingerprint(listOf(a.copy(raceName = "Race A2"))))
        assertNotEquals(base, announcedRacesFingerprint(listOf(a.copy(raceDate = "2026-12-03"))))
        assertNotEquals(base, announcedRacesFingerprint(listOf(a, b)))
    }

    @Test fun `a held list is never mistaken for none`() =
        assertNotEquals("", announcedRacesFingerprint(listOf(a)))
}
