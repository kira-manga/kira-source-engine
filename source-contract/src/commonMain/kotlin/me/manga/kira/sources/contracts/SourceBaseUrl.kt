package me.manga.kira.source.contracts

/**
 * Returns the normalized host of an absolute HTTP(S) source URL, or `null` when [value] is not a
 * usable network origin.
 *
 * Source base URLs also live in a user-editable Room projection. Keep this check independent of
 * the signed-config validator so a corrupt or stale persisted value such as `about:about` cannot
 * override a valid immutable descriptor or be mistaken for a user-configured mirror.
 */
public fun sourceBaseUrlHost(value: String): String? {
    if (value.isEmpty() || value.any {
            it.isWhitespace() || it.code <= 0x20 || it.code in 0x7F..0x9F || it in "\\\"<>^`{|}"
        }
    ) {
        return null
    }
    var index = 0
    while (index < value.length) {
        if (value[index] == '%') {
            if (index + 2 >= value.length || !value[index + 1].isAsciiHex() || !value[index + 2].isAsciiHex()) {
                return null
            }
            index += 3
        } else {
            index++
        }
    }
    val firstHash = value.indexOf('#')
    if (firstHash >= 0 && value.indexOf('#', startIndex = firstHash + 1) >= 0) return null
    val schemeEnd = value.indexOf("://")
    val hasScheme = schemeEnd > 0
    val scheme = if (hasScheme) value.substring(0, schemeEnd).asciiLowercase() else ""
    val authority =
        if (hasScheme) {
            value
                .substring(schemeEnd + SCHEME_SEPARATOR_LENGTH)
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
        } else {
            ""
        }
    val host =
        when {
            !hasScheme -> null
            scheme != "http" && scheme != "https" -> null
            authority.isEmpty() || '@' in authority || '%' in authority -> null
            authority.startsWith('[') -> bracketedHost(authority)
            else -> domainHost(authority)
        }
    return host?.asciiLowercase()?.takeIf { it.isNotBlank() }
}

public fun isValidSourceBaseUrl(value: String): Boolean =
    '?' !in value && '#' !in value && sourceBaseUrlHost(value) != null

private fun bracketedHost(authority: String): String? {
    val closingBracket = authority.indexOf(']')
    if (closingBracket <= 1) return null
    val suffix = authority.substring(closingBracket + 1)
    if (suffix.isNotEmpty() && !isValidPortSuffix(suffix)) return null
    val literal = authority.substring(1, closingBracket)
    return literal.takeIf(::isIpv6Literal)
}

private fun domainHost(authority: String): String? {
    if ('[' in authority || ']' in authority) return null
    val separator = authority.lastIndexOf(':')
    val host = authority.substringBefore(':')
    val hasSingleSeparator = separator == authority.indexOf(':')
    val hasValidPort = separator < 0 || isValidPortSuffix(authority.substring(separator))
    if (host.isEmpty() || !hasSingleSeparator || !hasValidPort) return null
    if (host.any { it.code < 0xA0 && !it.isAsciiLetter() && it !in '0'..'9' && it !in "-._~!$&'()*+,;=" }) {
        return null
    }
    val labels = host.split('.')
    if (labels.any { it.isEmpty() }) return null
    if (host.all { it.code < 0x80 } &&
        (host.length > MAX_DNS_NAME_LENGTH || labels.any { it.length > MAX_DNS_LABEL_LENGTH })
    ) {
        return null
    }
    val lastLabel = labels.last().asciiLowercase()
    val numericLooking = lastLabel.all { it in '0'..'9' } ||
        (lastLabel.startsWith("0x") && lastLabel.drop(2).all { it.isAsciiHex() })
    if (numericLooking && !isCanonicalIpv4(host)) return null
    return host
}

private fun isValidPortSuffix(suffix: String): Boolean {
    if (!suffix.startsWith(':')) return false
    val digits = suffix.substring(1)
    if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return false
    return digits.toIntOrNull()?.let { it in MIN_PORT..MAX_PORT } == true
}

private fun isCanonicalIpv4(host: String): Boolean {
    if (host.startsWith('.') || host.endsWith('.') || host.count { it == '.' } != 3) return false
    val octets = host.split('.')
    return octets.size == 4 && octets.all { octet ->
        octet.length in 1..3 && octet.all { it in '0'..'9' } &&
            (octet.length == 1 || octet.first() != '0') && (octet.toIntOrNull() ?: 256) <= 255
    }
}

private fun isIpv6Literal(literal: String): Boolean {
    if (':' !in literal) return false
    val compression = literal.indexOf("::")
    val groups = if (compression >= 0) {
        if (literal.indexOf("::", startIndex = compression + 2) >= 0) return false
        val before = literal.substring(0, compression)
        val after = literal.substring(compression + 2)
        (if (before.isEmpty()) emptyList() else before.split(':')) +
            (if (after.isEmpty()) emptyList() else after.split(':'))
    } else {
        literal.split(':')
    }
    var width = 0
    for ((index, group) in groups.withIndex()) {
        if ('.' in group) {
            if (index != groups.lastIndex || !literal.endsWith(group) || !isCanonicalIpv4(group)) return false
            width += 2
        } else {
            if (group.length !in 1..4 || group.any { !it.isAsciiHex() }) return false
            width++
        }
    }
    return if (compression >= 0) width < 8 else width == 8
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

private fun Char.isAsciiHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

internal fun String.asciiLowercase(): String = buildString(length) {
    for (char in this@asciiLowercase) {
        append(if (char in 'A'..'Z') char + ('a' - 'A') else char)
    }
}

private const val SCHEME_SEPARATOR_LENGTH = 3
private const val MIN_PORT = 1
private const val MAX_PORT = 65_535
private const val MAX_DNS_NAME_LENGTH = 253
private const val MAX_DNS_LABEL_LENGTH = 63
