package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The picture of the moment the person is looking for, for the bar of the time. */
internal val LocalSeekThumbnail = staticCompositionLocalOf<StateFlow<SeekThumbnail?>> { MutableStateFlow(null) }

private val BUBBLE_WIDTH = 184.dp
private val BUBBLE_SHAPE = RoundedCornerShape(12.dp)

/**
 * The picture over the point of the bar it is of. It takes no room: what is around it stays in its
 * place when it comes and goes.
 */
@Composable
internal fun SeekThumbnailBubble(place: Float, over: Dp, colors: KaiPlayerColors, modifier: Modifier = Modifier) {
    val now by LocalSeekThumbnail.current.collectAsState()
    var last by remember { mutableStateOf<SeekThumbnail?>(null) }
    now?.let { last = it }
    val shown = animateFloatAsState(if (now != null) 1f else 0f, tween(if (now != null) 140 else 180), label = "thumbnail")
    val picture = last ?: return
    if (now == null && shown.value == 0f) return
    val shape = picture.image.let { it.width.toFloat() / it.height.toFloat().coerceAtLeast(1f) }.coerceIn(1f, 2.4f)
    Layout(
        modifier = modifier,
        content = {
            Image(
                bitmap = picture.image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .graphicsLayer { alpha = shown.value }
                    .width(BUBBLE_WIDTH)
                    .aspectRatio(shape)
                    .clip(BUBBLE_SHAPE)
                    .background(Color.Black)
                    .border(
                        2.dp,
                        Brush.horizontalGradient(if (colors.gradient.size == 1) List(2) { colors.gradient.first() } else colors.gradient),
                        BUBBLE_SHAPE
                    )
            )
        }
    ) { measurables, constraints ->
        val placed = measurables.first().measure(Constraints())
        layout(constraints.maxWidth, 0) {
            val x = (place * constraints.maxWidth - placed.width / 2f).roundToInt()
                .coerceIn(0, (constraints.maxWidth - placed.width).coerceAtLeast(0))
            placed.place(x, -placed.height - over.roundToPx())
        }
    }
}
