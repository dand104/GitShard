package io.gitshard.gitshard.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun SwipeRevealRow(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    revealWidth: Dp,
    shape: Shape,
    actions: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val revealWidthPx = remember(density, revealWidth) { with(density) { revealWidth.toPx() } }
    val offsetX = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val springSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()

    LaunchedEffect(expanded, revealWidthPx) {
        val target = if (expanded) -revealWidthPx else 0f
        if (offsetX.value != target) {
            offsetX.animateTo(target, animationSpec = springSpec)
        }
    }

    val dragState = rememberDraggableState { delta ->
        scope.launch {
            offsetX.snapTo((offsetX.value + delta).coerceIn(-revealWidthPx, 0f))
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape),
    ) {
        if (offsetX.value < -0.5f) {
            Row(
                modifier = Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(end = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                content = actions,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    onDragStopped = { velocity ->
                        val shouldOpen = velocity < -300f ||
                            (velocity <= 300f && offsetX.value < -revealWidthPx * 0.4f)
                        onExpandedChange(shouldOpen)
                        scope.launch {
                            offsetX.animateTo(
                                targetValue = if (shouldOpen) -revealWidthPx else 0f,
                                animationSpec = springSpec,
                            )
                        }
                    },
                ),
        ) {
            content()
        }
    }
}
