package me.manga.kira.source.engine.internal

import me.manga.kira.source.contracts.model.TransformSpec

/**
 * The library of generic, named string transforms a config may chain onto an extracted field. Every
 * transform is pure (String → String) and compiled into the binary — a config can only *reference*
 * these by name, never define new ones. That is the safety floor of the data-only-config model.
 *
 * Adding a transform here (and registering its name in [DefaultStrategyRegistry]) is the supported way
 * to extend the engine; configs then opt in by name.
 */
internal object Transforms {

    /** Names recognised by [apply]; mirrored by the strategy registry for validation. */
    val NAMES: Set<String> = setOf(
        "trim",
        "lowercase",
        "uppercase",
        "strip-html",
        "clean-html",
        "regex-replace",
        "regex-extract",
        "replace",
        "remove",
        "prepend",
        "append",
        "substring-before",
        "substring-after",
        "default",
        "enum-map",
        "format-number",
        "decimal",
    )

    fun apply(
        value: String,
        specs: List<TransformSpec>,
        compiledRegexes: Map<String, Regex> = emptyMap(),
    ): String {
        if (specs.isEmpty()) return value
        var acc = clampLength(value)
        for (spec in specs) {
            acc = clampLength(applyOne(acc, spec, compiledRegexes))
        }
        return acc
    }

    private fun applyOne(
        value: String,
        spec: TransformSpec,
        compiledRegexes: Map<String, Regex>,
    ): String = when (spec.fn) {
        "trim" -> value.trim()
        "lowercase" -> value.lowercase()
        "uppercase" -> value.uppercase()
        "strip-html" -> STRIP_HTML.replace(value, "").trim()
        // Mirror of legacy cleanHtmlContent: strip tags, decode the common named/numeric entities,
        // collapse whitespace runs, trim. Kept faithful so config-driven descriptions match legacy.
        "clean-html" -> STRIP_HTML.replace(value, "")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&amp;", "&")
            .replace(WHITESPACE, " ")
            .trim()
        // Mirror of legacy formatChapterNumber: a whole-valued number drops its fractional ".0".
        "format-number" -> {
            val trimmed = value.trim()
            trimmed.toLongOrNull()?.toString()
                ?: trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { d ->
                    if (d in -EXACT_DOUBLE_INT_BOUND..EXACT_DOUBLE_INT_BOUND && d == d.toLong().toDouble()) {
                        d.toLong().toString()
                    } else {
                        d.toString()
                    }
                } ?: value
        }
        // Render as a Double's canonical string (e.g. "8" -> "8.0"), matching a Kotlin `Double.toString()`
        // boundary like Azora's `averageRating?.toString()`. Non-numeric, non-finite, or blank values pass through.
        "decimal" -> value.toDoubleOrNull()?.takeIf { it.isFinite() }?.toString() ?: value
        "regex-replace" -> {
            val pattern = spec.args["pattern"].orEmpty()
            val replacement = spec.args["replacement"].orEmpty()
            if (pattern.isEmpty()) {
                value
            } else {
                val regex = resolveSafeRegex(pattern, compiledRegexes) ?: return value
                val slice = if (value.length > MAX_REGEX_INPUT_CHARS) value.substring(0, MAX_REGEX_INPUT_CHARS) else value
                runCatching {
                    boundedRegexReplace(slice, regex, replacement, MAX_OUTPUT_CHARS)
                }.getOrDefault(value)
            }
        }
        // Pull a substring out by regex: `pattern` (required), `group` (capture index, default 0 = whole
        // match), `which` ("first" default | "last"). No match → value passes through unchanged. E.g.
        // extract the LAST numeric token of a chapter title (3asq) with pattern "\d+(\.\d+)?", which=last.
        "regex-extract" -> {
            val pattern = spec.args["pattern"].orEmpty()
            if (pattern.isEmpty()) {
                value
            } else {
                val regex = resolveSafeRegex(pattern, compiledRegexes) ?: return value
                val slice = if (value.length > MAX_REGEX_INPUT_CHARS) value.substring(0, MAX_REGEX_INPUT_CHARS) else value
                runCatching {
                    val matches = regex.findAll(slice)
                    val match = if (spec.args["which"] == "last") matches.lastOrNull() else matches.firstOrNull()
                    val group = spec.args["group"]?.toIntOrNull() ?: 0
                    match?.groupValues?.getOrNull(group)?.takeIf { it.isNotEmpty() } ?: value
                }.getOrDefault(value)
            }
        }
        "replace" -> boundedReplace(value, spec.args["from"].orEmpty(), spec.args["to"].orEmpty(), MAX_OUTPUT_CHARS)
        "remove" -> {
            val needle = spec.args["value"].orEmpty()
            if (needle.isEmpty()) value else value.replace(needle, "")
        }
        "prepend" -> {
            val prefix = spec.args["value"].orEmpty()
            if (prefix.length >= MAX_OUTPUT_CHARS) {
                prefix.substring(0, MAX_OUTPUT_CHARS)
            } else {
                prefix + value.take(MAX_OUTPUT_CHARS - prefix.length)
            }
        }
        "append" -> {
            val suffix = spec.args["value"].orEmpty()
            if (value.length >= MAX_OUTPUT_CHARS) {
                value.substring(0, MAX_OUTPUT_CHARS)
            } else {
                value + suffix.take(MAX_OUTPUT_CHARS - value.length)
            }
        }
        "substring-before" -> spec.args["delimiter"]?.let { value.substringBefore(it) } ?: value
        "substring-after" -> spec.args["delimiter"]?.let { value.substringAfter(it) } ?: value
        "default" -> value.ifBlank { spec.args["value"].orEmpty() }
        "enum-map" -> spec.args[value] ?: spec.args["__default__"] ?: value
        else -> value // unknown transforms are rejected by the validator; be inert if one slips through
    }

