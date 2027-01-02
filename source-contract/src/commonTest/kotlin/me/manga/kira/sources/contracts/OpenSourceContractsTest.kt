package me.manga.kira.source.contracts

import me.manga.kira.source.contracts.model.OpenSourceArtifact
import me.manga.kira.source.contracts.model.OpenSourcePackage
import me.manga.kira.source.contracts.model.OpenSourceRepositoryManifest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenSourceContractsTest {
    private val validSourceJson = """
        {
          "api": "demo-source",
          "language": "(EN)",
          "displayName": "Demo Source",
          "baseUrl": "https://demo.example.org",
          "engine": "generic",
          "enabled": false,
          "endpoints": {
            "home": { "url": "{baseUrl}/home", "format": "json", "root": "items" }
          },
          "fields": {
            "item.title": { "path": "title" },
            "item.url": { "path": "url" }
          }
        }
    """.trimIndent()

    private val validSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun parseStrict_and_parseStrictSource_enforce_strict_json_byte_caps_and_nesting_depth() {
        val strictDoc = """{"schemaVersion":1,"sources":[$validSourceJson]}"""
        assertIs<SourceEngineResult.Success<*>>(SourceConfigParser.parseStrict(strictDoc))
        assertIs<SourceEngineResult.Success<*>>(SourceConfigParser.parseStrictSource(validSourceJson))

        // Lenient JSON (unquoted keys) succeeds on legacy parse() for compatibility, fails on parseStrict().
        val lenientDoc = """{schemaVersion:1,sources:[]}"""
        assertIs<SourceEngineResult.Success<*>>(SourceConfigParser.parse(lenientDoc))
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            SourceConfigParser.parseStrict(lenientDoc),
        )
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            SourceConfigParser.parseStrictSource("""{api:"x",language:"en",baseUrl:"https://a.test"}"""),
        )

        // Byte cap rejection (including multi-byte UTF-8).
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            SourceConfigParser.parseStrict(strictDoc, maxBytes = 32),
        )
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            SourceConfigParser.parseStrictSource(validSourceJson, maxBytes = 32),
        )

        // Deeply nested JSON (> maxDepth) is rejected iteratively without StackOverflowError.
        val deepNested = "{\"schemaVersion\":1,\"extra\":" + "[".repeat(40) + "1" + "]".repeat(40) + "}"
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            SourceConfigParser.parseStrict(deepNested, maxDepth = 32),
        )

        // Braces/brackets inside JSON string literals do NOT count toward nesting depth.
        val bracesInString = """{"schemaVersion":1,"generatedAt":"${"[".repeat(50)}","sources":[]}"""
        assertIs<SourceEngineResult.Success<*>>(SourceConfigParser.parseStrict(bracesInString, maxDepth = 8))
    }

    @Test
    fun openSourceParser_auto_detects_all_four_supported_formats() {
        // 1. Multi-source repository manifest (inline + linked sha256 entry).
        val repoJson = """
            {
              "formatVersion": 1,
              "kind": "kira-source-repo",
              "repo": {
                "id": "community.en.manga",
                "name": "Community EN Sources",
                "description": "Open kira-source-engine repo",
                "homepageUrl": "https://repo.example.org",
                "maintainer": { "name": "Maintainer", "url": "https://maintainer.example.org" },
                "license": "MIT",
                "revision": 3,
                "minEngineVersion": "0.3.0"
              },
              "sources": [
                {
                  "id": "demo-source",
                  "version": "1.0.0",
                  "author": { "name": "Author One" },
                  "nsfw": false,
                  "tags": ["en", "manga"],
                  "config": $validSourceJson
                },
                {
                  "id": "linked-source",
                  "version": "1.2.3-beta.1",
                  "author": { "name": "Author Two", "url": "https://author.example.org" },
                  "configUrl": "sources/linked-source.json",
                  "sha256": "$validSha256"
                }
              ]
            }
        """.trimIndent()
        val repoArtifact = assertIs<SourceEngineResult.Success<OpenSourceArtifact>>(OpenSourceParser.parse(repoJson)).value
        val repo = assertIs<OpenSourceArtifact.Repository>(repoArtifact).manifest
        assertEquals(OpenSourceRepositoryManifest.KIND, repo.kind)
        assertEquals("community.en.manga", repo.repo.id)
        assertEquals(2, repo.sources.size)
        assertEquals("demo-source", repo.sources[0].config?.api)
        assertEquals("sources/linked-source.json", repo.sources[1].configUrl)
        assertEquals(validSha256, repo.sources[1].sha256)
        assertIs<SourceEngineResult.Success<OpenSourceRepositoryManifest>>(OpenSourceParser.parseRepository(repoJson))

        // 2. Single-source package.
        val pkgJson = """
            {
              "formatVersion": 1,
              "kind": "kira-source",
              "source": {
                "id": "demo-source",
                "version": "1.0.0",
                "author": { "name": "Author One" },
                "config": $validSourceJson
              }
            }
        """.trimIndent()
        val pkgArtifact = assertIs<SourceEngineResult.Success<OpenSourceArtifact>>(OpenSourceParser.parse(pkgJson)).value
        val pkg = assertIs<OpenSourceArtifact.SingleSource>(pkgArtifact).pkg
        assertEquals(OpenSourcePackage.KIND, pkg.kind)
        assertEquals("demo-source", pkg.source.id)
        assertIs<SourceEngineResult.Success<OpenSourcePackage>>(OpenSourceParser.parsePackage(pkgJson))

        // 3. Direct SourceConfigDocument.
        val docJson = """{"schemaVersion":1,"revision":2,"sources":[$validSourceJson]}"""
        val docArtifact = assertIs<SourceEngineResult.Success<OpenSourceArtifact>>(OpenSourceParser.parse(docJson)).value
        val doc = assertIs<OpenSourceArtifact.Document>(docArtifact).document
        assertEquals(1, doc.schemaVersion)
        assertEquals(1, doc.sources.size)

        // 4. Bare SourceConfig.
        val bareArtifact = assertIs<SourceEngineResult.Success<OpenSourceArtifact>>(OpenSourceParser.parse(validSourceJson)).value
        val bare = assertIs<OpenSourceArtifact.BareConfig>(bareArtifact).config
        assertEquals("demo-source", bare.api)
    }

    @Test
    fun openSourceParser_rejects_malformed_oversized_deep_and_policy_violating_payloads() {
        val rejectedPayloads = listOf(
            // Unknown or non-string kind / unsupported formatVersion / schemaVersion
            """{"formatVersion":1,"kind":"unknown-kind"}""",
            """{"formatVersion":1,"kind":123}""",
            """{"formatVersion":2,"kind":"kira-source","source":{"id":"demo","version":"1.0.0","author":{"name":"A"},"config":$validSourceJson}}""",
            """{"schemaVersion":2,"sources":[]}""",
            // Lenient syntax rejected
            """{formatVersion:1,kind:"kira-source"}""",
            // Empty / non-object / unrecognized object
            "",
            "[]",
            """{"hello":"world"}""",
            // Deep nesting (> 32)
            """{"formatVersion":1,"kind":"kira-source","extra":${"[".repeat(35)}1${"]".repeat(35)}}""",
            // Missing both config and configUrl
            """{"formatVersion":1,"kind":"kira-source","source":{"id":"demo","version":"1.0.0","author":{"name":"A"}}}""",
            // Both config and configUrl set (must be mutually exclusive)
            """{"formatVersion":1,"kind":"kira-source","source":{"id":"demo","version":"1.0.0","author":{"name":"A"},"config":$validSourceJson,"configUrl":"a.json","sha256":"$validSha256"}}""",
            // Linked configUrl without sha256 or uppercase/bad sha256 or http:// configUrl
            """{"formatVersion":1,"kind":"kira-source","source":{"id":"demo","version":"1.0.0","author":{"name":"A"},"configUrl":"a.json"}}""",
            """{"formatVersion":1,"kind":"kira-source","source":{"id":"demo","version":"1.0.0","author":{"name":"A"},"configUrl":"a.json","sha256":"${validSha256.uppercase()}"}}""",
            """{"formatVersion":1,"kind":"kira-source","source":{"id":"demo","version":"1.0.0","author":{"name":"A"},"configUrl":"http://evil.example/a.json","sha256":"$validSha256"}}""",
            // Bad author / homepage URL (cleartext)
            """{"formatVersion":1,"kind":"kira-source","source":{"id":"demo","version":"1.0.0","author":{"name":"A","url":"http://a.test"},"config":$validSourceJson}}""",
            // Invalid semver / invalid entry id
            """{"formatVersion":1,"kind":"kira-source","source":{"id":"Bad_ID","version":"1.0.0","author":{"name":"A"},"config":$validSourceJson}}""",
            """{"formatVersion":1,"kind":"kira-source","source":{"id":"demo","version":"v1","author":{"name":"A"},"config":$validSourceJson}}""",
            // Duplicate entry IDs in repo
            """{"formatVersion":1,"kind":"kira-source-repo","repo":{"id":"repo.test","name":"R","maintainer":{"name":"M"}},"sources":[{"id":"dup","version":"1.0.0","author":{"name":"A"},"config":$validSourceJson},{"id":"dup","version":"1.0.1","author":{"name":"A"},"config":$validSourceJson}]}""",
            // Path traversal in repo id
            """{"formatVersion":1,"kind":"kira-source-repo","repo":{"id":"repo..bad","name":"R","maintainer":{"name":"M"}},"sources":[]}""",
        )
        for (payload in rejectedPayloads) {
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
                OpenSourceParser.parse(payload),
                "Expected rejection for: $payload",
            )
        }

        // Single-source artifact exceeding 256 KiB is rejected even under default parse() limit.
        val oversizedBare = """{"api":"big","language":"en","baseUrl":"https://demo.example.org","displayName":"${"x".repeat(OpenSourceParser.MAX_SINGLE_SOURCE_BYTES)}"}"""
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            OpenSourceParser.parse(oversizedBare),
        )

        // > 64 sources in repo or document is rejected.
        val manySources = (1..65).joinToString(",") { idx ->
            """{"id":"src-$idx","version":"1.0.0","author":{"name":"A"},"config":$validSourceJson}"""
        }
        val overRepo = """{"formatVersion":1,"kind":"kira-source-repo","repo":{"id":"repo.big","name":"Big","maintainer":{"name":"M"}},"sources":[$manySources]}"""
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            OpenSourceParser.parse(overRepo),
        )
    }

    @Test
    fun openSourceNamespace_formats_parses_and_isolates_external_apis() {
        assertEquals("ext:community.ar:demo-1", OpenSourceNamespace.namespacedApi("community.ar", "demo-1"))
        assertEquals("ext:repo_1:Source_A", OpenSourceNamespace.namespacedApiOrNull("repo_1", "Source_A"))
        assertTrue(OpenSourceNamespace.isExternalApi("ext:community.ar:demo-1"))
        assertTrue(OpenSourceNamespace.isExternalApi("EXT:community.ar:demo-1"))
        assertFalse(OpenSourceNamespace.isExternalApi("Team X"))
        assertEquals("community.ar", OpenSourceNamespace.repoIdOf("ext:community.ar:demo-1"))
        assertEquals("demo-1", OpenSourceNamespace.rawApiOf("ext:community.ar:demo-1"))
        assertNull(OpenSourceNamespace.repoIdOf("Team X"))
        assertNull(OpenSourceNamespace.rawApiOf("ext:bad..repo:demo"))

        for (badRaw in listOf("", ".", "..", "a:b", "ext:foo", "Team X", "a/b")) {
            assertFalse(OpenSourceNamespace.isValidRawApi(badRaw), "badRaw=$badRaw")
            assertNull(OpenSourceNamespace.namespacedApiOrNull("repo.ok", badRaw), "badRaw=$badRaw")
            assertFailsWith<IllegalArgumentException> { OpenSourceNamespace.namespacedApi("repo.ok", badRaw) }
        }
        for (badRepo in listOf("", "a", "Repo", "a..b", "a:b", "-bad")) {
            assertFalse(OpenSourceNamespace.isValidRepoId(badRepo), "badRepo=$badRepo")
            assertNull(OpenSourceNamespace.namespacedApiOrNull(badRepo, "demo"), "badRepo=$badRepo")
        }
    }

    @Test
    fun sourceBaseUrl_uses_ascii_case_folding() {
        assertEquals("example.com", sourceBaseUrlHost("HTTPS://EXAMPLE.COM/path"))
        assertEquals("bücher.test", sourceBaseUrlHost("HTTPS://Bücher.TEST/path"))
        // Dotted capital I (U+0130) must stay intact as a single non-ASCII char rather than expanding.
        assertEquals("\u0130stanbul.test", sourceBaseUrlHost("https://\u0130stanbul.TEST/path"))
    }
}
