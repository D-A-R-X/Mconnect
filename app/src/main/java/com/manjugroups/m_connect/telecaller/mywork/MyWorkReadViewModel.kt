package com.manjugroups.m_connect.telecaller.mywork

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class MyWorkReadState(
    val items: List<MyWorkReadItem> = emptyList(),
    val page: MyWorkReadPage? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

/** Lifecycle-owned reads only; no timers, per-row requests or business effects. */
class MyWorkReadViewModel(
    private val source: MyWorkReadSource,
    private val actorNow: () -> MyWorkReadActor?,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    private val mutable = MutableStateFlow(MyWorkReadState())
    val state = mutable.asStateFlow()
    private var visible = false
    private var generation = 0L
    private var job: Job? = null
    private var owner: MyWorkReadActor? = null
    private var query: MyWorkReadQuery? = null
    private var searchText = ""
    private var requestKey: Triple<MyWorkReadQuery, String, Int>? = null

    fun show(query: MyWorkReadQuery) {
        visible = true
        this.query = query
        refresh()
    }

    fun hide() {
        visible = false
        generation++
        job?.cancel()
        job = null
        owner = null
        requestKey = null
        // No actor-specific content is retained while this screen is hidden.
        mutable.value = MyWorkReadState()
    }

    fun search(text: String) {
        val next = text.trim()
        if (next == searchText) return
        searchText = next
        refresh()
    }

    fun refresh() = load(append = false)
    fun nextPage() {
        val page = mutable.value.page ?: return
        if (searchText.isEmpty() && page.page < page.totalPages) load(append = true)
    }

    private fun load(append: Boolean) {
        if (!visible) return
        val actor = actorNow()
        if (actor == null) {
            generation++; job?.cancel(); owner = null
            mutable.value = MyWorkReadState(error = "Sign in to view My Work")
            return
        }
        if (!actor.matches(owner)) {
            owner = actor
            requestKey = null
            mutable.value = MyWorkReadState()
        }
        if (append && mutable.value.loading) return
        val filter = query ?: return
        val text = searchText
        if (text.isNotEmpty() && text.codePointCount(0, text.length) < 2) {
            generation++; job?.cancel()
            mutable.value = MyWorkReadState(error = "Enter at least two characters to search.")
            return
        }
        val before = if (append) mutable.value else MyWorkReadState()
        val page = if (append) (before.page?.page ?: 0) + 1 else 1
        val key = Triple(filter, text, page)
        if (mutable.value.loading && requestKey == key) return
        requestKey = key
        val requestGeneration = ++generation
        job?.cancel()
        mutable.value = before.copy(loading = true, error = null)
        job = viewModelScope.launch {
            fun current() = visible && requestGeneration == generation && actor.matches(actorNow())
            try {
                if (text.isNotEmpty()) {
                    val items = source.search(actor, text, clock())
                    if (current()) mutable.value = MyWorkReadState(items = items)
                } else {
                    val result = source.mission(actor, filter, page, clock())
                    if (current()) mutable.value = MyWorkReadState(
                        items = (before.items + result.items).distinctBy { it.id }, page = result)
                }
            } catch (cancel: CancellationException) {
                if (visible && requestGeneration == generation && !actor.matches(actorNow())) {
                    owner = null
                    mutable.value = MyWorkReadState(error = "Sign in to view My Work")
                }
                throw cancel
            } catch (failure: Exception) {
                if (current()) mutable.value = before.copy(error = when (failure) {
                    is MyWorkReadFailure -> failure.message
                    is java.io.IOException -> "Check your connection and try again."
                    else -> "Couldn't read My Work data. Please refresh."
                })
            }
        }
    }
}
