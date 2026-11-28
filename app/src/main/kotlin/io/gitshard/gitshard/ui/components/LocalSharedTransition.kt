package io.gitshard.gitshard.ui.components

import androidx.compose.animation.SharedTransitionScope
import androidx.compose.runtime.staticCompositionLocalOf

val LocalSharedTransitionScope = staticCompositionLocalOf<SharedTransitionScope> {
    error("LocalSharedTransitionScope is not provided")
}
