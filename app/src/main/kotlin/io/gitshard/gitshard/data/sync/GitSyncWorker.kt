package io.gitshard.gitshard.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import io.gitshard.gitshard.data.prefs.AppPreferences
import io.gitshard.gitshard.data.prefs.AppSettings
import io.gitshard.gitshard.git.SyncResult
import java.util.concurrent.TimeUnit

class GitSyncWorker(
    appContext: Context,
    params: WorkerParameters,
    private val syncCoordinator: VaultSyncCoordinator,
    private val appPreferences: AppPreferences,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val forceRun = inputData.getBoolean(KEY_FORCE, false)
        if (!forceRun && !appPreferences.current().autoSyncEnabled) {
            return Result.success()
        }

        val targetVaultIds = inputData.getNullableStringArray(KEY_VAULT_IDS)
            ?.mapNotNull { it?.takeIf(String::isNotBlank) }
            ?.distinct()
            .orEmpty()
        val results = when {
            targetVaultIds.isNotEmpty() -> syncCoordinator.syncVaults(targetVaultIds).values
            else -> {
                val targetVaultId = inputData.getString(KEY_VAULT_ID)?.takeIf { it.isNotBlank() }
                if (targetVaultId != null) {
                    listOf(syncCoordinator.sync(targetVaultId))
                } else if (!forceRun && syncCoordinator.isAppInForeground()) {
                    return Result.success()
                } else {
                    syncCoordinator.syncAll().values
                }
            }
        }
        return resolveWorkResult(results, runAttemptCount)
    }

    companion object {
        const val KEY_VAULT_ID = "vault_id"
        const val KEY_VAULT_IDS = "vault_ids"
        const val KEY_FORCE = "force"
        internal const val MAX_RETRY_ATTEMPTS = 3

        internal fun resolveWorkResult(
            results: Collection<SyncResult>,
            runAttemptCount: Int,
        ): Result {
            val errors = results.filterIsInstance<SyncResult.Error>()
            if (errors.isEmpty()) return Result.success()
            return if (errors.any { it.isRetryable } && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                Result.failure()
            }
        }
    }
}

class GitSyncWorkerFactory(
    private val syncCoordinator: VaultSyncCoordinator,
    private val appPreferences: AppPreferences,
) : WorkerFactory() {

    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? = when (workerClassName) {
        GitSyncWorker::class.java.name -> GitSyncWorker(
            appContext = appContext,
            params = workerParameters,
            syncCoordinator = syncCoordinator,
            appPreferences = appPreferences,
        )
        else -> null
    }
}

interface BackgroundSyncScheduler {
    fun enqueueSessionSync(
        vaultIds: Collection<String>,
        delaySeconds: Long,
        syncOnMeteredNetwork: Boolean,
        requiresNetwork: Boolean,
    )

    fun cancelSessionSync()
}

internal object NoOpBackgroundSyncScheduler : BackgroundSyncScheduler {
    override fun enqueueSessionSync(
        vaultIds: Collection<String>,
        delaySeconds: Long,
        syncOnMeteredNetwork: Boolean,
        requiresNetwork: Boolean,
    ) = Unit

    override fun cancelSessionSync() = Unit
}

class WorkManagerSyncScheduler(
    context: Context,
) : BackgroundSyncScheduler {
    private val appContext = context.applicationContext

    override fun enqueueSessionSync(
        vaultIds: Collection<String>,
        delaySeconds: Long,
        syncOnMeteredNetwork: Boolean,
        requiresNetwork: Boolean,
    ) {
        GitSyncScheduler.enqueueSessionSync(
            workManager = WorkManager.getInstance(appContext),
            vaultIds = vaultIds,
            delaySeconds = delaySeconds,
            syncOnMeteredNetwork = syncOnMeteredNetwork,
            requiresNetwork = requiresNetwork,
        )
    }

    override fun cancelSessionSync() {
        GitSyncScheduler.cancelSessionSync(WorkManager.getInstance(appContext))
    }
}

