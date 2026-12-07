package io.gitshard.gitshard

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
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
        observeProcessLifecycle()
        observePeriodicSyncSettings()
    }

    private fun observeProcessLifecycle() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    container.syncCoordinator.onAppForeground()
                }

                override fun onStop(owner: LifecycleOwner) {
                    container.syncCoordinator.onAppBackground()
                }
            },
        )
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
