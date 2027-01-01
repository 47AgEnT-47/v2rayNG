package com.v2ray.ang.ui.mobile.compose

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.interactiveScrollbar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

data class ScrollbarConfig(
    val thickness: Dp = 4.dp,
    val activeThickness: Dp = 6.dp,
    val touchWidth: Dp = 24.dp,
    val minThumbSize: Dp = 24.dp,
    val thumbColor: Color = Color.Unspecified,
    val trackColor: Color = Color.Transparent,
    val padding: Dp = 2.dp,
    val cornerRadius: Dp = 2.dp,
    val fadeOutDurationMs: Int = 1500,
    val fadeAnimDurationMs: Int = 300,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Modifier.verticalScrollbar(
    scrollState: ScrollState,
    config: ScrollbarConfig = ScrollbarConfig(),
): Modifier {
    val indicator = scrollState.scrollIndicatorState ?: return this
    val scope = rememberCoroutineScope()
    val scrollTo: (Float) -> Unit = { fraction ->
        val max = scrollState.maxValue
        if (max > 0) {
            scope.launch {
                scrollState.scrollTo((max * fraction.coerceIn(0f, 1f)).roundToInt())
            }
        }
    }
    return this.interactiveScrollbar(
        state = indicator,
        orientation = Orientation.Vertical,
        onThumbDrag = scrollTo,
        onTrackPress = scrollTo,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Modifier.horizontalScrollbar(
    scrollState: ScrollState,
    config: ScrollbarConfig = ScrollbarConfig(),
): Modifier {
    val indicator = scrollState.scrollIndicatorState ?: return this
    val scope = rememberCoroutineScope()
    val scrollTo: (Float) -> Unit = { fraction ->
        val max = scrollState.maxValue
        if (max > 0) {
            scope.launch {
                scrollState.scrollTo((max * fraction.coerceIn(0f, 1f)).roundToInt())
            }
        }
    }
    return this.interactiveScrollbar(
        state = indicator,
        orientation = Orientation.Horizontal,
        onThumbDrag = scrollTo,
        onTrackPress = scrollTo,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Modifier.verticalScrollbar(
    lazyListState: LazyListState,
    config: ScrollbarConfig = ScrollbarConfig(),
): Modifier {
    val indicator = lazyListState.scrollIndicatorState ?: return this
    val scope = rememberCoroutineScope()
    val scrollTo: (Float) -> Unit = { fraction ->
        val total = lazyListState.layoutInfo.totalItemsCount
        if (total > 0) {
            scope.launch {
                lazyListState.scrollToItem(((total - 1) * fraction.coerceIn(0f, 1f)).roundToInt())
            }
        }
    }
    return this.interactiveScrollbar(
        state = indicator,
        orientation = Orientation.Vertical,
        onThumbDrag = scrollTo,
        onTrackPress = scrollTo,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Modifier.verticalScrollbar(
    lazyGridState: LazyGridState,
    config: ScrollbarConfig = ScrollbarConfig(),
): Modifier {
    val indicator = lazyGridState.scrollIndicatorState ?: return this
    val scope = rememberCoroutineScope()
    val scrollTo: (Float) -> Unit = { fraction ->
        val total = lazyGridState.layoutInfo.totalItemsCount
        if (total > 0) {
            scope.launch {
                lazyGridState.scrollToItem(((total - 1) * fraction.coerceIn(0f, 1f)).roundToInt())
            }
        }
    }
    return this.interactiveScrollbar(
        state = indicator,
        orientation = Orientation.Vertical,
        onThumbDrag = scrollTo,
        onTrackPress = scrollTo,
    )
}