object GitSyncScheduler {
    const val PERIODIC_WORK_NAME = "gitshard_periodic_sync"
    const val SESSION_WORK_NAME = "gitshard_session_sync"
    const val ONE_TIME_WORK_ALL = "gitshard_sync_all"
    const val ONE_TIME_WORK_PREFIX = "gitshard_sync_vault_"
    const val WORK_TAG = "gitshard_sync"

    private const val INITIAL_BACKOFF_SECONDS = 30L

    fun schedulePeriodic(
        workManager: WorkManager,
        settings: AppSettings,
    ) {
        if (!settings.autoSyncEnabled) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }

        val intervalMinutes = settings.syncIntervalMinutes
            .coerceAtLeast(AppSettings.MIN_SYNC_INTERVAL_MINUTES)
            .toLong()
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkTypeFor(settings.syncOnMeteredNetwork))
            .setRequiresBatteryNotLow(true)
            .build()

        val request = PeriodicWorkRequestBuilder<GitSyncWorker>(intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, INITIAL_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(WORK_TAG)
            .build()

        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun enqueue(
        workManager: WorkManager,
        vaultId: String? = null,
        syncOnMeteredNetwork: Boolean = true,
        force: Boolean = true,
        initialDelaySeconds: Long = 0L,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
    ) {
        val request = buildOneTimeRequest(
            inputData = buildInputData(vaultId = vaultId, vaultIds = emptyList(), force = force),
            syncOnMeteredNetwork = syncOnMeteredNetwork,
            requiresNetwork = true,
            initialDelaySeconds = initialDelaySeconds,
        )
        workManager.enqueueUniqueWork(uniqueWorkName(vaultId), policy, request)
    }

    fun enqueueSessionSync(
        workManager: WorkManager,
        vaultIds: Collection<String>,
        delaySeconds: Long,
        syncOnMeteredNetwork: Boolean = true,
        requiresNetwork: Boolean = true,
    ) {
        val normalized = vaultIds.filter { it.isNotBlank() }.distinct()
        if (normalized.isEmpty()) return

        val request = buildOneTimeRequest(
            inputData = buildInputData(vaultId = null, vaultIds = normalized, force = false),
            syncOnMeteredNetwork = syncOnMeteredNetwork,
            requiresNetwork = requiresNetwork,
            initialDelaySeconds = delaySeconds.coerceAtLeast(0L),
        )
        workManager.enqueueUniqueWork(SESSION_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    fun cancelSessionSync(workManager: WorkManager) {
        workManager.cancelUniqueWork(SESSION_WORK_NAME)
    }

    private fun buildOneTimeRequest(
        inputData: Data,
        syncOnMeteredNetwork: Boolean,
        requiresNetwork: Boolean,
        initialDelaySeconds: Long,
    ): OneTimeWorkRequest {
        val constraints = Constraints.Builder()
            .apply {
                if (requiresNetwork) {
                    setRequiredNetworkType(networkTypeFor(syncOnMeteredNetwork))
                }
            }
            .build()

        return OneTimeWorkRequestBuilder<GitSyncWorker>()
            .setConstraints(constraints)
            .setInputData(inputData)
            .apply {
                if (initialDelaySeconds > 0L) {
                    setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
                }
            }
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, INITIAL_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(WORK_TAG)
            .build()
    }

    private fun buildInputData(
        vaultId: String?,
        vaultIds: List<String>,
        force: Boolean,
    ): Data =
        Data.Builder()
            .putBoolean(GitSyncWorker.KEY_FORCE, force)
            .apply {
                if (!vaultId.isNullOrBlank()) putString(GitSyncWorker.KEY_VAULT_ID, vaultId)
                if (vaultIds.isNotEmpty()) putStringArray(GitSyncWorker.KEY_VAULT_IDS, vaultIds.toTypedArray())
            }
            .build()

    private fun uniqueWorkName(vaultId: String?): String =
        if (!vaultId.isNullOrBlank()) "$ONE_TIME_WORK_PREFIX$vaultId" else ONE_TIME_WORK_ALL

    private fun networkTypeFor(allowMetered: Boolean): NetworkType =
        if (allowMetered) NetworkType.CONNECTED else NetworkType.UNMETERED
}
