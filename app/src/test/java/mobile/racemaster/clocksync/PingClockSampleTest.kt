package mobile.racemaster.clocksync

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import mobile.racemaster.serversync.MuleSyncClient
import mobile.racemaster.serversync.PingOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

/** The ping carries the server's clock: a real local HTTP server stands in for racemaster's `/api/ping`. */
class PingClockSampleTest {
    private lateinit var server: HttpServer
    private lateinit var base: String
    private var body = """{"ok":true,"sink":true,"nowMs":1234567890123}"""
    private var tick = 0L

    @Before fun start() {
        // a fake monotonic clock that advances 30 ms per reading, so each ping looks like a 30 ms round trip
        AppClock.resetForTest({ tick.also { tick += 30 } }, { 0L })
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/ping") { ex ->
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @After fun stop() {
        server.stop(0)
        AppClock.resetForTest({ 0L }, { System.currentTimeMillis() })
    }

    @Test fun `a ping reply with nowMs gives a clock sample with the monotonic instants either side`() = runBlocking {
        val outcome = MuleSyncClient().ping(base) as PingOutcome.Responded
        assertEquals(true, outcome.okField)
        val sample = outcome.clockSample
        assertNotNull(sample)
        assertEquals(1234567890123L, sample!!.serverNowMs)
        assertEquals(30L, sample.rttMs)
    }

    @Test fun `an older server without nowMs still pings fine, with no sample`() = runBlocking {
        body = """{"ok":true,"sink":true}"""
        val outcome = MuleSyncClient().ping(base) as PingOutcome.Responded
        assertEquals(true, outcome.okField)
        assertNull(outcome.clockSample)
    }
}
