package mobile.racemaster.appupdate

import mobile.racemaster.serverstatus.ServerStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatePolicyTest {
    @Test fun `a build only ever asks for its own build type`() {
        assertEquals("debug", AppUpdatePolicy.variantFor(true))
        assertEquals("release", AppUpdatePolicy.variantFor(false))
    }

    @Test fun `newer means a higher version code, not a different name`() {
        assertTrue(AppUpdatePolicy.isNewer(37, 36))
        assertFalse(AppUpdatePolicy.isNewer(36, 36))
        assertFalse("never offers a downgrade", AppUpdatePolicy.isNewer(35, 36))
    }

    @Test fun `the automatic check runs only when online, never while sync is off or the login is bad`() {
        for (status in ServerStatus.entries) {
            assertEquals(status.name, status == ServerStatus.ONLINE, AppUpdatePolicy.mayCheckAutomatically(status))
        }
    }

    @Test fun `sizes read naturally`() {
        assertEquals("19.4 MB", AppUpdatePolicy.formatSize(19_400_000))
        assertEquals("512 KB", AppUpdatePolicy.formatSize(512_000))
        assertEquals("900 bytes", AppUpdatePolicy.formatSize(900))
    }
}
