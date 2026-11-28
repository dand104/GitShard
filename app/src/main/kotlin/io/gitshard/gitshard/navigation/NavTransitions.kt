package io.gitshard.gitshard.navigation

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.unit.IntOffset

object NavTransitions {

    fun forward(motion: MotionScheme): ContentTransform {
        val spatialOffset = motion.defaultSpatialSpec<IntOffset>()
        val spatialScale = motion.defaultSpatialSpec<Float>()
        val enterFade = motion.defaultEffectsSpec<Float>()
        val exitFade = motion.fastEffectsSpec<Float>()

        return ContentTransform(
            targetContentEnter = slideInHorizontally(spatialOffset) { it / 5 } + fadeIn(enterFade),
            initialContentExit = slideOutHorizontally(spatialOffset) { -it / 10 } +
                scaleOut(spatialScale, targetScale = 0.96f) +
                fadeOut(exitFade),
            targetContentZIndex = 1f,
        )
    }

    fun pop(motion: MotionScheme): ContentTransform {
        val spatialOffset = motion.defaultSpatialSpec<IntOffset>()
        val spatialScale = motion.defaultSpatialSpec<Float>()
        val enterFade = motion.defaultEffectsSpec<Float>()
        val exitFade = motion.fastEffectsSpec<Float>()

        return ContentTransform(
            targetContentEnter = slideInHorizontally(spatialOffset) { -it / 10 } +
                scaleIn(spatialScale, initialScale = 0.96f) +
                fadeIn(enterFade),
            initialContentExit = slideOutHorizontally(spatialOffset) { it / 5 } + fadeOut(exitFade),
            targetContentZIndex = -1f,
        )
    }

    fun predictivePop(motion: MotionScheme): ContentTransform {
        val spatialScale = motion.defaultSpatialSpec<Float>()
        val enterFade = motion.defaultEffectsSpec<Float>()
        val exitFade = motion.fastEffectsSpec<Float>()

        return ContentTransform(
            targetContentEnter = scaleIn(spatialScale, initialScale = 0.94f) + fadeIn(enterFade),
            initialContentExit = scaleOut(spatialScale, targetScale = 0.90f) + fadeOut(exitFade),
            targetContentZIndex = -1f,
        )
    }
}
