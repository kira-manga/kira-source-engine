package me.manga.kira.source.engine.internal

import me.manga.kira.source.contracts.SourceEngineError
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceFilterSelections
import me.manga.kira.source.contracts.model.FilterDefinition
import me.manga.kira.source.contracts.model.FilterRequestSpec

/**
 * The request contribution of one composed filter set — what [FilterRequestComposer] hands the
 * engine to merge into an outgoing request. All fields are additive over the endpoint's static
 * template parts.
 */
internal data class ComposedFilters(
    /** Raw (unencoded) query parameters, in filter-declaration order. Percent-encoded at append time. */
    val queryPairs: List<Pair<String, String>> = emptyList(),
    /** Form entries appended AFTER the endpoint's static formBody. Sent raw (Ktor form-encodes). */
    val formEntries: List<Pair<String, String>> = emptyList(),
    /** Headers merged OVER the computed request headers (filter wins on same name). */
    val headerEntries: Map<String, String> = emptyMap(),
    /** Extra template vars for `path` targets (percent-encoded, bound only to URL / form surfaces). */
    val pathTemplateVars: Map<String, String> = emptyMap(),
    /** Extra template vars for `body-json` targets (JSON-escaped / JSON array, bound only to jsonBody). */
    val jsonTemplateVars: Map<String, String> = emptyMap(),
) {
    companion object {
        val EMPTY = ComposedFilters()
    }
}

/**
 * The single, deterministic mapping from declared filters + user selections to request parts
 * (config-driven filters, 2026-07 — docs/sources/CONFIG_DRIVEN_FILTERS_PLAN.md §3). Pure function
 * of its inputs; NO api branching, NO expression evaluation — behavior comes only from the
 * validated [FilterDefinition] vocabulary.
 *
 * Guarantees (each pinned by FilterRequestComposerTest):
 * - unknown selection ids and unknown option values are dropped (stale UI state can never inject
 *   arbitrary parameters);
 * - select conflicting values resolve to the FIRST by option-declaration order;
 * - defaults apply when no selection exists; empty + omitIfEmpty ⇒ the parameter is absent;
 * - a hidden filter (unsatisfied visibleWhen) contributes nothing;
 * - exclude counterparts drop values also present on their include side (include wins);
 * - a required filter that still resolves empty fails closed (`Validation.Required("filter:<id>")`).
 */
