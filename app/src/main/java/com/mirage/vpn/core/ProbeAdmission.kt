package com.mirage.vpn.core

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cross-process arbitration between manual UI probes (`testProfiles`, `testProfileDeep`)
 * and adaptive background candidate probe waves.
 *
 * Uses a single per-process [Mutex] plus a non-blocking exclusive [FileLock] on `[0, 1)`
 * in `noBackupFilesDir`. Process death releases the file descriptor automatically.
 */
internal class ProbeAdmission(
    private val lockFile: File,
    private val localMutex: Mutex = processMutex,
) {
    internal class ProbeLease internal constructor(
        private val raf: RandomAccessFile,
        private val fileLock: FileLock,
        private val localMutex: Mutex,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                runCatching { fileLock.release() }
                runCatching { raf.close() }
            } finally {
                runCatching { localMutex.unlock() }
            }
        }
    }

    fun tryAcquire(): ProbeLease? {
        if (!localMutex.tryLock()) return null
        var raf: RandomAccessFile? = null
        try {
            lockFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            val opened = RandomAccessFile(lockFile, "rw")
            raf = opened
            val lock = opened.channel.tryLock(0L, 1L, false)
            if (lock == null) {
                runCatching { opened.close() }
                localMutex.unlock()
                return null
            }
            return ProbeLease(opened, lock, localMutex)
        } catch (_: OverlappingFileLockException) {
            runCatching { raf?.close() }
            localMutex.unlock()
            return null
        } catch (_: IOException) {
            runCatching { raf?.close() }
            localMutex.unlock()
            return null
        } catch (t: Throwable) {
            runCatching { raf?.close() }
            localMutex.unlock()
            throw t
        }
    }

    companion object {
        internal const val LOCK_FILE_NAME = ".adaptive_probe_admission.lock"
        internal val processMutex: Mutex = Mutex()

        fun forContext(context: Context): ProbeAdmission =
            ProbeAdmission(File(context.noBackupFilesDir, LOCK_FILE_NAME), processMutex)
    }
}
