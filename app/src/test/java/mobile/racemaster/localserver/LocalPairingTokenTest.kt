package mobile.racemaster.localserver

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPairingTokenTest {

    // The same vector the web app asserts in test/phone-token.test.js: if either side's salt or
    // algorithm changes, one of the two tests fails instead of every phone being locked out.
    @Test
    fun matchesTheVectorTheWebAppAsserts() {
        assertEquals("rm-phone-link/v1/fell-race-dongle", LOCAL_PAIRING_SALT)
        assertEquals("01a9c0e0bd0f9d029352eb97cdb29e51", localPairingTokenFor("Pixel 7"))
    }

    @Test
    fun isThirtyTwoLowercaseHexCharactersAndStablePerName() {
        val token = localPairingTokenFor("Finish")
        assertTrue(token.matches(Regex("[0-9a-f]{32}")))
        assertEquals(token, localPairingTokenFor("Finish"))
    }

    @Test
    fun differsForADifferentName() {
        assertNotEquals(localPairingTokenFor("Finish"), localPairingTokenFor("Finish 2"))
    }

    @Test
    fun hashesNonAsciiNamesAsUtf8() {
        assertTrue(localPairingTokenFor("Björk’s phone").matches(Regex("[0-9a-f]{32}")))
    }

    // The scan reads exactly these field names off the unauthenticated ping.
    @Test
    fun pingReplyCarriesTheDeviceNameAndId() {
        val json = Json.encodeToString(LocalPingResponse(ok = true, deviceName = "Pixel 7", deviceId = "abc"))
        assertEquals("""{"ok":true,"deviceName":"Pixel 7","deviceId":"abc"}""", json)
    }
}
