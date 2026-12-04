package mobile.racemaster.data.localserver

import mobile.racemaster.data.mule.AvailableRace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnouncedRaceRepositoryTest {

    private var now = 1_000L
    private val repo = AnnouncedRaceRepository { now }

    private fun race(label: String, name: String = "", date: String = "") = AvailableRace(label, name, date, "")

    @Test
    fun replaceLogsEachRaceWithItsSourceAndTime() {
        repo.replace(listOf(race("a", "Race A", "2026-12-04")), AnnouncementSource.WEB_APP_WIFI)

        assertEquals(
            listOf(RaceAnnouncement("a", "Race A", "2026-12-04", AnnouncementSource.WEB_APP_WIFI, 1_000L)),
            repo.arrivals.value,
        )
        assertEquals(listOf(race("a", "Race A", "2026-12-04")), repo.announced.value)
    }

    @Test
    fun sameRaceFromSameSourceRefreshesRatherThanDuplicates() {
        repo.replace(listOf(race("a")), AnnouncementSource.MULE_BLUETOOTH)
        now = 2_000L
        repo.replace(listOf(race("a")), AnnouncementSource.MULE_BLUETOOTH)

        assertEquals(1, repo.arrivals.value.size)
        assertEquals(2_000L, repo.arrivals.value.single().receivedAtMillis)
    }

    @Test
    fun sameRaceFromTwoSourcesKeepsBoth() {
        repo.recordServerRaces(listOf(race("a", "Race A")))
        now = 2_000L
        repo.replace(listOf(race("a")), AnnouncementSource.MULE_BLUETOOTH)

        assertEquals(
            listOf(AnnouncementSource.MULE_BLUETOOTH, AnnouncementSource.SERVER),
            repo.arrivals.value.map { it.source },
        )
    }

    @Test
    fun serverRacesDoNotTouchTheAnnouncedFallbackList() {
        repo.replace(listOf(race("web")), AnnouncementSource.WEB_APP_WIFI)
        repo.recordServerRaces(listOf(race("server")))

        assertEquals(listOf(race("web")), repo.announced.value)
    }

    @Test
    fun anEmptyAnnounceKeepsTheLogButClearsTheCurrentList() {
        repo.replace(listOf(race("a")), AnnouncementSource.WEB_APP_WIFI)
        repo.replace(emptyList(), AnnouncementSource.WEB_APP_WIFI)

        assertTrue(repo.announced.value.isEmpty())
        assertEquals(1, repo.arrivals.value.size)
    }

    @Test
    fun logIsBoundedKeepingTheNewest() {
        repeat(250) { i ->
            now = i.toLong()
            repo.recordServerRaces(listOf(race("r$i")))
        }

        assertEquals(200, repo.arrivals.value.size)
        assertEquals("r249", repo.arrivals.value.first().raceLabel)
        assertEquals("r50", repo.arrivals.value.last().raceLabel)
    }
}
