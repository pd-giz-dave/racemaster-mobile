package mobile.racemaster.data.ble

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectLeaseTest {

    private val semaphore = Semaphore(1)
    private val mutex = Mutex()

    private fun lease() = ConnectLease("AA:BB", semaphore, mutex)

    @Test
    fun acquireTakesBothGatesAndReleaseGivesBothBack() = runBlocking {
        val lease = lease()
        lease.acquire()
        assertEquals(0, semaphore.availablePermits)
        assertTrue(mutex.isLocked)
        assertTrue(lease.ownsAddress())
        lease.release()
        assertEquals(1, semaphore.availablePermits)
        assertFalse(mutex.isLocked)
        assertFalse(lease.holdsAnything())
    }

    @Test
    fun releaseIsIdempotentAndNeverOverReleasesTheSemaphore() = runBlocking {
        val lease = lease()
        lease.acquire()
        lease.release()
        lease.release()
        lease.release()
        // The pre-lease code over-released here (abandon + disconnect + cancel each gave a permit
        // back), which let two connects run at once.
        assertEquals(1, semaphore.availablePermits)
    }

    @Test
    fun releasingALeaseThatNeverAcquiredAnythingReleasesNothing() {
        val lease = lease()
        lease.release()
        assertEquals(1, semaphore.availablePermits)
        assertFalse(mutex.isLocked)
        assertFalse(lease.holdsAnything())
    }

    @Test
    fun aRequestCancelledWhileQueuedForThePermitNeverTakesOrReleasesOne() = runBlocking {
        val holder = lease()
        holder.acquire()

        val queued = lease()
        val queuedJob = launch(start = CoroutineStart.UNDISPATCHED) { queued.acquire() }
        yield()
        queuedJob.cancelAndJoin()

        // The queued request was abandoned before it was ever given the permit: releasing it must
        // not hand the holder's permit back out from under it.
        queued.release()
        assertEquals(0, semaphore.availablePermits)
        assertTrue(mutex.isLocked)
        assertFalse(queued.holdsAnything())
        assertFalse(queued.ownsAddress())

        holder.release()
        assertEquals(1, semaphore.availablePermits)
    }

    @Test
    fun aQueuedRequestProceedsOnceTheHolderReleases() = runBlocking {
        val holder = lease()
        holder.acquire()
        val next = lease()
        val acquired = async { next.acquire(); true }
        yield()
        assertFalse(acquired.isCompleted)
        holder.release()
        assertTrue(acquired.await())
        assertTrue(next.ownsAddress())
        next.release()
        assertEquals(1, semaphore.availablePermits)
    }
}
