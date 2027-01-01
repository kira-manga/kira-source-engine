package me.manga.kira.source.engine

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import me.manga.kira.source.contracts.SourceBaseUrlProvider
import me.manga.kira.source.contracts.SourceChallengeListener
import me.manga.kira.source.contracts.SourceChapter
import me.manga.kira.source.contracts.SourceEngineError
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceFilterSelections
import me.manga.kira.source.contracts.SourceHeaderProvider
import me.manga.kira.source.contracts.SourceMangaRef
import me.manga.kira.source.contracts.SourceRequest
import me.manga.kira.source.contracts.SourceResponse
import me.manga.kira.source.contracts.SourceTransport
import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec
import me.manga.kira.source.contracts.model.FilterConditionSpec
import me.manga.kira.source.contracts.model.FilterDefinition
import me.manga.kira.source.contracts.model.FilterOptionSpec
import me.manga.kira.source.contracts.model.FilterRequestSpec
import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.contracts.model.TransformSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Unit tests for `{id}` extraction, case-insensitive `absolutize()` schemes, and case-insensitive header merging. */
class GenericSourceEngineUrlAndHeaderTest {
    private class RecordingTransport(private val respond: suspend (SourceRequest) -> SourceResponse) : SourceTransport {
        val requests = mutableListOf<SourceRequest>()

        override suspend fun execute(request: SourceRequest): SourceResponse {
            requests += request
            return respond(request)
        }
    }

    private fun <T> SourceEngineResult<T>.valueOrFail(): T = when (this) {
        is SourceEngineResult.Success -> value
        is SourceEngineResult.Failure -> fail("Expected success, got $error")
    }

    private fun baseConfig(
        headers: Map<String, String> = emptyMap(),
        usesCapturedHeaders: Boolean = true,
        filters: List<FilterDefinition> = emptyList(),
    ) = SourceConfig(
        api = "url-header-fixture",
        language = "en",
        baseUrl = "https://api.example.com",
        imageBase = "https://img.example.com",
        engine = "generic",
        headers = headers,
        usesCapturedHeaders = usesCapturedHeaders,
        endpoints = mapOf(
            "home" to EndpointSpec("{baseUrl}/home", format = "json", root = "items"),
            "search" to EndpointSpec("{baseUrl}/search?q={queryEncoded}", format = "json", root = "items"),
            "details" to EndpointSpec("{baseUrl}/api/manga/{id}/info", format = "json"),
            "pages" to EndpointSpec("{chapterUrl}", format = "json", root = "pages"),
        ),
        fields = mapOf(
            "item.title" to FieldSpec(path = "title"),
            "item.url" to FieldSpec(path = "url"),
            "item.cover" to FieldSpec(path = "cover"),
            "detail.title" to FieldSpec(path = "title"),
            "detail.cover" to FieldSpec(path = "cover"),
            "detail.chapters" to FieldSpec(listPath = "chapters"),
            "chapter.number" to FieldSpec(path = "num"),
            "chapter.url" to FieldSpec(path = "url"),
            "page.image" to FieldSpec(path = ""),
        ),
        filters = filters,
    )

