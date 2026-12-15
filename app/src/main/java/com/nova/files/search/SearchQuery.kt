package com.nova.files.search

import com.nova.files.cloud.core.SearchCategory
import com.nova.files.cloud.core.SearchSpec
import com.nova.files.core.FileCategory
import com.nova.files.core.FileTypes
import java.text.Normalizer

/** What the user typed, split into words, "exact phrases" and extensions (".pdf" or "ext:pdf"). */
data class ParsedQuery(val terms: List<String>, val phrases: List<String>, val extensions: Set<String>) {
    val isEmpty get() = terms.isEmpty() && phrases.isEmpty() && extensions.isEmpty()

    companion object {
        private val token = Regex("\"([^\"]*)\"?|(\\S+)")
        private val dotExt = Regex("^\\.[\\p{L}\\p{N}]{1,10}$")

        fun parse(raw: String): ParsedQuery {
            val terms = ArrayList<String>(); val phrases = ArrayList<String>(); val exts = LinkedHashSet<String>()
            for (m in token.findAll(norm(raw))) {
                val phrase = m.groups[1]?.value
                if (phrase != null) { phrase.trim().replace(Regex("\\s+"), " ").takeIf { it.isNotEmpty() }?.let { phrases += it }; continue }
                val t = m.groups[2]!!.value
                when {
                    t.startsWith("ext:") && t.length > 4 -> exts += t.removePrefix("ext:").trimStart('.')
                    dotExt.matches(t) -> exts += t.substring(1)
                    else -> terms += t
                }
            }
            return ParsedQuery(terms.distinct(), phrases.distinct(), exts)
        }

        /** Case-folded, NFC-normalised text used for every comparison. */
        fun norm(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC).lowercase()

        /** "My_Holiday-2024.jpg" -> "my holiday 2024 jpg": lets "my holiday" match names using _ - . separators. */
        fun spaced(s: String): String = norm(s).replace(Regex("[\\s_\\-.+()\\[\\]]+"), " ").trim()
    }
}

enum class TypeFilter(val label: String) {
    ALL("All types"), FOLDERS("Folders"), IMAGES("Images"), VIDEOS("Videos"), AUDIO("Audio"), PDF("PDF"), DOCUMENTS("Documents"), APKS("APK files");

    /** Extensions for local filtering; null = no extension restriction. */
    fun extensions(): Set<String>? = when (this) {
        ALL, FOLDERS -> null
        IMAGES -> FileTypes.extensions(FileCategory.IMAGE)
        VIDEOS -> FileTypes.extensions(FileCategory.VIDEO)
        AUDIO -> FileTypes.extensions(FileCategory.AUDIO)
        PDF -> setOf("pdf")
        DOCUMENTS -> FileTypes.extensions(FileCategory.DOCUMENT) - "pdf"
        APKS -> FileTypes.extensions(FileCategory.APK)
    }

    fun cloudCategory(): SearchCategory? = when (this) {
        ALL -> null; FOLDERS -> SearchCategory.FOLDER; IMAGES -> SearchCategory.IMAGE; VIDEOS -> SearchCategory.VIDEO
        AUDIO -> SearchCategory.AUDIO; PDF -> SearchCategory.PDF; DOCUMENTS -> SearchCategory.DOCUMENT
        APKS -> null   // cloud providers have no APK category: matched by extension (see cloudSpec)
    }
}

enum class DateFilter(val label: String, val days: Int?) {
    ANY("Any time", null), DAY("Last 24 hours", 1), WEEK("Last 7 days", 7), MONTH("Last 30 days", 30), YEAR("Last year", 365);
    fun after(now: Long): Long? = days?.let { now - it * 86_400_000L }
}

enum class SizeFilter(val label: String, val min: Long?, val max: Long?) {
    ANY("Any size", null, null), SMALL("Under 1 MB", null, 1L shl 20), MEDIUM("1 MB – 100 MB", 1L shl 20, 100L shl 20),
    LARGE("100 MB – 1 GB", 100L shl 20, 1L shl 30), HUGE("Over 1 GB", 1L shl 30, null);
    fun accepts(size: Long?): Boolean = this == ANY || (size != null && (min == null || size >= min) && (max == null || size < max))
}

enum class SearchSort(val label: String) { RELEVANCE("Relevance"), NAME("Name"), DATE("Date"), SIZE("Size") }

