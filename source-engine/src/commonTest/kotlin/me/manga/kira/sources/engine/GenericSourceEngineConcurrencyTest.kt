package me.manga.kira.source.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import me.manga.kira.source.contracts.SourceBaseUrlProvider
import me.manga.kira.source.contracts.SourceChapter
import me.manga.kira.source.contracts.SourceChapterRef
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceHeaderProvider
import me.manga.kira.source.contracts.SourceListItem
import me.manga.kira.source.contracts.SourceMangaRef
import me.manga.kira.source.contracts.SourcePage
import me.manga.kira.source.contracts.SourceResponse
import me.manga.kira.source.contracts.SourceTransport
import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec
import me.manga.kira.source.contracts.model.SourceConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Deterministic barrier-based concurrency tests verifying that overlapping invocations on a single
 * [GenericSourceEngine] instance retain their own resolved base URL across suspension points.
 */
class GenericSourceEngineConcurrencyTest {

    private fun <T> SourceEngineResult<T>.valueOrFail(): T = when (this) {
        is SourceEngineResult.Success -> value
        is SourceEngineResult.Failure -> fail("expected success, got $error")
    }

    @Test
    fun concurrent_home_and_search_keep_each_invocations_resolved_base_url() = runTest {
        val bases = ArrayDeque(listOf(MIRROR_A, MIRROR_B))
        val homeInFlight = CompletableDeferred<Unit>()
        val releaseHome = CompletableDeferred<Unit>()
        val requestedUrls = mutableListOf<String>()

        val engine = GenericSourceEngine(
            config = HTML_LIST_CONFIG,
            baseUrlProvider = SourceBaseUrlProvider { bases.removeFirst() },
            headerStore = SourceHeaderProvider { emptyMap() },
            http = SourceTransport { request ->
                requestedUrls += request.url
                when (request.url) {
                    "$MIRROR_A/home?page=1" -> {
                        homeInFlight.complete(Unit)
                        releaseHome.await()
                        SourceResponse(
                            status = 200,
                            body = """
                                <html><body>
                                  <div class="card">
                                    <a class="title" href="/series/alpha">Alpha</a>
                                    <img class="cover" src="/covers/alpha.jpg" />
                                    <div class="chip"><a href="/series/alpha/ch-1">1</a></div>
                                  </div>
                                </body></html>
                            """.trimIndent(),
                        )
                    }

                    "$MIRROR_B/search?q=beta&page=1" -> {
                        SourceResponse(
                            status = 200,
                            body = """
                                <html><body>
                                  <div class="card">
                                    <a class="title" href="/series/beta">Beta</a>
                                    <img class="cover" src="/covers/beta.jpg" />
                                    <div class="chip"><a href="/series/beta/ch-2">2</a></div>
                                  </div>
                                </body></html>
                            """.trimIndent(),
                        )
                    }

                    else -> fail("unexpected request URL: ${request.url}")
                }
            },
        )

        val homeDeferred = async { engine.home(1) }
        homeInFlight.await()

        val searchResult = engine.search("beta", 1).valueOrFail()
        releaseHome.complete(Unit)
        val homeResult = homeDeferred.await().valueOrFail()

        assertEquals(
            listOf(
                SourceListItem(
                    api = API,
                    language = "en",
                    title = "Alpha",
                    url = "$MIRROR_A/series/alpha",
                    coverUrl = "$MIRROR_A/covers/alpha.jpg",
                    rating = null,
                    genres = emptyList(),
                    recentChapters = listOf(SourceChapterRef(number = "1", url = "$MIRROR_A/series/alpha/ch-1")),
                ),
            ),
            homeResult,
        )
        assertEquals(
            listOf(
                SourceListItem(
                    api = API,
                    language = "en",
                    title = "Beta",
                    url = "$MIRROR_B/series/beta",
                    coverUrl = "$MIRROR_B/covers/beta.jpg",
                    rating = null,
                    genres = emptyList(),
                    recentChapters = listOf(SourceChapterRef(number = "2", url = "$MIRROR_B/series/beta/ch-2")),
                ),
            ),
            searchResult,
        )
        assertEquals(listOf("$MIRROR_A/home?page=1", "$MIRROR_B/search?q=beta&page=1"), requestedUrls)
    }

