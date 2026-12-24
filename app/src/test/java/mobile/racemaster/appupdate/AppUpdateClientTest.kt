package mobile.racemaster.appupdate

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import mobile.racemaster.serversync.MuleSyncClient
import mobile.racemaster.serversync.ServerRequestException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest

/** The client side of the app-update endpoints: a real local HTTP server stands in for racemaster, so this exercises the actual
 *  OkHttp/Ktor stack, including the streamed, verified download. */
class AppUpdateClientTest {
    private lateinit var server: HttpServer
    private lateinit var base: String
    private lateinit var dir: File
    private val requests = mutableListOf<String>()
    private var respond: (HttpExchange) -> Unit = { reply(it, 404, """{"error":"nope"}""") }

    private val apk = ByteArray(700_000) { (it * 31).toByte() }
    private val apkSha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    private fun reply(ex: HttpExchange, status: Int, body: String) = replyBytes(ex, status, body.toByteArray(), "application/json")

    private fun replyBytes(ex: HttpExchange, status: Int, bytes: ByteArray, type: String) {
        ex.responseHeaders.add("Content-Type", type)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    @Before fun start() {
        dir = Files.createTempDirectory("updates").toFile()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            requests.add("${ex.requestURI} auth=${ex.requestHeaders.getFirst("Authorization")}")
            respond(ex)
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @After fun stop() {
        server.stop(0)
        dir.deleteRecursively()
    }

    @Test fun `latest reports each build type, with null for one that is not published`() = runBlocking {
        respond = { reply(it, 200, """{"builds":{"debug":{"versionName":"0.0.37","versionCode":37,"size":10,"sha256":"ab"},"release":null}}""") }
        val client = MuleSyncClient()
        val latest = client.getAppLatest(base, "tok")
        assertEquals(37, latest.builds["debug"]?.versionCode)
        assertNull(latest.builds["release"])
        assertEquals("/api/app/latest auth=Bearer tok", requests.single())
        client.close()
    }

    @Test fun `latest throws with the status on a rejected token`() = runBlocking {
        respond = { reply(it, 401, """{"error":"Unauthorised"}""") }
        val client = MuleSyncClient()
        try { client.getAppLatest(base, "bad"); fail("expected an exception") } catch (e: ServerRequestException) { assertEquals(401, e.statusCode) }
        client.close()
    }

    @Test fun `whats-new passes from and to and decodes the entries`() = runBlocking {
        respond = { reply(it, 200, """{"entries":[{"version":"0.0.37","highlights":["a","b"]}],"fromKnown":false}""") }
        val client = MuleSyncClient()
        val notes = client.getAppWhatsNew(base, "tok", "0.0.36", "0.0.37")!!
        assertEquals(listOf("a", "b"), notes.entries.single().highlights)
        assertFalse(notes.fromKnown)
        assertTrue(requests.single().startsWith("/api/app/whats-new?from=0.0.36&to=0.0.37"))
        client.close()
    }

    @Test fun `whats-new is null, not empty, when the server has no notes`() = runBlocking {
        respond = { reply(it, 404, """{"error":"No notes"}""") }
        val client = MuleSyncClient()
        assertNull(client.getAppWhatsNew(base, "tok", "0.0.36"))
        client.close()
    }

    @Test fun `a good download is streamed, verified and saved`() = runBlocking {
        respond = { replyBytes(it, 200, apk, "application/vnd.android.package-archive") }
        val client = MuleSyncClient()
        val target = File(dir, "a.apk")
        var last = 0L
        client.downloadApk(base, "tok", "debug", target, apk.size.toLong(), apkSha) { last = it }
        assertArrayEquals(apk, target.readBytes())
        assertEquals(apk.size.toLong(), last)
        assertFalse(File(dir, "a.apk.part").exists())
        assertTrue(requests.single().startsWith("/api/app/download/debug auth=Bearer tok"))
        client.close()
    }

    @Test fun `a download whose checksum is wrong is deleted, not kept`() = runBlocking {
        respond = { replyBytes(it, 200, apk, "application/vnd.android.package-archive") }
        val client = MuleSyncClient()
        val target = File(dir, "a.apk")
        try {
            client.downloadApk(base, "tok", "debug", target, apk.size.toLong(), "0".repeat(64)) {}
            fail("expected a checksum failure")
        } catch (e: IOException) {
            assertNotNull(e.message)
        }
        assertFalse(target.exists())
        assertFalse(File(dir, "a.apk.part").exists())
        client.close()
    }

    @Test fun `a download of the wrong size is deleted, not kept`() = runBlocking {
        respond = { replyBytes(it, 200, apk.copyOf(1000), "application/vnd.android.package-archive") }
        val client = MuleSyncClient()
        val target = File(dir, "a.apk")
        try { client.downloadApk(base, "tok", "debug", target, apk.size.toLong(), apkSha) {}; fail("expected a size failure") } catch (_: IOException) {}
        assertFalse(target.exists())
        client.close()
    }

    @Test fun `a 404 is a typed error and leaves nothing behind`() = runBlocking {
        respond = { reply(it, 404, """{"error":"No release build has been published"}""") }
        val client = MuleSyncClient()
        val target = File(dir, "a.apk")
        try { client.downloadApk(base, "tok", "release", target, 1, "x") {}; fail("expected an exception") } catch (e: ServerRequestException) { assertEquals(404, e.statusCode) }
        assertFalse(target.exists())
        client.close()
    }
}
