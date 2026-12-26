package me.manga.kira.source.contracts

import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.contracts.model.SourceConfigDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceConfigParserTest {
    @Test
    fun parses_full_document_with_defaults_and_ignores_unknown_keys() {
        val raw =
            """
            {
              "schemaVersion": 1,
              "generatedAt": "2026-12-26T00:00:00Z",
              "revision": 42,
              "futureDocumentFlag": true,
              "sources": [
                {
                  "api": "Alpha",
                  "language": "(EN)",
                  "baseUrl": "https://alpha.example",
                  "unknownSourceKey": { "nested": [1, 2, 3] },
                  "endpoints": {
                    "home": { "url": "{baseUrl}/home", "format": "json", "root": "items", "extraEndpointField": "ignored" }
                  },
                  "fields": {
                    "item.title": { "path": "title", "extraFieldProp": 99 }
                  }
                }
              ]
            }
            """.trimIndent()

        val result = assertIs<SourceEngineResult.Success<SourceConfigDocument>>(SourceConfigParser.parse(raw))
        val doc = result.value
        assertEquals(1, doc.schemaVersion)
        assertEquals("2026-12-26T00:00:00Z", doc.generatedAt)
        assertEquals(42L, doc.revision)
        assertEquals(1, doc.sources.size)

        val source = doc.sources.single()
        assertEquals("Alpha", source.api)
        assertEquals("Alpha", source.displayName)
        assertEquals("(EN)", source.language)
        assertEquals("https://alpha.example", source.baseUrl)
        assertEquals("", source.imageBase)
        assertFalse(source.enabled)
        assertEquals(0, source.priority)
        assertEquals("legacy", source.engine)
        assertTrue(source.usesCapturedHeaders)
        assertEquals("WORKING", source.siteState)
        assertEquals("active", source.lifecycle)
        assertNull(source.icon)
        assertEquals(emptyList(), source.filters)
        assertEquals("{baseUrl}/home", source.endpoints.getValue("home").url)
        assertEquals("title", source.fields.getValue("item.title").path)
    }

    @Test
    fun parses_minimal_document_with_empty_sources() {
        val result = assertIs<SourceEngineResult.Success<SourceConfigDocument>>(
            SourceConfigParser.parse("""{"schemaVersion":1}"""),
        )
        assertEquals(1, result.value.schemaVersion)
        assertNull(result.value.generatedAt)
        assertEquals(0L, result.value.revision)
        assertEquals(emptyList(), result.value.sources)
    }

    @Test
    fun parseSource_decodes_single_source_with_filters_and_icon() {
        val raw =
            """
            {
              "api": "Beta",
              "language": "(AR)",
              "displayName": "Beta Reader",
              "baseUrl": "https://beta.example",
              "imageBase": "https://cdn.beta.example",
              "enabled": true,
              "priority": 3,
              "engine": "generic",
              "usesCapturedHeaders": false,
              "icon": { "resourceKey": "beta_icon", "remoteUrl": "https://cdn.beta.example/icon.png" },
              "filters": [
                {
                  "id": "sort",
                  "label": "Sort",
                  "type": "select",
                  "options": [{ "value": "latest", "label": "Latest" }],
                  "default": "latest",
                  "request": { "target": "query", "param": "sort" }
                }
              ],
              "unrecognizedKey": "ignored"
            }
            """.trimIndent()

        val result = assertIs<SourceEngineResult.Success<SourceConfig>>(SourceConfigParser.parseSource(raw))
        val source = result.value
        assertEquals("Beta", source.api)
        assertEquals("Beta Reader", source.displayName)
        assertEquals("generic", source.engine)
        assertTrue(source.enabled)
        assertEquals(3, source.priority)
        assertFalse(source.usesCapturedHeaders)
        assertEquals("beta_icon", source.icon?.resourceKey)
        assertEquals("https://cdn.beta.example/icon.png", source.icon?.remoteUrl)
        assertEquals(1, source.filters.size)
        assertEquals("sort", source.filters.single().id)
        assertEquals("latest", source.filters.single().default)
    }

    @Test
    fun parse_fails_closed_on_malformed_or_incomplete_documents() {
        val invalidDocuments = listOf(
            "",
            "   ",
            "{",
            "[]",
            "\"not-an-object\"",
            "123",
            "{}",
            """{"schemaVersion":"not-an-int"}""",
            """{"schemaVersion":1,"sources":"not-a-list"}""",
            """{"schemaVersion":1,"sources":[{"api":"MissingFields"}]}""",
        )

        for (raw in invalidDocuments) {
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
                SourceConfigParser.parse(raw),
                "Expected InvalidResponse for document: $raw",
            )
        }
    }

    @Test
    fun parseSource_fails_closed_on_malformed_or_incomplete_sources() {
        val invalidSources = listOf(
            "",
            "   ",
            "{broken",
            "[]",
            "{}",
            """{"api":"OnlyApi"}""",
            """{"api":"NoBase","language":"en"}""",
            """{"api":"BadPriority","language":"en","baseUrl":"https://x.test","priority":"high"}""",
        )

        for (raw in invalidSources) {
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
                SourceConfigParser.parseSource(raw),
                "Expected InvalidResponse for source: $raw",
            )
        }
    }
}