    @Test
    fun concurrent_details_with_paginated_chapters_keep_each_invocations_resolved_base_url() = runTest {
        val bases = ArrayDeque(listOf(MIRROR_A, MIRROR_B))
        val firstDetailsPausedAtPage1 = CompletableDeferred<Unit>()
        val releaseFirstDetails = CompletableDeferred<Unit>()
        val requestedUrls = mutableListOf<String>()

        val engine = GenericSourceEngine(
            config = SEPARATED_DETAILS_CONFIG,
            baseUrlProvider = SourceBaseUrlProvider { bases.removeFirst() },
            headerStore = SourceHeaderProvider { emptyMap() },
            http = SourceTransport { request ->
                requestedUrls += request.url
                when (request.url) {
                    "$MIRROR_A/series/a" -> SourceResponse(
                        status = 200,
                        body = """{"title":"Series A","cover":"/covers/a.webp"}""",
                    )

                    "$MIRROR_A/series/a/chapters?page=1" -> {
                        firstDetailsPausedAtPage1.complete(Unit)
                        releaseFirstDetails.await()
                        SourceResponse(
                            status = 200,
                            body = """{"chapters":[{"id":"a1","name":"A1"}],"hasNext":true}""",
                        )
                    }

                    "$MIRROR_A/series/a/chapters?page=2" -> SourceResponse(
                        status = 200,
                        body = """{"chapters":[{"id":"a2","name":"A2"}],"hasNext":false}""",
                    )

                    "$MIRROR_B/series/b" -> SourceResponse(
                        status = 200,
                        body = """{"title":"Series B","cover":"/covers/b.webp"}""",
                    )

                    "$MIRROR_B/series/b/chapters?page=1" -> SourceResponse(
                        status = 200,
                        body = """{"chapters":[{"id":"b1","name":"B1"}],"hasNext":true}""",
                    )

                    "$MIRROR_B/series/b/chapters?page=2" -> SourceResponse(
                        status = 200,
                        body = """{"chapters":[{"id":"b2","name":"B2"}],"hasNext":false}""",
                    )

                    else -> fail("unexpected request URL: ${request.url}")
                }
            },
        )

        val mangaA = SourceMangaRef(API, "en", "Series A", "$MIRROR_A/series/a", "")
        val mangaB = SourceMangaRef(API, "en", "Series B", "$MIRROR_B/series/b", "")

        val detailsADeferred = async { engine.details(mangaA) }
        firstDetailsPausedAtPage1.await()

        val detailsB = engine.details(mangaB).valueOrFail()
        releaseFirstDetails.complete(Unit)
        val detailsA = detailsADeferred.await().valueOrFail()

        assertEquals("$MIRROR_A/covers/a.webp", detailsA.coverUrl)
        assertEquals(
            listOf("$MIRROR_A/read/a1", "$MIRROR_A/read/a2"),
            detailsA.chapters.map { it.url },
        )
        assertEquals("$MIRROR_B/covers/b.webp", detailsB.coverUrl)
        assertEquals(
            listOf("$MIRROR_B/read/b1", "$MIRROR_B/read/b2"),
            detailsB.chapters.map { it.url },
        )
        assertEquals(
            listOf(
                "$MIRROR_A/series/a",
                "$MIRROR_A/series/a/chapters?page=1",
                "$MIRROR_B/series/b",
                "$MIRROR_B/series/b/chapters?page=1",
                "$MIRROR_B/series/b/chapters?page=2",
                "$MIRROR_A/series/a/chapters?page=2",
            ),
            requestedUrls,
        )
    }

