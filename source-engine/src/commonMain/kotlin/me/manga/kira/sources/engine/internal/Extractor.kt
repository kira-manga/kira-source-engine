package me.manga.kira.source.engine.internal

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.select.Evaluator
import com.fleeksoft.ksoup.select.QueryParser
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import me.manga.kira.source.contracts.model.EndpointSpec
import me.manga.kira.source.contracts.model.FieldSpec

/**
 * Immutable pre-compiled JSONPath plans and Ksoup CSS [Evaluator]s built once in
 * [me.manga.kira.source.engine.GenericSourceEngine] constructor and reused across all extractions.
 */
internal class CompiledExtractionPlans(
    val jsonPaths: Map<String, JsonPath.Compiled> = emptyMap(),
    val cssEvaluators: Map<String, Evaluator> = emptyMap(),
) {
    companion object {
        val EMPTY = CompiledExtractionPlans()
    }
}

/**
 * A single matched item (a JSON node or an HTML element) plus the rules for pulling string fields out
 * of it. Hides the JSON-vs-HTML distinction so [me.manga.kira.source.engine.GenericSourceEngine]
 * maps to domain models with one code path.
 */
internal interface ItemScope {
    /** The primary value for [spec] (with fallbacks/lazy-attr chain applied), or null if absent. */
    fun field(spec: FieldSpec): String?

    /** Every value matched by [spec]'s list locator (e.g. a genre chip list). */
    fun fieldList(spec: FieldSpec): List<String>

    /** Resolve a single raw value by locator (JSON path or CSS selector) — used for template vars. */
    fun raw(locator: String): String?

    /** Sub-scopes for a nested list within this item (e.g. a home item's `recentChapters`). */
    fun children(spec: FieldSpec): List<ItemScope>
}