    private fun resolveSafeRegex(pattern: String, compiledRegexes: Map<String, Regex>): Regex? {
        compiledRegexes[pattern]?.let { return it }
        if (!RegexSafety.isSafePortableRegex(pattern)) return null
        return runCatching { Regex(pattern) }.getOrNull()
    }

    private fun clampLength(value: String): String =
        if (value.length <= MAX_OUTPUT_CHARS) value else value.substring(0, MAX_OUTPUT_CHARS)

    private fun boundedReplace(input: String, from: String, to: String, maxChars: Int): String {
        if (from.isEmpty()) return clampLength(input)
        val firstHit = input.indexOf(from)
        if (firstHit < 0) return clampLength(input)
        val out = StringBuilder(minOf(input.length, maxChars))
        var cursor = 0
        var hit = firstHit
        while (hit >= 0 && out.length < maxChars) {
            appendCapped(out, input, cursor, hit, maxChars)
            if (out.length >= maxChars) break
            appendCapped(out, to, 0, to.length, maxChars)
            cursor = hit + from.length
            hit = input.indexOf(from, startIndex = cursor)
        }
        if (out.length < maxChars && cursor < input.length) {
            appendCapped(out, input, cursor, input.length, maxChars)
        }
        return out.toString()
    }

    private fun boundedRegexReplace(input: String, regex: Regex, replacement: String, maxChars: Int): String {
        val out = StringBuilder(minOf(input.length, maxChars))
        var lastEnd = 0
        for (match in regex.findAll(input)) {
            if (out.length >= maxChars) break
            val matchStart = match.range.first
            if (matchStart > lastEnd) {
                appendCapped(out, input, lastEnd, matchStart, maxChars)
            }
            if (out.length >= maxChars) break
            appendExpandedReplacement(out, replacement, match, maxChars)
            lastEnd = maxOf(lastEnd, match.range.last + 1)
        }
        if (out.length < maxChars && lastEnd < input.length) {
            appendCapped(out, input, lastEnd, input.length, maxChars)
        }
        return out.toString()
    }

    private fun appendExpandedReplacement(
        out: StringBuilder,
        replacement: String,
        match: MatchResult,
        maxChars: Int,
    ) {
        var i = 0
        val len = replacement.length
        while (i < len && out.length < maxChars) {
            val c = replacement[i]
            if (c == '\\' && i + 1 < len) {
                out.append(replacement[i + 1])
                i += 2
            } else if (c == '$' && i + 1 < len) {
                val next = replacement[i + 1]
                if (next == '{') {
                    val close = replacement.indexOf('}', startIndex = i + 2)
                    if (close > i + 2) {
                        val ref = replacement.substring(i + 2, close)
                        val idx = ref.toIntOrNull()
                        val groupValue = if (idx != null) match.groupValues.getOrNull(idx).orEmpty() else ""
                        appendCapped(out, groupValue, 0, groupValue.length, maxChars)
                        i = close + 1
                        continue
                    }
                } else if (next in '0'..'9') {
                    var idx = next - '0'
                    var end = i + 2
                    while (end < len && replacement[end] in '0'..'9') {
                        val candidate = idx * 10 + (replacement[end] - '0')
                        if (candidate <= match.groupValues.lastIndex) {
                            idx = candidate
                            end++
                        } else {
                            break
                        }
                    }
                    val groupValue = match.groupValues.getOrNull(idx).orEmpty()
                    appendCapped(out, groupValue, 0, groupValue.length, maxChars)
                    i = end
                    continue
                }
                out.append(c)
                i++
            } else {
                out.append(c)
                i++
            }
        }
    }

    private fun appendCapped(
        out: StringBuilder,
        source: String,
        start: Int,
        end: Int,
        maxChars: Int,
    ) {
        val remaining = maxChars - out.length
        if (remaining <= 0 || end <= start) return
        val copyEnd = minOf(end, start + remaining)
        out.append(source, start, copyEnd)
    }

    internal const val MAX_OUTPUT_CHARS = 65_536
    internal const val MAX_REGEX_INPUT_CHARS = 16_384
    private val STRIP_HTML = Regex("<[^>]*>")
    private val WHITESPACE = Regex("\\s+")
    private const val EXACT_DOUBLE_INT_BOUND = 9.007199254740992E15
}
