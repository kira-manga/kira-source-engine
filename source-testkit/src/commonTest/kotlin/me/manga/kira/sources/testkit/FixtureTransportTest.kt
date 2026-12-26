package me.manga.kira.sources.testkit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.manga.kira.source.contracts.SourceHttpMethod
import me.manga.kira.source.contracts.SourceRequest
import me.manga.kira.source.contracts.SourceResponse
import kotlin.test.Test
import kotlin.test.assertEquals

class FixtureTransportTest {
    @Test
    fun matches_method_and_url_and_records_requests() = runTest {
        val key = FixtureRequestKey(SourceHttpMethod.POST_JSON, "https://example.test/search")
        val expected = SourceResponse(status = 200, body = """{"items":[]}""")
        val transport = FixtureSourceTransport(mapOf(key to expected))
        val request =
            SourceRequest(
                url = key.url,
                method = key.method,
                jsonBody = """{"query":"kira"}""",
            )

        assertEquals(expected, transport.execute(request))
        assertEquals(listOf(request), transport.requests)
        assertEquals(listOf(request), transport.recordedRequests())
    }

    @Test
    fun unknown_request_fails_closed() = runTest {
        val transport = FixtureSourceTransport(emptyMap())

        val response = transport.execute(SourceRequest("https://example.test/unknown"))

        assertEquals(404, response.status)
        assertEquals("", response.body)
    }

    @Test
    fun concurrent_executions_record_every_request_without_data_loss() = runTest {
        val count = 64
        val responses = (0 until count).associate { index ->
            FixtureRequestKey(SourceHttpMethod.GET, "https://example.test/item/$index") to
                SourceResponse(status = 200, body = """{"id":$index}""")
        }
        val transport = FixtureSourceTransport(responses)

        val results = withContext(Dispatchers.Default) {
            (0 until count).map { index ->
                async {
                    val url = "https://example.test/item/$index"
                    val response = transport.execute(SourceRequest(url))
                    val snapshot = transport.requests
                    assertEquals(200, response.status)
                    assertEquals("""{"id":$index}""", response.body)
                    // Reading snapshot concurrently must always yield a consistent list.
                    snapshot.size
                }
            }.awaitAll()
        }

        assertEquals(count, results.size)
        val expectedUrls = (0 until count).map { "https://example.test/item/$it" }.toSet()
        assertEquals(count, transport.requests.size)
        assertEquals(expectedUrls, transport.requests.map { it.url }.toSet())
        assertEquals(transport.requests, transport.recordedRequests())
    }
}
