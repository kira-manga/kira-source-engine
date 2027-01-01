package me.manga.kira.source.engine.internal

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A deliberately small JSON path resolver — NOT a full JSONPath implementation. It supports the
 * subset the config model needs and nothing more, so behavior is predictable and fully testable:
 *
 *  - `$` or empty       → the root node
 *  - `a.b.c`            → nested object keys (leading `$.` optional)
 *  - `a[0]`             → array element by index
 *  - `a[*]`             → every element of an array (fan-out)
 *
 * Object-key segments are literal (including non-ASCII/punctuation keys), not expressions or
 * object wildcards. Only the bracket accessor performs array indexing/fan-out. Existing single
 * leading/trailing-dot and signed/zero-padded nonnegative-index aliases remain supported.
 *
 * Anything else (filters, recursive descent `..`, slices) is intentionally unsupported; the
 * validator should reject configs that need more than this until the engine grows real support.
 */
internal object JsonPath {

    /** Pre-parsed immutable JSONPath segment plan for reuse across items/pages. */
    class Compiled internal constructor(
        internal val segments: List<Pair<String, Accessor>>,
    )

    /** Compile [path] into a reusable [Compiled] plan, or null if unsupported. */
    fun compile(path: String): Compiled? = parse(path)?.let(::Compiled)

    /** Resolve a pre-compiled [compiled] path against [root], returning every matching node. */
    fun resolve(root: JsonElement, compiled: Compiled): List<JsonElement> {
        var current: List<JsonElement> = listOf(root)
        for ((name, accessor) in compiled.segments) {
            val next = ArrayList<JsonElement>()
            for (node in current) {
                val child = if (name.isEmpty()) node else (node as? JsonObject)?.get(name) ?: continue
                when (accessor) {
                    Accessor.None -> next.add(child)
                    Accessor.All -> (child as? JsonArray)?.let { next.addAll(it) }
                    is Accessor.Index -> (child as? JsonArray)?.getOrNull(accessor.index)?.let(next::add)
                }
            }
            current = next
            if (current.isEmpty()) break
        }
        return current
    }

    /**
     * Resolve [path] against [root], returning every matching node. A scalar path yields 0..1 nodes;
     * a `[*]` segment fans out. Used both for list roots and for scalar field extraction (take first).
     */
    fun resolve(root: JsonElement, path: String): List<JsonElement> {
        val compiled = compile(path) ?: return emptyList()
        return resolve(root, compiled)
    }

    /** First node matching [compiled], as a string, or null. */
    fun string(root: JsonElement, compiled: Compiled): String? =
        resolve(root, compiled).firstOrNull()?.asStringOrNull()

    /** First node matching [path], as a string, or null. Arrays/objects yield null (not stringified). */
    fun string(root: JsonElement, path: String): String? =
        resolve(root, path).firstOrNull()?.asStringOrNull()

    /** Flatten the array at [compiled] into a list of strings (drops nulls/non-scalars). */
    fun stringList(root: JsonElement, compiled: Compiled): List<String> =
        resolve(root, compiled).mapNotNull { it.asStringOrNull() }

    /** Flatten the array at [path] into a list of strings (drops nulls/non-scalars). */
    fun stringList(root: JsonElement, path: String): List<String> =
        resolve(root, path).mapNotNull { it.asStringOrNull() }

    /** Validation and execution consume the same subset, including the existing prefix/index aliases. */
    fun isSupported(path: String): Boolean = parse(path) != null

    private fun parse(path: String): List<Pair<String, Accessor>>? {
        val unprefixed = path.trim().removePrefix("$")
        // Empty segments inside a path resemble recursive descent, which we do not implement.
        if (unprefixed.contains("..")) return null
        val clean = unprefixed.removePrefix(".").removeSuffix(".")
        if (clean.isEmpty()) return emptyList()
        val segments = mutableListOf<Pair<String, Accessor>>()
        for (segment in clean.split('.')) {
            segments += parseSegment(segment) ?: return null
        }
        return segments
    }

    private fun parseSegment(segment: String): Pair<String, Accessor>? {
        val bracket = segment.indexOf('[')
        if (bracket < 0) return segment to Accessor.None
        val name = segment.substring(0, bracket)
        val close = segment.indexOf(']', bracket)
        // No truncated accessor, ignored suffix, quoted-key/filter/slice/union, or chained brackets.
        if (close != segment.lastIndex) return null
        val inside = segment.substring(bracket + 1, close)
        val accessor = when {
            inside == "*" -> Accessor.All
            // toIntOrNull deliberately preserves +1, 01 and -0 aliases; negative indices never resolve.
            else -> inside.toIntOrNull()?.takeIf { it >= 0 }?.let { Accessor.Index(it) } ?: return null
        }
        return name to accessor
    }

    internal sealed interface Accessor {
        data object None : Accessor
        data object All : Accessor
        data class Index(val index: Int) : Accessor
    }
}

/** Scalar string view of a JSON node: strings/numbers/booleans → content, null/array/object → null. */
internal fun JsonElement.asStringOrNull(): String? = when (this) {
    is JsonNull -> null
    is JsonPrimitive -> content
    else -> null
}