/** A JSON node scope. Field locators are [FieldSpec.path]; list locators are [FieldSpec.listPath]. */
internal class JsonItemScope(
    private val node: JsonElement,
    private val plans: CompiledExtractionPlans = CompiledExtractionPlans.EMPTY,
) : ItemScope {
    override fun field(spec: FieldSpec): String? {
        val primary = stringAt(spec.path)
        if (!primary.isNullOrEmpty()) return primary
        if (spec.fallbackPath.isNotEmpty()) {
            stringAt(spec.fallbackPath)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return primary
    }

    override fun fieldList(spec: FieldSpec): List<String> {
        val locator = spec.listPath.ifEmpty { spec.path }
        val compiled = plans.jsonPaths[locator]
        return if (compiled != null) JsonPath.stringList(node, compiled) else JsonPath.stringList(node, locator)
    }

    override fun raw(locator: String): String? = stringAt(locator)

    override fun children(spec: FieldSpec): List<ItemScope> {
        val locator = spec.listPath.ifEmpty { spec.path }
        val compiled = plans.jsonPaths[locator]
        val nodes = if (compiled != null) JsonPath.resolve(node, compiled) else JsonPath.resolve(node, locator)
        return nodes.toJsonItemScopes(plans)
    }

    private fun stringAt(locator: String): String? {
        val compiled = plans.jsonPaths[locator]
        return if (compiled != null) JsonPath.string(node, compiled) else JsonPath.string(node, locator)
    }
}

private fun List<JsonElement>.toJsonItemScopes(plans: CompiledExtractionPlans): List<ItemScope> =
    flatMap { if (it is JsonArray) it.toList() else listOf(it) }
        .filterNot { it is JsonNull }
        .map { JsonItemScope(it, plans) }

internal class MissingScriptIslandException(scriptId: String) :
    Exception("script island #$scriptId not found")

/** An HTML element scope. Field locators are [FieldSpec.selector]; list locators are [FieldSpec.listSelector]. */
internal class HtmlItemScope(
    private val element: Element,
    private val plans: CompiledExtractionPlans = CompiledExtractionPlans.EMPTY,
) : ItemScope {
    override fun field(spec: FieldSpec): String? {
        // Template-only HTML fields omit selector (defaults: selector="", attr="text") — skip reading
        // the whole card's concatenated text so the template runs without requiring ":not(*)" hacks.
        val skipSelfPrimary = spec.selector.isEmpty() && spec.attr == "text" && spec.template.isNotEmpty()
        val filterPlaceholders = spec.lazyAttrChain.isNotEmpty()

        val primary = if (skipSelfPrimary) {
            null
        } else {
            val target = if (spec.selector.isEmpty()) element else selectFirst(spec.selector)
            val rawPrimary = attrOf(target, spec.attr)
            if (!rawPrimary.isNullOrEmpty() && (!filterPlaceholders || !isPlaceholderImageValue(rawPrimary))) {
                return rawPrimary
            }
            for (attr in spec.lazyAttrChain) {
                attrOf(target, attr)
                    ?.takeIf { it.isNotEmpty() && !isPlaceholderImageValue(it) }
                    ?.let { return it }
            }
            if (filterPlaceholders && rawPrimary != null && isPlaceholderImageValue(rawPrimary)) null else rawPrimary
        }

        for (sel in spec.fallbackSelectors) {
            val el = selectFirst(sel) ?: continue
            attrOf(el, spec.attr)
                ?.takeIf { it.isNotEmpty() && (!filterPlaceholders || !isPlaceholderImageValue(it)) }
                ?.let { return it }
            for (attr in spec.lazyAttrChain) {
                attrOf(el, attr)
                    ?.takeIf { it.isNotEmpty() && !isPlaceholderImageValue(it) }
                    ?.let { return it }
            }
        }
        return primary
    }

    override fun fieldList(spec: FieldSpec): List<String> {
        val selector = spec.listSelector.ifEmpty { spec.selector }
        if (selector.isEmpty()) return emptyList()
        return selectAll(selector).mapNotNull { attrOf(it, spec.attr) }.filter { it.isNotEmpty() }
    }

    override fun raw(locator: String): String? = selectFirst(locator)?.text()

    override fun children(spec: FieldSpec): List<ItemScope> {
        val selector = spec.listSelector.ifEmpty { spec.selector }
        if (selector.isEmpty()) return emptyList()
        return selectAll(selector).map { HtmlItemScope(it, plans) }
    }

    private fun selectFirst(selector: String): Element? {
        val evaluator = plans.cssEvaluators[selector]
        return if (evaluator != null) element.selectFirst(evaluator) else element.selectFirst(selector)
    }

    private fun selectAll(selector: String): List<Element> {
        val evaluator = plans.cssEvaluators[selector]
        return if (evaluator != null) element.select(evaluator) else element.select(selector)
    }

    private fun attrOf(el: Element?, attr: String): String? = when (attr) {
        "", "text" -> el?.text()
        "html" -> el?.html()
        "ownText" -> el?.ownText()
        else -> el?.attr(attr) // Ksoup resolves "abs:src"/"abs:href" against the parse base URL
    }

    companion object {
        internal fun isPlaceholderImageValue(value: String): Boolean {
            val trimmed = value.trim()
            return trimmed.startsWith("data:", ignoreCase = true) ||
                trimmed.equals("about:blank", ignoreCase = true) ||
                trimmed.startsWith("javascript:", ignoreCase = true)
        }
    }
}

/** Turns raw response bodies into [ItemScope]s for the generic client. */
internal object Extractor {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun isHtml(endpoint: EndpointSpec): Boolean = when (endpoint.format) {
        "html" -> true
        // script-json is JSON-after-extraction: the response is HTML, but the data lives in a <script>
        // JSON island (e.g. Next.js __NEXT_DATA__), so it is parsed as JSON, not scraped via CSS.
        "json", "script-json", "dilar-ecies-v16" -> false
        else -> endpoint.listSelector.isNotEmpty()
    }

    /** Compile a CSS selector via Ksoup's [QueryParser], returning null if invalid/unsupported. */
    fun compileCssSelector(selector: String): Evaluator? = try {
        QueryParser.parse(selector)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Exception) {
        null
    }

    /** Parse with the executor's actual CSS implementation; never evaluate against provider content. */
    fun isSupportedSelector(selector: String): Boolean = compileCssSelector(selector) != null

    /** Item scopes for a list endpoint (home/popular/search) or a page-image list. */
    fun listScopes(
        body: String,
        baseUrl: String,
        endpoint: EndpointSpec,
        plans: CompiledExtractionPlans = CompiledExtractionPlans.EMPTY,
    ): List<ItemScope> = parse(body, baseUrl, endpoint, plans).listScopes()

    /** The whole response as one scope, for extracting scalar detail fields. */
    fun rootScope(
        body: String,
        baseUrl: String,
        endpoint: EndpointSpec,
        plans: CompiledExtractionPlans = CompiledExtractionPlans.EMPTY,
    ): ItemScope = parse(body, baseUrl, endpoint, plans).rootScope()

    /**
     * Parse [body] ONCE into the right backing (HTML document or JSON element) and return a reusable
     * [ParsedBody]. The hot paths (a chapter's page list + its root scope, or a chapters page's list +
     * its pagination locator) read several scopes off the same response — sharing one parse avoids
     * re-running Ksoup/Json over large bodies.
     */
    fun parse(
        body: String,
        baseUrl: String,
        endpoint: EndpointSpec,
        plans: CompiledExtractionPlans = CompiledExtractionPlans.EMPTY,
    ): ParsedBody = ParsedBody(body, baseUrl, endpoint, plans)

    /**
     * The JSON text inside a `<script id="…">` island (default `__NEXT_DATA__`) — how client-rendered
     * (Next.js/RSC) sites expose their data when the visible DOM has none. Uses a fast linear scan
     * first to avoid allocating a full HTML DOM tree on megabyte pages, falling back to Ksoup on any
     * non-trivial markup. Throws when the island is absent/blank.
     */
    private fun scriptJson(body: String, scriptId: String): String {
        val id = scriptId.ifEmpty { "__NEXT_DATA__" }
        fastScanScriptJson(body, id)?.let { return it }
        val el = Ksoup.parse(body).selectFirst("script#$id")
        return el?.data()?.takeIf { it.isNotBlank() }
            ?: el?.html()?.takeIf { it.isNotBlank() }
            ?: throw MissingScriptIslandException(id)
    }

    /**
     * Single-pass linear scan for `<script ... id="<id>" ...>{...}</script>` outside HTML comments.
     * Returns null on any ambiguity or non-JSON content so the caller safely falls back to Ksoup.
     */
    internal fun fastScanScriptJson(body: String, id: String): String? {
        if (id.isEmpty()) return null
        val len = body.length
        var pos = 0
        while (pos < len) {
            val scriptIdx = body.indexOf("<script", startIndex = pos, ignoreCase = true)
            if (scriptIdx < 0) return null
            // Skip any HTML comments that start before this <script tag.
            val commentIdx = body.indexOf("<!--", startIndex = pos)
            if (commentIdx >= 0 && commentIdx < scriptIdx) {
                val commentEnd = body.indexOf("-->", startIndex = commentIdx + 4)
                if (commentEnd < 0) return null
                pos = commentEnd + 3
                continue
            }
            val afterTagName = scriptIdx + 7
            if (afterTagName >= len) return null
            val boundary = body[afterTagName]
            if (boundary != ' ' && boundary != '\t' && boundary != '\r' && boundary != '\n' && boundary != '/' && boundary != '>') {
                pos = afterTagName
                continue
            }
            // Parse opening tag attributes up to unquoted '>'.
            var cursor = afterTagName
            var matchedId = false
            var selfClosing = false
            var tagEnd = -1
            while (cursor < len) {
                val iterStart = cursor
                while (cursor < len && body[cursor].isWhitespace()) cursor++
                if (cursor >= len) return null
                if (body[cursor] == '>') {
                    tagEnd = cursor
                    break
                }
                if (body[cursor] == '/') {
                    if (cursor + 1 < len && body[cursor + 1] == '>') {
                        selfClosing = true
                        tagEnd = cursor + 1
                        break
                    }
                    // Stray '/' inside an opening tag (HTML5 treats '/' between attributes as a
                    // separator); advance past it so scanning always makes strict forward progress.
                    cursor++
                    continue
                }
                val nameStart = cursor
                while (cursor < len && !body[cursor].isWhitespace() && body[cursor] != '=' && body[cursor] != '>' && body[cursor] != '/') {
                    cursor++
                }
                val attrName = body.substring(nameStart, cursor)
                while (cursor < len && body[cursor].isWhitespace()) cursor++
                var attrValue: String? = null
                if (cursor < len && body[cursor] == '=') {
                    cursor++
                    while (cursor < len && body[cursor].isWhitespace()) cursor++
                    if (cursor >= len) return null
                    val quote = body[cursor]
                    if (quote == '"' || quote == '\'') {
                        val valStart = cursor + 1
                        val valEnd = body.indexOf(quote, startIndex = valStart)
                        if (valEnd < 0) return null
                        attrValue = body.substring(valStart, valEnd)
                        cursor = valEnd + 1
                    } else {
                        val valStart = cursor
                        while (cursor < len && !body[cursor].isWhitespace() && body[cursor] != '>') cursor++
                        attrValue = body.substring(valStart, cursor)
                    }
                }
                if (attrName.equals("id", ignoreCase = true) && attrValue == id) {
                    matchedId = true
                }
                if (cursor <= iterStart) return null
            }
            if (tagEnd < 0) return null
            if (selfClosing) {
                pos = tagEnd + 1
                continue
            }
            val closeStart = findClosingScriptTag(body, tagEnd + 1) ?: return null
            if (matchedId) {
                val content = body.substring(tagEnd + 1, closeStart)
                val trimmed = content.trim()
                if (trimmed.isNotEmpty() && (trimmed.startsWith('{') || trimmed.startsWith('['))) {
                    return content
                }
                return null
            }
            pos = closeStart + 8
        }
        return null
    }

    private fun findClosingScriptTag(body: String, fromIndex: Int): Int? {
        var search = fromIndex
        while (search < body.length) {
            val idx = body.indexOf("</script", startIndex = search, ignoreCase = true)
            if (idx < 0) return null
            val after = idx + 8
            if (after < body.length) {
                val c = body[after]
                if (c == '>' || c.isWhitespace()) return idx
            }
            search = after
        }
        return null
    }

    /**
     * All scalar values a [locator] matches on a response — used for chapter-list pagination: an HTML
     * pagination widget's page-number texts, or a JSON `has_next`/`total` flag. HTML → matched elements'
     * text; JSON → the path's value(s) as strings.
     */
    fun locatorValues(
        body: String,
        baseUrl: String,
        endpoint: EndpointSpec,
        locator: String,
        plans: CompiledExtractionPlans = CompiledExtractionPlans.EMPTY,
    ): List<String> = parse(body, baseUrl, endpoint, plans).locatorValues(locator)

    private fun htmlScopes(doc: Element, selector: String, plans: CompiledExtractionPlans): List<ItemScope> {
        if (selector.isBlank()) return emptyList()
        val elements = plans.cssEvaluators[selector]?.let { doc.select(it) } ?: doc.select(selector)
        return elements.map { HtmlItemScope(it, plans) }
    }

    private fun jsonScopes(doc: JsonElement, rootPath: String, plans: CompiledExtractionPlans): List<ItemScope> {
        // The root may be a COMMA-separated list of candidate paths; the first whose array is non-empty
        // wins (coalesce) — e.g. DilarV2 page images live in `webp_pages` when present, else `pages`.
        val candidates = coalescedPaths(rootPath)
        for (candidate in candidates) {
            val compiled = plans.jsonPaths[candidate]
            val resolved = if (compiled != null) JsonPath.resolve(doc, compiled) else JsonPath.resolve(doc, candidate)
            val scopes = resolved.toJsonItemScopes(plans)
            if (scopes.isNotEmpty()) return scopes
        }
        return emptyList()
    }

    /** The same candidate spelling is used by extraction and declaration validation. */
    fun coalescedPaths(rootPath: String): List<String> =
        rootPath.split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(rootPath) }

    /**
     * One response body parsed a single time. Whichever backing the [endpoint] format implies (an HTML
     * [Document], a JSON island for `script-json`, or the body-as-JSON) is built once in [init] and then
     * reused by [listScopes]/[rootScope]/[locatorValues] — so a hot path that needs more than one of them
     * (page list + root, or chapter list + pagination locator) never re-parses the body.
     */
    class ParsedBody(
        body: String,
        baseUrl: String,
        private val endpoint: EndpointSpec,
        private val plans: CompiledExtractionPlans = CompiledExtractionPlans.EMPTY,
    ) {
        private val html: Boolean = isHtml(endpoint)
        private val htmlDoc: Document? = if (html) Ksoup.parse(body, baseUrl) else null

        // For script-json the JSON scopes/root come from the <script> island; for plain json from the body.
        private val jsonDoc: JsonElement? = when {
            html -> null
            endpoint.format == "script-json" -> json.parseToJsonElement(scriptJson(body, endpoint.scriptId))
            else -> json.parseToJsonElement(body)
        }

        fun listScopes(): List<ItemScope> =
            if (html) htmlScopes(htmlDoc!!, endpoint.listSelector, plans) else jsonScopes(jsonDoc!!, endpoint.root, plans)

        fun rootScope(): ItemScope =
            if (html) HtmlItemScope(htmlDoc!!, plans) else JsonItemScope(jsonDoc!!, plans)

        /** Inline lists use the same parsed document/island as scalar fields and pagination. */
        fun subScopes(locator: FieldSpec): List<ItemScope> =
            if (html) htmlScopes(htmlDoc!!, locator.listSelector.ifEmpty { locator.selector }, plans)
            else jsonScopes(jsonDoc!!, locator.listPath.ifEmpty { locator.path }, plans)

        fun locatorValues(locator: String): List<String> {
            if (locator.isBlank()) return emptyList()
            return if (html) {
                val elements = plans.cssEvaluators[locator]?.let { htmlDoc!!.select(it) } ?: htmlDoc!!.select(locator)
                elements.map { it.text() }.filter { it.isNotBlank() }
            } else {
                val doc = jsonDoc!!
                val compiled = plans.jsonPaths[locator]
                if (compiled != null) {
                    JsonPath.stringList(doc, compiled).ifEmpty {
                        JsonPath.string(doc, compiled)?.let { listOf(it) } ?: emptyList()
                    }
                } else {
                    JsonPath.stringList(doc, locator).ifEmpty {
                        JsonPath.string(doc, locator)?.let { listOf(it) } ?: emptyList()
                    }
                }
            }
        }
    }
}
