package me.manga.kira.source.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import me.manga.kira.source.contracts.SourceChapter
import me.manga.kira.source.contracts.SourceConfigParser
import me.manga.kira.source.contracts.SourceEngineError
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceMangaRef
import me.manga.kira.source.contracts.SourceResponse
import me.manga.kira.source.contracts.SourceTransport
import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec
import me.manga.kira.source.contracts.model.FilterDefinition
import me.manga.kira.source.contracts.model.FilterOptionSpec
import me.manga.kira.source.contracts.model.FilterRequestSpec
import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.contracts.model.SourceConfigDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class Phase1ParserExpressivenessAndValidationTest {
    private val validator = DefaultSourceConfigValidator(DefaultStrategyRegistry())

    private fun <T> SourceEngineResult<T>.valueOrFail(): T = when (this) {
        is SourceEngineResult.Success -> value
        is SourceEngineResult.Failure -> fail("Expected success, got $error")
    }

    @Test
    fun html_lazyAttrChain_skips_data_about_blank_and_javascript_placeholders() = runTest {
        val cfg = SourceConfig(
            api = "lazy-html",
            language = "en",
            baseUrl = "https://site.test",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/home", format = "html", listSelector = "div.card"),
                "pages" to EndpointSpec("{chapterUrl}", format = "html", listSelector = "div.reader img"),
            ),
            fields = mapOf(
                "item.title" to FieldSpec(selector = "h3", attr = "text"),
                "item.url" to FieldSpec(selector = "a", attr = "abs:href"),
                "item.cover" to FieldSpec(
                    selector = "img.primary",
                    attr = "abs:src",
                    lazyAttrChain = listOf("abs:data-src", "abs:data-lazy-src"),
                    fallbackSelectors = listOf("img.backup"),
                ),
                "page.image" to FieldSpec(
                    selector = "",
                    attr = "abs:src",
                    lazyAttrChain = listOf("abs:data-src", "abs:data-lazy-src"),
                ),
            ),
        )
        val homeHtml = """
            <html><body>
              <div class="card">
                <a href="/m/1"><h3>SvgPlaceholder</h3></a>
                <img class="primary" src="data:image/svg+xml;base64,PHN2Zz4=" data-src="/covers/1.webp" />
              </div>
              <div class="card">
                <a href="/m/2"><h3>AboutBlankAndJs</h3></a>
                <img class="primary" src="about:blank" data-src="javascript:void(0)" data-lazy-src="https://cdn.test/2.webp" />
              </div>
              <div class="card">
                <a href="/m/3"><h3>FallbackImg</h3></a>
                <img class="primary" src="data:image/gif;base64,R0lGODlhAQAB" />
                <img class="backup" src="data:image/png;base64,AAA" data-src="/covers/3.webp" />
              </div>
            </body></html>
        """.trimIndent()
        val pagesHtml = """
            <html><body><div class="reader">
              <img src="data:image/svg+xml;utf8,<svg/>" data-src="/ch/1/01.webp" />
              <img src="about:blank" data-lazy-src="/ch/1/02.webp" />
            </div></body></html>
        """.trimIndent()
        val http = SourceTransport { req ->
            if (req.url.endsWith("/home")) SourceResponse(200, homeHtml) else SourceResponse(200, pagesHtml)
        }
        val engine = GenericSourceEngine(cfg, http, FakeHeaderStore())

        val items = engine.home(1).valueOrFail()
        assertEquals(
            listOf(
                "https://site.test/covers/1.webp",
                "https://cdn.test/2.webp",
                "https://site.test/covers/3.webp",
            ),
            items.map { it.coverUrl },
        )

        val pages = engine.pages(
            SourceMangaRef("lazy-html", "en", "T", "https://site.test/m/1", ""),
            SourceChapter("1", "1", "https://site.test/m/1/ch-1", null),
        ).valueOrFail()
        assertEquals(
            listOf("https://site.test/ch/1/01.webp", "https://site.test/ch/1/02.webp"),
            pages.map { it.url },
        )
    }

    @Test
    fun html_template_only_fields_work_without_not_star_selector_hacks() = runTest {
        val cfg = SourceConfig(
            api = "template-html",
            language = "en",
            baseUrl = "https://site.test",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/home", format = "html", listSelector = "div.card"),
            ),
            fields = mapOf(
                // Template-only HTML field: selector="" and attr="text" (defaults) without ":not(*)"!
                "item.title" to FieldSpec(
                    template = "[{kind}] {name}",
                    vars = mapOf("kind" to "span.kind", "name" to "span.name"),
                ),
                "item.url" to FieldSpec(
                    template = "{baseUrl}/series/{slug}",
                    vars = mapOf("slug" to "span.slug"),
                ),
            ),
        )
        assertEquals(emptyList(), validator.validate(SourceConfigDocument(1, sources = listOf(cfg))).errors)
        val html = """
            <div class="card">
              <span class="kind">Manhwa</span>
              <span class="name">Tower</span>
              <span class="slug">tower-of-god</span>
              <p>Extra card text that previously blocked template evaluation!</p>
            </div>
        """.trimIndent()
        val items = GenericSourceEngine(cfg, SourceTransport { SourceResponse(200, html) }, FakeHeaderStore()).home(1).valueOrFail()
        assertEquals("[Manhwa] Tower", items.single().title)
        assertEquals("https://site.test/series/tower-of-god", items.single().url)
    }

    @Test
    fun fast_script_json_scanner_handles_comments_earlier_scripts_and_custom_ids() = runTest {
        val cfg = SourceConfig(
            api = "script-fast",
            language = "en",
            baseUrl = "https://next.test",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec(
                    url = "{baseUrl}/home",
                    format = "script-json",
                    scriptId = "__APP_STATE__",
                    root = "items",
                ),
            ),
            fields = mapOf(
                "item.title" to FieldSpec(path = "title"),
                "item.url" to FieldSpec(path = "url"),
            ),
        )
        val html = """
            <!doctype html>
            <html><head>
              <!-- <script id="__APP_STATE__">{"items":[{"title":"CommentTrap","url":"/bad"}]}</script> -->
              <script>var decoy = '<script id="__APP_STATE__">{"items":[{"title":"InlineTrap","url":"/bad"}]}<\/script>';</script>
              <script id="__APP_STATE__2" type="application/json">{"items":[{"title":"PrefixTrap","url":"/bad"}]}</script>
              <script type="application/json" ID="__APP_STATE__">{"items":[{"title":"RealItem","url":"/real"}]}</script>
            </head><body></body></html>
        """.trimIndent()
        val items = GenericSourceEngine(cfg, SourceTransport { SourceResponse(200, html) }, FakeHeaderStore()).home(1).valueOrFail()
        assertEquals(listOf("RealItem"), items.map { it.title })
        assertEquals(listOf("https://next.test/real"), items.map { it.url })

        // Missing island still fails closed with InvalidResponse.
        val missing = GenericSourceEngine(cfg, SourceTransport { SourceResponse(200, "<html><body>no script</body></html>") }, FakeHeaderStore()).home(1)
        assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), missing)
    }

    @Test
    fun fast_script_json_scanner_terminates_cleanly_on_stray_slashes_in_opening_tags() = runTest {
        val cfg = SourceConfig(
            api = "script-slash",
            language = "en",
            baseUrl = "https://next.test",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec(
                    url = "{baseUrl}/home",
                    format = "script-json",
                    root = "items",
                ),
            ),
            fields = mapOf(
                "item.title" to FieldSpec(path = "title"),
                "item.url" to FieldSpec(path = "url"),
            ),
        )

        val cases = listOf(
            """<html><head><script / async id="__NEXT_DATA__">{"items":[{"title":"SlashAsync","url":"/1"}]}</script></head></html>""" to "SlashAsync",
            """<html><head><script a/b id="__NEXT_DATA__">{"items":[{"title":"SlashAttr","url":"/2"}]}</script></head></html>""" to "SlashAttr",
            """<html><head><script / / / >var x=1;</script><script id="__NEXT_DATA__" / async>{"items":[{"title":"AfterStray","url":"/3"}]}</script></head></html>""" to "AfterStray",
        )
        for ((html, expectedTitle) in cases) {
            val items = GenericSourceEngine(cfg, SourceTransport { SourceResponse(200, html) }, FakeHeaderStore()).home(1).valueOrFail()
            assertEquals(listOf(expectedTitle), items.map { it.title }, html)
        }

        // Unclosed tag with stray slash terminates cleanly and fails closed with InvalidResponse.
        val unclosed = GenericSourceEngine(
            cfg,
            SourceTransport { SourceResponse(200, """<html><script / async id="__NEXT_DATA__" """) },
            FakeHeaderStore(),
        ).home(1)
        assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), unclosed)
    }

    @Test
    fun filter_options_limit_raised_to_1024_while_preserving_complexity_cap() {
        fun makeSource(optionCount: Int) = SourceConfig(
            api = "ManyGenres",
            language = "en",
            baseUrl = "https://genres.test",
            engine = "generic",
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/h", listSelector = "div"),
                "search" to EndpointSpec("{baseUrl}/s?q={queryEncoded}", listSelector = "div"),
            ),
            filters = listOf(
                FilterDefinition(
                    id = "genres",
                    label = "Genres",
                    type = "multiselect",
                    options = (1..optionCount).map { FilterOptionSpec("g$it", "Genre $it") },
                    request = FilterRequestSpec(target = "query", param = "g", encode = "csv"),
                ),
            ),
        )

        // 350 and 1024 options pass validation.
        assertEquals(emptyList(), validator.validate(SourceConfigDocument(1, sources = listOf(makeSource(350)))).errors)
        assertEquals(emptyList(), validator.validate(SourceConfigDocument(1, sources = listOf(makeSource(1024)))).errors)

        // 1025 options rejected.
        val over = validator.validate(SourceConfigDocument(1, sources = listOf(makeSource(1025))))
        assertFalse(over.isValid)
        assertTrue(over.errors.any { it.contains("filters[].options") && it.contains("1024") })

        // MAX_SOURCE_COMPLEXITY (20_000) still enforced across multiple large filters (21 * 1000 = 21_000 > 20_000).
        val manyFilters = (1..21).map { idx ->
            FilterDefinition(
                id = "tags_$idx",
                label = "Tags $idx",
                type = "multiselect",
                options = (1..1000).map { FilterOptionSpec("v$it") },
                request = FilterRequestSpec(target = "query", param = "t$idx", encode = "csv"),
            )
        }
        val complexSource = makeSource(1).copy(filters = manyFilters)
        val tooComplex = validator.validate(SourceConfigDocument(1, sources = listOf(complexSource)))
        assertFalse(tooComplex.isValid)
        assertTrue(tooComplex.errors.any { it.contains("complexity") && it.contains("20000") })
    }

    @Test
    fun new_schema_fields_validate_and_backwards_compatible_v1_json_parses_with_safe_defaults() {
        val v1MinimalJson = """
            {
              "schemaVersion": 1,
              "sources": [{
                "api": "LegacyV1",
                "language": "en",
                "baseUrl": "https://v1.test",
                "engine": "generic",
                "endpoints": {"home": {"url": "{baseUrl}/home", "root": "items"}}
              }]
            }
        """.trimIndent()
        val parsedMinimal = SourceConfigParser.parse(v1MinimalJson).valueOrFail().sources.single()
        assertEquals(emptyList(), parsedMinimal.trustedDomainSuffixes)
        assertEquals(emptyMap(), parsedMinimal.imageHeaders)
        assertEquals("none", parsedMinimal.defaultHeadersPolicy)
        assertEquals(emptyList(), parsedMinimal.identityHosts)
        assertEquals(emptyMap(), parsedMinimal.endpoints.getValue("home").headers)
        assertEquals(emptyList(), parsedMinimal.endpoints.getValue("home").challengeMarkers)
        assertEquals(1, parsedMinimal.endpoints.getValue("home").pageStart)
        assertEquals(emptyList(), validator.validate(SourceConfigDocument(1, sources = listOf(parsedMinimal))).errors)

        val validExtended = parsedMinimal.copy(
            trustedDomainSuffixes = listOf("mangalik.net", "cdn.example.co.uk"),
            imageHeaders = mapOf("Referer" to "{baseUrl}/", "Accept" to "image/webp"),
            defaultHeadersPolicy = "browser",
            identityHosts = listOf("api.mangak.io"),
            endpoints = mapOf(
                "home" to EndpointSpec(
                    url = "{baseUrl}/home",
                    root = "items",
                    headers = mapOf("X-Origin" to "{baseUrl}"),
                    challengeMarkers = listOf("Checking your browser"),
                    pageStart = 0,
                ),
            ),
        )
        assertEquals(emptyList(), validator.validate(SourceConfigDocument(1, sources = listOf(validExtended))).errors)

        // Reject invalid values for every new field.
        val badSuffix = validator.validate(SourceConfigDocument(1, sources = listOf(parsedMinimal.copy(trustedDomainSuffixes = listOf("*.mangalik.net", "com")))))
        assertFalse(badSuffix.isValid)
        assertTrue(badSuffix.errors.any { it.contains("trustedDomainSuffixes") })

        val badPolicy = validator.validate(SourceConfigDocument(1, sources = listOf(parsedMinimal.copy(defaultHeadersPolicy = "strict"))))
        assertFalse(badPolicy.isValid)
        assertTrue(badPolicy.errors.any { it.contains("defaultHeadersPolicy") })

        val badImageHeader = validator.validate(SourceConfigDocument(1, sources = listOf(parsedMinimal.copy(imageHeaders = mapOf("Host" to "evil.test")))))
        assertFalse(badImageHeader.isValid)
        assertTrue(badImageHeader.errors.any { it.contains("imageHeaders") })

        val badIdentityHost = validator.validate(SourceConfigDocument(1, sources = listOf(parsedMinimal.copy(identityHosts = listOf("https://api.mangak.io")))))
        assertFalse(badIdentityHost.isValid)
        assertTrue(badIdentityHost.errors.any { it.contains("identityHosts") })

        val badEndpoint = parsedMinimal.copy(
            endpoints = mapOf(
                "home" to EndpointSpec(
                    url = "{baseUrl}/home",
                    root = "items",
                    headers = mapOf("Content-Length" to "10"),
                    challengeMarkers = listOf(" "),
                    pageStart = -1,
                ),
            ),
        )
        val badEpResult = validator.validate(SourceConfigDocument(1, sources = listOf(badEndpoint)))
        assertFalse(badEpResult.isValid)
        assertTrue(badEpResult.errors.any { it.contains("headers") })
        assertTrue(badEpResult.errors.any { it.contains("challengeMarkers") })
        assertTrue(badEpResult.errors.any { it.contains("pageStart") })
    }

    @Test
    fun chaptersPaginated_runs_bounded_parallel_waves_with_max_concurrency_3_and_supports_pageStart() = runTest {
        val cfg = SourceConfig(
            api = "ParallelChapters",
            language = "en",
            baseUrl = "https://ch.test",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/home", format = "json", root = "items"),
                "details" to EndpointSpec("{baseUrl}/series/{id}", format = "json"),
                "chapters" to EndpointSpec(
                    url = "{baseUrl}/series/{id}/chapters?p={page}",
                    format = "json",
                    root = "chapters",
                    pageParam = "page",
                    pageStart = 0,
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
        assertEquals(emptyList(), validator.validate(SourceConfigDocument(1, sources = listOf(cfg))).errors)

        var inFlight = 0
        var maxInFlight = 0
        val http = SourceTransport { req ->
            if (!req.url.contains("/chapters")) {
                return@SourceTransport SourceResponse(200, """{"title":"ParallelSeries"}""")
            }
            val p = req.url.substringAfter("p=").toInt()
            inFlight++
            if (inFlight > maxInFlight) maxInFlight = inFlight
            try {
                // Vary delay so later pages complete before earlier ones — verifying exact output ordering!
                delay(((6 - p).coerceAtLeast(1)) * 10L)
                SourceResponse(
                    200,
                    """{"chapters":[{"num":"$p","name":"Ch $p","url":"/ch/$p"}],"last_page":6}""",
                )
            } finally {
                inFlight--
            }
        }
        val details = GenericSourceEngine(cfg, http, FakeHeaderStore())
            .details(SourceMangaRef("ParallelChapters", "en", "ParallelSeries", "https://ch.test/series/42", ""))
            .valueOrFail()

        // Pages 0..6 fetched in order, bounded concurrency observed (> 1 and <= 3).
        assertEquals(listOf("0", "1", "2", "3", "4", "5", "6"), details.chapters.map { it.number })
        assertTrue(maxInFlight in 2..3, "Expected bounded parallel concurrency in 2..3, observed $maxInFlight")

        // Failure on a middle page fails the entire details call (never returns partial chapters).
        val failingHttp = SourceTransport { req ->
            if (!req.url.contains("/chapters")) return@SourceTransport SourceResponse(200, """{"title":"ParallelSeries"}""")
            val p = req.url.substringAfter("p=").toInt()
            if (p == 3) SourceResponse(500, "err")
            else SourceResponse(200, """{"chapters":[{"num":"$p","name":"Ch $p","url":"/ch/$p"}],"last_page":5}""")
        }
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.Http(500)),
            GenericSourceEngine(cfg, failingHttp, FakeHeaderStore())
                .details(SourceMangaRef("ParallelChapters", "en", "ParallelSeries", "https://ch.test/series/42", "")),
        )
    }
}
