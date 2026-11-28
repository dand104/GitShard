package io.gitshard.gitshard

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.gitshard.gitshard.data.prefs.ThemeMode
import io.gitshard.gitshard.navigation.GitShardNavDisplay
import io.gitshard.gitshard.navigation.Route
import io.gitshard.gitshard.ui.theme.GitShardTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val appContainer = (application as GitShardApp).container

        setContent {
            val settings by appContainer.appSettings.collectAsStateWithLifecycle()
            val registryState by appContainer.vaultRegistryState.collectAsStateWithLifecycle()

            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }

            DisposableEffect(darkTheme) {
                val style = if (darkTheme) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                onDispose {}
            }

            val startRoute = remember(registryState != null) {
                registryState?.let { state ->
                    if (state.activeVault != null) {
                        Route.Workspace
                    } else {
                        Route.VaultSetup(canNavigateBack = false)
                    }
                }
            }

            GitShardTheme(
                darkTheme = darkTheme,
                dynamicColor = settings.dynamicColor,
            ) {
                if (startRoute == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background),
                    )
                } else {
                    GitShardNavDisplay(
                        appContainer = appContainer,
                        startRoute = startRoute,
                    )
                }
            }
        }
    }
}
