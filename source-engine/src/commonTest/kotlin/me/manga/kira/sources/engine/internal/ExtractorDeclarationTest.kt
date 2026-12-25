package me.manga.kira.source.engine.internal

import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExtractorDeclarationTest {
    @Test
    fun selectors_are_checked_by_the_actual_executor_parser() {
        for (selector in listOf("div:has(a[href]):not(.locked)", "h3:contains(الفصل)", "a[href^='/read/'] + span", "p:not(:has(i))", "img:nth-child(2)")) {
            assertTrue(Extractor.isSupportedSelector(selector), selector)
        }
        for (selector in listOf("div[", "", " ")) assertFalse(Extractor.isSupportedSelector(selector), selector)
    }

    @Test
    fun empty_scalar_selector_is_current_scope_but_raw_selector_is_not() {
        val scope = Extractor.rootScope("<p>text</p>", "https://example.test", EndpointSpec("unused", format = "html"))
        assertEquals("text", scope.field(FieldSpec()))
        assertFalse(Extractor.isSupportedSelector(""))
    }

    @Test
    fun coalesced_paths_retain_exact_existing_empty_candidate_behavior() {
        assertEquals(listOf("preferred", "pages"), Extractor.coalescedPaths(" ,preferred,, pages, "))
        assertEquals(listOf(""), Extractor.coalescedPaths(""))
        assertEquals(listOf(","), Extractor.coalescedPaths(","))
        assertEquals(listOf("  "), Extractor.coalescedPaths("  "))
    }

    @Test
    fun json_scopes_and_children_filter_json_null_without_halting_coalesced_roots() {
        val coalescedBody = """{"webp_pages":null,"pages":[null,{"url":"a.jpg"},null,{"url":"b.jpg"}]}"""
        val endpoint = EndpointSpec("unused", format = "json", root = "webp_pages,pages")
        val scopes = Extractor.listScopes(coalescedBody, "https://example.test", endpoint)
        assertEquals(listOf("a.jpg", "b.jpg"), scopes.map { it.field(FieldSpec(path = "url")) })

        val nullArrayBody = """{"webp_pages":[null,null],"pages":[{"url":"fallback.jpg"}]}"""
        val fallbackScopes = Extractor.listScopes(nullArrayBody, "https://example.test", endpoint)
        assertEquals(listOf("fallback.jpg"), fallbackScopes.map { it.field(FieldSpec(path = "url")) })

        val rootOnlyNull = Extractor.listScopes("""{"items":null}""", "https://example.test", EndpointSpec("unused", format = "json", root = "items"))
        assertEquals(emptyList(), rootOnlyNull)

        val parent = Extractor.rootScope("""{"recent":[null,{"n":"1"},null],"empty":null}""", "https://example.test", EndpointSpec("unused", format = "json"))
        assertEquals(listOf("1"), parent.children(FieldSpec(listPath = "recent")).map { it.field(FieldSpec(path = "n")) })
        assertEquals(emptyList(), parent.children(FieldSpec(listPath = "empty")))
    }

    @Test
    fun html_field_checks_primary_lazy_attrs_before_fallbacks_and_lazy_attrs_on_fallbacks() {
        val primaryLazyHtml = """
            <div>
              <img class="main" src="" data-src="https://cdn.test/primary-lazy.jpg">
              <img class="fallback" src="https://cdn.test/fallback-src.jpg">
            </div>
        """.trimIndent()
        val primaryScope = Extractor.rootScope(primaryLazyHtml, "https://example.test", EndpointSpec("unused", format = "html"))
        val spec = FieldSpec(
            selector = "img.main",
            attr = "src",
            fallbackSelectors = listOf("img.fallback"),
            lazyAttrChain = listOf("data-src", "data-lazy"),
        )
        assertEquals("https://cdn.test/primary-lazy.jpg", primaryScope.field(spec))

        val fallbackLazyHtml = """
            <div>
              <img class="fallback" src="" data-lazy="https://cdn.test/fallback-lazy.jpg">
            </div>
        """.trimIndent()
        val fallbackScope = Extractor.rootScope(fallbackLazyHtml, "https://example.test", EndpointSpec("unused", format = "html"))
        assertEquals("https://cdn.test/fallback-lazy.jpg", fallbackScope.field(spec))
    }
}