internal object FilterRequestComposer {
    fun compose(
        filters: List<FilterDefinition>,
        verb: String,
        selections: SourceFilterSelections,
    ): SourceEngineResult<ComposedFilters> {
        val applicable = filters.filter { verb in it.appliesTo }
        if (applicable.isEmpty()) return SourceEngineResult.Success(ComposedFilters.EMPTY)

        // Logical values (option values / "true"|"false" / free text) for EVERY declared filter —
        // visibility conditions reference logical values, never wire encodings.
        val byId = LinkedHashMap<String, FilterDefinition>(filters.size)
        val rawLogical = LinkedHashMap<String, List<String>>(filters.size)
        for (filter in filters) {
            byId[filter.id] = filter
            rawLogical[filter.id] = logicalValueOf(filter, selections)
        }

        val evaluator = VisibilityEvaluator(byId, rawLogical)

        val queryPairs = mutableListOf<Pair<String, String>>()
        val formEntries = mutableListOf<Pair<String, String>>()
        val headerEntries = LinkedHashMap<String, String>()
        val pathTemplateVars = LinkedHashMap<String, String>()
        val jsonTemplateVars = LinkedHashMap<String, String>()

        for (filter in applicable) {
            val request = filter.request
            if (!evaluator.isVisible(filter.id)) {
                if (request.target == "body-json") {
                    jsonTemplateVars[request.param] = if (request.encode == "json-array") "[]" else ""
                }
                continue
            }
            val values = wireValueOf(filter, evaluator.effectiveLogical(filter.id))

            if (values.isEmpty()) {
                if (filter.required) {
                    return SourceEngineResult.Failure(SourceEngineError.Required("filter:${filter.id}"))
                }
                when (request.target) {
                    // Placeholder holes can never be omitted — deterministic empty expansions.
                    // (`path` is validator-guaranteed a non-empty default; this is the defensive floor.)
                    "path" -> pathTemplateVars[request.param] = ""
                    "body-json" -> jsonTemplateVars[request.param] = if (request.encode == "json-array") "[]" else ""
                    "header" -> if (!request.omitIfEmpty) {
                        if (!HeaderNamePolicy.isHttpFieldName(request.param) ||
                            HeaderNamePolicy.isForbidden(request.param) ||
                            HeaderNamePolicy.isSensitive(request.param)
                        ) {
                            return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                        }
                        putHeader(headerEntries, request.param, "")
                    }
                    else -> if (!request.omitIfEmpty) addPairs(filter, listOf(""), queryPairs, formEntries)
                }
                continue
            }

            when (request.target) {
                "query", "form" -> addPairs(filter, values, queryPairs, formEntries)
                "header" -> {
                    val headerValue = headerValueOf(request, values)
                    if (!HeaderNamePolicy.isHttpFieldName(request.param) ||
                        HeaderNamePolicy.isForbidden(request.param) ||
                        HeaderNamePolicy.isSensitive(request.param) ||
                        !HeaderNamePolicy.isValidHeaderValue(headerValue)
                    ) {
                        return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                    }
                    putHeader(headerEntries, request.param, headerValue)
                }
                "path" -> {
                    val selectedValues = if (request.encode == "csv") values else listOf(values.first())
                    if (selectedValues.any { it == "." || it == ".." }) {
                        return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                    }
                    if (request.encode == "csv" && !isSafePathDelimiter(request.delimiter)) {
                        return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                    }
                    val encodedDelimiter =
                        if (request.encode == "csv") encodePathDelimiter(request.delimiter) else ""
                    val encodedSegment =
                        selectedValues.joinToString(encodedDelimiter) { UrlEncode.encode(it) }
                    if (encodedSegment == "." || encodedSegment == "..") {
                        return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                    }
                    pathTemplateVars[request.param] = encodedSegment
                }
                "body-json" ->
                    jsonTemplateVars[request.param] =
                        if (request.encode == "json-array") {
                            values.joinToString(",", prefix = "[", postfix = "]") { "\"${JsonEscape.escape(it)}\"" }
                        } else {
                            JsonEscape.escape(values.first())
                        }
            }
        }

        return SourceEngineResult.Success(
            ComposedFilters(
                queryPairs = queryPairs,
                formEntries = formEntries,
                headerEntries = headerEntries,
                pathTemplateVars = pathTemplateVars,
                jsonTemplateVars = jsonTemplateVars,
            ),
        )
    }

    /**
     * Append raw query pairs to an already-expanded URL, percent-encoding names AND values with the
     * engine's [UrlEncode] (RFC 3986; `genre[]` → `genre%5B%5D`, space → `%20` — byte-parity with
     * the legacy builders).
     */
    fun appendQueryPairs(
        url: String,
        pairs: List<Pair<String, String>>,
    ): String {
        if (pairs.isEmpty()) return url
        val fragmentIndex = url.indexOf('#')
        val base = if (fragmentIndex >= 0) url.substring(0, fragmentIndex) else url
        val fragment = if (fragmentIndex >= 0) url.substring(fragmentIndex) else ""
        val queryString = pairs.joinToString("&") { (name, value) -> "${UrlEncode.encode(name)}=${UrlEncode.encode(value)}" }
        return base + (if (base.contains('?')) "&" else "?") + queryString + fragment
    }

    private fun addPairs(
        filter: FilterDefinition,
        values: List<String>,
        queryPairs: MutableList<Pair<String, String>>,
        formEntries: MutableList<Pair<String, String>>,
    ) {
        val request = filter.request
        val pairs =
            when (request.encode) {
                "repeat" -> values.map { request.param to it }
                "csv" -> listOf(request.param to values.joinToString(request.delimiter))
                else -> listOf(request.param to values.first())
            }
        when (request.target) {
            "query" -> queryPairs += pairs
            "form" -> formEntries += pairs
        }
    }

    private fun headerValueOf(
        request: FilterRequestSpec,
        values: List<String>,
    ): String =
        when (request.encode) {
            "repeat", "csv" -> values.joinToString(request.delimiter)
            else -> values.first()
        }

    private fun putHeader(
        headerEntries: MutableMap<String, String>,
        name: String,
        value: String,
    ) {
        headerEntries.keys.removeAll { it.equals(name, ignoreCase = true) }
        headerEntries[name] = value
    }

