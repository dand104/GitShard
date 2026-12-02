package io.gitshard.gitshard.core

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class VaultMutationKind {
    CONTENT,
    STRUCTURE,
    CONFIG,
}

data class VaultMutation(
    val vaultId: String,
    val kind: VaultMutationKind,
)

class VaultLockManager {
    private val workTreeLocks = ConcurrentHashMap<String, Mutex>()
    private val mutationVersions = ConcurrentHashMap<String, AtomicLong>()
    private val _mutations = MutableSharedFlow<VaultMutation>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val mutations: SharedFlow<VaultMutation> = _mutations.asSharedFlow()

    suspend fun <T> withWorkTreeLock(
        vaultId: String,
        block: suspend () -> T,
    ): T {
        val mutex = workTreeLocks.computeIfAbsent(vaultId) { Mutex() }
        return mutex.withLock { block() }
    }

    fun mutationVersion(vaultId: String): Long =
        mutationVersions[vaultId]?.get() ?: 0L

    fun markMutated(
        vaultId: String,
        kind: VaultMutationKind = VaultMutationKind.STRUCTURE,
    ) {
        mutationVersions.computeIfAbsent(vaultId) { AtomicLong(0L) }.incrementAndGet()
        _mutations.tryEmit(VaultMutation(vaultId, kind))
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
