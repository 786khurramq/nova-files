package com.nova.files.cloud.core

/** Broad file kinds Universal Search can filter by on the provider side. */
enum class SearchCategory { FOLDER, IMAGE, VIDEO, AUDIO, PDF, DOCUMENT }

/**
 * Provider-neutral description of a Universal Search request. Providers translate as much as they
 * can into their native search API; the app re-checks every result, so a provider that can't apply
 * a filter server-side only costs extra results, never wrong ones.
 */
data class SearchSpec(
    /** Every term must match (case-insensitive). */
    val terms: List<String> = emptyList(),
    /** Exact phrases. */
    val phrases: List<String> = emptyList(),
    /** Lower-case extensions without the dot; any may match. */
    val extensions: Set<String> = emptySet(),
    /** Any may match; empty = all kinds. */
    val categories: Set<SearchCategory> = emptySet(),
    /** Epoch millis; only items modified at or after this. */
    val modifiedAfter: Long? = null,
    /** Also match inside file contents where the provider supports it. */
    val content: Boolean = false,
) {
    /** Plain text form for providers that only take a single query string. */
    val text: String get() = (phrases + terms + extensions).joinToString(" ").trim()
    val hasText: Boolean get() = terms.isNotEmpty() || phrases.isNotEmpty() || extensions.isNotEmpty()
}
