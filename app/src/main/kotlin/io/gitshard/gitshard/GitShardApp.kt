package io.gitshard.gitshard

import android.app.Application
import androidx.work.Configuration
import androidx.work.WorkManager
import io.gitshard.gitshard.data.sync.GitSyncScheduler
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

class GitShardApp : Application(), Configuration.Provider {

    lateinit var container: AppContainer
        private set

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(container.workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        observePeriodicSyncSettings()
    }

    private fun observePeriodicSyncSettings() {
        container.appScope.launch {
            container.appPreferences.settings
                .distinctUntilChangedBy {
                    Triple(it.autoSyncEnabled, it.syncIntervalMinutes, it.syncOnMeteredNetwork)
                }
                .collect { settings ->
                    GitSyncScheduler.schedulePeriodic(
                        workManager = WorkManager.getInstance(this@GitShardApp),
                        settings = settings,
                    )
                }
        }
    }
}
