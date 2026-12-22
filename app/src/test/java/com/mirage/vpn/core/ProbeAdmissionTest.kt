package com.mirage.vpn.core

import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProbeAdmissionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun acquireBlocksSecondCallerAndReleaseRestoresAccess() {
        val lockFile = File(tempFolder.root, ProbeAdmission.LOCK_FILE_NAME)
        val mutex = Mutex()
        val admission = ProbeAdmission(lockFile, mutex)

        val lease1 = admission.tryAcquire()
        assertNotNull(lease1)

        // Same-process contention fails immediately (BUSY)
        assertNull(admission.tryAcquire())

        // Idempotent close releases lock
        lease1!!.close()
        lease1.close()

        val lease2 = admission.tryAcquire()
        assertNotNull(lease2)
        lease2!!.close()
    }

    @Test
    fun separateAdmissionInstancesOnSameFileContendViaFileLock() {
        val lockFile = File(tempFolder.root, ProbeAdmission.LOCK_FILE_NAME)
        val a = ProbeAdmission(lockFile, Mutex())
        val b = ProbeAdmission(lockFile, Mutex())

        val leaseA = a.tryAcquire()
        assertNotNull(leaseA)

        // Even with a distinct local Mutex, FileChannel.tryLock rejects overlapping lock
        assertNull(b.tryAcquire())

        leaseA!!.close()

        val leaseB = b.tryAcquire()
        assertNotNull(leaseB)
        leaseB!!.close()
    }

    @Test
    fun hundredSequentialAcquiresLeaveNoStaleLock() {
        val lockFile = File(tempFolder.root, ProbeAdmission.LOCK_FILE_NAME)
        val admission = ProbeAdmission(lockFile, Mutex())

        repeat(100) {
            val lease = admission.tryAcquire()
            assertNotNull("Expected lease on iteration $it", lease)
            lease!!.close()
        }
    }

    @Test
    fun doubleCloseOfPreviousLeaseDoesNotUnlockSubsequentOwner() {
        val lockFile = File(tempFolder.root, ProbeAdmission.LOCK_FILE_NAME)
        val admission = ProbeAdmission(lockFile, Mutex())

        val lease1 = admission.tryAcquire()
        assertNotNull(lease1)
        lease1!!.close()

        val lease2 = admission.tryAcquire()
        assertNotNull(lease2)

        // Second close on stale lease1 must be a no-op and keep lease2 locked
        lease1.close()
        assertNull(admission.tryAcquire())

        lease2!!.close()
        val lease3 = admission.tryAcquire()
        assertNotNull(lease3)
        lease3!!.close()
    }
}
