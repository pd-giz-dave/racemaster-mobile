package mobile.racemaster.data.db

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fails the build when the database version is bumped without an explicit Migration.
 *
 * Release builds don't fall back to wiping the database (see [ALL_MIGRATIONS]), so a bump with no
 * Migration would crash every upgraded phone on first launch. Room writes an exported schema JSON
 * per version into app/schemas, so the highest-numbered file there is the version the code is at.
 */
class MigrationCoverageTest {
    private fun schemaDir(): File =
        listOf("schemas", "app/schemas")
            .map { File(it, "mobile.racemaster.data.db.RacemasterDatabase") }
            .first { it.isDirectory }

    @Test
    fun `the latest schema version has a migration ending at it`() {
        val latest = schemaDir().listFiles { f -> f.extension == "json" }!!
            .maxOf { it.nameWithoutExtension.toInt() }
        assertTrue(
            "Schema version $latest has no Migration ending at it in ALL_MIGRATIONS " +
                "(RacemasterDatabase.kt). Release builds would refuse to open the database; add one.",
            ALL_MIGRATIONS.any { it.endVersion == latest },
        )
    }

    @Test
    fun `no migration is registered twice or jumps backwards`() {
        ALL_MIGRATIONS.forEach { assertTrue("${it.startVersion}->${it.endVersion}", it.endVersion > it.startVersion) }
        val pairs = ALL_MIGRATIONS.map { it.startVersion to it.endVersion }
        assertTrue("duplicate migration registered", pairs.size == pairs.toSet().size)
    }
}
