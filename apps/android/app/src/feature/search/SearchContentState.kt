package com.lomo.app.feature.search

internal enum class SearchContentState(val key: String) {
    EmptyInitial("empty-initial"),
    NoResults("no-results"),
    Results("results"),
}

internal fun resolveSearchContentState(
    query: String,
    showLoading: Boolean,
    hasResults: Boolean,
    hasActiveExits: Boolean = false,
): SearchContentState = when {
    query.isBlank() -> SearchContentState.EmptyInitial

    // The same list hosts the loading indicator before the first row and during refresh.
    hasResults || hasActiveExits || showLoading -> SearchContentState.Results

    else -> SearchContentState.NoResults
}