/** A complete search request. [location]: null = everywhere, [DEVICE] = this device, otherwise a cloud account id. */
data class SearchRequest(
    val raw: String,
    val type: TypeFilter = TypeFilter.ALL,
    val date: DateFilter = DateFilter.ANY,
    val size: SizeFilter = SizeFilter.ANY,
    val sort: SearchSort = SearchSort.RELEVANCE,
    val location: String? = null,
    val content: Boolean = false,
    val showHidden: Boolean = false,
) {
    val query: ParsedQuery = ParsedQuery.parse(raw)
    /** True when there is something to search for (text or at least one filter). */
    val isActive get() = !query.isEmpty || type != TypeFilter.ALL || date != DateFilter.ANY || size != SizeFilter.ANY

    fun includes(loc: String) = location == null || location == loc

    fun cloudSpec(now: Long) = SearchSpec(
        terms = query.terms, phrases = query.phrases,
        extensions = if (type == TypeFilter.APKS && query.extensions.isEmpty()) FileTypes.extensions(FileCategory.APK) else query.extensions,
        categories = setOfNotNull(type.cloudCategory()), modifiedAfter = date.after(now), content = content,
    )

    companion object { const val DEVICE = "device" }
}

/** Pure matching and ranking shared by every location, so results behave the same everywhere. */
object SearchMatch {

    /** Name check: every term is contained; every phrase is contained, also across _ - . separators. */
    fun nameMatches(name: String, q: ParsedQuery): Boolean {
        val n = ParsedQuery.norm(name); val sp = ParsedQuery.spaced(name)
        return q.terms.all { n.contains(it) || sp.contains(ParsedQuery.spaced(it)) } &&
            q.phrases.all { n.contains(it) || sp.contains(ParsedQuery.spaced(it)) }
    }

    fun extOf(name: String) = name.substringAfterLast('.', "").lowercase()

    /** Full filter check. [contentMatch] skips the name check for results a provider matched by content. */
    fun accepts(name: String, isDir: Boolean, size: Long?, modified: Long?, r: SearchRequest, now: Long, contentMatch: Boolean = false): Boolean {
        if (!r.showHidden && name.startsWith(".")) return false
        if (!contentMatch && !nameMatches(name, r.query)) return false
        if (r.query.extensions.isNotEmpty() && (isDir || extOf(name) !in r.query.extensions)) return false
        when (r.type) {
            TypeFilter.ALL -> {}
            TypeFilter.FOLDERS -> if (!isDir) return false
            else -> if (isDir || extOf(name) !in r.type.extensions()!!) return false
        }
        if (r.size != SizeFilter.ANY && (isDir || !r.size.accepts(size))) return false
        r.date.after(now)?.let { if (modified == null || modified < it) return false }
        return true
    }

    /** Higher is better: exact name, then prefix, then word starts, then plain contains; small bonus for recent items. */
    fun score(name: String, isDir: Boolean, modified: Long?, q: ParsedQuery, now: Long): Int {
        val n = ParsedQuery.norm(name)
        val base = if (isDir) n else n.substringBeforeLast('.', n)
        val words = ParsedQuery.spaced(base).split(' ').filter { it.isNotEmpty() }
        val wanted = q.phrases + q.terms
        var s = 0
        val joined = ParsedQuery.spaced(wanted.joinToString(" "))
        if (wanted.isNotEmpty()) {
            if (ParsedQuery.spaced(base) == joined) s += 100
            else if (ParsedQuery.spaced(base).startsWith(joined)) s += 60
        }
        wanted.forEach { w ->
            val sw = ParsedQuery.spaced(w)
            s += when {
                words.any { it == sw } -> 25
                words.any { it.startsWith(sw) } || ParsedQuery.spaced(base).contains(" $sw") -> 15
                n.contains(w) -> 5
                else -> 0
            }
        }
        if (isDir) s += 3
        if (modified != null) { val ageDays = (now - modified) / 86_400_000L; s += when { ageDays < 7 -> 6; ageDays < 30 -> 4; ageDays < 365 -> 1; else -> 0 } }
        return s
    }

    /** Escapes a value for an SQL LIKE pattern using '\' as the escape character. */
    fun likeEscape(v: String) = v.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
