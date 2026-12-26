package me.manga.kira.source.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.SerializationException
import me.manga.kira.source.contracts.SourceChapter
import me.manga.kira.source.contracts.SourceChapterRef
import me.manga.kira.source.contracts.SourceChallengeListener
import me.manga.kira.source.contracts.SourceDetails
import me.manga.kira.source.contracts.SourceEngine
import me.manga.kira.source.contracts.SourceEngineError
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceFeaturedItem
import me.manga.kira.source.contracts.SourceFilterSelections
import me.manga.kira.source.contracts.SourceHeaderProvider
import me.manga.kira.source.contracts.SourceBaseUrlProvider
import me.manga.kira.source.contracts.SourceHttpMethod
import me.manga.kira.source.contracts.SourceListItem
import me.manga.kira.source.contracts.SourceMangaRef
import me.manga.kira.source.contracts.SourcePage
import me.manga.kira.source.contracts.SourceRequest
import me.manga.kira.source.contracts.SourceResponse
import me.manga.kira.source.contracts.SourceTransport
import me.manga.kira.source.contracts.isValidSourceBaseUrl
import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec
import me.manga.kira.source.contracts.model.FilterSpec
import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.contracts.model.TransformSpec
import me.manga.kira.source.engine.internal.ComposedFilters
import me.manga.kira.source.engine.internal.DateStrategies
import me.manga.kira.source.engine.internal.Extractor
import me.manga.kira.source.engine.internal.DilarChapterProtocol
import me.manga.kira.source.contracts.SourceSensitiveTransport
import me.manga.kira.source.contracts.SourceSessionCryptography
import me.manga.kira.source.engine.internal.FilterRequestComposer
import me.manga.kira.source.engine.internal.HeaderNamePolicy
import me.manga.kira.source.engine.internal.HttpDestination
import me.manga.kira.source.engine.internal.HttpReference
import me.manga.kira.source.engine.internal.ItemScope
import me.manga.kira.source.engine.internal.JsonEscape
import me.manga.kira.source.engine.internal.MissingScriptIslandException
import me.manga.kira.source.engine.internal.SourceHeaderPolicy
import me.manga.kira.source.engine.internal.Templates
import me.manga.kira.source.engine.internal.Transforms
import me.manga.kira.source.engine.internal.UrlEncode

/**
 * The one generic source implementation. It satisfies [SourceEngine] for ANY source whose
 * behavior can be described by a [SourceConfig] — by interpreting that config (HTTP request templates
 * + named extraction/transform/date strategies) against an injected [SourceTransport], then mapping the
 * extracted strings onto neutral contract models. Special protocols are explicitly named compiled
 * capabilities with host-supplied primitive ports; there is no HTTP library or legacy fallback.
 *
 * The generic path is the only executable source path. A failure is returned to the caller; no
 * legacy adapter is inferred. Golden-fixture tests remain the engine's behavioural specification.
 *
 * Extracted relative links still use the source's base URL (for Ksoup `abs:*` and [absolutize]),
 * not [SourceResponse.finalUrl]. GET redirects are resolved independently against each requested
 * hop, with source headers selected before every send by immutable signed credential authority.
 *
 * The effective base URL is resolved once per public verb invocation from the active catalog
 * projection through [SourceBaseUrlProvider], falling back to [SourceConfig.baseUrl] when none
 * is stored, and threaded explicitly through request preparation and extraction so concurrent
 * calls on the same engine instance cannot interfere with each other.
 */
