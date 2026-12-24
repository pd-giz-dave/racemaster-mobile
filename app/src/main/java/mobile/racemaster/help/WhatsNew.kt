package mobile.racemaster.help

import android.content.res.Resources
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobile.racemaster.R

/** One version's worth of user-visible highlights — see [HelpScreen]'s own "What's New" card, and
 *  the update dialog (appupdate/), which shows the same shape fetched from the server. */
@Serializable
data class VersionNotes(val version: String, val highlights: List<String>)

/**
 * The release notes, newest first, kept in `res/raw/whats_new.json`: the one place they are
 * written. The publish script (scripts/publish-app-releases.sh) copies that same file to the
 * server, which cuts out the versions a phone has not seen yet, so what the Help screen shows and
 * what an update offers can never drift apart. Add a new entry at the front of the file for every
 * release (bump-and-publish.sh refuses to publish a version that has none).
 */
object WhatsNew {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(text: String): List<VersionNotes> = json.decodeFromString(text)

    fun load(resources: Resources): List<VersionNotes> =
        parse(resources.openRawResource(R.raw.whats_new).bufferedReader().use { it.readText() })
}
