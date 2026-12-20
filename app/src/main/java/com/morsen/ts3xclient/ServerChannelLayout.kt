package com.morsen.ts3xclient

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * One 12 dp step per nesting level. Cap unusually deep hierarchies to keep
 * enough room for channel names, avatars and role badges on small screens.
 */
internal fun channelTreeIndentDp(depth: Int, viewportWidthDp: Int): Int =
    (depth.coerceAtLeast(0).toLong() * 12L)
        .coerceAtMost((viewportWidthDp.coerceAtLeast(0) / 3).toLong()).toInt()

@Composable
internal fun channelTreeIndent(depth: Int): Dp =
    channelTreeIndentDp(depth, LocalConfiguration.current.screenWidthDp).dp

private const val HEADER_SCROLL_FACTOR = 0.5f

/** Negative scroll deltas hide the header; positive ones reveal it at half the list speed. */
internal fun nextServerHeaderOffset(offset: Float, height: Float, delta: Float): Float =
    (offset.coerceIn(-height.coerceAtLeast(0f), 0f) + delta * HEADER_SCROLL_FACTOR).coerceIn(-height.coerceAtLeast(0f), 0f)

private class ServerHeaderPosition : NestedScrollConnection {
    var heightPx = 0f
    var offsetPx by mutableFloatStateOf(0f)
        private set

    fun reveal() { offsetPx = 0f }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        // Observe actual list movement, including inertial scrolling. Only the
        // header moves at half speed; the list retains its original scroll physics.
        if (consumed.y != 0f) offsetPx = nextServerHeaderOffset(offsetPx, heightPx, consumed.y)
        // If the top is reached during a reverse drag with unconsumed motion,
        // finish revealing the header rather than leaving it stranded off-screen.
        if (available.y > 0f) offsetPx = nextServerHeaderOffset(offsetPx, heightPx, available.y)
        return Offset.Zero
    }
}

/**
 * The list owns the whole viewport. Its initial/end padding is measured from
 * the actual overlay sizes so the first and last rows remain reachable.
 * Moving the header only invalidates placement, not each lazy row's measure.
 */
@Composable
internal fun ServerChannelLayout(
    listState: LazyListState,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit,
    selectedChannel: @Composable () -> Unit,
    audioDock: @Composable () -> Unit,
    content: @Composable (PaddingValues) -> Unit
) {
    val position = remember(listState) { ServerHeaderPosition() }
    LaunchedEffect(listState) {
        snapshotFlow { !listState.canScrollBackward }.collect { atTop ->
            if (atTop) position.reveal()
        }
    }
    SubcomposeLayout(modifier.fillMaxSize().clipToBounds().nestedScroll(position)) { constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val wrap = Constraints(maxWidth = width, maxHeight = height)
        val dock = subcompose("dock") { Box(Modifier.fillMaxWidth()) { audioDock() } }
            .single().measure(wrap)
        val head = subcompose("header") { Box(Modifier.fillMaxWidth()) { header() } }
            .single().measure(wrap.copy(maxHeight = (height - dock.height).coerceAtLeast(0)))
        // Reserve a minimum window into the list on compact/landscape displays.
        val detailMax = (height - dock.height - head.height - 44.dp.roundToPx()).coerceAtLeast(0)
        val detail = subcompose("selected") { Box(Modifier.fillMaxWidth().clipToBounds()) { selectedChannel() } }
            .single().measure(wrap.copy(maxHeight = detailMax))
        position.heightPx = head.height.toFloat()

        val padding = PaddingValues(
            top = (head.height + detail.height).toDp(),
            bottom = dock.height.toDp()
        )
        val list = subcompose("list") { content(padding) }.single()
            .measure(Constraints.fixed(width, height))
        layout(width, height) {
            val y = position.offsetPx.coerceIn(-head.height.toFloat(), 0f).roundToInt()
            list.placeRelative(0, 0)
            detail.placeRelative(0, head.height + y)
            head.placeRelative(0, y)
            dock.placeRelative(0, height - dock.height)
        }
    }
}
