package com.esmo.scanner

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch

/**
 * A grid whose cells can be long-pressed and dragged anywhere to reorder (like CamScanner's
 * page overview). [items] is reordered live; [onMoved] is called once when the drag ends.
 */
@Composable
fun <T : Any> ReorderGrid(
    items: List<T>,
    key: (T) -> String,
    onMove: (from: Int, to: Int) -> Unit,
    onMoved: () -> Unit,
    modifier: Modifier = Modifier,
    footer: (LazyGridScope.() -> Unit)? = null,
    cell: @Composable (item: T, index: Int, dragging: Boolean) -> Unit,
) {
    val state = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    var dragKey by remember { mutableStateOf<String?>(null) }
    var delta by remember { mutableStateOf(Offset.Zero) }
    // Where the dragged cell was laid out before the last move; while the grid still shows it there
    // (not yet re-laid out), no further move is attempted (prevents the cell flipping back and forth).
    var pending by remember { mutableStateOf<androidx.compose.ui.unit.IntOffset?>(null) }
    val list by rememberUpdatedState(items)
    val keyOf by rememberUpdatedState(key)
    val move by rememberUpdatedState(onMove)
    val moved by rememberUpdatedState(onMoved)

    fun LazyGridItemInfo.hit(p: Offset) =
        p.x >= offset.x && p.x <= offset.x + size.width && p.y >= offset.y && p.y <= offset.y + size.height

    LazyVerticalGrid(
        GridCells.Adaptive(150.dp),
        modifier,
        state = state,
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        itemsIndexed(items, key = { _, it -> key(it) }) { i, item ->
            val k = key(item)
            val dragging = dragKey == k
            Box(
                Modifier
                    .zIndex(if (dragging) 1f else 0f)
                    .graphicsLayer {
                        if (dragging) {
                            translationX = delta.x; translationY = delta.y
                            scaleX = 1.06f; scaleY = 1.06f; shadowElevation = 24f
                        }
                    }
                    .pointerInput(k) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { dragKey = k; delta = Offset.Zero; pending = null },
                            onDrag = { ch, amount ->
                                ch.consume()
                                delta += amount
                                val info = state.layoutInfo
                                val cur = info.visibleItemsInfo.firstOrNull { it.key == k } ?: return@detectDragGesturesAfterLongPress
                                val p = pending
                                if (p != null && cur.offset == p) return@detectDragGesturesAfterLongPress
                                pending = null
                                val center = cur.offset.toOffset() + Offset(cur.size.width / 2f, cur.size.height / 2f) + delta
                                val keys = list.map(keyOf)
                                val target = info.visibleItemsInfo.firstOrNull {
                                    it.key != k && it.key is String && (it.key as String) in keys && it.hit(center)
                                }
                                if (target != null) {
                                    val from = keys.indexOf(k)
                                    val to = keys.indexOf(target.key as String)
                                    if (from >= 0 && to >= 0) {
                                        move(from, to)
                                        // The dragged cell is re-laid out in the target's slot: keep it under the finger.
                                        delta += (cur.offset - target.offset).toOffset()
                                        pending = cur.offset
                                    }
                                }
                                val edge = 120f
                                val viewport = info.viewportEndOffset.toFloat()
                                if (center.y < edge) scope.launch { state.scrollBy(-24f) }
                                else if (center.y > viewport - edge) scope.launch { state.scrollBy(24f) }
                            },
                            onDragEnd = { dragKey = null; delta = Offset.Zero; pending = null; moved() },
                            onDragCancel = { dragKey = null; delta = Offset.Zero; pending = null; moved() },
                        )
                    },
            ) { cell(item, i, dragging) }
        }
        footer?.invoke(this)
    }
}
