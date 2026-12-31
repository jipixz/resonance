package com.jipix.resonance.ui.player

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.unit.Dp
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Rows per second the list scrolls when the finger is a full row past its edge. */
private const val AUTO_SCROLL_ROWS_PER_SECOND = 16f

/**
 * Drag-to-reorder for the queue.
 *
 * The gesture lives on the *list*, not on each row's handle. A handle sits
 * inside the very row the drag re-slots, so its detector could be cancelled
 * half way through a reorder, and its callbacks closed over the position the
 * row had when it was first composed: the second drag of a row moved whichever
 * song had since taken that place. The list never moves, and the row is
 * tracked by [LazyListState] key, so neither can happen here.
 *
 * Rows trade places on screen as the finger crosses them, but the player hears
 * about it once, on release ([onDrop]). Telling it at every crossing moved the
 * playing index mid-gesture and made it rebuild its timeline for each row.
 *
 * Assumes every row has the same height, which is what lets a slot be found
 * from the layout alone, whatever order the rows are in at that moment.
 */
@Stable
internal class QueueReorderState(
    private val list: LazyListState,
    private val scope: CoroutineScope,
) {
    /** Key of the lifted row, kept until it has finished settling into place. */
    var activeKey: Any? by mutableStateOf(null)
        private set

    /** True only while the finger is down on a row, not while it settles. */
    var isDragging by mutableStateOf(false)
        private set

    /** Where the drag started and where the row is now, in list positions. */
    var from by mutableStateOf(-1)
        private set
    var to by mutableStateOf(-1)
        private set

    var onSwap: (from: Int, to: Int) -> Unit = { _, _ -> }
    var onDrop: (from: Int, to: Int) -> Unit = { _, _ -> }

    /** The row's top edge under the finger, in viewport coordinates. */
    private var fingerTop by mutableFloatStateOf(0f)
    private var settleOffset by mutableFloatStateOf(0f)
    private var rowSize = 0
    private var scrollJob: Job? = null
    private var settleJob: Job? = null

    /** Distance between the lifted row's slot and where it should be drawn. */
    fun translation(): Float {
        if (!isDragging) return settleOffset
        val slot = slotTop(to) ?: return 0f
        return visibleTop() - slot
    }

    fun start(y: Float): Boolean {
        val row = list.layoutInfo.visibleItemsInfo
            .firstOrNull { y >= it.offset && y < it.offset + it.size } ?: return false
        settleJob?.cancel()
        settleOffset = 0f
        rowSize = row.size
        from = row.index
        to = row.index
        fingerTop = row.offset.toFloat()
        activeKey = row.key
        isDragging = true
        return true
    }

    fun dragBy(delta: Float) {
        if (!isDragging) return
        fingerTop += delta
        swapIfNeeded()
        if (overshoot() != 0f && scrollJob?.isActive != true) {
            scrollJob = scope.launch { autoScroll() }
        }
    }

    fun drop() {
        if (!isDragging) return
        scrollJob?.cancel()
        val start = translation()
        settleOffset = start
        isDragging = false
        if (from != to) onDrop(from, to)
        settleJob = scope.launch {
            animate(
                initialValue = start,
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
            ) { value, _ -> settleOffset = value }
            activeKey = null
        }
    }

    /** Where [position] ends up once the move in progress is applied. */
    fun shifted(position: Int): Int = shiftedByMove(position, from, to)

    private fun viewportStart() = list.layoutInfo.viewportStartOffset.toFloat()
    private fun viewportEnd() = list.layoutInfo.viewportEndOffset.toFloat()

    /** The row stays whole on screen even when the finger goes past the list. */
    private fun visibleTop(): Float {
        val lowest = (viewportEnd() - rowSize).coerceAtLeast(viewportStart())
        return fingerTop.coerceIn(viewportStart(), lowest)
    }

    private fun slotTop(position: Int): Float? {
        val visible = list.layoutInfo.visibleItemsInfo
        val reference = visible.firstOrNull() ?: return null
        return (reference.offset + (position - reference.index) * rowSize).toFloat()
    }

    private fun swapIfNeeded() {
        val visible = list.layoutInfo.visibleItemsInfo
        if (visible.isEmpty()) return
        val centre = visibleTop() + rowSize / 2f
        val target = when {
            centre < visible.first().offset -> visible.first().index
            else -> visible.lastOrNull { centre >= it.offset }?.index ?: return
        }
        if (target == to) return
        // The list anchors its scroll to the first visible *key*. Moving that
        // row away would drag the whole list along with it, so pin the position.
        val first = list.firstVisibleItemIndex
        if (to == first || target == first) {
            list.requestScrollToItem(first, list.firstVisibleItemScrollOffset)
        }
        onSwap(to, target)
        to = target
    }

    /** Signed, in rows: how far past the list's edge the finger is holding the row. */
    private fun overshoot(): Float = when {
        rowSize == 0 -> 0f
        fingerTop < viewportStart() && list.canScrollBackward ->
            (fingerTop - viewportStart()) / rowSize
        fingerTop + rowSize > viewportEnd() && list.canScrollForward ->
            (fingerTop + rowSize - viewportEnd()) / rowSize
        else -> 0f
    }.coerceIn(-1.5f, 1.5f)

    private suspend fun autoScroll() {
        var last = withFrameNanos { it }
        while (isDragging) {
            val now = withFrameNanos { it }
            val seconds = (now - last) / 1_000_000_000f
            last = now
            val speed = overshoot()
            if (speed == 0f) return
            list.dispatchRawDelta(speed * AUTO_SCROLL_ROWS_PER_SECOND * rowSize * seconds)
            swapIfNeeded()
        }
    }
}

/** Where the row at [position] lands after the row at [from] is moved to [to]. */
internal fun shiftedByMove(position: Int, from: Int, to: Int): Int = when {
    from == to -> position
    position == from -> to
    from < to && position in (from + 1)..to -> position - 1
    to < from && position in to until from -> position + 1
    else -> position
}

/**
 * Starts a reorder from a vertical drag inside the trailing [handleWidth].
 *
 * It listens on the way *down* to the rows, so once it takes a drag the row
 * under the finger never sees it: not as a tap, not as a scroll. A sideways
 * drag from the same spot is left alone, because that is swipe-to-remove. A
 * plain tap on the handle does nothing; it used to play the song.
 */
internal fun Modifier.reorderFromHandle(
    state: QueueReorderState,
    handleWidth: Dp,
    onLift: () -> Unit,
    onRelease: () -> Unit,
): Modifier = pointerInput(state) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (down.position.x < size.width - handleWidth.toPx()) return@awaitEachGesture

        var travelled = Offset.Zero
        var lifted = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (change.changedToUpIgnoreConsumed()) {
                    if (lifted || travelled.getDistance() < viewConfiguration.touchSlop) {
                        change.consume()
                    }
                    break
                }
                val delta = change.positionChangeIgnoreConsumed()
                travelled += delta
                if (!lifted) {
                    if (travelled.getDistance() < viewConfiguration.touchSlop) continue
                    if (abs(travelled.x) > abs(travelled.y)) break
                    if (!state.start(down.position.y)) break
                    lifted = true
                    onLift()
                    state.dragBy(travelled.y)
                } else {
                    state.dragBy(delta.y)
                }
                event.changes.forEach { it.consume() }
            }
        } finally {
            // Also reached if the sheet closes mid-drag, so the order on screen
            // is always the order the player ends up with.
            if (lifted) {
                state.drop()
                onRelease()
            }
        }
    }
}