    @Test
    fun id_extraction_strips_query_and_fragment_and_fails_closed_when_missing_or_unsafe() = runTest {
        val http = RecordingTransport { SourceResponse(200, """{"title":"Fixture"}""") }
        val engine = GenericSourceEngine(baseConfig(), http, FakeHeaderStore())

        val validCases = listOf(
            "https://api.example.com/manga/one-piece?tab=chapters" to "https://api.example.com/api/manga/one-piece/info",
            "https://api.example.com/manga/one-piece#top" to "https://api.example.com/api/manga/one-piece/info",
            "https://api.example.com/manga/one-piece/?tab=chapters#top" to "https://api.example.com/api/manga/one-piece/info",
            // Non-URL relative/bare fixtures still strip ?query and #fragment safely.
            "/manga/bare-slug/?a=1#b" to "https://api.example.com/api/manga/bare-slug/info",
            "bare-slug#section" to "https://api.example.com/api/manga/bare-slug/info",
        )

        for ((itemUrl, expectedRequestUrl) in validCases) {
            http.requests.clear()
            engine.details(SourceMangaRef("url-header-fixture", "en", "Fixture", itemUrl, "")).valueOrFail()
            assertEquals(expectedRequestUrl, http.requests.single().url, "itemUrl=$itemUrl")
        }

        // Pathless, dot-segment, empty, and malformed scheme URLs fail closed before transport.
        val invalidCases = listOf(
            "",
            "https://site.com",
            "https://site.com/",
            "https://site.com?ref=home#frag",
            "..",
            ".",
            "/manga/..",
            "/manga/.",
            "https://api.example.com/manga/..",
            "https://api.example.com/manga/.",
            "https://user@site.com",
            "https://user@site.com/manga/1",
        )

        for (itemUrl in invalidCases) {
            http.requests.clear()
            val result = engine.details(SourceMangaRef("url-header-fixture", "en", "Fixture", itemUrl, ""))
            assertEquals(SourceEngineResult.Failure(SourceEngineError.Required("request:id")), result, "itemUrl=$itemUrl")
            assertTrue(http.requests.isEmpty(), "Expected no transport call for itemUrl=$itemUrl")
        }
    }

    @Test
    fun absolutize_preserves_uppercase_and_mixed_case_http_schemes_without_prepending_base_url() = runTest {
        val homeBody = """
            {
              "items": [
                {
                  "title": "Upper HTTPS",
                  "url": "HTTPS://api.example.com/manga/1",
                  "cover": "HTTPS://img.example.com/covers/1.jpg"
                },
                {
                  "title": "Mixed HTTP",
                  "url": "HtTp://api.example.com/manga/2",
                  "cover": "HTTP://img.example.com/covers/2.jpg"
                }
              ]
            }
        """.trimIndent()
        val detailsBody = """
            {
              "title": "Upper HTTPS",
              "cover": "HTTPS://img.example.com/covers/detail.jpg",
              "chapters": [
                { "num": "1", "url": "HTTPS://api.example.com/manga/1/ch/1" }
              ]
            }
        """.trimIndent()
        val http = RecordingTransport { request ->
            if (request.url.endsWith("/home")) {
                SourceResponse(200, homeBody)
            } else {
                SourceResponse(200, detailsBody)
            }
        }
        val engine = GenericSourceEngine(baseConfig(), http, FakeHeaderStore())

        val items = engine.home(1).valueOrFail()
        assertEquals(listOf("HTTPS://api.example.com/manga/1", "HtTp://api.example.com/manga/2"), items.map { it.url })
        assertEquals(listOf("HTTPS://img.example.com/covers/1.jpg", "HTTP://img.example.com/covers/2.jpg"), items.map { it.coverUrl })

        val details = engine.details(SourceMangaRef("url-header-fixture", "en", "Upper HTTPS", "https://api.example.com/manga/1", "")).valueOrFail()
        assertEquals("HTTPS://img.example.com/covers/detail.jpg", details.coverUrl)
        assertEquals("HTTPS://api.example.com/manga/1/ch/1", details.chapters.single().url)
    }

