package me.manga.kira.source.engine

import kotlinx.coroutines.test.runTest
import me.manga.kira.source.contracts.SourceBaseUrlProvider
import me.manga.kira.source.contracts.SourceChallengeListener
import me.manga.kira.source.contracts.SourceChapter
import me.manga.kira.source.contracts.SourceEngineError
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceHttpMethod
import me.manga.kira.source.contracts.SourceMangaRef
import me.manga.kira.source.contracts.SourceP256Session
import me.manga.kira.source.contracts.SourcePage
import me.manga.kira.source.contracts.SourceRequest
import me.manga.kira.source.contracts.SourceResponse
import me.manga.kira.source.contracts.SourceSensitiveTransport
import me.manga.kira.source.contracts.SourceSessionCryptography
import me.manga.kira.source.contracts.SourceTransport
import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec
import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.contracts.model.SourceConfigDocument
import me.manga.kira.source.engine.internal.DilarChapterProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class Phase1RedirectsCanonicalizationAndErrorsTest {
    private val itemsBody = """{"items":[{"title":"Solo","url":"https://api.test/manga/1","cover":"https://img.test/1.jpg"}]}"""

    private fun <T> SourceEngineResult<T>.valueOrFail(): T = when (this) {
        is SourceEngineResult.Success -> value
        is SourceEngineResult.Failure -> fail("Expected success, got $error")
    }

    private fun baseConfig(
        baseUrl: String = "https://api.test",
        imageBase: String = "https://img.test",
        previousHosts: List<String> = emptyList(),
        previousImageHosts: List<String> = emptyList(),
        headers: Map<String, String> = mapOf("User-Agent" to "TestUA", "Referer" to "https://api.test/manga/1/ch-2"),
        endpoints: Map<String, EndpointSpec> = mapOf(
            "home" to EndpointSpec("{baseUrl}/home", format = "json", root = "items"),
            "search" to EndpointSpec(
                url = "{baseUrl}/ajax",
                method = "post-form",
                format = "json",
                root = "items",
                formBody = mapOf("q" to "{query}"),
            ),
            "details" to EndpointSpec("{baseUrl}/details/{id}", format = "json"),
            "pages" to EndpointSpec("{chapterUrl}", format = "json", root = "pages"),
        ),
    ) = SourceConfig(
        api = "phase1-fixture",
        language = "en",
        baseUrl = baseUrl,
        imageBase = imageBase,
        engine = "generic",
        headers = headers,
        previousHosts = previousHosts,
        previousImageHosts = previousImageHosts,
        endpoints = endpoints,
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
    )

    @Test
    fun same_origin_post_307_and_308_replay_up_to_three_hops_and_block_cross_origin() = runTest {
        for (method in listOf("post-form", "post-json")) {
            for (status in listOf(307, 308)) {
                val requests = mutableListOf<SourceRequest>()
                val http = SourceTransport { req ->
                    requests += req
                    when (requests.size) {
                        1 -> SourceResponse(status, "", mapOf("Location" to "/ajax/v2"))
                        2 -> SourceResponse(status, "", mapOf("Location" to "/ajax/v3"))
                        3 -> SourceResponse(status, "", mapOf("Location" to "https://api.test/ajax/v4"))
                        else -> SourceResponse(200, itemsBody)
                    }
                }
                val searchEp = EndpointSpec(
                    url = "{baseUrl}/ajax",
                    method = method,
                    format = "json",
                    root = "items",
                    formBody = if (method == "post-form") mapOf("q" to "{query}") else emptyMap(),
                    jsonBody = if (method == "post-json") """{"q":"{queryJson}"}""" else "",
                )
                val cfg = baseConfig(endpoints = baseConfig().endpoints + ("search" to searchEp))
                val items = GenericSourceEngine(cfg, http, FakeHeaderStore(mapOf("Cookie" to "c=1"))).search("naruto", 1).valueOrFail()
                assertEquals(listOf("Solo"), items.map { it.title })
                assertEquals(
                    listOf("https://api.test/ajax", "https://api.test/ajax/v2", "https://api.test/ajax/v3", "https://api.test/ajax/v4"),
                    requests.map { it.url },
                )
                val expectedMethod = if (method == "post-form") SourceHttpMethod.POST_FORM else SourceHttpMethod.POST_JSON
                assertTrue(requests.all { it.method == expectedMethod })
                if (method == "post-form") {
                    assertTrue(requests.all { it.formBody == listOf("q" to "naruto") })
                } else {
                    assertTrue(requests.all { it.jsonBody == """{"q":"naruto"}""" })
                }

                // 4th redirect exceeds max 3 POST hops -> InvalidResponse.
                val tooMany = mutableListOf<SourceRequest>()
                val cappedHttp = SourceTransport { req ->
                    tooMany += req
                    SourceResponse(status, "", mapOf("Location" to "/ajax/hop-${tooMany.size}"))
                }
                val capped = GenericSourceEngine(cfg, cappedHttp, FakeHeaderStore()).search("naruto", 1)
                assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), capped)
                assertEquals(4, tooMany.size)

                // Cross-origin 307/308 POST MUST NEVER replay.
                val crossRequests = mutableListOf<SourceRequest>()
                val crossHttp = SourceTransport { req ->
                    crossRequests += req
                    SourceResponse(status, "", mapOf("Location" to "https://other.test/ajax"))
                }
                val cross = GenericSourceEngine(cfg, crossHttp, FakeHeaderStore()).search("naruto", 1)
                assertEquals(SourceEngineResult.Failure(SourceEngineError.Http(status)), cross)
                assertEquals(1, crossRequests.size)
            }
        }
    }

    @Test
    fun same_origin_post_301_302_replays_only_on_trailing_slash_difference() = runTest {
        for (status in listOf(301, 302)) {
            // Trailing slash added: replayed.
            val slashReqs = mutableListOf<SourceRequest>()
            val slashHttp = SourceTransport { req ->
                slashReqs += req
                if (slashReqs.size == 1) SourceResponse(status, "", mapOf("Location" to "/ajax/")) else SourceResponse(200, itemsBody)
            }
            val result = GenericSourceEngine(baseConfig(), slashHttp, FakeHeaderStore()).search("bleach", 1).valueOrFail()
            assertEquals("Solo", result.single().title)
            assertEquals(listOf("https://api.test/ajax", "https://api.test/ajax/"), slashReqs.map { it.url })
            assertTrue(slashReqs.all { it.method == SourceHttpMethod.POST_FORM && it.formBody == listOf("q" to "bleach") })

            // Different path on same origin: NOT replayed.
            val otherPathReqs = mutableListOf<SourceRequest>()
            val otherPathHttp = SourceTransport { req ->
                otherPathReqs += req
                SourceResponse(status, "", mapOf("Location" to "/other"))
            }
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.Http(status)),
                GenericSourceEngine(baseConfig(), otherPathHttp, FakeHeaderStore()).search("bleach", 1),
            )
            assertEquals(1, otherPathReqs.size)

            // Cross-origin trailing slash: NOT replayed.
            val crossSlashReqs = mutableListOf<SourceRequest>()
            val crossSlashHttp = SourceTransport { req ->
                crossSlashReqs += req
                SourceResponse(status, "", mapOf("Location" to "https://other.test/ajax/"))
            }
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.Http(status)),
                GenericSourceEngine(baseConfig(), crossSlashHttp, FakeHeaderStore()).search("bleach", 1),
            )
            assertEquals(1, crossSlashReqs.size)
        }
    }

    @Test
    fun redirect_cycle_fails_fast_on_hop_two_instead_of_burning_twenty_hops() = runTest {
        val requests = mutableListOf<SourceRequest>()
        val http = SourceTransport { req ->
            requests += req
            if (req.url == "https://api.test/home") {
                SourceResponse(302, "", mapOf("Location" to "/step-b"))
            } else {
                SourceResponse(302, "", mapOf("Location" to "/home"))
            }
        }
        val result = GenericSourceEngine(baseConfig(), http, FakeHeaderStore()).home(1)
        assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), result)
        assertEquals(listOf("https://api.test/home", "https://api.test/step-b"), requests.map { it.url })

        // Case-variant / default-port self-loop also fails fast on hop 1.
        val caseLoopReqs = mutableListOf<SourceRequest>()
        val caseLoopHttp = SourceTransport { req ->
            caseLoopReqs += req
            SourceResponse(302, "", mapOf("Location" to "HTTPS://API.TEST:443/home"))
        }
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            GenericSourceEngine(baseConfig(), caseLoopHttp, FakeHeaderStore()).home(1),
        )
        assertEquals(1, caseLoopReqs.size)
    }

    @Test
    fun www_alias_get_redirect_maintains_tier_b_headers_and_strips_tier_a_credentials() = runTest {
        val requests = mutableListOf<SourceRequest>()
        val http = SourceTransport { req ->
            requests += req
            if (requests.size == 1) {
                SourceResponse(301, "", mapOf("Location" to "https://www.api.test/home"))
            } else {
                SourceResponse(200, itemsBody)
            }
        }
        val captured = mapOf("Cookie" to "session=secret", "Authorization" to "Bearer secret")
        GenericSourceEngine(baseConfig(), http, FakeHeaderStore(captured)).home(1).valueOrFail()
        assertEquals(listOf("https://api.test/home", "https://www.api.test/home"), requests.map { it.url })
        assertEquals("session=secret", requests[0].headers["Cookie"])
        assertEquals("Bearer secret", requests[0].headers["Authorization"])
        // Hop 2 on www. alias: Tier A stripped, Tier B UA kept, Referer normalized to origin-only!
        assertEquals(mapOf("User-Agent" to "TestUA", "Referer" to "https://api.test/"), requests[1].headers)
    }

    @Test
    fun runtime_host_canonicalization_rewrites_previousHosts_and_previousImageHosts_preserving_path_query_fragment() = runTest {
        val cfg = baseConfig(
            baseUrl = "https://fareeqx.com",
            imageBase = "https://cdn.fareeqx.com",
            previousHosts = listOf("olympustaff.com", "old.olympustaff.net"),
            previousImageHosts = listOf("old-cdn.olympustaff.com"),
        )
        val homeJson = """
            {
              "items": [
                {
                  "title": "Series X",
                  "url": "https://olympustaff.com/series/x?tab=chapters#latest",
                  "cover": "https://old-cdn.olympustaff.com/covers/x.webp?w=300#c"
                },
                {
                  "title": "Series Y",
                  "url": "https://OLD.OLYMPUSTAFF.NET/series/y",
                  "cover": "https://olympustaff.com/wp-content/uploads/y.jpg"
                }
              ]
            }
        """.trimIndent()
        val detailsJson = """
            {
              "title": "Series X",
              "cover": "https://old-cdn.olympustaff.com/covers/detail.webp?v=2",
              "chapters": [
                {"num": "1", "url": "https://olympustaff.com/series/x/ch-1?lang=ar#p1"}
              ]
            }
        """.trimIndent()
        val pagesJson = """
            {
              "pages": [
                "https://old-cdn.olympustaff.com/ch/1/01.webp?sig=abc",
                "https://olympustaff.com/uploads/ch/1/02.webp"
              ]
            }
        """.trimIndent()
        val http = SourceTransport { req ->
            when {
                req.url.endsWith("/home") -> SourceResponse(200, homeJson)
                req.url.contains("/details/") -> SourceResponse(200, detailsJson)
                else -> SourceResponse(200, pagesJson)
            }
        }
        val engine = GenericSourceEngine(cfg, http, FakeHeaderStore())

        val items = engine.home(1).valueOrFail()
        assertEquals("https://fareeqx.com/series/x?tab=chapters#latest", items[0].url)
        assertEquals("https://cdn.fareeqx.com/covers/x.webp?w=300#c", items[0].coverUrl)
        assertEquals("https://fareeqx.com/series/y", items[1].url)
        assertEquals("https://fareeqx.com/wp-content/uploads/y.jpg", items[1].coverUrl)

        val details = engine.details(SourceMangaRef("phase1-fixture", "en", "Series X", "https://fareeqx.com/series/x", "")).valueOrFail()
        assertEquals("https://cdn.fareeqx.com/covers/detail.webp?v=2", details.coverUrl)
        assertEquals("https://fareeqx.com/series/x/ch-1?lang=ar#p1", details.chapters.single().url)

        val pages = engine.pages(
            SourceMangaRef("phase1-fixture", "en", "Series X", "https://fareeqx.com/series/x", ""),
            SourceChapter("1", "Ch 1", "https://fareeqx.com/series/x/ch-1", null),
        ).valueOrFail()
        assertEquals(
            listOf(
                "https://cdn.fareeqx.com/ch/1/01.webp?sig=abc",
                "https://fareeqx.com/uploads/ch/1/02.webp",
            ),
            pages.map { it.url },
        )
    }

    @Test
    fun dehardcoded_dilar_works_on_custom_signed_https_origin_ignores_live_mirror_and_maps_426() = runTest {
        val customConfig = SourceConfig(
            api = "DilarMirror",
            language = "(AR)",
            baseUrl = "https://dilar2.example",
            engine = "generic",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/api/series/", format = "json", root = "series"),
                "pages" to EndpointSpec("{baseUrl}/api/chapters/{chapterId}", format = DilarChapterProtocol.FORMAT, root = "pages"),
            ),
            fields = mapOf(
                "item.title" to FieldSpec(path = "title"),
                "item.url" to FieldSpec(path = "url"),
                "page.image" to FieldSpec(path = "url"),
                "page.order" to FieldSpec(path = "order"),
            ),
        )
        val validator = DefaultSourceConfigValidator(DefaultStrategyRegistry())
        assertEquals(emptyList(), validator.validate(SourceConfigDocument(1, sources = listOf(customConfig))).errors)

        val manga = SourceMangaRef("DilarMirror", "(AR)", "F", "https://dilar2.example/api/mangas/7", "")
        val chapter = SourceChapter("1", "", "https://dilar2.example/r/42", null)
        val readyPlain = """{"id":"42","series_id":"7","storage_key":"123/fixture","media_token":"tok","pages":[{"url":"001.webp","order":1}],"webp_pages":[],"showable":true,"encoded":true}"""
        val envelope = """{"v":16,"e":1729000000,"epk":"BAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","iv":"AA","ct":"AQ","tag":"AAAAAAAAAAAAAAAAAAAAAA"}"""

        val requests = mutableListOf<SourceRequest>()
        val harness = object : SourceSensitiveTransport, SourceSessionCryptography {
            override suspend fun execute(request: SourceRequest, maxResponseBytes: Int): SourceResponse {
                requests += request
                return SourceResponse(200, envelope)
            }
            override suspend fun createP256Session(): SourceP256Session = object : SourceP256Session {
                override val publicKey: ByteArray get() = ByteArray(65).also { it[0] = 4; it[64] = 1 }
                override suspend fun sharedSecret(peerPublicKey: ByteArray): ByteArray = ByteArray(32)
                override fun close() = Unit
            }
            override suspend fun sha256(input: ByteArray): ByteArray = ByteArray(32)
            override suspend fun sha384(input: ByteArray): ByteArray = ByteArray(48)
            override suspend fun hmacSha384(key: ByteArray, input: ByteArray): ByteArray = ByteArray(48)
            override suspend fun decryptChaCha20Poly1305(key: ByteArray, nonce: ByteArray, ciphertextAndTag: ByteArray, associatedData: ByteArray): ByteArray =
                readyPlain.encodeToByteArray()
        }

        // Mutable baseUrlProvider MUST be ignored for DilarChapterProtocol!
        val engine = GenericSourceEngine(
            config = customConfig,
            http = { fail("Regular transport must not be called") },
            headerStore = { fail("Captured headers must not be read") },
            baseUrlProvider = SourceBaseUrlProvider { "https://attacker-mirror.example" },
            sensitiveHttp = harness,
            sessionCryptography = harness,
        )
        val pages = assertIs<SourceEngineResult.Success<List<SourcePage>>>(engine.pages(manga, chapter)).value
        assertEquals(listOf("https://dilar2.example/api/chapters/42"), requests.map { it.url })
        assertEquals(listOf("https://dilar2.example/uploads/releases/123/fixture/hq/001.webp?t=tok"), pages.map { it.url })

        // Regular HTTP 426 also maps to ProtocolUpgradeRequired.
        val http426 = SourceTransport { SourceResponse(426, "Upgrade Required") }
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.ProtocolUpgradeRequired(426)),
            GenericSourceEngine(baseConfig(), http426, FakeHeaderStore()).home(1),
        )
    }

    @Test
    fun challenge_error_detects_cf_mitigated_429_520_to_524_and_http_200_challengeMarkers() = runTest {
        val signals = mutableListOf<Pair<String, String>>()
        val listener = SourceChallengeListener { api, url -> signals += api to url }

        // 1. cf-mitigated: challenge header (case-insensitive) on any status.
        val cfHeaderHttp = SourceTransport {
            SourceResponse(403, "Access denied", headers = mapOf("CF-Mitigated" to "Challenge"))
        }
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.Challenge(403, "https://api.test/home")),
            GenericSourceEngine(baseConfig(), cfHeaderHttp, FakeHeaderStore(), cloudflare = listener).home(1),
        )
        assertEquals(listOf("phase1-fixture" to "https://api.test/home"), signals)

        // 2. Statuses 429 and 520..524 -> Challenge(status, url).
        for (status in listOf(429, 520, 521, 522, 523, 524)) {
            signals.clear()
            val http = SourceTransport { SourceResponse(status, "edge error") }
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.Challenge(status, "https://api.test/home")),
                GenericSourceEngine(baseConfig(), http, FakeHeaderStore(), cloudflare = listener).home(1),
                "status=$status",
            )
            assertEquals(listOf("phase1-fixture" to "https://api.test/home"), signals, "status=$status")
        }

        // 3. HTTP-200 challengeMarkers interstitial detection.
        val markedConfig = baseConfig(
            endpoints = baseConfig().endpoints + (
                "home" to EndpointSpec(
                    url = "{baseUrl}/home",
                    format = "json",
                    root = "items",
                    challengeMarkers = listOf("Checking your browser", "ddos-guard"),
                )
            ),
        )
        signals.clear()
        val softChallengeHttp = SourceTransport { SourceResponse(200, "<html>Please wait: CHECKING YOUR BROWSER...</html>") }
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.Challenge(200, "https://api.test/home")),
            GenericSourceEngine(markedConfig, softChallengeHttp, FakeHeaderStore(), cloudflare = listener).home(1),
        )
        assertEquals(listOf("phase1-fixture" to "https://api.test/home"), signals)

        // Clean HTTP-200 without markers still succeeds normally.
        signals.clear()
        val cleanHttp = SourceTransport { SourceResponse(200, itemsBody) }
        val cleanItems = GenericSourceEngine(markedConfig, cleanHttp, FakeHeaderStore(), cloudflare = listener).home(1).valueOrFail()
        assertEquals(listOf("Solo"), cleanItems.map { it.title })
        assertTrue(signals.isEmpty())
    }
}
