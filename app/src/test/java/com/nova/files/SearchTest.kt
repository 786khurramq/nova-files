package com.nova.files

import com.nova.files.cloud.core.SearchCategory
import com.nova.files.search.*
import org.junit.Assert.*
import org.junit.Test

class SearchTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    @Test fun parsesTermsPhrasesAndExtensions() {
        val q = ParsedQuery.parse("  Report \"Q3  Sales\" .pdf ext:DOCX report  ")
        assertEquals(listOf("report"), q.terms)
        assertEquals(listOf("q3 sales"), q.phrases)
        assertEquals(setOf("pdf", "docx"), q.extensions)
        assertTrue(ParsedQuery.parse("   ").isEmpty)
        // An unterminated quote still counts as a phrase; special characters are kept as text.
        assertEquals(listOf("my file"), ParsedQuery.parse("\"my file").phrases)
        assertEquals(listOf("50%_off", "(draft)"), ParsedQuery.parse("50%_off (draft)").terms)
    }

    @Test fun matchesCaseInsensitivelyAcrossSeparators() {
        fun m(name: String, q: String) = SearchMatch.nameMatches(name, ParsedQuery.parse(q))
        assertTrue(m("My_Holiday-2024.JPG", "holiday"))
        assertTrue(m("My_Holiday-2024.JPG", "\"my holiday\""))
        assertTrue(m("My_Holiday-2024.JPG", "HOLI 2024"))
        assertFalse(m("My_Holiday-2024.JPG", "holiday 2023"))
        assertTrue(m("hol.txt", "hol"))
        // NFD input matches an NFC name.
        assertTrue(m("Café menu.pdf", "café"))
    }

    @Test fun filtersByTypeSizeDateAndHidden() {
        fun ok(name: String, dir: Boolean = false, size: Long? = 10, mod: Long? = now, r: SearchRequest) = SearchMatch.accepts(name, dir, size, mod, r, now)
        val images = SearchRequest("", type = TypeFilter.IMAGES)
        assertTrue(ok("a.jpg", r = images)); assertFalse(ok("a.pdf", r = images)); assertFalse(ok("Pics", true, r = images))
        assertTrue(ok("Pics", true, r = SearchRequest("pic", type = TypeFilter.FOLDERS)))
        assertFalse(ok("pic.jpg", r = SearchRequest("pic", type = TypeFilter.FOLDERS)))
        assertTrue(ok("x.pdf", r = SearchRequest("", type = TypeFilter.PDF)))
        assertFalse(ok("x.docx", r = SearchRequest("", type = TypeFilter.PDF)))
        assertTrue(ok("x.docx", r = SearchRequest("", type = TypeFilter.DOCUMENTS)))
        // APK files: local match by extension, and cloud searches ask for APK extensions instead of a category.
        val apks = SearchRequest("game", type = TypeFilter.APKS)
        assertTrue(ok("game_1.2(5).apks", r = apks)); assertTrue(ok("Game.apk", r = apks)); assertFalse(ok("game.zip", r = apks))
        assertTrue(apks.cloudSpec(now).extensions.containsAll(setOf("apk", "apks", "xapk")))
        assertTrue(apks.cloudSpec(now).categories.isEmpty())
        assertEquals(setOf("pdf"), SearchRequest(".pdf", type = TypeFilter.APKS).cloudSpec(now).extensions)
        assertTrue(ok("big.mkv", size = 2L shl 30, r = SearchRequest("", size = SizeFilter.HUGE)))
        assertFalse(ok("small.mkv", size = 10, r = SearchRequest("", size = SizeFilter.HUGE)))
        assertFalse(ok("old.txt", mod = now - 40 * day, r = SearchRequest("", date = DateFilter.MONTH)))
        assertTrue(ok("new.txt", mod = now - 2 * day, r = SearchRequest("", date = DateFilter.WEEK)))
        assertFalse(ok(".secret", r = SearchRequest("secret")))
        assertTrue(ok(".secret", r = SearchRequest("secret", showHidden = true)))
        assertFalse(ok("notes.txt", r = SearchRequest("notes .pdf")))
        // Content matches from a provider skip the name check but still respect filters.
        assertTrue(SearchMatch.accepts("Q3.pdf", false, 1, now, SearchRequest("revenue", content = true), now, contentMatch = true))
        assertFalse(SearchRequest("").isActive); assertTrue(SearchRequest("", type = TypeFilter.VIDEOS).isActive)
    }

    @Test fun ranksExactThenPrefixThenContains() {
        val q = ParsedQuery.parse("invoice")
        val old = now - 400 * day
        val exact = SearchMatch.score("Invoice.pdf", false, old, q, now)
        val prefix = SearchMatch.score("Invoice March.pdf", false, old, q, now)
        val word = SearchMatch.score("March invoice copy.pdf", false, old, q, now)
        val inside = SearchMatch.score("preinvoiced.pdf", false, old, q, now)
        assertTrue("$exact $prefix $word $inside", exact > prefix && prefix > word && word > inside)
        val hits = listOf(SearchHit("1", "b", false, 5, 1, ""), SearchHit("2", "A", true, null, 3, ""), SearchHit("3", "c", false, 9, 2, ""))
        assertEquals(listOf("A", "b", "c"), LocalSearch.sortHits(hits, SearchSort.NAME).map { it.name })
        assertEquals(listOf("A", "c", "b"), LocalSearch.sortHits(hits, SearchSort.DATE).map { it.name })
        assertEquals(listOf("c", "b", "A"), LocalSearch.sortHits(hits, SearchSort.SIZE).map { it.name })
    }

    @Test fun buildsSafeMediaStoreSql() {
        val sql = LocalSql.files(SearchRequest("50%_off \"q3 report\" .pdf", size = SizeFilter.SMALL, date = DateFilter.DAY), now, 34)
        assertEquals(sql.selection.count { it == '?' }, sql.args.size)
        assertTrue(sql.args.contains("%50\\%\\_off%"))
        assertTrue(sql.args.contains("%q3%report%"))
        assertTrue(sql.args.contains("%.pdf"))
        assertTrue(sql.args.contains((1L shl 20).toString()))
        assertTrue(sql.args.contains(((now - day) / 1000).toString()))
        assertTrue(sql.selection.contains("NOT LIKE"))   // hidden paths excluded by default
        assertTrue(sql.order.contains("date_modified DESC"))
        assertTrue(sql.selection.contains("_display_name LIKE"))
        assertTrue(LocalSql.files(SearchRequest("x"), now, 28).selection.contains("_data LIKE"))
        val typed = LocalSql.files(SearchRequest("", type = TypeFilter.AUDIO, sort = SearchSort.NAME, showHidden = true), now, 34)
        assertTrue(typed.args.contains("%.mp3")); assertFalse(typed.selection.contains("NOT LIKE")); assertTrue(typed.order.contains("NOCASE"))
        assertEquals("a\\\\b", SearchMatch.likeEscape("a\\b"))
    }

    @Test fun cloudSpecCarriesFilters() {
        val spec = SearchRequest("tax \"year end\" .pdf", type = TypeFilter.PDF, date = DateFilter.YEAR, content = true).cloudSpec(now)
        assertEquals(listOf("tax"), spec.terms); assertEquals(listOf("year end"), spec.phrases); assertEquals(setOf("pdf"), spec.extensions)
        assertEquals(setOf(SearchCategory.PDF), spec.categories); assertEquals(now - 365 * day, spec.modifiedAfter); assertTrue(spec.content)
    }

    @Test fun historyIsDeduplicatedAndCapped() {
        var h = emptyList<String>()
        (1..25).forEach { h = SearchHistory.add(h, "q$it") }
        assertEquals(SearchHistory.MAX, h.size); assertEquals("q25", h.first())
        h = SearchHistory.add(h, "Q10")
        assertEquals("Q10", h.first()); assertEquals(1, h.count { it.equals("q10", true) }); assertEquals(SearchHistory.MAX, h.size)
    }
}
