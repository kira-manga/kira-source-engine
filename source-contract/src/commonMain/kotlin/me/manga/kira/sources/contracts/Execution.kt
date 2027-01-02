package me.manga.kira.source.contracts

import kotlinx.datetime.LocalDate

/**
 * Network boundary used by the shared engine. Implementations are supplied by the app and backend;
 * the engine itself never depends on a concrete HTTP client.
 *
 * Each [execute] sends to exactly one HTTP destination/hop. Implementations MUST NOT automatically
 * follow redirects, replay a request to another destination, or reattach stored source headers that
 * the engine withheld. Ordinary same-target connection retries are allowed. The engine alone owns
 * bounded GET redirects, strictly same-origin POST replay (`307`/`308` and trailing-slash
 * `301`/`302`), and header selection before each hop. An adapter that silently follows redirects
 * violates this contract even if it reports finalUrl.
 */
public fun interface SourceTransport {
    public suspend fun execute(request: SourceRequest): SourceResponse
}

public enum class SourceHttpMethod {
    GET,
    POST_FORM,
    POST_JSON,
}

public data class SourceRequest(
    public val url: String,
    public val method: SourceHttpMethod = SourceHttpMethod.GET,
    public val headers: Map<String, String> = emptyMap(),
    public val formBody: List<Pair<String, String>>? = null,
    public val jsonBody: String? = null,
)

public data class SourceResponse(
    public val status: Int,
    public val body: String,
    /** Expose Location only for a single unambiguous field value; never comma-join duplicate values. */
    public val headers: Map<String, String> = emptyMap(),
    /** Observational metadata only: never permission to send headers or proof of a safe redirect. */
    public val finalUrl: String? = null,
)

public fun interface SourceHeaderProvider {
    public suspend fun headersFor(api: String): Map<String, String>
}

public fun interface SourceBaseUrlProvider {
    public suspend fun baseUrlFor(api: String): String?
}

public fun interface SourceChallengeListener {
    public fun onChallenge(api: String, url: String)
}

public data class SourceFilterSelections(
    public val byId: Map<String, List<String>> = emptyMap(),
) {
    public companion object {
        public val EMPTY: SourceFilterSelections = SourceFilterSelections()
    }
}

public sealed interface SourceEngineResult<out T> {
    public data class Success<T>(public val value: T) : SourceEngineResult<T>

    public data class Failure(public val error: SourceEngineError) : SourceEngineResult<Nothing>
}

public sealed interface SourceEngineError {
    public data class Required(public val field: String) : SourceEngineError

    public data class Http(public val status: Int) : SourceEngineError

    public data class Challenge(public val status: Int, public val url: String) : SourceEngineError

    public data class ProtocolUpgradeRequired(public val status: Int = 426) : SourceEngineError

    public data object NoConnectivity : SourceEngineError

    public data object Timeout : SourceEngineError

    public data object InvalidResponse : SourceEngineError

    public data class Unexpected(public val category: String) : SourceEngineError
}

public data class SourceListItem(
    public val api: String,
    public val language: String,
    public val title: String,
    public val url: String,
    public val coverUrl: String,
    public val rating: Int?,
    public val genres: List<String>,
    public val recentChapters: List<SourceChapterRef> = emptyList(),
)

public data class SourceChapterRef(
    public val number: String,
    public val url: String,
)

public data class SourceFeaturedItem(
    public val api: String,
    public val language: String,
    public val title: String,
    public val url: String,
    public val coverUrl: String,
)

public data class SourceMangaRef(
    public val api: String,
    public val language: String,
    public val title: String,
    public val url: String,
    public val coverUrl: String,
)

public data class SourceDetails(
    public val api: String,
    public val language: String,
    public val title: String,
    public val url: String,
    public val coverUrl: String,
    public val description: String,
    public val author: String,
    public val rating: String,
    public val status: String,
    public val genres: List<String>,
    public val chapters: List<SourceChapter>,
)

public data class SourceChapter(
    public val number: String,
    public val name: String,
    public val url: String,
    public val date: LocalDate?,
)

public data class SourcePage(
    public val url: String,
    /** Selected for this exact URL. A downstream fetcher must independently confine any redirects. */
    public val headers: Map<String, String> = emptyMap(),
)
