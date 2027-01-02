package me.manga.kira.source.engine

import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec
import me.manga.kira.source.contracts.model.FilterSpec
import me.manga.kira.source.contracts.model.IconSpec
import me.manga.kira.source.contracts.model.PaginationSpec
import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.contracts.model.SourceConfigDocument
import me.manga.kira.source.contracts.model.TransformSpec
import me.manga.kira.source.engine.internal.DilarChapterProtocol
import me.manga.kira.source.engine.internal.RegexSafety
import me.manga.kira.source.engine.internal.Transforms
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecurityHardeningAndTrustProfileTest {
    private val officialValidator = DefaultSourceConfigValidator(DefaultStrategyRegistry())
    private val untrustedValidator = DefaultSourceConfigValidator(
        DefaultStrategyRegistry(),
        SourceTrustProfile.UNTRUSTED_EXTERNAL,
    )

    private fun cleanUntrustedSource(
        api: String = "community-src",
        baseUrl: String = "https://manga.example.org",
        imageBase: String = "https://cdn.example.org",
        endpoints: Map<String, EndpointSpec> = mapOf(
            "home" to EndpointSpec("{baseUrl}/home?page={page}", format = "json", root = "items"),
            "details" to EndpointSpec("{itemUrl}", format = "json"),
            "pages" to EndpointSpec("{chapterUrl}", format = "json", root = "pages"),
        ),
        fields: Map<String, FieldSpec> = mapOf(
            "item.title" to FieldSpec(path = "title"),
            "item.url" to FieldSpec(path = "url"),
            "page.image" to FieldSpec(path = ""),
        ),
    ) = SourceConfig(
        api = api,
        language = "(EN)",
        baseUrl = baseUrl,
        imageBase = imageBase,
        enabled = false,
        engine = "generic",
        lifecycle = "active",
        endpoints = endpoints,
        fields = fields,
    )

    @Test
    fun tier_b_strict_allowlist_strips_arbitrary_session_headers_and_tier_a_strips_forbidden_and_crlf() {
        val policy = HostTrustPolicy(
            baseUrl = "https://manga.example.org",
            trustedDomainSuffixes = listOf("example.org"),
        )
        val rawHeaders = linkedMapOf(
            "User-Agent" to "OldUA",
            "user-agent" to "KiraAgent/1.0",
            "Referer" to "https://manga.example.org/series/123?token=secret#frag",
            "Accept" to "image/webp,*/*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Accept-Encoding" to "gzip, br",
            "Origin" to "https://manga.example.org",
            "Sec-Fetch-Dest" to "image",
            "Sec-Fetch-Mode" to "no-cors",
            "Sec-Fetch-Site" to "same-site",
            "Sec-Ch-Ua" to "\"Chromium\";v=\"131\"",
            "Sec-Ch-Ua-Mobile" to "?1",
            "Sec-Ch-Ua-Platform" to "\"Android\"",
            "DNT" to "1",
            // Session/custom headers that previously leaked on denylist-only Tier B:
            "X-Session-Id" to "sess-secret",
            "X-JWT" to "jwt-secret",
            "X-Auth" to "auth-secret",
            "X-CSRF" to "csrf-secret",
            "X-Signature" to "sig-secret",
            "X-Access-Key" to "key-secret",
            "Cf-Access-Jwt-Assertion" to "cf-secret",
            "Cookie" to "cf_clearance=secret",
            // Forbidden/framing/invalid headers that must be stripped on BOTH Tier A and Tier B:
            "Host" to "evil.example",
            "Transfer-Encoding" to "chunked",
            "Proxy-Authorization" to "Basic secret",
            "Set-Cookie" to "a=1",
            "X-Injected" to "ok\r\nEvil: 1",
            "Bad Name" to "value",
        )

        // Tier A: keeps valid credentials & custom headers, deduplicates case-insensitively,
        // and strips forbidden framing/routing headers, invalid names, and CRLF values.
        val tierA = policy.headersFor("https://manga.example.org/api/v1", rawHeaders)
        assertEquals("KiraAgent/1.0", tierA["user-agent"])
        assertFalse("User-Agent" in tierA)
        assertEquals("sess-secret", tierA["X-Session-Id"])
        assertEquals("cf_clearance=secret", tierA["Cookie"])
        assertEquals("https://manga.example.org/series/123?token=secret#frag", tierA["Referer"])
        for (stripped in listOf("Host", "Transfer-Encoding", "Proxy-Authorization", "Set-Cookie", "X-Injected", "Bad Name")) {
            assertFalse(stripped in tierA, "Tier A must strip $stripped")
        }

        // Tier B: strictly allowlisted public transport headers only, with origin-only Referer.
        val tierB = policy.headersFor("https://cdn.example.org/1.webp", rawHeaders)
        assertEquals(
            mapOf(
                "user-agent" to "KiraAgent/1.0",
                "Referer" to "https://manga.example.org/",
                "Accept" to "image/webp,*/*",
                "Accept-Language" to "en-US,en;q=0.9",
                "Accept-Encoding" to "gzip, br",
                "Origin" to "https://manga.example.org",
                "Sec-Fetch-Dest" to "image",
                "Sec-Fetch-Mode" to "no-cors",
                "Sec-Fetch-Site" to "same-site",
                "Sec-Ch-Ua" to "\"Chromium\";v=\"131\"",
                "Sec-Ch-Ua-Mobile" to "?1",
                "Sec-Ch-Ua-Platform" to "\"Android\"",
                "DNT" to "1",
            ),
            tierB,
        )
    }

    @Test
    fun domain_suffix_validator_rejects_public_suffixes_and_multi_tenant_cloud_hosts() {
        val disallowed = listOf(
            "co.uk", "com.au", "org.uk", "co.jp", "com.br", "co.nz", "co.za", "com.mx",
            "com.cn", "com.tr", "com.sa", "com.eg", "org.au", "net.au", "ac.uk", "gov.uk",
            "github.io", "githubusercontent.com", "pages.dev", "workers.dev", "r2.dev",
            "cloudfront.net", "amazonaws.com", "s3.amazonaws.com", "b-cdn.net", "netlify.app",
            "vercel.app", "herokuapp.com", "appspot.com", "azurewebsites.net", "web.app",
            "firebaseapp.com", "fly.dev", "onrender.com", "glitch.me", "blogspot.com",
            "wordpress.com", "tumblr.com", "wasabisys.com",
        )
        for (suffix in disallowed) {
            assertFalse(HostTrustPolicy.isValidDomainSuffix(suffix), "Must reject suffix $suffix")
            assertFalse(HostTrustPolicy.isValidDomainSuffix(suffix.uppercase()), "Must reject uppercase $suffix")
            val doc = SourceConfigDocument(1, sources = listOf(cleanUntrustedSource().copy(trustedDomainSuffixes = listOf(suffix))))
            assertFalse(officialValidator.validate(doc).isValid, "Official validator must reject $suffix")
        }

        // Legitimate registrable domain and tenant subdomains remain valid suffixes.
        for (allowed in listOf("mangalik.net", "cdn.mangalik.co.uk", "my-org.github.io")) {
            assertTrue(HostTrustPolicy.isValidDomainSuffix(allowed), "Should allow $allowed")
        }
    }

    @Test
    fun redos_and_non_portable_regex_patterns_are_rejected_while_safe_patterns_pass() {
        val unsafePatterns = listOf(
            "(a+)+",
            "([a-z]*)*",
            "(a|aa)+",
            "(.*a){20}",
            "(a)\\1",
            "(?=foo)bar",
            "(?!foo)bar",
            "(?<=foo)bar",
            "(?<!foo)bar",
            "a++",
            "a*+",
            "a?+",
            "a{1,3}+",
            "(?>a+)",
            "\\p{L}+",
            "[\\P{Arabic}]+",
            "a{101}",
        )
        for (pattern in unsafePatterns) {
            assertNotNull(RegexSafety.checkPortableRegex(pattern), "Must reject regex: $pattern")
            val src = cleanUntrustedSource(
                fields = mapOf(
                    "item.title" to FieldSpec(
                        path = "title",
                        transform = listOf(TransformSpec("regex-replace", mapOf("pattern" to pattern, "replacement" to ""))),
                    ),
                    "item.url" to FieldSpec(path = "url"),
                ),
            )
            assertFalse(officialValidator.validate(SourceConfigDocument(1, sources = listOf(src))).isValid, "Validator must reject $pattern")
        }

        val safePatterns = listOf(
            "\\d+",
            "\\d+(\\.\\d+)?",
            "Chapter (\\d+(?:\\.\\d+)?)",
            "[^0-9]",
            "(cat|dog)+",
            "^[A-Za-z0-9_-]{1,32}$",
        )
        for (pattern in safePatterns) {
            assertNull(RegexSafety.checkPortableRegex(pattern), "Should accept safe pattern: $pattern")
        }
    }

    @Test
    fun transforms_enforce_output_cap_against_oom_amplification_and_slice_regex_input() {
        // 25 chained doubling regex-replace steps must NEVER blow up memory; regex input is sliced to 16 KiB
        // and total output is strictly capped at 64 KiB.
        val doublingChain = List(25) {
            TransformSpec("regex-replace", mapOf("pattern" to ".*", "replacement" to "\$0\$0"))
        }
        val regexOut = Transforms.apply("abcdefghij", doublingChain)
        assertEquals(Transforms.MAX_REGEX_INPUT_CHARS * 2, regexOut.length)
        assertTrue(regexOut.length <= Transforms.MAX_OUTPUT_CHARS)

        val quintupleChain = List(5) {
            TransformSpec("regex-replace", mapOf("pattern" to ".*", "replacement" to "\$0\$0\$0\$0\$0"))
        }
        assertEquals(Transforms.MAX_OUTPUT_CHARS, Transforms.apply("a".repeat(4000), quintupleChain).length)

        // Single-step replace amplification is also bounded deterministically to 64 KiB.
        val replaceAmplify = List(10) {
            TransformSpec("replace", mapOf("from" to "a", "to" to "a".repeat(20)))
        }
        val replaceOut = Transforms.apply("aaaaaaaaaa", replaceAmplify)
        assertEquals(Transforms.MAX_OUTPUT_CHARS, replaceOut.length)

        // Regex input slice cap (16 KiB): marker placed beyond 16 KiB is not scanned by regex-extract.
        val longInput = "x".repeat(Transforms.MAX_REGEX_INPUT_CHARS + 100) + "99999"
        val extracted = Transforms.apply(
            longInput,
            listOf(TransformSpec("regex-extract", mapOf("pattern" to "\\d+"))),
        )
        assertEquals(longInput.take(Transforms.MAX_OUTPUT_CHARS), extracted)
    }

    @Test
    fun untrusted_external_profile_accepts_clean_config_and_rejects_every_hardening_violation() {
        val clean = cleanUntrustedSource()
        assertEquals(emptyList(), untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean))).errors)

        // 1. Engine, lifecycle, enabled
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean.copy(engine = "legacy")))).isValid)
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean.copy(lifecycle = "disabled")))).isValid)
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean.copy(enabled = true)))).isValid)

        // 2. Cleartext HTTP & private/local/IP/single-label/Unicode hosts
        val badBaseUrls = listOf(
            "http://manga.example.org",
            "https://127.0.0.1",
            "https://169.254.169.254",
            "https://[::1]",
            "https://[::ffff:127.0.0.1]",
            "https://localhost",
            "https://api.localhost",
            "https://nas.local",
            "https://svc.internal",
            "https://host.arpa",
            "https://intranet",
            "https://bücher.example.org",
        )
        for (url in badBaseUrls) {
            assertFalse(
                untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean.copy(baseUrl = url)))).isValid,
                "Must reject untrusted baseUrl=$url",
            )
        }

        // 3. Forbidden dilar-ecies-v16, previousHosts, previousImageHosts, icon.resourceKey
        val dilarUntrusted = clean.copy(
            imageBase = "",
            usesCapturedHeaders = false,
            endpoints = mapOf(
                "home" to EndpointSpec("{baseUrl}/home", format = "json", root = "items"),
                "pages" to EndpointSpec("{baseUrl}/api/chapters/{chapterId}", format = DilarChapterProtocol.FORMAT, root = "pages"),
            ),
        )
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(dilarUntrusted))).isValid)
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean.copy(previousHosts = listOf("old.example.org"))))).isValid)
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean.copy(previousImageHosts = listOf("old-cdn.example.org"))))).isValid)
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean.copy(icon = IconSpec(resourceKey = "azora"))))).isValid)
        assertTrue(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean.copy(icon = IconSpec(remoteUrl = "https://cdn.example.org/icon.png"))))).isValid)

        // 4. trustedHosts <= 4 and trustedDomainSuffixes <= 2 matching registrable domain of baseUrl/imageBase
        assertTrue(
            untrustedValidator.validate(
                SourceConfigDocument(1, sources = listOf(clean.copy(trustedHosts = listOf("a.example.org", "b.example.org", "c.example.org", "d.example.org")))),
            ).isValid,
        )
        assertFalse(
            untrustedValidator.validate(
                SourceConfigDocument(1, sources = listOf(clean.copy(trustedHosts = listOf("a.example.org", "b.example.org", "c.example.org", "d.example.org", "e.example.org")))),
            ).isValid,
        )
        assertTrue(
            untrustedValidator.validate(
                SourceConfigDocument(1, sources = listOf(clean.copy(trustedDomainSuffixes = listOf("example.org", "sub.example.org")))),
            ).isValid,
        )
        assertFalse(
            untrustedValidator.validate(
                SourceConfigDocument(1, sources = listOf(clean.copy(trustedDomainSuffixes = listOf("unrelated.net")))),
            ).isValid,
        )
        assertFalse(
            untrustedValidator.validate(
                SourceConfigDocument(1, sources = listOf(clean.copy(trustedDomainSuffixes = listOf("example.org", "a.example.org", "b.example.org")))),
            ).isValid,
        )

        // 5. Endpoint URL bait-and-switch & unknown verbs & listFilters on non-list verbs
        val badUrls = listOf(
            "https://attacker.evil.org/steal",
            "http://manga.example.org/home",
            "{baseUrl}.evil.org/home",
            "https://127.0.0.1/home",
        )
        for (epUrl in badUrls) {
            val bad = clean.copy(endpoints = clean.endpoints + ("home" to EndpointSpec(epUrl, format = "json", root = "items")))
            assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(bad))).isValid, "Must reject endpoint.url=$epUrl")
        }
        // Literal HTTPS URL matching declared trustedHosts IS allowed.
        val declaredApi = clean.copy(
            trustedHosts = listOf("api.example.org"),
            endpoints = clean.endpoints + ("home" to EndpointSpec("https://api.example.org/v1/home?p={page}", format = "json", root = "items")),
        )
        assertEquals(emptyList(), untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(declaredApi))).errors)

        val unknownVerb = clean.copy(endpoints = clean.endpoints + ("detail" to EndpointSpec("{itemUrl}", format = "json")))
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(unknownVerb))).isValid)

        val badListFilter = clean.copy(
            endpoints = clean.endpoints + ("details" to EndpointSpec("{itemUrl}", format = "json", listFilters = listOf(FilterSpec("x", "notNull")))),
        )
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(badListFilter))).isValid)

        // 6. Ksoup CSS regex pseudo-selectors & selector length cap > 256
        val regexSelectors = listOf(
            "div:matches((a+)+)",
            "div:matchesOwn(foo)",
            "div:matchesWholeText(bar)",
            "div:matchesWholeOwnText(baz)",
            "img[src~=(a+)+]",
            "div." + "a".repeat(260),
        )
        for (sel in regexSelectors) {
            val htmlSrc = clean.copy(
                endpoints = mapOf("home" to EndpointSpec("{baseUrl}/home", format = "html", listSelector = "div.card")),
                fields = mapOf("item.title" to FieldSpec(selector = sel), "item.url" to FieldSpec(selector = "a", attr = "href")),
            )
            assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(htmlSrc))).isValid, "Must reject selector=$sel")
        }

        // 7. Transform steps > 16, arg length > 512, regex length > 128, complexity > 5_000
        val tooManyTransforms = clean.copy(
            fields = clean.fields + ("item.title" to FieldSpec(path = "title", transform = List(17) { TransformSpec("trim") })),
        )
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(tooManyTransforms))).isValid)

        val longArg = clean.copy(
            fields = clean.fields + ("item.title" to FieldSpec(path = "title", transform = listOf(TransformSpec("prepend", mapOf("value" to "x".repeat(513)))))),
        )
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(longArg))).isValid)

        val longRegex = clean.copy(
            fields = clean.fields + ("item.title" to FieldSpec(path = "title", transform = listOf(TransformSpec("regex-extract", mapOf("pattern" to "a".repeat(129)))))),
        )
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(longRegex))).isValid)
        // 129-char safe regex still passes TRUSTED_OFFICIAL (cap 256).
        assertTrue(officialValidator.validate(SourceConfigDocument(1, sources = listOf(longRegex))).isValid)

        val overComplex = clean.copy(
            fields = (1..200).associate { idx ->
                "f$idx" to FieldSpec(path = "p", fallbackSelectors = List(26) { "div" })
            },
        )
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(overComplex))).isValid)

        // Pagination start bounded in untrusted mode (<= 100).
        assertFalse(untrustedValidator.validate(SourceConfigDocument(1, sources = listOf(clean.copy(pagination = PaginationSpec(start = 101))))).isValid)
    }
}