public class GenericSourceEngine(
    private val config: SourceConfig,
    private val http: SourceTransport,
    private val headerStore: SourceHeaderProvider,
    private val cloudflare: SourceChallengeListener? = null,
    private val baseUrlProvider: SourceBaseUrlProvider? = null,
    private val sensitiveHttp: SourceSensitiveTransport? = null,
    private val sessionCryptography: SourceSessionCryptography? = null,
) : SourceEngine {

    public override val api: String = config.api

    private val staticHeaders = config.headers.toMap()
    private val headerPolicy = SourceHeaderPolicy(config.baseUrl, config.imageBase, config.trustedHosts)
    private val compiledRegexes: Map<String, Regex> = buildMap {
        for (spec in config.fields.values) {
            for (transform in spec.transform) {
                if (transform.fn == "regex-replace" || transform.fn == "regex-extract") {
                    val pattern = transform.args["pattern"].orEmpty()
                    if (pattern.isNotEmpty() && pattern !in this) {
                        runCatching { Regex(pattern) }.getOrNull()?.let { put(pattern, it) }
                    }
                }
            }
        }
    }

    /**
     * Resolve the effective base URL from the live [SourceBaseUrlProvider] once per verb invocation,
     * before request preparation or extraction runs. A null provider or a blank/invalid stored value
     * keeps the frozen config baseUrl. This extraction base is not credential authority: the actual
     * destination is checked independently.
     */
    private suspend fun resolveEffectiveBaseUrl(): String {
        // The Room projection is user-editable and can contain stale values from older releases.
        // Only a real HTTP(S) origin may override the already-validated immutable descriptor.
        val live =
            baseUrlProvider
                ?.baseUrlFor(config.api)
                ?.takeIf { isValidSourceBaseUrl(it) && HttpDestination.parse(it) != null }
        return live ?: config.baseUrl
    }

    public override suspend fun home(page: Int): SourceEngineResult<List<SourceListItem>> = withFailureBoundary {
        fetchList("home", page, query = "", map = ::homeFeedItemFrom)
    }

    public override suspend fun featured(page: Int): SourceEngineResult<List<SourceFeaturedItem>> = withFailureBoundary {
        // Home-only declarations are valid; absence of the optional carousel is not a feed error.
        if (config.endpoints["featured"] == null) return@withFailureBoundary SourceEngineResult.Success(emptyList())
        when (val result = fetchList("featured", page, query = "", map = ::featuredFrom)) {
            // Carousels may repeat their complete card set for seamless scrolling. Keep the first
            // occurrence in provider order, not a hard-coded number of slides.
            is SourceEngineResult.Success -> SourceEngineResult.Success(result.value.distinctBy { it.url })
            is SourceEngineResult.Failure -> result
        }
    }

    public override suspend fun search(
        query: String,
        page: Int,
        filters: SourceFilterSelections,
    ): SourceEngineResult<List<SourceListItem>> = withFailureBoundary {
        fetchList("search", page, query = query, selections = filters, map = ::homeFeedItemFrom)
    }

    public override suspend fun details(manga: SourceMangaRef): SourceEngineResult<SourceDetails> = withFailureBoundary {
        val endpoint = config.endpoints["details"]
            ?: return@withFailureBoundary SourceEngineResult.Failure(SourceEngineError.Required("endpoint:details"))
        val baseUrl = resolveEffectiveBaseUrl()
        val detailHeaders = requestHeaders()
        val base = runRequest(
            endpoint,
            vars(baseUrl = baseUrl, itemUrl = manga.url),
            precomputedHeaders = detailHeaders,
            requireItemId = true,
        ) { resp ->
            detailsFrom(manga, endpoint, resp.body, baseUrl)
        }
        // Some sources serve manga metadata and chapters through two distinct endpoints.
        // scalars and the chapter list from two DISTINCT endpoints. When a `chapters` endpoint is declared,
        // fetch it as a SECOND request and replace the (inline) chapter list with the chapters parsed from
        // THAT body — using the chapters endpoint's own root/listSelector (so JSON `root` and HTML
        // `listSelector`/POST_FORM all work). If the second request fails, the whole details request
        // fails instead of returning a misleading chapter-less success.
        val chaptersEndpoint = config.endpoints["chapters"]
        if (base !is SourceEngineResult.Success || chaptersEndpoint == null) return@withFailureBoundary base
        when (
            val chapters = chaptersPaginated(
                chaptersEndpoint,
                vars(baseUrl = baseUrl, itemUrl = manga.url),
                baseUrl,
                detailHeaders,
            )
        ) {
            is SourceEngineResult.Success -> SourceEngineResult.Success(base.value.copy(chapters = chapters.value))
            is SourceEngineResult.Failure -> chapters
        }
    }

    public override suspend fun pages(
        manga: SourceMangaRef,
        chapter: SourceChapter,
    ): SourceEngineResult<List<SourcePage>> = withFailureBoundary {
        val endpoint = config.endpoints["pages"]
            ?: return@withFailureBoundary SourceEngineResult.Failure(SourceEngineError.Required("endpoint:pages"))
        val baseUrl = resolveEffectiveBaseUrl()
        val pageHeaders = if (endpoint.format == DilarChapterProtocol.FORMAT) emptyMap() else requestHeaders()
        // Reuse the already-read headers for the HTTP request too — pages() opens a chapter on the hot
        // path, and a second requestHeaders() would re-read persistent storage.
        val result = runRequest(endpoint, vars(baseUrl = baseUrl, itemUrl = manga.url, chapterUrl = chapter.url), precomputedHeaders = pageHeaders, encryptedReader = true, requireItemId = true) { resp ->
                // Parse the (large) page body once and read both the page list and the response root off it.
                val parsed = Extractor.parse(resp.body, baseUrl, endpoint)
                val scopes = parsed.listScopes()
                // The response root scope + chosen-list dir let a page.image template reference a sibling of
                // the page array (e.g. DilarV2's `{root:storage_key}`) and the `{root:__dir}` token bound to
                // which coalesced list-root (webp_pages vs pages) was used.
                val rootScope = parsed.rootScope()
                val chosenDir = chosenRootDir(rootScope, endpoint)
                // If the source exposes a per-page order field, sort numerically by it (generic, reusable):
                // some APIs return page images out of array order (mirrors legacy `images.sortedBy { order }`).
                val ordered = if (config.fields["page.order"] != null) {
                    scopes.sortedBy { text(it, "page.order", baseUrl).toDoubleOrNull()?.takeIf { n -> n.isFinite() } ?: 0.0 }
                } else {
                    scopes
                }
                val htmlImages = Extractor.isHtml(endpoint)
                ordered.mapNotNull { scope ->
                    pageDestination(scope, rootScope, chosenDir, htmlImages, baseUrl)?.let { destination ->
                        SourcePage(url = destination.url, headers = headerPolicy.headersFor(destination, pageHeaders))
                    }
                }
        }
        // A challenge/interstitial or a document with no usable images is not a readable chapter.
        if (result is SourceEngineResult.Success && result.value.isEmpty()) {
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        } else {
            result
        }
    }

    // --- request plumbing -------------------------------------------------------------------------

    private suspend fun <T> fetchList(
        verb: String,
        page: Int,
        query: String,
        selections: SourceFilterSelections = SourceFilterSelections(),
        map: (ItemScope, String, String) -> T,
    ): SourceEngineResult<List<T>> {
        val endpoint = config.endpoints[verb]
            ?: return SourceEngineResult.Failure(SourceEngineError.Required("endpoint:$verb"))
        if (endpoint.singlePage && page != config.pagination.start) return SourceEngineResult.Success(emptyList())
        val baseUrl = resolveEffectiveBaseUrl()
        // Declarative filter → request mapping (CONFIG_DRIVEN_FILTERS_PLAN.md §3). Defaults apply
        // even to an empty selection; a source with no declared filters composes to EMPTY.
        val composed = when (val c = FilterRequestComposer.compose(config.filters, verb, selections)) {
            is SourceEngineResult.Success -> c.value
            is SourceEngineResult.Failure -> return c
        }
        return runRequest(endpoint, vars(baseUrl = baseUrl, page = page, query = query), composed) { resp ->
            Extractor.listScopes(resp.body, baseUrl, endpoint)
                .filter { passesFilters(it, endpoint.listFilters) }
                .filterNot { isBlacklistedByGenre(it, verb) }
                .map { map(it, verb, baseUrl) }
        }
    }

    /**
     * Keep/drop a list item by [SourceConfig] endpoint [FilterSpec]s — all must pass. Mirrors legacy
     * content filters that the JSONPath subset can't express inline (e.g. DilarV2 search dropping
     * `series_type.name == "Novel"` / deleted entries from the "Manga" group). `include` keeps the item
     * when the predicate matches; `exclude` drops it when it matches.
     */
    private fun passesFilters(scope: ItemScope, filters: List<FilterSpec>): Boolean {
        for (f in filters) {
            val v = scope.raw(f.path)
            val matched = when (f.op) {
                "equals" -> v == f.value
                "notEquals" -> v != f.value
                "contains" -> v?.contains(f.value, ignoreCase = true) == true
                "notNull" -> !v.isNullOrEmpty()
                "isNull" -> v.isNullOrEmpty()
                else -> false
            }
            val keep = if (f.mode == "include") matched else !matched
            if (!keep) return false
        }
        return true
    }

    /**
     * Drop a list item whose genres intersect [SourceConfig.blacklistGenres] — case-insensitive
     * substring match, mirroring the legacy `hasBlacklistedGenres` (`genre.lowercase().contains(bl)`).
     * Sources that declare a blacklist (e.g. Zazamanga's adult-genre list) thus filter their home/search/
     * featured feeds for parity. A source with no blacklist, or one whose items carry no `item.genres`,
     * never filters.
     */
    private fun isBlacklistedByGenre(scope: ItemScope, verb: String): Boolean {
        if (config.blacklistGenres.isEmpty()) return false
        // Resolve genres through the per-verb override (e.g. `search.item.genres`) just like the mapping
        // path does — otherwise a source declaring genres only for a specific verb would silently skip
        // blacklist filtering on that verb. No genres declared for this verb → nothing to filter.
        val key = verbKey(verb, "item.genres")
        if (config.fields[key] == null) return false
        val genres = textList(scope, key)
        return genres.any { g -> config.blacklistGenres.any { bl -> g.contains(bl, ignoreCase = true) } }
    }

    private suspend fun <T> runRequest(
        endpoint: EndpointSpec,
        vars: Map<String, String>,
        composed: ComposedFilters = ComposedFilters.EMPTY,
        precomputedHeaders: Map<String, String>? = null,
        encryptedReader: Boolean = false,
        requireItemId: Boolean = false,
        extract: (SourceResponse) -> T,
    ): SourceEngineResult<T> {
        return withFailureBoundary {
            // Filter query pairs append AFTER template expansion (percent-encoded, ?/& aware);
            // filter headers override same-name computed headers; filter form entries append after
            // the static formBody in declaration order. All deterministic — see FilterRequestComposer.
            val method = methodOf(endpoint.method)
            val requestTemplates = listOf(endpoint.url) + when (method) {
                SourceHttpMethod.POST_FORM -> endpoint.formBody.values
                SourceHttpMethod.POST_JSON -> listOf(endpoint.jsonBody)
                else -> emptyList()
            }
            if (requestTemplates.any { "chapterId" in Templates.references(it) } && vars["chapterId"].isNullOrEmpty()) {
                return@withFailureBoundary SourceEngineResult.Failure(SourceEngineError.Required("request:chapterId"))
            }
            val requiresId =
                "id" in Templates.references(endpoint.url) ||
                    (requireItemId && requestTemplates.any { "id" in Templates.references(it) })
            if (requiresId && vars["id"].isNullOrEmpty()) {
                return@withFailureBoundary SourceEngineResult.Failure(SourceEngineError.Required("request:id"))
            }
            val requestVars = vars + composed.templateVars
            val url = FilterRequestComposer.appendQueryPairs(Templates.expand(endpoint.url, requestVars), composed.queryPairs)
            val headers = mergeHeadersCaseInsensitively(precomputedHeaders ?: requestHeaders(), composed.headerEntries)
            val form = if (method == SourceHttpMethod.POST_FORM) {
                endpoint.formBody.map { (key, value) -> key to Templates.expand(value, requestVars) } + composed.formEntries
            } else {
                null
            }
            // POST_JSON: expand the configured body template (e.g. {"query":"{queryJson}","includes":["Manga"]})
            // and send it as the request body. Non-filter request vars are JSON-escaped; {queryJson} and
            // body-json filter vars are already JSON-encoded and must not be double-escaped.
            val jsonBody = if (method == SourceHttpMethod.POST_JSON && endpoint.jsonBody.isNotEmpty()) {
                val jsonVars = buildMap(vars.size + composed.templateVars.size) {
                    for ((key, value) in vars) {
                        put(key, if (key == "queryJson") value else JsonEscape.escape(value))
                    }
                    putAll(composed.templateVars)
                }
                Templates.expand(endpoint.jsonBody, jsonVars)
            } else {
                null
            }
            val response = if (endpoint.format == DilarChapterProtocol.FORMAT) {
                if (!encryptedReader || method != SourceHttpMethod.GET || config.usesCapturedHeaders ||
                    staticHeaders.isNotEmpty() || headers.isNotEmpty()
                ) {
                    return@withFailureBoundary SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                }
                val privateTransport = sensitiveHttp
                    ?: return@withFailureBoundary SourceEngineResult.Failure(SourceEngineError.Required("capability:sensitive-transport"))
                val cryptography = sessionCryptography
                    ?: return@withFailureBoundary SourceEngineResult.Failure(SourceEngineError.Required("capability:session-cryptography"))
                DilarChapterProtocol(cryptography, privateTransport).read(url, vars["id"].orEmpty())
            } else {
                executeWithRedirects(
                    SourceRequest(url = url, method = method, formBody = form, jsonBody = jsonBody),
                    headers,
                    resolvedBaseUrl = vars["baseUrl"].orEmpty(),
                )
            }
            when (response) {
                is SourceEngineResult.Failure -> response
                is SourceEngineResult.Success -> SourceEngineResult.Success(extract(response.value))
            }
        }
    }

    /**
     * Public verbs include provider reads and request preparation in the typed failure contract.
     * Individual requests reuse this boundary so their existing result-based composition is unchanged.
     * Cancellation always escapes as the original exception.
     */
    private suspend fun <T> withFailureBoundary(block: suspend () -> SourceEngineResult<T>): SourceEngineResult<T> =
        try {
            block()
        } catch (t: TimeoutCancellationException) {
            if (currentCoroutineContext().isActive) {
                SourceEngineResult.Failure(SourceEngineError.Timeout)
            } else {
                throw t
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: MissingScriptIslandException) {
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        } catch (_: InvalidHeaderException) {
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        } catch (_: InvalidChapterOrderException) {
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        } catch (e: UnresolvedTemplateVarException) {
            // A required URL-template value was empty; reject the broken-but-plausible request.
            SourceEngineResult.Failure(SourceEngineError.Required("var:${e.field}:${e.varName}"))
        } catch (e: Exception) {
            SourceEngineResult.Failure(classifyError(e))
        }

    /** A transport executes one hop. Neither a prior hop nor finalUrl can authorize the next one. */
    private suspend fun executeWithRedirects(
        request: SourceRequest,
        headerSnapshot: Map<String, String>,
        resolvedBaseUrl: String,
    ): SourceEngineResult<SourceResponse> {
        val initialDestination = HttpDestination.parse(request.url)
            ?: return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        val liveBaseOrigin = HttpDestination.parse(resolvedBaseUrl)?.credentialOrigin
        val allowChallengeSignal =
            headerPolicy.isAuthorized(initialDestination) ||
                (initialDestination.credentialOrigin != null && initialDestination.credentialOrigin == liveBaseOrigin)
        var destination = initialDestination
        // Ktor's default bound is twenty total sends, not twenty redirects per transport call.
        repeat(20) {
            currentCoroutineContext().ensureActive()
            val response = http.execute(
                request.copy(url = destination.url, headers = headerPolicy.headersFor(destination, headerSnapshot)),
            )
            currentCoroutineContext().ensureActive()
            if (response.body.length > MAX_RESPONSE_CHARS) {
                return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
            }
            if (isCloudflareChallenge(response)) {
                // Preserve the challenge signal's original logical-request URL when its origin is authorized.
                if (allowChallengeSignal) {
                    cloudflare?.onChallenge(config.api, request.url)
                }
                return SourceEngineResult.Failure(SourceEngineError.Http(403))
            }
            if (request.method != SourceHttpMethod.GET || response.status !in GET_REDIRECT_STATUSES) {
                return if (response.status in 200..299) {
                    SourceEngineResult.Success(response)
                } else {
                    SourceEngineResult.Failure(SourceEngineError.Http(response.status))
                }
            }
            // Location is a single URI reference, not a comma-separated list. Ports must expose
            // only one unambiguous field; also reject conflicting case-variant keys in their map.
            val locations = response.headers.filterKeys { it.equals("Location", ignoreCase = true) }.values.distinct()
            if (locations.isEmpty()) return SourceEngineResult.Failure(SourceEngineError.Http(response.status))
            if (locations.size != 1) return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
            val next = destination.resolve(locations.single())
                ?: return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
            if (destination.scheme == "https" && next.scheme == "http") {
                return SourceEngineResult.Failure(SourceEngineError.Http(response.status))
            }
            destination = next
        }
        return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
    }

    /**
     * Bucket a non-cancellation provider/preparation, transport or parse [Throwable] without exposing
     * implementation details or messages across the shared contract.
     */
    private fun classifyError(t: Throwable): SourceEngineError {
        val chain = causeChain(t)
        if (chain.any { it is SerializationException }) {
            return SourceEngineError.InvalidResponse
        }
        if (chain.any(::isTimeoutThrowable)) {
            return SourceEngineError.Timeout
        }
        if (chain.any(::isOfflineThrowable)) {
            return SourceEngineError.NoConnectivity
        }
        if (chain.any { node ->
                node::class.simpleName.orEmpty().let { it.contains("Serialization") || it.contains("Json") }
            }
        ) {
            return SourceEngineError.InvalidResponse
        }
        return SourceEngineError.Unexpected(t::class.simpleName ?: "unknown")
    }

    private fun causeChain(root: Throwable): List<Throwable> {
        val chain = ArrayList<Throwable>(MAX_ERROR_CAUSE_DEPTH)
        var current: Throwable? = root
        while (current != null && chain.size < MAX_ERROR_CAUSE_DEPTH && chain.none { it === current }) {
            chain += current
            current = current.cause
        }
        return chain
    }

    private fun isTimeoutThrowable(throwable: Throwable): Boolean {
        val name = throwable::class.simpleName.orEmpty()
        if (name == "SocketTimeoutException" || name.endsWith("TimeoutException")) return true
        val raw = throwable.message.orEmpty().lowercase()
        return raw.contains("timeout") || raw.contains("timed out") || containsErrorCode(raw, "-1001")
    }

    private fun isOfflineThrowable(throwable: Throwable): Boolean {
        val name = throwable::class.simpleName.orEmpty()
        if (name in OFFLINE_EXCEPTION_NAMES) return true
        val raw = throwable.message.orEmpty().lowercase()
        return OFFLINE_MESSAGE_MARKERS.any { raw.contains(it) } ||
            OFFLINE_ERROR_CODES.any { containsErrorCode(raw, it) }
    }

    private fun containsErrorCode(message: String, code: String): Boolean {
        var start = message.indexOf(code)
        while (start >= 0) {
            val beforeOk = start == 0 || !message[start - 1].isDigit()
            val end = start + code.length
            val afterOk = end == message.length || !message[end].isDigit()
            if (beforeOk && afterOk) return true
            start = message.indexOf(code, startIndex = start + 1)
        }
        return false
    }

    /**
     * Static config headers, plus the per-api captured headers ONLY when [SourceConfig.usesCapturedHeaders]
     * is set. A header-free source (e.g. Azora) skips the header-store read entirely — no needless I/O
     * or log noise on every fetch. Copy caller-owned inputs so a suspended request/redirect chain
     * and its page results retain one snapshot, even if storage changes before the response arrives.
     */
    private suspend fun requestHeaders(): Map<String, String> =
        if (config.usesCapturedHeaders) {
            mergeHeadersCaseInsensitively(staticHeaders, headerStore.headersFor(config.api))
        } else {
            mergeHeadersCaseInsensitively(emptyMap(), staticHeaders)
        }

    private fun mergeHeadersCaseInsensitively(
        base: Map<String, String>,
        overrides: Map<String, String>,
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>(base.size + overrides.size)
        for ((key, value) in base) {
            if (!HeaderNamePolicy.isHttpFieldName(key) ||
                HeaderNamePolicy.isForbiddenRequestHeader(key) ||
                !HeaderNamePolicy.isValidHeaderValue(value)
            ) {
                throw InvalidHeaderException()
            }
            merged.keys.removeAll { it.equals(key, ignoreCase = true) }
            merged[key] = value
        }
        for ((key, value) in overrides) {
            if (!HeaderNamePolicy.isHttpFieldName(key) ||
                HeaderNamePolicy.isForbiddenRequestHeader(key) ||
                !HeaderNamePolicy.isValidHeaderValue(value)
            ) {
                throw InvalidHeaderException()
            }
            merged.keys.removeAll { it.equals(key, ignoreCase = true) }
            merged[key] = value
        }
        return merged
    }

    private class InvalidHeaderException : Exception()

    private fun methodOf(method: String): SourceHttpMethod = when (method.lowercase()) {
        "post-form", "post_form", "postform" -> SourceHttpMethod.POST_FORM
        "post-json", "post_json", "postjson" -> SourceHttpMethod.POST_JSON
        else -> SourceHttpMethod.GET
    }

    private fun isCloudflareChallenge(response: SourceResponse): Boolean {
        if (response.status != 403 && response.status != 503) return false
        val body = response.body
        val hasChallengeMarker =
            body.contains("Just a moment", ignoreCase = true) ||
                body.contains("cf-chl", ignoreCase = true) ||
                body.contains("challenge-platform", ignoreCase = true)
        return if (response.status == 503) {
            hasChallengeMarker
        } else {
            hasChallengeMarker || body.contains("Cloudflare", ignoreCase = true)
        }
    }

    // --- mapping ----------------------------------------------------------------------------------

    /**
     * Per-verb field override: a field may be overridden for a specific list verb via a `<verb>.<base>`
     * key (e.g. `featured.item.title`, `search.item.url`). Absent → the shared `item.*`. This lets one
     * source map a verb whose response shape differs from the others — Demonicscans' featured carousel, or
     * Tapas where home/featured are JSON (story-api) but search is HTML.
     */
    private fun verbKey(verb: String, base: String): String =
        if (config.fields.containsKey("$verb.$base")) "$verb.$base" else base

    /** A home/search row, including the recent-chapter chips (preserves the rich Home data). */
    private fun homeFeedItemFrom(scope: ItemScope, verb: String, baseUrl: String): SourceListItem {
        val htmlImages = config.endpoints[verb]?.let(Extractor::isHtml) == true
        return SourceListItem(
            api = config.api,
            language = config.language,
            title = text(scope, verbKey(verb, "item.title"), baseUrl),
            url = link(scope, verbKey(verb, "item.url"), baseUrl),
            coverUrl = image(scope, verbKey(verb, "item.cover"), baseUrl, htmlImages = htmlImages).orEmpty(),
            rating = ratingInt(text(scope, verbKey(verb, "item.rating"), baseUrl)),
            genres = textList(scope, verbKey(verb, "item.genres")),
            recentChapters = recentChaptersFrom(scope, verb, baseUrl),
        )
    }

    private val lockedValues = setOf("true", "1", "yes")

    /**
     * A chapter is hidden when the source declares a `chapter.locked` field that resolves truthy
     * (Azora: `isLocked=true`). Generic + reusable for any site with paid/locked chapters — sources
     * without the field never filter. Locked chapters return empty images, so hiding them avoids a
     * dead-end blank reader.
     */
    private fun isLockedChapter(scope: ItemScope, baseUrl: String, rootScope: ItemScope? = null): Boolean {
        if (config.fields["chapter.locked"] == null) return false
        return text(scope, "chapter.locked", baseUrl, rootScope).trim().lowercase() in lockedValues
    }

    /** Per-item recent-chapter chips: each sub-scope under `item.recentChapters` mapped via chapter.* fields. */
    private fun recentChaptersFrom(scope: ItemScope, verb: String, baseUrl: String): List<SourceChapterRef> {
        val spec = config.fields[verbKey(verb, "item.recentChapters")] ?: return emptyList()
        val chapters = scope.children(spec).filterNot { isLockedChapter(it, baseUrl, scope) }
        val ordered = if ("chapter.order" in config.fields) {
            // Resolve every required key eagerly: sorting a singleton may never invoke a selector.
            chapters.map { it to chapterOrder(it, scope, baseUrl) }.sortedByDescending { it.second }.map { it.first }
        } else {
            chapters
        }
        return ordered.map { ch ->
            SourceChapterRef(
                number = text(ch, "chapter.number", baseUrl, scope),
                url = link(ch, "chapter.url", baseUrl, scope),
            )
        }.filter { isNavigable(it.url) }
    }

    /** A featured-carousel row (cover + title only); honors `featured.item.*` overrides via [verbKey]. */
    private fun featuredFrom(scope: ItemScope, verb: String, baseUrl: String): SourceFeaturedItem {
        val htmlImages = config.endpoints[verb]?.let(Extractor::isHtml) == true
        return SourceFeaturedItem(
            api = config.api,
            language = config.language,
            title = text(scope, verbKey(verb, "item.title"), baseUrl),
            url = link(scope, verbKey(verb, "item.url"), baseUrl),
            coverUrl = image(scope, verbKey(verb, "item.cover"), baseUrl, htmlImages = htmlImages).orEmpty(),
        )
    }

    private fun detailsFrom(manga: SourceMangaRef, endpoint: EndpointSpec, body: String, baseUrl: String): SourceDetails {
        val parsed = Extractor.parse(body, baseUrl, endpoint)
        val root = parsed.rootScope()
        val chapterLocator = config.fields["detail.chapters"]
        val chapters = if (chapterLocator != null) {
            chapterCollectionFrom(parsed.subScopes(chapterLocator), root, baseUrl).orderedChapters()
        } else {
            emptyList()
        }
        return SourceDetails(
            api = config.api,
            language = config.language,
            title = text(root, "detail.title", baseUrl).ifEmpty { manga.title },
            url = manga.url,
            coverUrl = image(root, "detail.cover", baseUrl, htmlImages = Extractor.isHtml(endpoint)) ?: manga.coverUrl,
            description = text(root, "detail.description", baseUrl),
            author = text(root, "detail.author", baseUrl),
            rating = text(root, "detail.rating", baseUrl),
            status = text(root, "detail.status", baseUrl),
            genres = textList(root, "detail.genres"),
            chapters = chapters,
        )
    }

    /**
     * SourceChapter list parsed from a DEDICATED `chapters` response (the two-request "separated details"
     * pattern). The list is located via the chapters endpoint's own `root`/`listSelector`; each element
     * is mapped through the same `chapter.*` fields + locked-filter as the inline path.
     */
    private fun chaptersFrom(parsed: Extractor.ParsedBody, baseUrl: String): List<ExtractedChapter> {
        return chapterCollectionFrom(parsed.listScopes(), parsed.rootScope(), baseUrl)
    }

    /** Optional grouped releases: keep every child identity and its own containing group's context. */
    private fun chapterCollectionFrom(scopes: List<ItemScope>, outer: ItemScope, baseUrl: String): List<ExtractedChapter> {
        fun extract(children: List<ItemScope>, root: ItemScope): List<ExtractedChapter> =
            children.filterNot { isLockedChapter(it, baseUrl, root) }
                .map { chapterFrom(it, root, baseUrl) }
                .filter { isNavigable(it.chapter.url) }
        val entries = config.fields["chapter.entries"] ?: return extract(scopes, outer)
        return scopes.flatMap { group -> extract(group.children(entries), group) }
    }

    /**
     * A chapter is kept only if it has a real destination. Locked/paywalled chapters on some sites use a
     * placeholder `href="#"` (Team X) or no link — those resolve to a URL ending in `#` (or blank) and are
     * dropped, mirroring legacy `url != "#"` filtering. Real chapter URLs never end in `#`, so this never
     * drops a genuine chapter.
     */
    private fun isNavigable(url: String): Boolean = url.isNotBlank() && !url.endsWith("#")

    /**
     * Fetch the `chapters` endpoint, paginating when [EndpointSpec.pageParam] is set: loop `pageParam=1,2,…`
     * and concatenate, deciding "is there more?" from [EndpointSpec.lastPageLocator] (a numeric pagination
     * widget → loop while page < max; or a `true`/`false` has-next flag). Mirrors the legacy multi-page
     * chapter loops (Team X HTML pagination, Tapas JSON `has_next`). With no `pageParam` it is a single
     * fetch (the original separated-details behavior). A failure on any required page fails the whole
     * details call rather than returning the chapters gathered so far as a complete result.
     */
    private suspend fun chaptersPaginated(
        endpoint: EndpointSpec,
        baseVars: Map<String, String>,
        baseUrl: String,
        precomputedHeaders: Map<String, String>,
    ): SourceEngineResult<List<SourceChapter>> {
        if (endpoint.pageParam in Templates.RESERVED_CHAPTER_PAGE_PARAMS) {
            return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        }
        if (endpoint.pageParam.isEmpty()) {
            return runRequest(endpoint, baseVars, precomputedHeaders = precomputedHeaders, requireItemId = true) { resp ->
                chaptersFrom(Extractor.parse(resp.body, baseUrl, endpoint), baseUrl).orderedChapters()
            }
        }
        val all = mutableListOf<ExtractedChapter>()
        var page = 1
        var maxPage = Int.MAX_VALUE
        val safetyCap = 200
        while (page <= minOf(maxPage, safetyCap)) {
            val pageVars = baseVars + (endpoint.pageParam to page.toString())
            val res = runRequest(endpoint, pageVars, precomputedHeaders = precomputedHeaders, requireItemId = true) { resp ->
                // Parse each chapters page once; the chapter list and the pagination locator both read it.
                val parsed = Extractor.parse(resp.body, baseUrl, endpoint)
                val groups = parsed.listScopes()
                val chapters = chapterCollectionFrom(groups, parsed.rootScope(), baseUrl)
                // A nonempty grouped page may contain only empty/locked release collections.
                // That does not terminate an explicitly continuing feed. Keep the existing true
                // empty-page sentinel, and the unchanged mapped-empty behavior for flat sources.
                val terminalEmpty = if ("chapter.entries" in config.fields) groups.isEmpty() else chapters.isEmpty()
                Triple(chapters, paginationState(parsed, endpoint, page), terminalEmpty)
            }
            when (res) {
                is SourceEngineResult.Failure -> return res
                is SourceEngineResult.Success -> {
                    val (chs, state, terminalEmpty) = res.value
                    if (terminalEmpty && page > 1) break
                    all += chs
                    state.maxPage?.let { maxPage = it }
                    if (!state.hasNext) break
                    // The bound limits work, not the source's chapter count. If more are required,
                    // returning the accumulated prefix as a complete list would silently lose data.
                    if (page == safetyCap) return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                    page++
                }
            }
        }
        return SourceEngineResult.Success(all.orderedChapters())
    }

    private data class PageState(val hasNext: Boolean, val maxPage: Int?)

    /** Decide whether to keep paging from the [EndpointSpec.lastPageLocator] values on the current page. */
    private fun paginationState(parsed: Extractor.ParsedBody, endpoint: EndpointSpec, currentPage: Int): PageState {
        val loc = endpoint.lastPageLocator
        if (loc.isEmpty()) return PageState(hasNext = false, maxPage = null)
        val values = parsed.locatorValues(loc)
        val first = values.firstOrNull()?.trim().orEmpty()
        when (first.lowercase()) {
            "true" -> return PageState(hasNext = true, maxPage = null)
            "false", "", "null" -> return PageState(hasNext = false, maxPage = null)
        }
        val maxNum = values.mapNotNull { it.trim().toIntOrNull() }.maxOrNull()
        if (maxNum != null) return PageState(hasNext = currentPage < maxNum, maxPage = maxNum)
        // A non-empty, non-boolean, non-numeric locator value means "there is a next page" — e.g. a
        // DRF-style `next` cursor/URL that is a string while more pages remain and null/absent once
        // exhausted (SwatManga chapters). The empty-page break + safetyCap in chaptersPaginated bound it.
        return PageState(hasNext = true, maxPage = null)
    }

    private data class ExtractedChapter(val chapter: SourceChapter, val order: Double?)
    private class InvalidChapterOrderException : Exception()

    /** Optional numeric newest-first order. Missing/malformed values must not silently become zero. */
    private fun chapterOrder(scope: ItemScope, rootScope: ItemScope, baseUrl: String): Double? {
        if ("chapter.order" !in config.fields) return null
        return text(scope, "chapter.order", baseUrl, rootScope).toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: throw InvalidChapterOrderException()
    }

    private fun List<ExtractedChapter>.orderedChapters(): List<SourceChapter> =
        (if ("chapter.order" in config.fields) sortedByDescending { it.order } else this).map { it.chapter }

    private fun chapterFrom(scope: ItemScope, rootScope: ItemScope, baseUrl: String): ExtractedChapter = ExtractedChapter(
        chapter = SourceChapter(
            number = text(scope, "chapter.number", baseUrl, rootScope),
            name = text(scope, "chapter.name", baseUrl, rootScope),
            url = link(scope, "chapter.url", baseUrl, rootScope),
            date = config.fields["chapter.date"]?.let { spec ->
                scope.field(spec)?.let { DateStrategies.parse(Transforms.apply(it, spec.transform, compiledRegexes), spec.dateStrategy) }
            },
        ),
        order = chapterOrder(scope, rootScope, baseUrl),
    )

    // --- field helpers ----------------------------------------------------------------------------

    /** Extract + transform a scalar text field; "" if absent. */
    private fun text(scope: ItemScope, key: String, baseUrl: String, rootScope: ItemScope? = null): String {
        val spec = config.fields[key] ?: return ""
        return resolveField(scope, key, spec, baseUrl, rootScope)
    }

    /**
     * Resolve a field to its final string. Primary-or-template: if the primary locator
     * ([FieldSpec.path]/[FieldSpec.selector]) yields a non-empty value, use it; otherwise, if a
     * [FieldSpec.template] is set, expand it with `{baseUrl}`/`{imageBase}` plus [FieldSpec.vars]
     * resolved from the scope. Transforms always apply last. This expresses both "build a URL from an
     * id" (no primary, always template) and "title, else 'SourceChapter N'" (primary with template fallback).
     *
     * [strict] makes the template fail-closed: a required var that cannot be resolved (an empty
     * response locator) throws [UnresolvedTemplateVarException] instead of expanding to "" and yielding
     * a broken-but-plausible URL. URL fields ([link]/[image]) resolve strict; lenient text fields (a
     * `"SourceChapter {num}"` display fallback) tolerate an empty var.
     */
    private fun resolveField(
        scope: ItemScope,
        key: String,
        spec: FieldSpec,
        baseUrl: String,
        rootScope: ItemScope? = null,
        chosenDir: String = "",
        strict: Boolean = false,
    ): String {
        val primary = scope.field(spec)?.takeIf { it.isNotEmpty() }
        val base = when {
            primary != null -> primary
            spec.template.isNotEmpty() -> Templates.expand(spec.template, fieldVars(scope, key, spec, baseUrl, rootScope, chosenDir, strict))
            else -> ""
        }
        return Transforms.apply(base, spec.transform, compiledRegexes)
    }

    private fun fieldVars(
        scope: ItemScope,
        key: String,
        spec: FieldSpec,
        baseUrl: String,
        rootScope: ItemScope? = null,
        chosenDir: String = "",
        strict: Boolean = false,
    ): Map<String, String> = buildMap {
        put("baseUrl", baseUrl.trimEnd('/'))
        put("imageBase", config.imageBase.trimEnd('/'))
        // A var expr is "locator" or "locator|fn1|fn2": resolve the locator from the scope, then apply
        // the named (argless) transforms. This lets a template var be normalized — e.g. "number|format-number"
        // reproduces legacy `formatChapterNumber` when building a "SourceChapter <n>" fallback name.
        spec.vars.forEach { (name, expr) ->
            val parts = expr.split('|')
            val loc0 = parts[0].trim()
            // `root:__dir` is an internal coalesce sentinel that is legitimately empty when the endpoint
            // declares no rootDirs — never a "required var", so it never trips the strict check below.
            val isDirToken = loc0 == "root:__dir"
            val resolved = when {
                isDirToken -> chosenDir
                // Pages: response root. Chapters: the object containing the chapter collection
                // (response root for details/chapters, parent feed item for recent chapters).
                // This scope is passed by value through extraction, never stored between requests.
                loc0.startsWith("root:") -> rootScope?.raw(loc0.removePrefix("root:").trim()).orEmpty()
                // Otherwise resolve against the per-item scope. The locator may list COMMA-separated
                // fallback locators (first non-empty wins) — lets one var span sources whose field name
                // drifts per verb (e.g. SwatManga: home `serie_id`, featured `serie.id`, search `id`).
                else -> parts[0].split(',')
                    .firstNotNullOfOrNull { loc -> scope.raw(loc.trim())?.takeIf { it.isNotEmpty() } }
                    .orEmpty()
            }
            // Fail-closed: a required template var that resolved to nothing would expand to "" and build a
            // broken URL (e.g. ".../postId="). Throw so runRequest fails closed.
            if (strict && !isDirToken && resolved.isEmpty()) throw UnresolvedTemplateVarException(key, name)
            val value = if (parts.size > 1) {
                Transforms.apply(resolved, parts.drop(1).map { TransformSpec(fn = it.trim()) }, compiledRegexes)
            } else {
                resolved
            }
            put(name, value)
        }
    }

    /**
     * A required template var resolved to nothing. Thrown from [fieldVars] when a URL field's template
     * references a var whose response locator is empty; caught in [withFailureBoundary] and mapped to
     * [SourceEngineError.Required] so the verb fails rather than emitting a plausible-but-wrong
     * URL. Carries no `cause` — it is a deliberate fail-closed signal, not a transport failure.
     */
    private class UnresolvedTemplateVarException(val field: String, val varName: String) :
        Exception("unresolved template var '$varName' for field '$field'")

    /**
     * For a coalesced list-root (`endpoint.root = "webp_pages,pages"`), the dir token paired with whichever
     * candidate is non-empty in the response root — surfaced to page templates as `{root:__dir}`. Empty
     * when the endpoint declares no [EndpointSpec.rootDirs].
     */
    private fun chosenRootDir(rootScope: ItemScope, endpoint: EndpointSpec): String {
        if (endpoint.rootDirs.isEmpty()) return ""
        val paths = Extractor.coalescedPaths(endpoint.root)
        paths.forEachIndexed { i, p ->
            if (p.isNotEmpty() && rootScope.children(FieldSpec(listPath = p)).isNotEmpty()) {
                return endpoint.rootDirs.getOrElse(i) { "" }
            }
        }
        return endpoint.rootDirs.lastOrNull().orEmpty()
    }

    private fun textList(scope: ItemScope, key: String): List<String> {
        val spec = config.fields[key] ?: return emptyList()
        return scope.fieldList(spec).map { Transforms.apply(it, spec.transform, compiledRegexes) }.filter { it.isNotBlank() }
    }

    /** A link field, absolutised against the live base URL. Resolves strict (a broken URL must fail-close). */
    private fun link(scope: ItemScope, key: String, baseUrl: String, rootScope: ItemScope? = null): String {
        val spec = config.fields[key] ?: return ""
        return absolutize(resolveField(scope, key, spec, baseUrl, rootScope, strict = true), baseUrl)
    }

    /** An image field, absolutised against [SourceConfig.imageBase] (falling back to the live base); null if absent. */
    private fun image(
        scope: ItemScope,
        key: String,
        baseUrl: String,
        rootScope: ItemScope? = null,
        chosenDir: String = "",
        htmlImages: Boolean = false,
    ): String? {
        val spec = config.fields[key] ?: return null
        val value = resolveField(scope, key, spec, baseUrl, rootScope, chosenDir, strict = true).takeIf { it.isNotEmpty() } ?: return null
        return absolutize(
            value,
            config.imageBase.ifEmpty { baseUrl },
            encodePathSpaces = htmlImages && spec.template.isEmpty(),
        ).takeIf { it.isNotEmpty() }
    }

    /** Only extracted HTML path spaces are accommodated; URI and credential guards remain strict. */
    private fun pageDestination(
        scope: ItemScope,
        rootScope: ItemScope,
        chosenDir: String,
        htmlImages: Boolean,
        baseUrl: String,
    ): HttpDestination? {
        val spec = config.fields["page.image"] ?: return null
        val extracted = resolveField(scope, "page.image", spec, baseUrl, rootScope, chosenDir, strict = true)
        val value = if (htmlImages && spec.template.isEmpty()) {
            HttpDestination.encodeExtractedImagePathSpaces(extracted)
        } else extracted
        if (value.isEmpty() || !HttpDestination.isSafeImageReference(value)) return null
        val url = if (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) {
            value
        } else {
            absolutize(value, config.imageBase.ifEmpty { baseUrl })
        }
        return HttpDestination.parse(url)
    }

    private fun ratingInt(value: String): Int? =
        value.toIntOrNull() ?: value.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()

    private fun absolutize(value: String, base: String, encodePathSpaces: Boolean = false): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return ""
        val normalized = if (encodePathSpaces) HttpDestination.encodeExtractedImagePathSpaces(trimmed) else trimmed
        val candidate = when {
            normalized.startsWith("http://", ignoreCase = true) || normalized.startsWith("https://", ignoreCase = true) -> normalized
            normalized.startsWith("///") -> return ""
            normalized.startsWith("//") -> "https:$normalized"
            else -> {
                val beforeBoundary = normalized.substringBefore('/').substringBefore('?').substringBefore('#')
                val colon = beforeBoundary.indexOf(':')
                if (colon >= 0) {
                    val candidateScheme = beforeBoundary.substring(0, colon)
                    if (candidateScheme.isNotEmpty() &&
                        candidateScheme.first().let { it in 'a'..'z' || it in 'A'..'Z' } &&
                        candidateScheme.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "+-." }
                    ) {
                        return ""
                    }
                }
                if (normalized.startsWith("/")) {
                    originOf(base) + normalized
                } else {
                    "${base.trim().trimEnd('/')}/$normalized"
                }
            }
        }
        return HttpDestination.parse(candidate)?.url ?: ""
    }

    private fun originOf(base: String): String {
        val trimmedBase = base.trim().trimEnd('/')
        val schemeEnd = trimmedBase.indexOf("://")
        if (schemeEnd < 0) return trimmedBase
        val authorityStart = schemeEnd + 3
        val pathStart = trimmedBase.indexOfAny(charArrayOf('/', '?', '#'), startIndex = authorityStart)
        return if (pathStart < 0) trimmedBase else trimmedBase.substring(0, pathStart)
    }

    private fun extractItemId(itemUrl: String): String {
        val parsed = HttpDestination.parse(itemUrl)
        if (parsed != null) return parsed.lastPathSegment().orEmpty()
        val ref = HttpReference.parse(itemUrl) ?: return ""
        if (ref.scheme != null || ref.authority != null) return ""
        val segment = ref.path.trimEnd('/').substringAfterLast('/')
        return segment.takeIf { it.isNotEmpty() && it != "." && it != ".." }.orEmpty()
    }

    private fun vars(
        baseUrl: String,
        page: Int = config.pagination.start,
        query: String = "",
        itemUrl: String = "",
        chapterUrl: String = "",
    ): Map<String, String> = mapOf(
        "baseUrl" to baseUrl.trimEnd('/'),
        "imageBase" to config.imageBase.trimEnd('/'),
        "page" to page.toString(),
        // Zero-based page index for APIs that count pages from 0 (e.g. Tapas: API page = UI page - 1).
        "pageOffset" to (page - 1).coerceAtLeast(0).toString(),
        "query" to query,
        "queryEncoded" to UrlEncode.encode(query),
        "queryJson" to JsonEscape.escape(query),
        "itemUrl" to itemUrl,
        "chapterUrl" to chapterUrl,
        "chapterId" to HttpDestination.parse(chapterUrl)?.lastPathSegment().orEmpty(),
        "id" to extractItemId(itemUrl),
    )

    internal companion object {
        const val MAX_RESPONSE_CHARS: Int = 8 * 1024 * 1024
        private const val MAX_ERROR_CAUSE_DEPTH: Int = 8
        private val GET_REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        private val OFFLINE_EXCEPTION_NAMES = setOf(
            "UnknownHostException",
            "UnresolvedAddressException",
            "ConnectException",
            "NoRouteToHostException",
        )
        private val OFFLINE_MESSAGE_MARKERS = listOf(
            "unable to resolve",
            "unknown host",
            "network is unreachable",
            "connection refused",
            "appears to be offline",
            "cannot find host",
            "hostname could not be found",
            "could not connect to the server",
            "network connection was lost",
        )
        private val OFFLINE_ERROR_CODES = listOf("-1009", "-1003", "-1004", "-1005")
    }
}