    @Test
    fun headers_merge_case_insensitively_across_static_captured_and_filter_layers() = runTest {
        val staticHeaders = mapOf(
            "User-Agent" to "static-ua",
            "Referer" to "https://static.example.com",
            "X-Lang" to "en",
            "Accept" to "application/json",
        )
        val capturedHeaders = mapOf(
            "user-agent" to "captured-ua",
            "REFERER" to "https://captured.example.com",
            "Cookie" to "session=fixture",
        )
        val filters = listOf(
            FilterDefinition(
                id = "lang",
                label = "Language",
                type = "text",
                request = FilterRequestSpec(target = "header", param = "x-lang"),
            ),
            FilterDefinition(
                id = "ua",
                label = "UA",
                type = "text",
                request = FilterRequestSpec(target = "header", param = "USER-AGENT"),
            ),
        )
        val http = RecordingTransport { request ->
            if (request.url.contains("/chapter/")) {
                SourceResponse(200, """{"pages":["https://img.example.com/1.webp"]}""")
            } else {
                SourceResponse(200, """{"items":[]}""")
            }
        }
        val engine = GenericSourceEngine(
            config = baseConfig(headers = staticHeaders, usesCapturedHeaders = true, filters = filters),
            http = http,
            headerStore = FakeHeaderStore(capturedHeaders),
        )

        // Home: static + captured merges case-insensitively (no duplicate User-Agent / user-agent or Referer / REFERER).
        engine.home(1).valueOrFail()
        assertEquals(
            mapOf(
                "X-Lang" to "en",
                "Accept" to "application/json",
                "user-agent" to "captured-ua",
                "REFERER" to "https://captured.example.com",
                "Cookie" to "session=fixture",
            ),
            http.requests.last().headers,
        )

        // Search: filter headers override both static and captured headers case-insensitively.
        engine.search(
            query = "q",
            page = 1,
            filters = SourceFilterSelections(mapOf("lang" to listOf("ar"), "ua" to listOf("filter-ua"))),
        ).valueOrFail()
        assertEquals(
            mapOf(
                "Accept" to "application/json",
                "REFERER" to "https://captured.example.com",
                "Cookie" to "session=fixture",
                "x-lang" to "ar",
                "USER-AGENT" to "filter-ua",
            ),
            http.requests.last().headers,
        )

        // Pages: page headers also carry deduplicated case-insensitive merged headers.
        val pages = engine.pages(
            SourceMangaRef("url-header-fixture", "en", "Fixture", "https://api.example.com/manga/1", ""),
            SourceChapter("1", "Ch 1", "https://api.example.com/chapter/1", null),
        ).valueOrFail()
        assertEquals(
            mapOf(
                "X-Lang" to "en",
                "Accept" to "application/json",
                "user-agent" to "captured-ua",
                "REFERER" to "https://captured.example.com",
                "Cookie" to "session=fixture",
            ),
            pages.single().headers,
        )
    }

