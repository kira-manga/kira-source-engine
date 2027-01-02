package me.manga.kira.source.engine.internal

/**
 * Static, KMP-portable ReDoS & dialect safety analyzer for config-supplied regex patterns.
 *
 * Rejects catastrophic-backtracking shapes (nested quantifiers, ambiguous quantified alternations,
 * excessive repetition bounds) and JVM-only / non-portable constructs (backreferences, lookarounds,
 * possessive quantifiers, atomic groups, `\p{...}` Unicode property classes) so every accepted
 * pattern compiles and executes safely across JVM, Android, and iOS/Native.
 */
internal object RegexSafety {
    private const val MAX_GROUP_DEPTH = 16
    private const val MAX_QUANTIFIER_BOUND = 100

    fun isSafePortableRegex(pattern: String): Boolean = checkPortableRegex(pattern) == null

    /** Returns `null` when safe, or a short static diagnostic reason (never echoing [pattern]). */
    fun checkPortableRegex(pattern: String): String? {
        if (pattern.isEmpty()) return null
        val len = pattern.length
        val groupStack = mutableListOf(GroupFrame(branchStartIndex = 0))
        var inCharClass = false
        var lastAtom = AtomKind.NONE
        var lastClosedGroup: GroupFrame? = null
        var i = 0

        while (i < len) {
            val c = pattern[i]
            if (inCharClass) {
                if (c == '\\') {
                    if (i + 1 >= len) return "unterminated escape in character class"
                    val next = pattern[i + 1]
                    if (next == 'p' || next == 'P') return "non-portable unicode property class"
                    if (next == 'Q' || next == 'E') return "non-portable quote escape"
                    i += 2
                    continue
                }
                if (c == ']') {
                    inCharClass = false
                    lastAtom = AtomKind.SIMPLE
                    lastClosedGroup = null
                }
                i++
                continue
            }

            when (c) {
                '\\' -> {
                    if (i + 1 >= len) return "unterminated escape"
                    val next = pattern[i + 1]
                    if (next in '1'..'9' || next == 'k' || next == 'g') {
                        return "backreferences are not allowed"
                    }
                    if (next == 'p' || next == 'P') {
                        return "non-portable unicode property class"
                    }
                    if (next == 'Q' || next == 'E' || next == 'G' || next == 'A' || next == 'Z' || next == 'z' || next == 'X') {
                        return "non-portable escape sequence"
                    }
                    lastAtom = AtomKind.SIMPLE
                    lastClosedGroup = null
                    i += 2
                }
                '[' -> {
                    inCharClass = true
                    i++
                    if (i < len && pattern[i] == '^') i++
                    if (i < len && pattern[i] == ']') i++
                }
                '(' -> {
                    if (groupStack.size >= MAX_GROUP_DEPTH) {
                        return "excessive group nesting"
                    }
                    if (i + 1 < len && pattern[i + 1] == '?') {
                        if (i + 2 >= len) return "invalid group syntax"
                        when (pattern[i + 2]) {
                            ':' -> {
                                i += 3
                                groupStack.add(GroupFrame(branchStartIndex = i))
                            }
                            '=', '!' -> return "lookahead is not allowed"
                            '<' -> {
                                return if (i + 3 < len && (pattern[i + 3] == '=' || pattern[i + 3] == '!')) {
                                    "lookbehind is not allowed"
                                } else {
                                    "non-portable group syntax"
                                }
                            }
                            '>' -> return "atomic groups are not allowed"
                            else -> return "non-portable inline group modifier"
                        }
                    } else {
                        i++
                        groupStack.add(GroupFrame(branchStartIndex = i))
                    }
                    lastAtom = AtomKind.NONE
                    lastClosedGroup = null
                }
                ')' -> {
                    if (groupStack.size <= 1) return "unmatched closing parenthesis"
                    val closed = groupStack.removeAt(groupStack.lastIndex)
                    closed.branches.add(pattern.substring(closed.branchStartIndex, i))
                    if (closed.hasQuantifier) {
                        groupStack.last().hasQuantifier = true
                    }
                    lastAtom = AtomKind.GROUP_CLOSED
                    lastClosedGroup = closed
                    i++
                }
                '|' -> {
                    val top = groupStack.last()
                    top.branches.add(pattern.substring(top.branchStartIndex, i))
                    top.hasAlternation = true
                    top.branchStartIndex = i + 1
                    lastAtom = AtomKind.NONE
                    lastClosedGroup = null
                    i++
                }
                '*', '+', '?', '{' -> {
                    val parsed = parseQuantifier(pattern, i)
                    if (parsed == null) {
                        // Literal '{' not forming a quantifier.
                        lastAtom = AtomKind.SIMPLE
                        lastClosedGroup = null
                        i++
                        continue
                    }
                    if (parsed.error != null) return parsed.error
                    if (lastAtom == AtomKind.NONE) return "quantifier has no target atom"
                    if (lastAtom == AtomKind.QUANTIFIED) return "nested quantifiers are not allowed"

                    var afterQ = parsed.nextIndex
                    if (afterQ < len) {
                        when (pattern[afterQ]) {
                            '+' -> return "possessive quantifiers are not allowed"
                            '*' -> return "nested quantifiers are not allowed"
                            '?' -> {
                                afterQ++
                                if (afterQ < len && pattern[afterQ] in "+*?") {
                                    return "chained quantifiers are not allowed"
                                }
                            }
                        }
                    }

                    if (parsed.isRepeating) {
                        if (lastAtom == AtomKind.GROUP_CLOSED && lastClosedGroup != null) {
                            if (lastClosedGroup.hasQuantifier) {
                                return "nested quantifiers are not allowed"
                            }
                            if (lastClosedGroup.hasAlternation && hasAmbiguousAlternation(lastClosedGroup.branches)) {
                                return "ambiguous quantified alternation is not allowed"
                            }
                        }
                        groupStack.last().hasQuantifier = true
                    }

                    lastAtom = AtomKind.QUANTIFIED
                    lastClosedGroup = null
                    i = afterQ
                }
                else -> {
                    lastAtom = AtomKind.SIMPLE
                    lastClosedGroup = null
                    i++
                }
            }
        }

        if (inCharClass || groupStack.size != 1) {
            return "unterminated group or character class"
        }
        return null
    }

