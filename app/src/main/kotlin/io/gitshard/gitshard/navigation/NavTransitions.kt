package io.gitshard.gitshard.navigation

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.unit.IntOffset

object NavTransitions {

    fun forward(): ContentTransform {
        val spatialOffset = spring(
            dampingRatio = 0.86f,
            stiffness = 750f,
            visibilityThreshold = IntOffset(4, 4),
        )
        val spatialScale = spring(
            dampingRatio = 0.9f,
            stiffness = 750f,
            visibilityThreshold = 0.005f,
        )

        return ContentTransform(
            targetContentEnter = slideInHorizontally(spatialOffset) { it / 4 } + fadeIn(tween(150)),
            initialContentExit = slideOutHorizontally(spatialOffset) { -it / 10 } +
                scaleOut(spatialScale, targetScale = 0.95f) +
                fadeOut(tween(110)),
            targetContentZIndex = 1f,
            sizeTransform = null,
        )
    }

    fun pop(): ContentTransform {
        val spatialOffset = spring(
            dampingRatio = 0.92f,
            stiffness = 900f,
            visibilityThreshold = IntOffset(4, 4),
        )
        val spatialScale = spring(
            dampingRatio = 0.95f,
            stiffness = 900f,
            visibilityThreshold = 0.005f,
        )

        return ContentTransform(
            targetContentEnter = slideInHorizontally(spatialOffset) { -it / 10 } +
                scaleIn(spatialScale, initialScale = 0.95f) +
                fadeIn(tween(140)),
            initialContentExit = slideOutHorizontally(spatialOffset) { it / 4 } + fadeOut(tween(120)),
            targetContentZIndex = -1f,
            sizeTransform = null,
        )
    }

    fun predictivePop(): ContentTransform {
        val popScale = tween<Float>(durationMillis = 110, easing = FastOutSlowInEasing)
        val enterFade = tween<Float>(durationMillis = 100)
        val exitFade = tween<Float>(durationMillis = 80)

        return ContentTransform(
            targetContentEnter = scaleIn(popScale, initialScale = 0.94f) + fadeIn(enterFade),
            initialContentExit = scaleOut(popScale, targetScale = 0.90f) + fadeOut(exitFade),
            targetContentZIndex = -1f,
            sizeTransform = null,
        )
    }
}
