package com.esmo.scanner

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Work that must finish (saving pages, exporting, merging) runs here instead of in a screen's scope.
 * A screen's scope is cancelled as soon as the screen closes, which used to stop a save half-way and show
 * "The coroutine scope left the composition". This scope lives as long as the app.
 */
object Bg {
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> android.util.Log.e("ESMO", "background work failed", e) }
    )
}

/** Shows an error, but never for work that was merely stopped. */
fun errToast(c: Context, e: Throwable) {
    if (e is CancellationException) return
    toast(c, c.getString(R.string.err_generic, e.message ?: e.javaClass.simpleName))
}

/**
 * Processes [items] two at a time on background cores ([work]), then hands each result to [done] in the
 * original order, one by one (saving is not parallel). Two at a time uses the phone's big cores while
 * keeping memory low for full-resolution pages.
 */
suspend fun <T, R> inPairs(items: List<T>, work: (T) -> R, done: suspend (index: Int, item: T, result: R) -> Unit) {
    var i = 0
    for (chunk in items.chunked(2)) {
        val rs = coroutineScope { chunk.map { async(Dispatchers.Default) { work(it) } }.awaitAll() }
        chunk.forEachIndexed { j, t -> done(i + j, t, rs[j]) }
        i += chunk.size
    }
}