    private fun parseQuantifier(pattern: String, start: Int): ParsedQuantifier? {
        return when (pattern[start]) {
            '*', '+' -> ParsedQuantifier(nextIndex = start + 1, isRepeating = true)
            '?' -> ParsedQuantifier(nextIndex = start + 1, isRepeating = false)
            '{' -> {
                val close = pattern.indexOf('}', startIndex = start + 1)
                if (close < 0) return null
                val body = pattern.substring(start + 1, close)
                if (body.isEmpty()) return null
                val comma = body.indexOf(',')
                if (comma < 0) {
                    if (body.any { it !in '0'..'9' }) return null
                    val exact = body.toIntOrNull()
                        ?: return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound out of range")
                    if (exact > MAX_QUANTIFIER_BOUND) {
                        return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound exceeds maximum")
                    }
                    ParsedQuantifier(nextIndex = close + 1, isRepeating = exact > 1)
                } else {
                    val minStr = body.substring(0, comma)
                    val maxStr = body.substring(comma + 1)
                    if (minStr.isEmpty() || minStr.any { it !in '0'..'9' }) return null
                    if (maxStr.isNotEmpty() && maxStr.any { it !in '0'..'9' }) return null
                    val min = minStr.toIntOrNull()
                        ?: return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound out of range")
                    if (min > MAX_QUANTIFIER_BOUND) {
                        return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound exceeds maximum")
                    }
                    if (maxStr.isEmpty()) {
                        ParsedQuantifier(nextIndex = close + 1, isRepeating = true)
                    } else {
                        val max = maxStr.toIntOrNull()
                            ?: return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound out of range")
                        if (max < min || max > MAX_QUANTIFIER_BOUND) {
                            return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound out of range")
                        }
                        ParsedQuantifier(nextIndex = close + 1, isRepeating = max > 1)
                    }
                }
            }
            else -> null
        }
    }

    private fun hasAmbiguousAlternation(branches: List<String>): Boolean {
        val seenLeadingChars = HashSet<Char>(branches.size)
        for (branch in branches) {
            if (branch.isEmpty()) return true
            val first = branch[0]
            if (first == '.' || first == '[' || first == '(' || first == '^' || first == '$') {
                return true
            }
            val leadChar = if (first == '\\') {
                if (branch.length < 2) return true
                val escaped = branch[1]
                // Shorthand character classes (\d, \D, \w, \W, \s, \S, \b, \B) can overlap other branches.
                if (escaped in "dDwWsSbB") return true
                escaped
            } else {
                first
            }
            if (!seenLeadingChars.add(leadChar)) return true
        }
        return false
    }

    private enum class AtomKind { NONE, SIMPLE, GROUP_CLOSED, QUANTIFIED }

    private class GroupFrame(
        var branchStartIndex: Int,
        var hasQuantifier: Boolean = false,
        var hasAlternation: Boolean = false,
        val branches: MutableList<String> = mutableListOf(),
    )

    private data class ParsedQuantifier(
        val nextIndex: Int,
        val isRepeating: Boolean,
        val error: String? = null,
    )
}