    /**
     * The filter's LOGICAL value: selection if present, else default. Select/multiselect values are
     * pruned to declared options and re-ordered to option-declaration order (deterministic across
     * callers); a select keeps only the first survivor. A toggle resolves to `"true"`/`"false"`
     * (unset + no default = off). Number drops non-numeric input; text passes through non-empty.
     */
    private fun logicalValueOf(
        filter: FilterDefinition,
        selections: SourceFilterSelections,
    ): List<String> {
        val raw =
            selections.byId[filter.id]
                ?: if (filter.type == "multiselect") filter.defaults else listOf(filter.default).filter { it.isNotBlank() }
        return when (filter.type) {
            "select" -> orderedKnownValues(filter, raw).take(1)
            "multiselect" -> orderedKnownValues(filter, raw)
            "toggle" -> listOf(if (raw.firstOrNull() == "true") "true" else "false")
            "number" -> raw.take(1).filter { it.isNotBlank() && it.toDoubleOrNull()?.takeIf { n -> n.isFinite() } != null }
            else -> raw.take(1).filter { it.isNotBlank() } // text
        }
    }

    /** The WIRE value: identical to logical except toggles map to their declared true/false values. */
    private fun wireValueOf(
        filter: FilterDefinition,
        logical: List<String>,
    ): List<String> {
        if (filter.type != "toggle") return logical
        val wire = if (logical.firstOrNull() == "true") filter.request.trueValue else filter.request.falseValue
        return if (wire.isEmpty()) emptyList() else listOf(wire)
    }

    private fun orderedKnownValues(
        filter: FilterDefinition,
        raw: List<String>,
    ): List<String> {
        if (raw.isEmpty()) return emptyList()
        val indexByValue = filter.options.withIndex().associate { (index, option) -> option.value to index }
        return raw.filter { it in indexByValue }.distinct().sortedBy { indexByValue.getValue(it) }
    }

    internal fun isSafePathDelimiter(delimiter: String): Boolean =
        delimiter.none { char ->
            char in "/?#@\\%" || char.isWhitespace() || char.code <= 0x20 || char.code in 0x7F..0x9F
        }

    private const val PATH_SAFE_DELIMITER_CHARS =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~!$&'()*+,;=:"

    private fun encodePathDelimiter(delimiter: String): String =
        buildString(delimiter.length) {
            for (char in delimiter) {
                if (char in PATH_SAFE_DELIMITER_CHARS) {
                    append(char)
                } else {
                    append(UrlEncode.encode(char.toString()))
                }
            }
        }

    /** Transitive, memoized, cycle-safe visibility and visibility-gated excludeOf evaluation. */
    private class VisibilityEvaluator(
        private val byId: Map<String, FilterDefinition>,
        private val rawLogical: Map<String, List<String>>,
    ) {
        private val visibleMemo = HashMap<String, Boolean>(byId.size)
        private val visitingVisibility = HashSet<String>()
        private val effectiveLogicalMemo = HashMap<String, List<String>>(byId.size)
        private val visitingLogical = HashSet<String>()

        fun effectiveLogical(id: String): List<String> {
            effectiveLogicalMemo[id]?.let { return it }
            if (!visitingLogical.add(id)) return emptyList()
            try {
                val filter = byId[id]
                val base = rawLogical[id].orEmpty()
                val result = if (filter == null || filter.excludeOf.isBlank()) {
                    base
                } else {
                    val includeId = filter.excludeOf
                    if (isVisible(includeId)) {
                        val included = effectiveLogical(includeId).toSet()
                        base.filterNot { it in included }
                    } else {
                        base
                    }
                }
                if (visitingVisibility.isEmpty()) {
                    effectiveLogicalMemo[id] = result
                }
                return result
            } finally {
                visitingLogical.remove(id)
            }
        }

        fun isVisible(id: String): Boolean {
            visibleMemo[id]?.let { return it }
            val filter = byId[id] ?: return false
            if (!visitingVisibility.add(id)) return false
            try {
                val visible = filter.visibleWhen.all { condition ->
                    isVisible(condition.filter) &&
                        effectiveLogical(condition.filter).any { it in condition.anyOf }
                }
                visibleMemo[id] = visible
                return visible
            } finally {
                visitingVisibility.remove(id)
            }
        }
    }
}
