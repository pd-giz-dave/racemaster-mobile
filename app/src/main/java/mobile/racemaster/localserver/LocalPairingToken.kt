package mobile.racemaster.localserver

import java.security.MessageDigest

/**
 * The bearer token the web app presents to this phone's local server, derived from the phone's own
 * device name so the web app can compute it with no typing (ToDo.MD "Mobile app discovery"): the web
 * app's subnet scan finds a phone by asking the unauthenticated `GET /api/local/ping`, which names the
 * device, and the token follows from that name. First 32 hex characters of
 * SHA-256([LOCAL_PAIRING_SALT] + ":" + name), UTF-8.
 *
 * Deliberately obscure rather than secret — the salt is in the web app's source too, so anyone who
 * reads either can derive any phone's token. That is accepted for a closed dongle network: it only has
 * to stop a casual eavesdropper, and a determined one is not a realistic threat here. The web app's
 * `js/phone-token.js` holds the same salt and algorithm; `LocalPairingTokenTest` and the web app's
 * `test/phone-token.test.js` assert the same vector, so changing either side fails a test instead of
 * silently locking every phone out.
 *
 * Computed per request from the CURRENT device name (see [LocalHttpServer]), not stored, so renaming
 * the phone just works.
 */
const val LOCAL_PAIRING_SALT = "rm-phone-link/v1/fell-race-dongle"

fun localPairingTokenFor(deviceName: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest("$LOCAL_PAIRING_SALT:$deviceName".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(32)
