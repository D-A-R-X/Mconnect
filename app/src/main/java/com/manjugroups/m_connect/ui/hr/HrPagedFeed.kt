package com.manjugroups.m_connect.ui.hr

import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class HrReadPage<T>(val success: Boolean, val rows: List<T>, val nextCursor: String?, val hasMore: Boolean)

/** One HR list, loaded a page at a time with its original immutable query. */
internal class HrPagedFeed<T>(private val rowID: (T) -> String?) {
    private var epoch = 0
    private var loading = false
    private var started = false
    private var cursor: String? = null
    private var more = false
    private var rows = emptyList<T>()
    private val seenCursors = mutableSetOf<String>()
    private var fetch: (suspend (String?) -> HrReadPage<T>)? = null

    fun configure(read: suspend (String?) -> HrReadPage<T>) {
        epoch++; loading = false; started = false; cursor = null; more = false
        rows = emptyList(); seenCursors.clear(); fetch = read
    }

    suspend fun loadNext(): List<T>? {
        val read = fetch ?: return null
        if (loading || (started && !more)) return null
        val generation = epoch
        val requestedCursor = cursor
        loading = true
        try {
            val page = read(requestedCursor)
            currentCoroutineContext().ensureActive()
            if (generation != epoch) return null
            if (!page.success) throw IOException("Unable to load this list. Please try again.")
            if (page.hasMore && (page.nextCursor.isNullOrBlank() || page.nextCursor == requestedCursor || page.nextCursor in seenCursors)) {
                throw IOException("Unable to load the next page. Please refresh this list.")
            }
            val ids = rows.mapNotNull(rowID).toMutableSet()
            rows = rows + page.rows.filter { row -> rowID(row)?.let { ids.add(it) } ?: true }
            cursor = page.nextCursor
            page.nextCursor?.let { seenCursors.add(it) }
            started = true; more = page.hasMore
            return rows
        } finally {
            if (generation == epoch) loading = false
        }
    }
}
