package com.manjugroups.m_connect.ui.common

/**
 * Pure, Android-free rules behind [MconnectSearchBar] and
 * [MconnectSearchEmptyView] (AX-259), kept here so they are unit-tested.
 */
object MconnectSearchQuery {

    const val DEFAULT_DEBOUNCE_MS = 300L

    const val DEFAULT_NO_RESULTS_HINT = "Check the spelling or try a different search."

    /** What listeners receive: the typed text, trimmed. Null reads as "". */
    fun normalize(raw: CharSequence?): String = raw?.toString()?.trim().orEmpty()

    /** `No results for “ravi”`, or plain `No results` when there is no query. */
    fun noResultsTitle(query: CharSequence?): String {
        val q = normalize(query)
        return if (q.isEmpty()) "No results" else "No results for “$q”"
    }

    /** Debounce of 0 or less means the listener runs straight from the text change. */
    fun isImmediate(debounceMs: Long): Boolean = debounceMs <= 0L
}

/**
 * Remembers the last query handed to the listener so the same trimmed value is
 * never delivered twice in a row ("ravi" then "ravi " is one query).
 */
class SearchDispatchGate {
    var lastDispatched: String? = null
        private set

    /** True when [query] differs from what the listener last received. */
    fun shouldDispatch(query: String): Boolean = query != lastDispatched

    /** Records [query] as delivered. Returns false (and records nothing) for a repeat. */
    fun markDispatched(query: String): Boolean {
        if (!shouldDispatch(query)) return false
        lastDispatched = query
        return true
    }

    /** Sets the baseline without a delivery, e.g. after a silent setQuery. */
    fun reset(query: String?) {
        lastDispatched = query
    }
}
