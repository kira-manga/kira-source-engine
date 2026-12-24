package me.manga.kira.source.engine

import kotlinx.coroutines.test.runTest
import me.manga.kira.source.contracts.SourceChapter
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
import me.manga.kira.source.contracts.model.SourceConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** Unit tests for `{id}` extraction, case-insensitive `absolutize()` schemes, and case-insensitive header merging. */
class GenericSourceEngineUrlAndHeaderTest {
    private class RecordingTransport(private val respond: (SourceRequest) -> SourceResponse) : SourceTransport {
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
    fun id_extraction_strips_query_and_fragment_and_does_not_leak_hostname_for_pathless_urls() = runTest {
        val http = RecordingTransport { SourceResponse(200, """{"title":"Fixture"}""") }
        val engine = GenericSourceEngine(baseConfig(), http, FakeHeaderStore())

        val cases = listOf(
            "https://api.example.com/manga/one-piece?tab=chapters" to "https://api.example.com/api/manga/one-piece/info",
            "https://api.example.com/manga/one-piece#top" to "https://api.example.com/api/manga/one-piece/info",
            "https://api.example.com/manga/one-piece/?tab=chapters#top" to "https://api.example.com/api/manga/one-piece/info",
            // Pathless HTTP(S) URLs must resolve {id} to empty, never the hostname ("site.com").
            "https://site.com" to "https://api.example.com/api/manga//info",
            "https://site.com/" to "https://api.example.com/api/manga//info",
            "https://site.com?ref=home#frag" to "https://api.example.com/api/manga//info",
            // Non-URL relative/bare fixtures still strip ?query and #fragment safely.
            "/manga/bare-slug/?a=1#b" to "https://api.example.com/api/manga/bare-slug/info",
            "bare-slug#section" to "https://api.example.com/api/manga/bare-slug/info",
        )

        for ((itemUrl, expectedRequestUrl) in cases) {
            http.requests.clear()
            engine.details(SourceMangaRef("url-header-fixture", "en", "Fixture", itemUrl, "")).valueOrFail()
            assertEquals(expectedRequestUrl, http.requests.single().url, "itemUrl=$itemUrl")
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
}
