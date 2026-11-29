package io.gitshard.gitshard.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class VaultLockManager {
    private val workTreeLocks = ConcurrentHashMap<String, Mutex>()
    private val mutationVersions = ConcurrentHashMap<String, AtomicLong>()

    suspend fun <T> withWorkTreeLock(
        vaultId: String,
        block: suspend () -> T,
    ): T {
        val mutex = workTreeLocks.computeIfAbsent(vaultId) { Mutex() }
        return mutex.withLock { block() }
    }

    fun mutationVersion(vaultId: String): Long =
        mutationVersions[vaultId]?.get() ?: 0L

    fun markMutated(vaultId: String) {
        mutationVersions.computeIfAbsent(vaultId) { AtomicLong(0L) }.incrementAndGet()
    }

    suspend fun release(vaultId: String) {
        val mutex = workTreeLocks[vaultId]
        if (mutex == null) {
            mutationVersions.remove(vaultId)
            return
        }
        mutex.withLock {
            workTreeLocks.remove(vaultId, mutex)
            mutationVersions.remove(vaultId)
        }
    }
}
