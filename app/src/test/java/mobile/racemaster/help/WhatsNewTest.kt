package mobile.racemaster.help

import mobile.racemaster.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The release notes live in res/raw/whats_new.json, the one file both the Help screen and the server's update notes come from. */
class WhatsNewTest {
    private val notes = WhatsNew.parse(File("src/main/res/raw/whats_new.json").readText())

    private fun key(v: String) = v.split('.').map { it.toInt() }

    @Test fun `every entry has an X Y Z version and at least one highlight`() {
        assertTrue(notes.isNotEmpty())
        notes.forEach {
            assertTrue(it.version, Regex("""\d+\.\d+\.\d+""").matches(it.version))
            assertTrue("${it.version} has no highlights", it.highlights.isNotEmpty() && it.highlights.all { h -> h.isNotBlank() })
        }
    }

    @Test fun `versions are strictly newest first`() {
        notes.zipWithNext().forEach { (newer, older) ->
            assertTrue("${newer.version} must come before ${older.version}", compare(key(newer.version), key(older.version)) > 0)
        }
    }

    @Test fun `the newest entry is the version being built, so a release cannot ship without its notes`() {
        assertEquals(BuildConfig.VERSION_NAME, notes.first().version)
    }

    private fun compare(a: List<Int>, b: List<Int>): Int = a.zip(b).map { (x, y) -> x.compareTo(y) }.firstOrNull { it != 0 } ?: 0
}
