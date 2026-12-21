package mobile.racemaster.serversync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import mobile.racemaster.mule.SyncRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** What the client puts on the wire to the racemaster server: a big history push goes up gzipped (with a plain fallback
 *  for an older server) and replies come back gzipped and are read as normal. A real local HTTP server stands in for
 *  racemaster, so this exercises the actual OkHttp/Ktor stack. */
class MuleSyncClientCompressionTest {
    private class Seen(val contentEncoding: String?, val acceptEncoding: String?, val body: ByteArray)

    private lateinit var server: HttpServer
    private lateinit var base: String
    private val seen = mutableListOf<Seen>()
    private var respond: (HttpExchange, ByteArray) -> Unit = { ex, _ -> reply(ex, 200, """{"added":3}""") }

    private fun reply(ex: HttpExchange, status: Int, body: String, gzipped: Boolean = false) {
        var bytes = body.toByteArray()
        if (gzipped) {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(bytes) }
            bytes = out.toByteArray()
            ex.responseHeaders.add("Content-Encoding", "gzip")
        }
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes()
            seen.add(Seen(ex.requestHeaders.getFirst("Content-Encoding"), ex.requestHeaders.getFirst("Accept-Encoding"), body))
            respond(ex, body)
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @After fun stop() { server.stop(0) }

    private fun records(n: Int) = (1..n).map {
        SyncRecord(action = "Split", bibNumber = it, splitTime = 600 + it, splitNumber = 1, lineNumber = it.toLong(), refLineNumber = null, note = "a repeated note", timestampMillis = 1_700_000_000_000L + it * 1000)
    }

    private fun gunzip(bytes: ByteArray) = GZIPInputStream(bytes.inputStream()).use { it.readBytes() }.toString(Charsets.UTF_8)

    @Test fun `a big history push goes up gzipped and inflates to the same JSON`() = runBlocking {
        val client = MuleSyncClient()
        val result = client.pushRecords(base, "tok", "race-26-01-01", mapOf("dev" to records(400)))
        assertEquals(3, result.added)
        val s = seen.single()
        assertEquals("gzip", s.contentEncoding)
        val json = gunzip(s.body)
        assertTrue(json.contains("\"devices\"") && json.contains("\"dev\""))
        assertTrue("sent ${s.body.size} bytes for ${json.length} of JSON", s.body.size < json.length / 4)
        client.close()
    }

    @Test fun `a small push is sent plain`() = runBlocking {
        val client = MuleSyncClient()
        client.pushRecords(base, "tok", "race-26-01-01", mapOf("dev" to records(2)))
        val s = seen.single()
        assertNull(s.contentEncoding)
        assertTrue(s.body.toString(Charsets.UTF_8).contains("\"dev\""))
        client.close()
    }

    @Test fun `a server that refuses a gzipped body is sent plain JSON, and remembered`() = runBlocking {
        respond = { ex, _ ->
            if (ex.requestHeaders.getFirst("Content-Encoding") == "gzip") reply(ex, 400, """{"error":"Invalid JSON"}""")
            else reply(ex, 200, """{"added":7}""")
        }
        val client = MuleSyncClient()
        assertEquals(7, client.pushRecords(base, "tok", "race-26-01-01", mapOf("dev" to records(400))).added)
        assertEquals(listOf("gzip", null), seen.map { it.contentEncoding })
        assertTrue(seen[1].body.toString(Charsets.UTF_8).contains("\"devices\""))
        seen.clear()
        assertEquals(7, client.pushRecords(base, "tok", "race-26-01-01", mapOf("dev" to records(400))).added)
        assertEquals(listOf<String?>(null), seen.map { it.contentEncoding }) // no second gzip attempt
        client.close()
    }

    @Test fun `a genuine error status is not mistaken for a refused gzip body`() = runBlocking {
        respond = { ex, _ -> reply(ex, 401, """{"error":"Unauthorised"}""") }
        val client = MuleSyncClient()
        val failure = runCatching { client.pushRecords(base, "tok", "race-26-01-01", mapOf("dev" to records(400))) }.exceptionOrNull()
        assertTrue(failure is ServerRequestException && failure.statusCode == 401)
        assertEquals(1, seen.size)
        client.close()
    }

    @Test fun `replies are requested gzipped and read as normal`() = runBlocking {
        respond = { ex, _ -> reply(ex, 200, """{"dev":5,"other":9}""", gzipped = true) }
        val client = MuleSyncClient()
        val status = client.getSyncStatus(base, "tok", "race-26-01-01")
        assertEquals(mapOf("dev" to 5L, "other" to 9L), status)
        assertTrue("Accept-Encoding was ${seen.single().acceptEncoding}", seen.single().acceptEncoding?.contains("gzip") == true)
        assertFalse(seen.isEmpty())
        client.close()
    }
}
