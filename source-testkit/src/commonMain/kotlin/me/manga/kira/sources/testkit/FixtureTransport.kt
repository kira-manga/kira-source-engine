package me.manga.kira.sources.testkit

import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.manga.kira.source.contracts.SourceBaseUrlProvider
import me.manga.kira.source.contracts.SourceHeaderProvider
import me.manga.kira.source.contracts.SourceHttpMethod
import me.manga.kira.source.contracts.SourceRequest
import me.manga.kira.source.contracts.SourceResponse
import me.manga.kira.source.contracts.SourceTransport

/**
 * Exact request key used by [FixtureSourceTransport].
 *
 * Matching both method and URL prevents a preview or parity test from accidentally accepting the
 * right endpoint with the wrong HTTP verb.
 */
public data class FixtureRequestKey(
    public val method: SourceHttpMethod,
    public val url: String,
)

/**
 * Deterministic transport for backend, app, and shared-engine parity tests.
 *
 * Unknown requests fail closed with HTTP 404. Every request is recorded under a [Mutex] into an
 * immutable snapshot list so concurrent coroutines across JVM, Android, and Native dispatchers
 * cannot lose entries or race with readers inspecting [requests].
 */
public class FixtureSourceTransport(
    responses: Map<FixtureRequestKey, SourceResponse>,
) : SourceTransport {
    private val responses: Map<FixtureRequestKey, SourceResponse> = responses.toMap()
    private val mutex: Mutex = Mutex()
    private val backing: ArrayList<SourceRequest> = ArrayList()

    @Volatile
    private var recordedRequests: List<SourceRequest> = emptyList()

    public val requests: List<SourceRequest>
        get() = recordedRequests

    public suspend fun recordedRequests(): List<SourceRequest> =
        mutex.withLock { recordedRequests }

    public suspend fun clear() {
        mutex.withLock {
            backing.clear()
            recordedRequests = emptyList()
        }
    }

    public override suspend fun execute(request: SourceRequest): SourceResponse {
        mutex.withLock {
            backing.add(request)
            recordedRequests = backing.toList()
        }
        return responses[FixtureRequestKey(request.method, request.url)]
            ?: SourceResponse(status = 404, body = "")
    }
}

public class StaticSourceHeaderProvider(
    values: Map<String, Map<String, String>> = emptyMap(),
) : SourceHeaderProvider {
    private val values: Map<String, Map<String, String>> = values.mapValues { (_, headers) -> headers.toMap() }

    public override suspend fun headersFor(api: String): Map<String, String> = values[api].orEmpty()
}

public class StaticSourceBaseUrlProvider(
    values: Map<String, String> = emptyMap(),
) : SourceBaseUrlProvider {
    private val values: Map<String, String> = values.toMap()

    public override suspend fun baseUrlFor(api: String): String? = values[api]
}
