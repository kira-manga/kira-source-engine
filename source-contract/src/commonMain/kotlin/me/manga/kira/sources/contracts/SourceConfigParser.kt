package me.manga.kira.source.contracts

import kotlinx.serialization.json.Json
import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.contracts.model.SourceConfigDocument

/**
 * Parser for source configuration JSON.
 *
 * [parse] and [parseSource] remain compatibility-lenient for trusted bundled/cached catalogs.
 * [parseStrict] and [parseStrictSource] enforce strict JSON (`isLenient = false`), raw UTF-8 byte
 * bounds, and iterative nesting depth guards before decoding.
 */
public object SourceConfigParser {
    public const val DEFAULT_MAX_DOCUMENT_BYTES: Int = 1024 * 1024
    public const val DEFAULT_MAX_SOURCE_BYTES: Int = 256 * 1024
    public const val DEFAULT_MAX_JSON_DEPTH: Int = 32

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val strictJson = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    public fun parse(raw: String): SourceEngineResult<SourceConfigDocument> =
        decode { json.decodeFromString(SourceConfigDocument.serializer(), raw) }

    public fun parseSource(raw: String): SourceEngineResult<SourceConfig> =
        decode { json.decodeFromString(SourceConfig.serializer(), raw) }

    public fun parseStrict(
        raw: String,
        maxBytes: Int = DEFAULT_MAX_DOCUMENT_BYTES,
        maxDepth: Int = DEFAULT_MAX_JSON_DEPTH,
    ): SourceEngineResult<SourceConfigDocument> {
        if (!JsonSafetyGuard.isSafeJsonInput(raw, maxBytes, maxDepth)) {
            return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        }
        return decode { strictJson.decodeFromString(SourceConfigDocument.serializer(), raw) }
    }

    public fun parseStrictSource(
        raw: String,
        maxBytes: Int = DEFAULT_MAX_SOURCE_BYTES,
        maxDepth: Int = DEFAULT_MAX_JSON_DEPTH,
    ): SourceEngineResult<SourceConfig> {
        if (!JsonSafetyGuard.isSafeJsonInput(raw, maxBytes, maxDepth)) {
            return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        }
        return decode { strictJson.decodeFromString(SourceConfig.serializer(), raw) }
    }

    private inline fun <T> decode(block: () -> T): SourceEngineResult<T> =
        try {
            SourceEngineResult.Success(block())
        } catch (_: Exception) {
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        }
}

/**
 * Iterative pre-parse JSON byte-cap and nesting-depth guard that prevents `StackOverflowError`
 * before recursive serializers or `parseToJsonElement` inspect untrusted input.
 */
internal object JsonSafetyGuard {
    fun isSafeJsonInput(raw: String, maxBytes: Int, maxDepth: Int): Boolean {
        if (maxBytes <= 0 || maxDepth <= 0 || raw.isBlank()) return false
        if (raw.length > maxBytes) return false
        if (raw.encodeToByteArray().size > maxBytes) return false
        return hasAcceptableNestingDepth(raw, maxDepth)
    }

    fun hasAcceptableNestingDepth(raw: String, maxDepth: Int): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in 0 until raw.length) {
            val c = raw[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                } else if (c.code < 0x20) {
                    return false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> {
                        depth++
                        if (depth > maxDepth) return false
                    }
                    '}', ']' -> {
                        depth--
                        if (depth < 0) return false
                    }
                }
            }
        }
        return !inString && !escaped && depth == 0
    }
}
