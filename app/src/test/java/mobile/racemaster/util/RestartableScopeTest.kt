package mobile.racemaster.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RestartableScopeTest {
    private fun scope(onUncaught: (String, String, Throwable) -> Unit = { _, _, _ -> }) =
        RestartableScope("TestEngine", "Test", onUncaught)

    @Test
    fun `start and stop each report a change only once`() {
        val s = scope()
        assertTrue(s.start())
        assertFalse(s.start())
        assertTrue(s.stop())
        assertFalse(s.stop())
    }

    @Test
    fun `stopping before ever starting changes nothing`() {
        assertFalse(scope().stop())
    }

    @Test
    fun `stop cancels what was launched and leaves a live scope for the next start`() = runBlocking {
        val s = scope()
        s.start()
        val old = s.scope
        val running: Job = old.launch { CompletableDeferred<Unit>().await() }
        s.stop()
        withTimeout(2_000) { running.join() }
        assertTrue(running.isCancelled)
        assertNotSame(old, s.scope)
        s.start()
        val done = CompletableDeferred<Unit>()
        s.scope.launch { done.complete(Unit) }
        withTimeout(2_000) { done.await() }
    }

    @Test
    fun `an uncaught exception is reported and does not cancel the scope`() = runBlocking {
        val reported = CompletableDeferred<Triple<String, String, Throwable>>()
        val s = scope { tag, message, throwable -> reported.complete(Triple(tag, message, throwable)) }
        s.start()
        s.scope.launch { throw IllegalStateException("boom") }
        val (tag, message, throwable) = withTimeout(2_000) { reported.await() }
        assertEquals("Test", tag)
        assertTrue(message.contains("TestEngine"))
        assertEquals("boom", throwable.message)
        val after = CompletableDeferred<Unit>()
        s.scope.launch { after.complete(Unit) }
        withTimeout(2_000) { after.await() }
    }
}
