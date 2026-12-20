package mobile.racemaster.util

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNameGeneratorTest {

    @Test
    fun nameIsTwoWordsSeparatedByHyphen() {
        val name = generateDeviceName(Random(42))
        val parts = name.split("-")
        assertEquals(2, parts.size)
        assertTrue(parts[0].isNotBlank())
        assertTrue(parts[1].isNotBlank())
    }

    @Test
    fun sameSeedProducesSameName() {
        assertEquals(generateDeviceName(Random(7)), generateDeviceName(Random(7)))
    }

    @Test
    fun nameIsLowercaseOnly() {
        val name = generateDeviceName(Random(99))
        assertEquals(name.lowercase(), name)
    }

    @Test
    fun derivedNameIsStableForTheSameHardwareId() {
        assertEquals(deriveDeviceName("a1b2c3d4e5f60718"), deriveDeviceName("a1b2c3d4e5f60718"))
    }

    // Pins the algorithm: if this fails, every phone that has not stored its name was just renamed.
    @Test
    fun derivedNameForAKnownIdNeverChanges() {
        assertEquals("sturdy-cove", deriveDeviceName("a1b2c3d4e5f60718"))
    }

    @Test
    fun derivedNameIsAdjectiveHyphenNounInTheLibrary() {
        repeat(200) { i ->
            val parts = deriveDeviceName("id-$i").split("-")
            assertEquals(2, parts.size)
            assertTrue(parts[0] in ADJECTIVES)
            assertTrue(parts[1] in NOUNS)
        }
    }

    @Test
    fun differentPhonesMostlyGetDifferentNames() {
        val names = (0 until 200).map { deriveDeviceName("phone-$it") }.toSet()
        assertTrue("only ${names.size} distinct names from 200 ids", names.size > 150)
    }

    @Test
    fun derivedIdIsStableAndUuidShaped() {
        val id = deriveDeviceId("a1b2c3d4e5f60718")
        assertEquals(id, deriveDeviceId("a1b2c3d4e5f60718"))
        assertNotEquals(id, deriveDeviceId("a1b2c3d4e5f60719"))
        assertEquals(id, java.util.UUID.fromString(id).toString())
    }

    @Test
    fun unusableHardwareIdsAreRejected() {
        assertNull(usableHardwareId(null))
        assertNull(usableHardwareId("  "))
        assertNull(usableHardwareId("9774d56d682e549c"))
        assertEquals("a1b2c3d4e5f60718", usableHardwareId(" a1b2c3d4e5f60718 "))
    }
}
