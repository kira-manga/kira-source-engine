package me.manga.kira.source.engine.internal

/** Name-only policy for header filters; Backend static-header value policy remains separate. */
internal object HeaderNamePolicy {
    private val FORBIDDEN_REQUEST_NAMES = setOf(
        "host",
        "content-length",
        "transfer-encoding",
        "connection",
        "keep-alive",
        "proxy-connection",
        "te",
        "trailer",
        "upgrade",
        "expect",
        "set-cookie",
        "proxy-authorization",
    )
    private val FORBIDDEN_NAMES = FORBIDDEN_REQUEST_NAMES + "cookie"
    private val SENSITIVE_NAMES = setOf("authorization", "x-api-key", "api-key", "x-auth-token")
    private val SENSITIVE_SUBSTRINGS = listOf("token", "secret", "password")
    private val PUBLIC_TRANSPORT_ALLOWLIST = setOf(
        "user-agent",
        "referer",
        "accept",
        "accept-language",
        "accept-encoding",
        "origin",
        "sec-fetch-dest",
        "sec-fetch-mode",
        "sec-fetch-site",
        "sec-ch-ua",
        "sec-ch-ua-mobile",
        "sec-ch-ua-platform",
        "dnt",
    )
    private const val HTTP_TOKEN_PUNCTUATION = "!#\$%&'*+-.^_`|~"

    /** RFC 9110 field-name = token: non-empty, ASCII-only, and never trimmed or repaired. */
    fun isHttpFieldName(name: String): Boolean =
        name.isNotEmpty() &&
            name.all { char ->
                char in 'a'..'z' ||
                    char in 'A'..'Z' ||
                    char in '0'..'9' ||
                    char in HTTP_TOKEN_PUNCTUATION
            }

    /** Printable ASCII + SP (`0x20..0x7E`) only; rejects controls `< 0x20`, DEL `0x7F`, C1 `0x80..0x9F`, and non-ASCII. */
    fun isValidHeaderValue(value: String): Boolean =
        value.all { char -> char.code in 0x20..0x7E }

    /** Framing, routing, and response-only headers that must never be injected into outgoing requests. */
    fun isForbiddenRequestHeader(name: String): Boolean = name.asciiLowercase() in FORBIDDEN_REQUEST_NAMES

    fun isForbidden(name: String): Boolean = name.asciiLowercase() in FORBIDDEN_NAMES

    fun isSensitive(name: String): Boolean {
        val lower = name.asciiLowercase()
        return lower in SENSITIVE_NAMES || SENSITIVE_SUBSTRINGS.any { it in lower }
    }

    /** Strict Tier B public-transport header allowlist. */
    fun isPublicTransportHeader(name: String): Boolean = name.asciiLowercase() in PUBLIC_TRANSPORT_ALLOWLIST

    /**
     * Tier A credential / secret headers restricted strictly to exact signed credential origins.
     * Unified with [isSensitive] plus `Cookie` and `Proxy-Authorization`.
     */
    fun isCredentialHeader(name: String): Boolean {
        val lower = name.asciiLowercase()
        return lower == "cookie" || lower == "proxy-authorization" || isSensitive(name)
    }
}
