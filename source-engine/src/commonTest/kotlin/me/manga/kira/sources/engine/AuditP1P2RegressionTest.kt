package me.manga.kira.source.engine

import kotlinx.coroutines.test.runTest
import me.manga.kira.source.contracts.SourceEngineError
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceFilterSelections
import me.manga.kira.source.contracts.SourceMangaRef
import me.manga.kira.source.contracts.SourceRequest
import me.manga.kira.source.contracts.SourceResponse
import me.manga.kira.source.contracts.SourceTransport
import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec
import me.manga.kira.source.contracts.model.FilterDefinition
import me.manga.kira.source.contracts.model.FilterRequestSpec
import me.manga.kira.source.contracts.model.FilterSpec
import me.manga.kira.source.contracts.model.PaginationSpec
import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.contracts.model.SourceConfigDocument
import me.manga.kira.source.engine.internal.Extractor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class AuditP1P2RegressionTest {
    private val validator = DefaultSourceConfigValidator(DefaultStrategyRegistry())
    private val capabilities = SourceDeclarationCapabilities()

    private fun <T> SourceEngineResult<T>.valueOrFail(): T = when (this) {
        is SourceEngineResult.Success -> value
        is SourceEngineResult.Failure -> fail("Expected success, got $error")
    }

    @Test
    fun chaptersPaginated_prevents_pageStart_overflow_and_chunks_parallel_waves_stopping_on_terminalEmpty() = runTest {
        val base = SourceConfig(
            api = "chunked-chapters",
            language = "en",
            baseUrl = "https://ch.example.org",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/home", format = "json", root = "items"),
                "details" to EndpointSpec("{baseUrl}/series/{id}", format = "json"),
                "chapters" to EndpointSpec(
                    url = "{baseUrl}/series/{id}/chapters?page={page}",
                    format = "json",
                    root = "chapters",
                    pageParam = "page",
                    pageStart = 1,
                    lastPageLocator = "last_page",
                ),
            ),
            fields = mapOf(
                "detail.title" to FieldSpec(path = "title"),
                "chapter.number" to FieldSpec(path = "num"),
                "chapter.name" to FieldSpec(path = "name"),
                "chapter.url" to FieldSpec(path = "url"),
            ),
        )
        val manga = SourceMangaRef("chunked-chapters", "en", "S", "https://ch.example.org/series/1", "")

        // 1. Int.MAX_VALUE / >1000 pageStart fails validation AND fails closed in runtime (no integer overflow).
        val overflowCfg = base.copy(
            endpoints = base.endpoints + ("chapters" to base.endpoints.getValue("chapters").copy(pageStart = Int.MAX_VALUE)),
        )
        assertFalse(validator.validate(SourceConfigDocument(1, sources = listOf(overflowCfg))).isValid)
        val noChapterCallHttp = SourceTransport { req ->
            if (req.url.contains("/chapters")) fail("Overflow pageStart must not request chapters")
            SourceResponse(200, """{"title":"S"}""")
        }
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            GenericSourceEngine(overflowCfg, noChapterCallHttp, FakeHeaderStore()).details(manga),
        )

        // pagination.start bounds (0..1000) enforced in validator.
        assertFalse(validator.validate(SourceConfigDocument(1, sources = listOf(base.copy(pagination = PaginationSpec(start = -1))))).isValid)
        assertFalse(validator.validate(SourceConfigDocument(1, sources = listOf(base.copy(pagination = PaginationSpec(start = 1001))))).isValid)

        // 2. Chunked waves of 3: page 1 claims last_page=100, page 2 is terminalEmpty -> halts after wave 1 (pages 2..4), never launching 99 coroutines!
        val requestedChapterPages = mutableListOf<Int>()
        val chunkHttp = SourceTransport { req ->
            if (!req.url.contains("/chapters")) return@SourceTransport SourceResponse(200, """{"title":"S"}""")
            val p = req.url.substringAfter("page=").toInt()
            requestedChapterPages += p
            if (p == 1) {
                SourceResponse(200, """{"chapters":[{"num":"1","name":"Ch 1","url":"/c/1"}],"last_page":100}""")
            } else {
                SourceResponse(200, """{"chapters":[],"last_page":100}""")
            }
        }
        val details = GenericSourceEngine(base, chunkHttp, FakeHeaderStore()).details(manga).valueOrFail()
        assertEquals(listOf("1"), details.chapters.map { it.number })
        assertEquals(listOf(1, 2, 3, 4), requestedChapterPages.sorted())
    }

    @Test
    fun body_json_filter_cannot_inject_into_url_template() = runTest {
        val bodyFilter = FilterDefinition(
            id = "term",
            label = "Term",
            type = "text",
            request = FilterRequestSpec(target = "body-json", param = "term"),
        )
        val cfg = SourceConfig(
            api = "filter-split",
            language = "en",
            baseUrl = "https://split.example.org",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/home", format = "json", root = "items"),
                "search" to EndpointSpec(
                    url = "{baseUrl}/search?term={term}",
                    method = "post-json",
                    format = "json",
                    root = "items",
                    jsonBody = """{"term":"{term}"}""",
                ),
            ),
            filters = listOf(bodyFilter),
        )
        // Validator/capabilities reject referencing body-json filter in URL.
        val findings = capabilities.validate(cfg)
        assertTrue(findings.any { it.code == "template.variable.unsupported" && it.path == "endpoints[search].url" })

        // Even if unvalidated, runtime does NOT interpolate jsonTemplateVars into endpoint.url
        // (leaving {term} unexpanded, which HttpDestination rejects before any transport call).
        val requests = mutableListOf<SourceRequest>()
        val result = GenericSourceEngine(cfg, SourceTransport { requests += it; SourceResponse(200, "{}") }, FakeHeaderStore())
            .search("q", 1, SourceFilterSelections(mapOf("term" to listOf("foo&admin=1"))))
        assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), result)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun fastScanScriptJson_ignores_attribute_rawtext_template_decoys_and_html5_non_self_closing_script() {
        val htmlWithDecoys = """
            <!doctype html>
            <html>
            <head>
              <style>/* <script id="__NEXT_DATA__">{"items":[{"title":"StyleTrap"}]}</script> */</style>
              <noscript><script id="__NEXT_DATA__">{"items":[{"title":"NoscriptTrap"}]}</script></noscript>
            </head>
            <body>
              <div data-trap='<script id="__NEXT_DATA__">{"items":[{"title":"AttrTrap"}]}</script>'></div>
              <textarea><script id="__NEXT_DATA__">{"items":[{"title":"TextareaTrap"}]}</script></textarea>
              <template><script id="__NEXT_DATA__">{"items":[{"title":"TemplateTrap"}]}</script></template>
              <script id="__NEXT_DATA__" type="application/json">{"items":[{"title":"RealIsland"}]}</script>
            </body>
            </html>
        """.trimIndent()
        val scanned = Extractor.fastScanScriptJson(htmlWithDecoys, "__NEXT_DATA__")
        assertEquals("""{"items":[{"title":"RealIsland"}]}""", scanned)

        // HTML5 does NOT allow self-closing <script />: the first tag's body extends to </script>.
        val nonSelfClosing = """<html><script src="a.js" /><script id="__NEXT_DATA__">{"items":[{"title":"InsideFirst"}]}</script></html>"""
        assertNull(Extractor.fastScanScriptJson(nonSelfClosing, "__NEXT_DATA__"))

        // CSS metacharacters in scriptId are rejected by fastScanScriptJson and SourceDeclarationCapabilities.
        assertNull(Extractor.fastScanScriptJson("""<script id="a.b">{"ok":1}</script>""", "a.b"))
        val badScriptIdSource = SourceConfig(
            api = "bad-script-id",
            language = "en",
            baseUrl = "https://next.example.org",
            engine = "generic",
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/home", format = "script-json", scriptId = "a.b", root = "items"),
            ),
        )
        assertTrue(capabilities.validate(badScriptIdSource).any { it.path == "endpoints[home].scriptId" })
        assertFalse(validator.validate(SourceConfigDocument(1, sources = listOf(badScriptIdSource))).isValid)
    }

    @Test
    fun html_image_fallbackSelectors_skip_placeholder_data_uri_even_without_lazyAttrChain() = runTest {
        val cfg = SourceConfig(
            api = "fallback-placeholder",
            language = "en",
            baseUrl = "https://img.example.org",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf("home" to EndpointSpec("{baseUrl}/home", format = "html", listSelector = "div.card")),
            fields = mapOf(
                "item.title" to FieldSpec(selector = "h3", attr = "text"),
                "item.url" to FieldSpec(selector = "a", attr = "abs:href"),
                // No lazyAttrChain, only fallbackSelectors!
                "item.cover" to FieldSpec(selector = "img.primary", attr = "abs:src", fallbackSelectors = listOf("img.backup")),
            ),
        )
        val html = """
            <div class="card">
              <a href="/m/1"><h3>Series</h3></a>
              <img class="primary" src="data:image/svg+xml;base64,PHN2Zz4=" />
              <img class="backup" src="/covers/real.webp" />
            </div>
        """.trimIndent()
        val items = GenericSourceEngine(cfg, SourceTransport { SourceResponse(200, html) }, FakeHeaderStore()).home(1).valueOrFail()
        assertEquals("https://img.example.org/covers/real.webp", items.single().coverUrl)
    }

    @Test
    fun validator_rejects_query_and_unicode_hosts_in_baseUrl_and_imageBase_and_listFilters_on_non_list_verbs() {
        val base = SourceConfig(
            api = "url-check",
            language = "en",
            baseUrl = "https://ok.example.org",
            engine = "generic",
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/home", format = "json", root = "items"),
                "details" to EndpointSpec("{itemUrl}", format = "json"),
            ),
        )
        for (bad in listOf("https://ok.example.org?v=1", "https://bücher.example.org", "https://ok.example.org.")) {
            assertFalse(validator.validate(SourceConfigDocument(1, sources = listOf(base.copy(baseUrl = bad)))).isValid, "baseUrl=$bad")
            assertFalse(validator.validate(SourceConfigDocument(1, sources = listOf(base.copy(imageBase = bad)))).isValid, "imageBase=$bad")
        }
        val nonListFilter = base.copy(
            endpoints = base.endpoints + ("details" to EndpointSpec("{itemUrl}", format = "json", listFilters = listOf(FilterSpec("k", "notNull")))),
        )
        assertFalse(validator.validate(SourceConfigDocument(1, sources = listOf(nonListFilter))).isValid)
    }

    @Test
    fun redirect_visitedKey_preserves_port_for_non_credential_hosts() = runTest {
        val cfg = SourceConfig(
            api = "unicode-redirect",
            language = "en",
            baseUrl = "https://api.example.org",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf("home" to EndpointSpec("https://bücher.example.org:8080/a", format = "json", root = "items")),
            fields = mapOf("item.title" to FieldSpec(path = "title"), "item.url" to FieldSpec(path = "url")),
        )
        val requests = mutableListOf<String>()
        val http = SourceTransport { req ->
            requests += req.url
            if (requests.size == 1) {
                SourceResponse(302, "", mapOf("Location" to "https://bücher.example.org:8443/a"))
            } else {
                SourceResponse(200, """{"items":[{"title":"Ok","url":"https://api.example.org/m/1"}]}""")
            }
        }
        val items = GenericSourceEngine(cfg, http, FakeHeaderStore()).home(1).valueOrFail()
        assertEquals(listOf("Ok"), items.map { it.title })
        assertEquals(listOf("https://bücher.example.org:8080/a", "https://bücher.example.org:8443/a"), requests)
    }

    @Test
    fun absolutize_normalizes_dot_segments_query_only_refs_and_protocol_relative_scheme() = runTest {
        val cfg = SourceConfig(
            api = "rfc3986-absolutize",
            language = "en",
            baseUrl = "http://site.example.org/v2/api",
            imageBase = "http://img.example.org/uploads/v1",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf("home" to EndpointSpec("{baseUrl}/home", format = "json", root = "items")),
            fields = mapOf(
                "item.title" to FieldSpec(path = "title"),
                "item.url" to FieldSpec(path = "url"),
                "item.cover" to FieldSpec(path = "cover"),
            ),
        )
        val body = """
            {
              "items": [
                { "title": "DotSegments", "url": "../v3/./manga/1", "cover": "/a/../covers/./1.jpg" },
                { "title": "QueryOnly", "url": "?page=2", "cover": "//cdn.example.org/2.jpg" }
              ]
            }
        """.trimIndent()
        val items = GenericSourceEngine(cfg, SourceTransport { SourceResponse(200, body) }, FakeHeaderStore()).home(1).valueOrFail()
        assertEquals("http://site.example.org/v2/v3/manga/1", items[0].url)
        assertEquals("http://img.example.org/covers/1.jpg", items[0].coverUrl)
        assertEquals("http://site.example.org/v2/api?page=2", items[1].url)
        assertEquals("http://cdn.example.org/2.jpg", items[1].coverUrl)
    }

    @Test
    fun classifyError_recognizes_additional_ios_offline_codes() = runTest {
        val cfg = SourceConfig(
            api = "ios-offline",
            language = "en",
            baseUrl = "https://site.example.org",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf("home" to EndpointSpec("{baseUrl}/home", format = "json", root = "items")),
        )
        for (code in listOf("-1006", "-1018", "-1020")) {
            val http = SourceTransport { throw IllegalStateException("Error Domain=NSURLErrorDomain Code=$code") }
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.NoConnectivity),
                GenericSourceEngine(cfg, http, FakeHeaderStore()).home(1),
                "Expected NoConnectivity for iOS code $code",
            )
        }
    }
}
