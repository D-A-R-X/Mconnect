package com.manjugroups.m_connect.ui.common

/**
 * Switches a screen's existing [EmptyStateView] to the shared search wording
 * when the empty list is a search result (ported with the Airix My Work
 * screens). Keeps the view's image unless [imageResId] is given.
 */
fun EmptyStateView.showSearchNoResults(
    query: CharSequence?,
    hint: CharSequence = MconnectSearchQuery.DEFAULT_NO_RESULTS_HINT,
    imageResId: Int? = null,
) {
    imageResId?.let { setImage(it) }
    setTitle(MconnectSearchQuery.noResultsTitle(query))
    setDescription(hint)
}