    @Test
    fun invalid_static_or_captured_headers_fail_closed_before_transport() = runTest {
        val http = RecordingTransport { fail("Invalid header must not reach transport") }
        val badStatic = GenericSourceEngine(
            config = baseConfig(headers = mapOf("X-Bad" to "val\r\nX-Injected: 1"), usesCapturedHeaders = false),
            http = http,
            headerStore = FakeHeaderStore(),
        )
        assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), badStatic.home(1))

        val badCapturedValue = GenericSourceEngine(
            config = baseConfig(usesCapturedHeaders = true),
            http = http,
            headerStore = FakeHeaderStore(mapOf("Cookie" to "a=1\u0085b=2")),
        )
        assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), badCapturedValue.home(1))

        val badCapturedName = GenericSourceEngine(
            config = baseConfig(usesCapturedHeaders = true),
            http = http,
            headerStore = FakeHeaderStore(mapOf("Bad Header" to "value")),
        )
        assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), badCapturedName.home(1))
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun absolutize_trims_resolves_root_relative_against_origin_and_rejects_non_http_schemes() = runTest {
        val homeBody = """
            {
              "items": [
                {
                  "title": "Root Relative",
                  "url": "  /manga/1  ",
                  "cover": "  /covers/1.jpg  "
                },
                {
                  "title": "Relative Segment",
                  "url": "manga/2",
                  "cover": "covers/2.jpg"
                },
                {
                  "title": "Javascript And Data",
                  "url": "  javascript:alert(1)  ",
                  "cover": "data:image/png;base64,AAA"
                }
              ]
            }
        """.trimIndent()
        val config = baseConfig().copy(
            baseUrl = "https://api.example.com:8443/v2/api",
            imageBase = "https://img.example.com/uploads/v1",
        )
        val http = RecordingTransport { SourceResponse(200, homeBody) }
        val items = GenericSourceEngine(config, http, FakeHeaderStore()).home(1).valueOrFail()

        assertEquals("https://api.example.com:8443/manga/1", items[0].url)
        assertEquals("https://img.example.com/covers/1.jpg", items[0].coverUrl)
        assertEquals("https://api.example.com:8443/v2/api/manga/2", items[1].url)
        assertEquals("https://img.example.com/uploads/v1/covers/2.jpg", items[1].coverUrl)
        assertEquals("", items[2].url)
        assertEquals("", items[2].coverUrl)
    }

    @Test
    fun non_finite_ratings_and_page_orders_are_handled_safely() = runTest {
        val homeBody = """
            {
              "items": [
                { "title": "NaN", "url": "/1", "score": "NaN" },
                { "title": "Inf", "url": "/2", "score": "Infinity" },
                { "title": "NegInf", "url": "/3", "score": "-Infinity" },
                { "title": "Valid", "url": "/4", "score": "8.7" }
              ]
            }
        """.trimIndent()
        val pagesBody = """
            {
              "pages": [
                { "url": "https://img.example.com/2.webp", "order": "2" },
                { "url": "https://img.example.com/nan.webp", "order": "NaN" },
                { "url": "https://img.example.com/inf.webp", "order": "Infinity" },
                { "url": "https://img.example.com/1.webp", "order": "1" }
              ]
            }
        """.trimIndent()
        val config = baseConfig().copy(
            fields = baseConfig().fields + mapOf(
                "item.rating" to FieldSpec(path = "score"),
                "page.image" to FieldSpec(path = "url"),
                "page.order" to FieldSpec(path = "order"),
            ),
        )
        val http = RecordingTransport { request ->
            if (request.url.endsWith("/home")) SourceResponse(200, homeBody) else SourceResponse(200, pagesBody)
        }
        val engine = GenericSourceEngine(config, http, FakeHeaderStore())
        val items = engine.home(1).valueOrFail()
        assertNull(items[0].rating)
        assertNull(items[1].rating)
        assertNull(items[2].rating)
        assertEquals(8, items[3].rating)

        val pages = engine.pages(
            SourceMangaRef("url-header-fixture", "en", "Fixture", "https://api.example.com/manga/1", ""),
            SourceChapter("1", "Ch 1", "https://api.example.com/chapter/1", null),
        ).valueOrFail()
        assertEquals(
            listOf(
                "https://img.example.com/nan.webp",
                "https://img.example.com/inf.webp",
                "https://img.example.com/1.webp",
                "https://img.example.com/2.webp",
            ),
            pages.map { it.url },
        )
    }

    @Test
    fun chosen_root_dir_uses_coalesced_paths_ignoring_empty_comma_entries() = runTest {
        val config = baseConfig().copy(
            endpoints = baseConfig().endpoints + (
                "pages" to EndpointSpec(
                    url = "{chapterUrl}",
                    format = "json",
                    root = ",webp_pages,,pages",
                    rootDirs = listOf("hq_webp", "hq"),
                )
            ),
            fields = baseConfig().fields + (
                "page.image" to FieldSpec(
                    template = "{imageBase}/{dir}/{file}",
                    vars = mapOf("dir" to "root:__dir", "file" to "file"),
                )
            ),
        )
        val http = RecordingTransport {
            SourceResponse(200, """{"webp_pages":[{"file":"1.webp"}],"pages":[{"file":"1.jpg"}]}""")
        }
        val pages = GenericSourceEngine(config, http, FakeHeaderStore()).pages(
            SourceMangaRef("url-header-fixture", "en", "Fixture", "https://api.example.com/manga/1", ""),
            SourceChapter("1", "Ch 1", "https://api.example.com/chapter/1", null),
        ).valueOrFail()
        assertEquals(listOf("https://img.example.com/hq_webp/1.webp"), pages.map { it.url })
    }

    @Test
    fun service_unavailable_503_with_bare_cloudflare_text_is_not_misclassified_as_challenge() = runTest {
        val signals = mutableListOf<Pair<String, String>>()
        val listener = SourceChallengeListener { api, url -> signals += api to url }

        val outageHttp = RecordingTransport { SourceResponse(503, "<html><body>503 Service Unavailable - Cloudflare</body></html>") }
        val outageEngine = GenericSourceEngine(baseConfig(), outageHttp, FakeHeaderStore(), cloudflare = listener)
        assertEquals(SourceEngineResult.Failure(SourceEngineError.Http(503)), outageEngine.home(1))
        assertTrue(signals.isEmpty())

        val challengeHttp = RecordingTransport { SourceResponse(503, """<html><script src="/cdn-cgi/challenge-platform/h/b"></script></html>""") }
        val challengeEngine = GenericSourceEngine(baseConfig(), challengeHttp, FakeHeaderStore(), cloudflare = listener)
        assertEquals(SourceEngineResult.Failure(SourceEngineError.Challenge(503, "https://api.example.com/home")), challengeEngine.home(1))
        assertEquals(listOf("url-header-fixture" to "https://api.example.com/home"), signals)
    }

    @Test
    fun framing_and_routing_headers_in_static_or_captured_layers_fail_closed_before_transport() = runTest {
        val http = RecordingTransport { fail("Forbidden header must not reach transport") }
        val forbidden = listOf(
            "Host", "Content-Length", "Transfer-Encoding", "Connection",
            "Keep-Alive", "Proxy-Connection", "TE", "Trailer",
            "Upgrade", "Expect", "Set-Cookie", "Proxy-Authorization",
        )
        for (name in forbidden) {
            val badStatic = GenericSourceEngine(
                config = baseConfig(headers = mapOf(name to "value"), usesCapturedHeaders = false),
                http = http,
                headerStore = FakeHeaderStore(),
            )
            assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), badStatic.home(1), "static=$name")

            val badCaptured = GenericSourceEngine(
                config = baseConfig(usesCapturedHeaders = true),
                http = http,
                headerStore = FakeHeaderStore(mapOf(name to "value")),
            )
            assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), badCaptured.home(1), "captured=$name")
        }
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun live_base_url_provider_rejects_query_fragment_and_malformed_hosts() = runTest {
        val invalidMirrors = listOf(
            "https://mirror.example/api?v=1",
            "https://mirror.example/api#frag",
            "https://127.1",
            "https://0x7f000001",
            "https://mirror.example.",
            "https://mirror.example/{bad}",
        )
        for (mirror in invalidMirrors) {
            val http = RecordingTransport { SourceResponse(200, """{"items":[]}""") }
            val engine = GenericSourceEngine(
                config = baseConfig(usesCapturedHeaders = false),
                http = http,
                headerStore = FakeHeaderStore(),
                baseUrlProvider = SourceBaseUrlProvider { mirror },
            )
            engine.home(1).valueOrFail()
            assertEquals("https://api.example.com/home", http.requests.single().url, "mirror=$mirror")
        }
    }

    @Test
    fun challenge_listener_is_gated_to_authorized_or_resolved_live_base_initial_origins() = runTest {
        val signals = mutableListOf<Pair<String, String>>()
        val listener = SourceChallengeListener { api, url -> signals += api to url }
        val config = baseConfig(usesCapturedHeaders = false).copy(
            endpoints = baseConfig().endpoints + ("details" to EndpointSpec("{itemUrl}", format = "json")),
        )

        // Untrusted foreign initial URL does NOT fire onChallenge, while still failing Challenge(403, url).
        val foreignHttp = RecordingTransport { SourceResponse(403, "Just a moment") }
        val foreignEngine = GenericSourceEngine(config, foreignHttp, FakeHeaderStore(), cloudflare = listener)
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.Challenge(403, "https://foreign.test/manga/1")),
            foreignEngine.details(SourceMangaRef("url-header-fixture", "en", "X", "https://foreign.test/manga/1", "")),
        )
        assertTrue(signals.isEmpty())

        // Resolved live mirror base URL DOES fire onChallenge with its initial request URL.
        val mirrorHttp = RecordingTransport { SourceResponse(403, "Just a moment") }
        val mirrorEngine = GenericSourceEngine(
            config = config,
            http = mirrorHttp,
            headerStore = FakeHeaderStore(),
            cloudflare = listener,
            baseUrlProvider = SourceBaseUrlProvider { "https://mirror.example.com" },
        )
        assertEquals(SourceEngineResult.Failure(SourceEngineError.Challenge(403, "https://mirror.example.com/home")), mirrorEngine.home(1))
        assertEquals(listOf("url-header-fixture" to "https://mirror.example.com/home"), signals)
    }

    @Test
    fun extract_item_id_rejects_scheme_authority_and_malformed_relative_references() = runTest {
        val http = RecordingTransport { fail("Invalid itemUrl must not reach transport") }
        val engine = GenericSourceEngine(baseConfig(usesCapturedHeaders = false), http, FakeHeaderStore())
        val rejected = listOf(
            "//evil.test/manga/1",
            "javascript:alert(1)/1",
            "https:manga/1",
            "/manga/1\n",
            "/manga/1\\2",
            "/manga/%GG",
            " bare-slug ",
        )
        for (itemUrl in rejected) {
            val result = engine.details(SourceMangaRef("url-header-fixture", "en", "Fixture", itemUrl, ""))
            assertEquals(SourceEngineResult.Failure(SourceEngineError.Required("request:id")), result, "itemUrl=$itemUrl")
        }
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun absolutize_rejects_unsafe_urls_and_encodes_html_image_path_spaces() = runTest {
        val unsafeBody = """
            {
              "items": [
                { "title": "TripleSlash", "url": "///evil.test/1", "cover": "https://user@img.example.com/1.jpg" },
                { "title": "Backslash", "url": "https://api.example.com\\@evil.test/1", "cover": "/covers/bad\u0000.jpg" },
                { "title": "BadPort", "url": "https://api.example.com:0/1", "cover": "https://127.1/cover.jpg" }
              ]
            }
        """.trimIndent()
        val jsonHttp = RecordingTransport { SourceResponse(200, unsafeBody) }
        val items = GenericSourceEngine(baseConfig(usesCapturedHeaders = false), jsonHttp, FakeHeaderStore()).home(1).valueOrFail()
        assertEquals(listOf("", "", ""), items.map { it.url })
        assertEquals(listOf("", "", ""), items.map { it.coverUrl })

        val htmlConfig = baseConfig(usesCapturedHeaders = false).copy(
            endpoints = mapOf("home" to EndpointSpec("{baseUrl}/home", format = "html", listSelector = "div.card")),
            fields = mapOf(
                "item.title" to FieldSpec(selector = "a", attr = "text"),
                "item.url" to FieldSpec(selector = "a", attr = "href"),
                "item.cover" to FieldSpec(selector = "img", attr = "src"),
            ),
        )
        val htmlHttp = RecordingTransport {
            SourceResponse(200, """<div class="card"><a href="/m/1">T</a><img src="/covers/One Piece.jpg"></div>""")
        }
        val htmlItems = GenericSourceEngine(htmlConfig, htmlHttp, FakeHeaderStore()).home(1).valueOrFail()
        assertEquals("https://img.example.com/covers/One%20Piece.jpg", htmlItems.single().coverUrl)
    }

    @Test
    fun post_json_escapes_non_filter_vars_without_double_escaping_query_json_or_body_json_filters() = runTest {
        val http = RecordingTransport { SourceResponse(200, """{"items":[],"title":"Ok"}""") }
        val toggle = FilterDefinition(
            id = "advanced",
            label = "Advanced",
            type = "toggle",
            default = "false",
            request = FilterRequestSpec(target = "query", param = "adv", trueValue = "1"),
        )
        val hiddenGenres = FilterDefinition(
            id = "genres",
            label = "Genres",
            type = "multiselect",
            options = listOf(FilterOptionSpec("action")),
            defaults = listOf("action"),
            request = FilterRequestSpec(target = "body-json", param = "genres_json", encode = "json-array"),
            visibleWhen = listOf(FilterConditionSpec("advanced", listOf("true"))),
        )
        val authorFilter = FilterDefinition(
            id = "author",
            label = "Author",
            type = "text",
            default = "o\"da\\1",
            request = FilterRequestSpec(target = "body-json", param = "author_json", encode = "single"),
        )
        val config = baseConfig(usesCapturedHeaders = false, filters = listOf(toggle, hiddenGenres, authorFilter)).copy(
            endpoints = baseConfig().endpoints + mapOf(
                "search" to EndpointSpec(
                    url = "{baseUrl}/search",
                    method = "post-json",
                    format = "json",
                    root = "items",
                    jsonBody = """{"q":"{queryJson}","genres":{genres_json},"author":"{author_json}"}""",
                ),
                "details" to EndpointSpec(
                    url = "{baseUrl}/details",
                    method = "post-json",
                    format = "json",
                    jsonBody = """{"url":"{itemUrl}"}""",
                ),
            ),
        )
        val engine = GenericSourceEngine(config, http, FakeHeaderStore())
        engine.search("a\"b\\c", 1).valueOrFail()
        assertEquals(
            """{"q":"a\"b\\c","genres":[],"author":"o\"da\\1"}""",
            http.requests.last().jsonBody,
        )

        engine.details(SourceMangaRef("url-header-fixture", "en", "X", "https://api.example.com/manga/a\"b\\c", "")).valueOrFail()
        assertEquals(
            """{"url":"https://api.example.com/manga/a\"b\\c"}""",
            http.requests.last().jsonBody,
        )
    }

    @Test
    fun oversized_response_body_fails_closed_before_challenge_scan_or_parsing() = runTest {
        val signals = mutableListOf<Pair<String, String>>()
        val listener = SourceChallengeListener { api, url -> signals += api to url }
        val oversizedChallenge = "Just a moment " + "a".repeat(GenericSourceEngine.MAX_RESPONSE_CHARS)
        val http = RecordingTransport { SourceResponse(403, oversizedChallenge) }
        val engine = GenericSourceEngine(baseConfig(usesCapturedHeaders = false), http, FakeHeaderStore(), cloudflare = listener)
        assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), engine.home(1))
        assertTrue(signals.isEmpty())
    }

    @Test
    fun timeout_cancellation_and_cause_chain_error_classification_work_across_platforms() = runTest {
        // Inner TimeoutCancellationException (caller coroutine stays active) -> SourceEngineError.Timeout.
        val innerTimeoutHttp = RecordingTransport {
            withTimeout(10L) { delay(100L) }
            SourceResponse(200, """{"items":[]}""")
        }
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.Timeout),
            GenericSourceEngine(baseConfig(usesCapturedHeaders = false), innerTimeoutHttp, FakeHeaderStore()).home(1),
        )

        // Outer TimeoutCancellationException (caller coroutine cancelled) -> rethrown.
        val outerTimeoutHttp = RecordingTransport {
            delay(100L)
            SourceResponse(200, """{"items":[]}""")
        }
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(10L) {
                GenericSourceEngine(baseConfig(usesCapturedHeaders = false), outerTimeoutHttp, FakeHeaderStore()).home(1)
            }
        }

        // SerializationException takes priority even when its message contains "timeout" or "unknown host".
        val cases = listOf(
            SerializationException("unexpected token: timeout") to SourceEngineError.InvalidResponse,
            IllegalStateException("wrapper timeout", SerializationException("bad json")) to SourceEngineError.InvalidResponse,
            IllegalStateException("wrapper", SocketTimeoutException("read failed")) to SourceEngineError.Timeout,
            IllegalStateException("wrapper", HttpRequestTimeoutException("request failed")) to SourceEngineError.Timeout,
            IllegalStateException("Error Domain=NSURLErrorDomain Code=-1001") to SourceEngineError.Timeout,
            IllegalStateException("wrapper", UnknownHostException("dns")) to SourceEngineError.NoConnectivity,
            IllegalStateException("wrapper", UnresolvedAddressException("dns")) to SourceEngineError.NoConnectivity,
            IllegalStateException("wrapper", ConnectException("connect")) to SourceEngineError.NoConnectivity,
            IllegalStateException("wrapper", NoRouteToHostException("route")) to SourceEngineError.NoConnectivity,
            IllegalStateException("The Internet connection appears to be offline.") to SourceEngineError.NoConnectivity,
            IllegalStateException("A server with the specified hostname could not be found.") to SourceEngineError.NoConnectivity,
            IllegalStateException("Cannot find host") to SourceEngineError.NoConnectivity,
            IllegalStateException("Could not connect to the server.") to SourceEngineError.NoConnectivity,
            IllegalStateException("The network connection was lost.") to SourceEngineError.NoConnectivity,
            IllegalStateException("NSURLErrorDomain Code=-1009") to SourceEngineError.NoConnectivity,
            IllegalStateException("NSURLErrorDomain Code=-1003") to SourceEngineError.NoConnectivity,
            IllegalStateException("NSURLErrorDomain Code=-1004") to SourceEngineError.NoConnectivity,
            IllegalStateException("NSURLErrorDomain Code=-1005") to SourceEngineError.NoConnectivity,
            // Date-like token "2026-1001" must not false-match NSURLError -1001.
            IllegalStateException("unexpected failure 2026-1001") to SourceEngineError.Unexpected("IllegalStateException"),
        )
        for ((exception, expected) in cases) {
            val http = RecordingTransport { throw exception }
            val result = GenericSourceEngine(baseConfig(usesCapturedHeaders = false), http, FakeHeaderStore()).home(1)
            assertEquals(SourceEngineResult.Failure(expected), result, "exception=$exception")
        }
    }

    @Test
    fun details_snapshots_headers_once_across_details_and_paginated_chapters_and_precompiles_regexes() = runTest {
        var headerReads = 0
        val captured = mutableMapOf("X-Session" to "snapshot-1")
        val config = baseConfig(usesCapturedHeaders = true).copy(
            endpoints = baseConfig().endpoints + mapOf(
                "details" to EndpointSpec("{baseUrl}/series/{id}", format = "json"),
                "chapters" to EndpointSpec(
                    url = "{baseUrl}/series/{id}/chapters?page={page}",
                    format = "json",
                    root = "chapters",
                    pageParam = "page",
                    lastPageLocator = "hasNext",
                ),
            ),
            fields = baseConfig().fields + mapOf(
                "chapter.number" to FieldSpec(
                    path = "title",
                    transform = listOf(TransformSpec("regex-extract", mapOf("pattern" to "\\d+", "which" to "last"))),
                ),
                "chapter.name" to FieldSpec(path = "title"),
            ),
        )
        val http = RecordingTransport { request ->
            when (request.url) {
                "https://api.example.com/series/1" -> {
                    captured["X-Session"] = "mutated"
                    SourceResponse(200, """{"title":"Fixture"}""")
                }
                "https://api.example.com/series/1/chapters?page=1" ->
                    SourceResponse(200, """{"chapters":[{"title":"Ch 10","url":"/c/10"}],"hasNext":true}""")
                "https://api.example.com/series/1/chapters?page=2" ->
                    SourceResponse(200, """{"chapters":[{"title":"Ch 11","url":"/c/11"}],"hasNext":false}""")
                else -> fail("Unexpected URL ${request.url}")
            }
        }
        val engine = GenericSourceEngine(config, http, SourceHeaderProvider { headerReads++; captured })
        val details = engine.details(SourceMangaRef("url-header-fixture", "en", "Fixture", "https://api.example.com/series/1", "")).valueOrFail()
        assertEquals(1, headerReads)
        assertEquals(listOf("10", "11"), details.chapters.map { it.number })
        assertTrue(http.requests.all { it.headers == mapOf("X-Session" to "snapshot-1") })
    }

    private class UnknownHostException(message: String = "") : Exception(message)
    private class UnresolvedAddressException(message: String = "") : Exception(message)
    private class ConnectException(message: String = "") : Exception(message)
    private class NoRouteToHostException(message: String = "") : Exception(message)
    private class SocketTimeoutException(message: String = "") : Exception(message)
    private class HttpRequestTimeoutException(message: String = "") : Exception(message)
}