    @Test
    fun concurrent_pages_keep_each_invocations_resolved_base_url_and_header_snapshot() = runTest {
        val bases = ArrayDeque(listOf(MIRROR_A, MIRROR_B))
        val headerSnapshots = ArrayDeque(
            listOf(
                mapOf("X-Snapshot" to "alpha"),
                mapOf("X-Snapshot" to "beta"),
            ),
        )
        val pagesAInFlight = CompletableDeferred<Unit>()
        val releasePagesA = CompletableDeferred<Unit>()
        val requestedUrls = mutableListOf<String>()

        val engine = GenericSourceEngine(
            config = PAGES_CONFIG,
            baseUrlProvider = SourceBaseUrlProvider { bases.removeFirst() },
            headerStore = SourceHeaderProvider { headerSnapshots.removeFirst() },
            http = SourceTransport { request ->
                requestedUrls += request.url
                when (request.url) {
                    "$MIRROR_A/api/pages/10" -> {
                        pagesAInFlight.complete(Unit)
                        releasePagesA.await()
                        SourceResponse(
                            status = 200,
                            body = """{"pages":[{"file":"p1.webp"},{"file":"p2.webp"}]}""",
                        )
                    }

                    "$MIRROR_B/api/pages/20" -> SourceResponse(
                        status = 200,
                        body = """{"pages":[{"file":"q1.webp"}]}""",
                    )

                    else -> fail("unexpected request URL: ${request.url}")
                }
            },
        )

        val mangaA = SourceMangaRef(API, "en", "Alpha", "$MIRROR_A/series/a", "")
        val chapterA = SourceChapter("1", "Chapter 1", "$MIRROR_A/read/10", null)
        val mangaB = SourceMangaRef(API, "en", "Beta", "$MIRROR_B/series/b", "")
        val chapterB = SourceChapter("2", "Chapter 2", "$MIRROR_B/read/20", null)

        val pagesADeferred = async { engine.pages(mangaA, chapterA) }
        pagesAInFlight.await()

        val pagesB = engine.pages(mangaB, chapterB).valueOrFail()
        releasePagesA.complete(Unit)
        val pagesA = pagesADeferred.await().valueOrFail()

        assertEquals(
            listOf(
                SourcePage("$MIRROR_A/img/p1.webp", mapOf("X-Snapshot" to "alpha")),
                SourcePage("$MIRROR_A/img/p2.webp", mapOf("X-Snapshot" to "alpha")),
            ),
            pagesA,
        )
        assertEquals(
            listOf(
                SourcePage("$MIRROR_B/img/q1.webp", mapOf("X-Snapshot" to "beta")),
            ),
            pagesB,
        )
        assertEquals(listOf("$MIRROR_A/api/pages/10", "$MIRROR_B/api/pages/20"), requestedUrls)
    }

    private companion object {
        const val API = "concurrency-fixture"
        const val MIRROR_A = "https://mirror-a.example"
        const val MIRROR_B = "https://mirror-b.example"

        val HTML_LIST_CONFIG = SourceConfig(
            api = API,
            language = "en",
            baseUrl = "https://configured.example",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec(url = "{baseUrl}/home?page={page}", format = "html", listSelector = "div.card"),
                "search" to EndpointSpec(
                    url = "{baseUrl}/search?q={queryEncoded}&page={page}",
                    format = "html",
                    listSelector = "div.card",
                ),
            ),
            fields = mapOf(
                "item.title" to FieldSpec(selector = "a.title", attr = "text"),
                "item.url" to FieldSpec(selector = "a.title", attr = "abs:href"),
                "item.cover" to FieldSpec(selector = "img.cover", attr = "src"),
                "item.recentChapters" to FieldSpec(listSelector = "div.chip"),
                "chapter.number" to FieldSpec(selector = "a", attr = "text"),
                "chapter.url" to FieldSpec(selector = "a", attr = "href"),
            ),
        )

        val SEPARATED_DETAILS_CONFIG = SourceConfig(
            api = API,
            language = "en",
            baseUrl = "https://configured.example",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "details" to EndpointSpec(url = "{baseUrl}/series/{id}", format = "json"),
                "chapters" to EndpointSpec(
                    url = "{baseUrl}/series/{id}/chapters?page={page}",
                    format = "json",
                    root = "chapters",
                    pageParam = "page",
                    lastPageLocator = "hasNext",
                ),
            ),
            fields = mapOf(
                "detail.title" to FieldSpec(path = "title"),
                "detail.cover" to FieldSpec(path = "cover"),
                "chapter.number" to FieldSpec(path = "id"),
                "chapter.name" to FieldSpec(path = "name"),
                "chapter.url" to FieldSpec(template = "{baseUrl}/read/{id}", vars = mapOf("id" to "id")),
            ),
        )

        val PAGES_CONFIG = SourceConfig(
            api = API,
            language = "en",
            baseUrl = "https://configured.example",
            engine = "generic",
            trustedHosts = listOf("mirror-a.example", "mirror-b.example"),
            endpoints = mapOf(
                "pages" to EndpointSpec(url = "{baseUrl}/api/pages/{chapterId}", format = "json", root = "pages"),
            ),
            fields = mapOf(
                "page.image" to FieldSpec(template = "{baseUrl}/img/{file}", vars = mapOf("file" to "file")),
            ),
        )
    }
}
