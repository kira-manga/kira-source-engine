package me.manga.kira.source.engine

import kotlinx.coroutines.test.runTest
import me.manga.kira.source.contracts.SourceChapter
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceMangaRef
import me.manga.kira.source.contracts.SourceRequest
import me.manga.kira.source.contracts.SourceResponse
import me.manga.kira.source.contracts.SourceTransport
import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec
import me.manga.kira.source.contracts.model.SourceConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class HostTrustPolicyAndTwoTierHeaderTest {
    private val fullHeaders = linkedMapOf(
        "Cookie" to "cf_clearance=secret-cookie",
        "Authorization" to "Bearer secret-jwt",
        "Proxy-Authorization" to "Basic secret",
        "X-Api-Key" to "secret-api-key",
        "Api-Key" to "secret-api-key-2",
        "X-Auth-Token" to "secret-auth-token",
        "X-Refresh-Token" to "secret-refresh",
        "X-Client-Secret" to "secret-client",
        "X-User-Password" to "secret-password",
        "User-Agent" to "Mozilla/5.0 KiraTest",
        "Referer" to "https://mangalik.net/manga/solo-leveling/chapter-42?page=3#top",
        "Accept" to "image/webp,*/*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Origin" to "https://mangalik.net",
        "Sec-Fetch-Dest" to "image",
    )

    private val expectedTierAHeaders = fullHeaders.filterKeys { !it.equals("Proxy-Authorization", ignoreCase = true) }

    private val expectedTierBHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 KiraTest",
        "Referer" to "https://mangalik.net/",
        "Accept" to "image/webp,*/*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Origin" to "https://mangalik.net",
        "Sec-Fetch-Dest" to "image",
    )

    private fun <T> SourceEngineResult<T>.valueOrFail(): T = when (this) {
        is SourceEngineResult.Success -> value
        is SourceEngineResult.Failure -> fail("Expected success, got $error")
    }

    @Test
    fun tier_a_credentials_strictly_exact_origins_and_never_suffix_previous_identity_or_www() {
        val config = SourceConfig(
            api = "Mangalik",
            language = "(AR)",
            baseUrl = "https://mangalik.net",
            imageBase = "https://img.mangalik.net",
            engine = "generic",
            trustedHosts = listOf("exact.cdn.test"),
            trustedDomainSuffixes = listOf("mangalik.net"),
            previousHosts = listOf("old-mangalik.com"),
            previousImageHosts = listOf("old-cdn.example.net"),
            identityHosts = listOf("api.mangak.io"),
        )
        val policy = HostTrustPolicy.fromConfig(config)

        // Tier A exact origins receive full non-forbidden headers including credentials & full Referer,
        // while still stripping forbidden framing/routing headers like Proxy-Authorization.
        for (url in listOf("https://mangalik.net/api/x", "https://img.mangalik.net/1.webp", "https://exact.cdn.test/1.webp")) {
            assertEquals(HeaderTrustTier.CREDENTIAL, policy.trustTierFor(url), url)
            assertTrue(policy.isCredentialAuthorized(url), url)
            assertTrue(policy.isPublicTransportAuthorized(url), url)
            assertEquals(expectedTierAHeaders, policy.headersFor(url, fullHeaders), url)
        }

        // Tier B origins (suffixes + www. alias): ALL Tier A credentials stripped, Referer stripped to origin-only.
        val tierBUrls = listOf(
            "https://tempsolo.mangalik.net/chapters/1/01.webp",
            "https://s3solo.mangalik.net/chapters/1/01.webp",
            "https://s8solo.mangalik.net/chapters/1/01.webp",
            "https://a.b.mangalik.net/chapters/1/01.webp",
            "https://www.mangalik.net/manga/1",
        )
        for (url in tierBUrls) {
            assertEquals(HeaderTrustTier.PUBLIC_TRANSPORT, policy.trustTierFor(url), url)
            assertFalse(policy.isCredentialAuthorized(url), url)
            assertTrue(policy.isPublicTransportAuthorized(url), url)
            assertEquals(expectedTierBHeaders, policy.headersFor(url, fullHeaders), url)
        }

        // Untrusted destinations: previousHosts, previousImageHosts, identityHosts, HTTP downgrade,
        // non-dot-bounded suffix spoofs, non-443 suffix ports, trailing dot, foreign hosts -> NONE.
        val deniedUrls = listOf(
            "https://old-mangalik.com/manga/1",
            "https://old-cdn.example.net/1.webp",
            "https://api.mangak.io/v1/manga",
            "http://mangalik.net/manga/1",
            "http://tempsolo.mangalik.net/1.webp",
            "https://tempsolo.mangalik.net:8443/1.webp",
            "https://tempsolo.mangalik.net./1.webp",
            "https://evilmangalik.net/1.webp",
            "https://mangalik.net.evil.com/1.webp",
            "https://foreign.example/1.webp",
        )
        for (url in deniedUrls) {
            assertEquals(HeaderTrustTier.NONE, policy.trustTierFor(url), url)
            assertFalse(policy.isCredentialAuthorized(url), url)
            assertFalse(policy.isPublicTransportAuthorized(url), url)
            assertEquals(emptyMap(), policy.headersFor(url, fullHeaders), url)
        }
    }

    @Test
    fun www_apex_equivalence_and_http_to_https_upgrade_are_tier_b_only_and_never_apply_to_ips() {
        val wwwBase = HostTrustPolicy(baseUrl = "https://www.example.org")
        assertEquals(HeaderTrustTier.CREDENTIAL, wwwBase.trustTierFor("https://www.example.org/a"))
        assertEquals(HeaderTrustTier.PUBLIC_TRANSPORT, wwwBase.trustTierFor("https://example.org/a"))
        assertEquals(HeaderTrustTier.NONE, wwwBase.trustTierFor("http://example.org/a"))
        assertEquals(HeaderTrustTier.NONE, wwwBase.trustTierFor("http://www.example.org/a"))
        assertEquals(expectedTierBHeaders, wwwBase.headersFor("https://example.org/a", fullHeaders))

        val httpBase = HostTrustPolicy(baseUrl = "http://example.org")
        assertEquals(HeaderTrustTier.CREDENTIAL, httpBase.trustTierFor("http://example.org/a"))
        assertEquals(HeaderTrustTier.PUBLIC_TRANSPORT, httpBase.trustTierFor("https://example.org/a"))
        assertEquals(HeaderTrustTier.PUBLIC_TRANSPORT, httpBase.trustTierFor("https://www.example.org/a"))
        assertEquals(HeaderTrustTier.PUBLIC_TRANSPORT, httpBase.trustTierFor("http://www.example.org/a"))
        assertEquals(expectedTierBHeaders, httpBase.headersFor("https://www.example.org/a", fullHeaders))

        // IP literals never get www. equivalence.
        val ipPolicy = HostTrustPolicy(baseUrl = "https://192.0.2.1")
        assertEquals(HeaderTrustTier.CREDENTIAL, ipPolicy.trustTierFor("https://192.0.2.1/a"))
        assertEquals(HeaderTrustTier.NONE, ipPolicy.trustTierFor("https://www.192.0.2.1/a"))
    }

    @Test
    fun public_helpers_classify_credentials_normalize_referer_and_validate_suffixes() {
        assertTrue(HostTrustPolicy.isCredentialHeader("Cookie"))
        assertTrue(HostTrustPolicy.isCredentialHeader("AUTHORIZATION"))
        assertTrue(HostTrustPolicy.isCredentialHeader("Proxy-Authorization"))
        assertTrue(HostTrustPolicy.isCredentialHeader("X-Api-Key"))
        assertTrue(HostTrustPolicy.isCredentialHeader("Api-Key"))
        assertTrue(HostTrustPolicy.isCredentialHeader("X-Auth-Token"))
        assertTrue(HostTrustPolicy.isCredentialHeader("X-Session-Secret"))
        assertTrue(HostTrustPolicy.isCredentialHeader("X-User-Password"))
        assertFalse(HostTrustPolicy.isCredentialHeader("User-Agent"))
        assertFalse(HostTrustPolicy.isCredentialHeader("Referer"))
        assertFalse(HostTrustPolicy.isCredentialHeader("Accept"))

        assertEquals("https://mangalik.net/", HostTrustPolicy.normalizeRefererToOrigin("https://mangalik.net/manga/x/ch-1?a=1#h"))
        assertEquals("https://mangalik.net:8443/", HostTrustPolicy.normalizeRefererToOrigin("HTTPS://MANGALIK.NET:8443/ch/1"))
        assertEquals("http://example.test/", HostTrustPolicy.normalizeRefererToOrigin("http://example.test:80/ch/1"))
        assertNull(HostTrustPolicy.normalizeRefererToOrigin("not-a-url"))

        assertTrue(HostTrustPolicy.isValidDomainSuffix("mangalik.net"))
        assertTrue(HostTrustPolicy.isValidDomainSuffix("cdn.mangalik.co.uk"))
        assertFalse(HostTrustPolicy.isValidDomainSuffix("net"))
        assertFalse(HostTrustPolicy.isValidDomainSuffix("*.mangalik.net"))
        assertFalse(HostTrustPolicy.isValidDomainSuffix(".mangalik.net"))
        assertFalse(HostTrustPolicy.isValidDomainSuffix("mangalik.net."))
        assertFalse(HostTrustPolicy.isValidDomainSuffix("https://mangalik.net"))
        assertFalse(HostTrustPolicy.isValidDomainSuffix("mangalik.net:443"))
        assertFalse(HostTrustPolicy.isValidDomainSuffix("192.0.2.1"))
    }

    @Test
    fun defaultHeadersPolicy_browser_vs_none_and_case_insensitive_overrides_with_imageHeaders_and_endpoint_headers() = runTest {
        val requests = mutableListOf<SourceRequest>()
        val http = SourceTransport { req ->
            requests += req
            if (req.url.contains("/chapter/")) {
                SourceResponse(
                    200,
                    """{"pages":["https://mangalik.net/1.webp","https://s8solo.mangalik.net/2.webp","https://foreign.test/3.webp"]}""",
                )
            } else {
                SourceResponse(200, """{"items":[]}""")
            }
        }
        val base = SourceConfig(
            api = "BrowserPolicy",
            language = "en",
            baseUrl = "https://mangalik.net",
            imageBase = "https://img.mangalik.net",
            engine = "generic",
            trustedDomainSuffixes = listOf("mangalik.net"),
            usesCapturedHeaders = true,
            endpoints = mapOf(
                "home" to EndpointSpec(
                    url = "{baseUrl}/home",
                    format = "json",
                    root = "items",
                    headers = mapOf("X-Requested-With" to "XMLHttpRequest", "Origin" to "{baseUrl}"),
                ),
                "pages" to EndpointSpec("{baseUrl}/chapter/1", format = "json", root = "pages"),
            ),
            fields = mapOf(
                "item.title" to FieldSpec(path = "title"),
                "item.url" to FieldSpec(path = "url"),
                "page.image" to FieldSpec(path = ""),
            ),
        )
        val manga = SourceMangaRef("BrowserPolicy", "en", "T", "https://mangalik.net/m/1", "")
        val chapter = SourceChapter("1", "Ch 1", "https://mangalik.net/chapter/1", null)

        // 1. defaultHeadersPolicy = "none": no synthetic User-Agent or Referer added; endpoint.headers interpolated.
        GenericSourceEngine(base, http, FakeHeaderStore()).home(1).valueOrFail()
        assertEquals(
            mapOf("X-Requested-With" to "XMLHttpRequest", "Origin" to "https://mangalik.net"),
            requests.last().headers,
        )

        // 2. defaultHeadersPolicy = "browser": supplies mobile UA on requests, mobile UA + origin-only Referer on images.
        val browserConfig = base.copy(defaultHeadersPolicy = "browser")
        val browserEngine = GenericSourceEngine(
            browserConfig,
            http,
            FakeHeaderStore(mapOf("Cookie" to "cf=abc")),
        )
        browserEngine.home(1).valueOrFail()
        assertEquals(GenericSourceEngine.BROWSER_DEFAULT_USER_AGENT, requests.last().headers["User-Agent"])
        assertEquals("XMLHttpRequest", requests.last().headers["X-Requested-With"])
        assertEquals("https://mangalik.net", requests.last().headers["Origin"])
        assertEquals("cf=abc", requests.last().headers["Cookie"])

        val pages = browserEngine.pages(manga, chapter).valueOrFail()
        assertEquals(3, pages.size)
        // Tier A origin gets UA + origin-only Referer + Cookie.
        assertEquals(
            mapOf(
                "User-Agent" to GenericSourceEngine.BROWSER_DEFAULT_USER_AGENT,
                "Referer" to "https://mangalik.net/",
                "Cookie" to "cf=abc",
            ),
            pages[0].headers,
        )
        // Tier B suffix CDN gets UA + origin-only Referer, NO Cookie!
        assertEquals(
            mapOf(
                "User-Agent" to GenericSourceEngine.BROWSER_DEFAULT_USER_AGENT,
                "Referer" to "https://mangalik.net/",
            ),
            pages[1].headers,
        )
        // Foreign CDN gets emptyMap().
        assertEquals(emptyMap(), pages[2].headers)

        // 3. Case-insensitive overrides by headers / captured / imageHeaders (with {baseUrl} interpolation).
        val overriddenConfig = browserConfig.copy(
            headers = mapOf("user-agent" to "Static-UA/1.0"),
            imageHeaders = mapOf(
                "referer" to "{baseUrl}/manga/secret-title/ch-99",
                "Accept" to "image/avif,image/webp,*/*",
            ),
        )
        val overriddenPages = GenericSourceEngine(
            overriddenConfig,
            http,
            FakeHeaderStore(mapOf("USER-AGENT" to "Captured-UA/2.0", "Cookie" to "sid=123")),
        ).pages(manga, chapter).valueOrFail()

        // Tier A gets captured UA (overriding static/browser case-insensitively), imageHeaders referer & Accept, and Cookie.
        assertEquals(
            mapOf(
                "USER-AGENT" to "Captured-UA/2.0",
                "Cookie" to "sid=123",
                "referer" to "https://mangalik.net/manga/secret-title/ch-99",
                "Accept" to "image/avif,image/webp,*/*",
            ),
            overriddenPages[0].headers,
        )
        // Tier B suffix CDN strips Cookie AND strips Referer path to origin-only!
        assertEquals(
            mapOf(
                "USER-AGENT" to "Captured-UA/2.0",
                "referer" to "https://mangalik.net/",
                "Accept" to "image/avif,image/webp,*/*",
            ),
            overriddenPages[1].headers,
        )
    }
}
