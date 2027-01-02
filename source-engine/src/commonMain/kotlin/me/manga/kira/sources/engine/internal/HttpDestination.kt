package me.manga.kira.source.engine.internal

internal data class CredentialOrigin(val scheme: String, val host: String, val port: Int)

/**
 * A sendable HTTP(S) destination, not a native client's URL canonicalizer. A null [credentialOrigin]
 * means an otherwise usable spelling (such as Unicode or a trailing dot) must stay anonymous.
 * Malformed/ambiguous syntax instead fails [parse], before a request can reach a transport.
 */
internal class HttpDestination private constructor(
    val url: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val credentialOrigin: CredentialOrigin?,
    private val reference: HttpReference,
) {
    val path: String get() = reference.path
    val query: String? get() = reference.query
    val fragment: String? get() = reference.fragment

    fun resolve(location: String): HttpDestination? =
        HttpReference.parse(location)?.resolveAgainst(reference)?.encodedUrl()?.let { parse(it) }

    /** Rewrite scheme + authority to [target]'s origin, preserving exact path, query, and fragment. */
    fun withOriginOf(target: HttpDestination): HttpDestination? =
        HttpReference(
            scheme = target.reference.scheme,
            authority = target.reference.authority,
            path = reference.path,
            query = reference.query,
            fragment = reference.fragment,
        ).encodedUrl().let { parse(it) }

    /** True iff [other] has the exact same credential origin, query, fragment, and differs only by a single trailing '/'. */
    fun differsOnlyByTrailingSlash(other: HttpDestination): Boolean {
        if (credentialOrigin == null || credentialOrigin != other.credentialOrigin) return false
        if (reference.query != other.reference.query || reference.fragment != other.reference.fragment) return false
        val a = reference.path
        val b = other.reference.path
        return (b == "$a/" && !a.endsWith('/')) || (a == "$b/" && !b.endsWith('/'))
    }

    /** Canonical origin-only URL with trailing slash (e.g. `https://example.com/` or `https://example.com:8443/`). */
    fun originUrl(): String? {
        val origin = credentialOrigin ?: return null
        val defaultPort =
            (origin.scheme == "https" && origin.port == 443) ||
                (origin.scheme == "http" && origin.port == 80)
        return if (defaultPort) {
            "${origin.scheme}://${origin.host}/"
        } else {
            "${origin.scheme}://${origin.host}:${origin.port}/"
        }
    }

    /** Encoded identity only: no query/fragment, decoding, or re-encoding of an existing URL. */
    fun lastPathSegment(): String? = reference.path.trimEnd('/').substringAfterLast('/')
        .takeIf { it.isNotEmpty() && it != "." && it != ".." }

    companion object {
        fun parse(url: String): HttpDestination? {
            val reference = HttpReference.parse(url) ?: return null
            val scheme = reference.scheme?.asciiLowercase()?.takeIf { it == "http" || it == "https" } ?: return null
            val authority = reference.authority?.takeIf { it.isNotEmpty() } ?: return null
            if ('@' in authority || '%' in authority) return null

            val host: String
            val portSuffix: String
            val credentialHost: String?
            if (authority.startsWith('[')) {
                val end = authority.indexOf(']')
                if (end < 0 || !isIpv6Literal(authority.substring(1, end))) return null
                host = authority.substring(0, end + 1)
                portSuffix = authority.substring(end + 1)
                credentialHost = host.asciiLowercase()
            } else {
                if ('[' in authority || ']' in authority || authority.count { it == ':' } > 1) return null
                host = authority.substringBefore(':')
                portSuffix = authority.substring(host.length)
                if (!isUsableRegName(host)) return null
                // Numeric aliases are interpreted as IPv4 by some native stacks. Never let an
                // integer/octal/hex/short address fall through to an apparently ordinary DNS name.
                val lastLabel = host.removeSuffix(".").substringAfterLast('.').asciiLowercase()
                val numericLooking = lastLabel.all { it in '0'..'9' } ||
                    (lastLabel.startsWith("0x") && lastLabel.drop(2).all { it.isAsciiHex() })
                if (numericLooking && !isCanonicalIpv4(host)) return null
                credentialHost = host.takeIf { isCredentialDnsName(it) || isCanonicalIpv4(it) }?.asciiLowercase()
            }
            val port = if (portSuffix.isEmpty()) {
                if (scheme == "https") 443 else 80
            } else {
                if (!portSuffix.startsWith(':')) return null
                val digits = portSuffix.substring(1)
                if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
                digits.toIntOrNull()?.takeIf { it in 1..65_535 } ?: return null
            }
            return HttpDestination(url, scheme, host, port, credentialHost?.let { CredentialOrigin(scheme, it, port) }, reference)
        }

        /** Page extraction may keep its existing relative-base rules, but not repair an unsafe URI. */
        fun isSafeImageReference(value: String): Boolean {
            val reference = HttpReference.parse(value) ?: return false
            return when {
                reference.scheme != null -> parse(value) != null
                reference.authority != null -> parse("https:$value") != null
                else -> true
            }
        }

        /**
         * HTML page-image compatibility only: encode ASCII path spaces, not other URL components.
         * This is not validation; callers must still apply [isSafeImageReference] and [parse].
         */
        fun encodeExtractedImagePathSpaces(value: String): String {
            if (' ' !in value || value.first().isWhitespace() || value.last().isWhitespace()) return value
            val suffixStart = value.indexOfAny(charArrayOf('?', '#')).takeIf { it >= 0 } ?: value.length
            val authorityStart = when {
                value.startsWith("https://", ignoreCase = true) -> "https://".length
                value.startsWith("http://", ignoreCase = true) -> "http://".length
                value.startsWith("//") -> 2
                else -> {
                    // Do not reinterpret or repair a malformed/unsupported scheme as a relative path.
                    if (':' in value.substring(0, suffixStart).substringBefore('/')) return value
                    0
                }
            }
            val pathStart = if (authorityStart == 0) {
                0
            } else {
                value.indexOf('/', startIndex = authorityStart).takeIf { it in authorityStart until suffixStart }
                    ?: return value
            }
            return value.substring(0, pathStart) +
                value.substring(pathStart, suffixStart).replace(" ", "%20") + value.substring(suffixStart)
        }

        /** Extra trust entries are *bare* hosts, not endpoints or arbitrary-port authorities. */
        fun trustedHostOrigin(host: String): CredentialOrigin? {
            if (host.any { it in ":/?#" }) return null
            return parse("https://$host")?.credentialOrigin
        }

        /**
         * Bare ASCII DNS suffix with at least 2 labels (e.g. `mangalik.net`). Rejects wildcards,
         * schemes, ports, paths, trailing/leading dots, non-ASCII labels, single-label TLDs, IP
         * literals, multi-label public suffixes (e.g. `co.uk`, `com.au`), and shared multi-tenant
         * cloud/hosting/CDN domains (e.g. `github.io`, `pages.dev`, `cloudfront.net`).
         */
        fun isValidDomainSuffix(suffix: String): Boolean {
            if (suffix.isEmpty() || suffix.any { it in ":/?#@\\%*" || it.isWhitespace() || it.code <= 0x20 || it.code >= 0x7F }) {
                return false
            }
            if (!isCredentialDnsName(suffix) || isCanonicalIpv4(suffix)) return false
            val lower = suffix.asciiLowercase()
            val labels = lower.split('.')
            if (labels.size < 2) return false
            val lastLabel = labels.last()
            val numericTld = lastLabel.all { it in '0'..'9' } ||
                (lastLabel.startsWith("0x") && lastLabel.length > 2 && lastLabel.drop(2).all { it.isAsciiHex() })
            if (numericTld) return false
            if (lower in DISALLOWED_DOMAIN_SUFFIXES) return false
            return true
        }

        /**
         * True iff [host] is forbidden for untrusted external configs: IPv4/IPv6 literals,
         * `localhost`, `*.localhost`, `.local`, `.internal`, `.arpa`, single-label hosts, or
         * non-ASCII / non-canonical DNS names.
         */
        fun isDisallowedUntrustedHost(host: String): Boolean {
            if (host.isBlank()) return true
            if (host.startsWith('[') || isCanonicalIpv4(host)) return true
            if (!isDnsHost(host)) return true
            val lower = host.asciiLowercase()
            val labels = lower.split('.')
            if (labels.size < 2) return true
            if (lower == "localhost" || lower.endsWith(".localhost")) return true
            val tld = labels.last()
            if (tld in RESERVED_UNTRUSTED_TLDS) return true
            return false
        }

        /**
         * Best-effort registrable domain (eTLD+1) for an ASCII DNS host, aware of multi-label
         * public suffixes and multi-tenant hosting domains in [DISALLOWED_DOMAIN_SUFFIXES].
         */
        fun registrableDomain(host: String): String? {
            if (!isDnsHost(host)) return null
            val lower = host.asciiLowercase()
            val labels = lower.split('.')
            if (labels.size < 2) return null
            if (labels.size >= 3) {
                val lastThree = "${labels[labels.size - 3]}.${labels[labels.size - 2]}.${labels[labels.size - 1]}"
                if (lastThree in DISALLOWED_DOMAIN_SUFFIXES) {
                    return if (labels.size >= 4) {
                        "${labels[labels.size - 4]}.$lastThree"
                    } else {
                        null
                    }
                }
            }
            val lastTwo = "${labels[labels.size - 2]}.${labels[labels.size - 1]}"
            if (lastTwo in DISALLOWED_DOMAIN_SUFFIXES) {
                return if (labels.size >= 3) {
                    "${labels[labels.size - 3]}.$lastTwo"
                } else {
                    null
                }
            }
            return lastTwo
        }

        private val RESERVED_UNTRUSTED_TLDS = setOf(
            "localhost",
            "local",
            "internal",
            "arpa",
            "localdomain",
            "intranet",
            "lan",
            "corp",
            "private",
        )

        private val DISALLOWED_DOMAIN_SUFFIXES = setOf(
            // Common multi-label public suffixes (ccSLDs)
            "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "net.uk", "ltd.uk", "plc.uk",
            "com.au", "org.au", "net.au", "edu.au", "gov.au",
            "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp",
            "com.br", "org.br", "net.br", "gov.br",
            "co.nz", "org.nz", "net.nz",
            "co.za", "org.za", "net.za",
            "com.mx", "org.mx",
            "com.cn", "org.cn", "net.cn", "gov.cn",
            "com.tr", "org.tr", "net.tr",
            "com.sa", "org.sa", "net.sa",
            "com.eg", "org.eg", "net.eg",
            "co.in", "org.in", "net.in",
            "com.sg", "com.hk", "com.tw", "co.kr",
            "com.ar", "com.co", "com.pe", "com.my", "com.ph", "com.vn",
            "co.id", "co.th", "co.il", "com.ua", "com.pl",
            "com.ng", "com.pk", "com.bd",
            "com.kw", "com.qa", "com.bh", "com.om", "com.jo", "com.lb", "co.ke",
            "eu.org",
            // Shared multi-tenant cloud / hosting / CDN domains
            "github.io",
            "githubusercontent.com",
            "pages.dev",
            "workers.dev",
            "r2.dev",
            "cloudfront.net",
            "amazonaws.com",
            "s3.amazonaws.com",
            "b-cdn.net",
            "netlify.app",
            "vercel.app",
            "herokuapp.com",
            "appspot.com",
            "azurewebsites.net",
            "web.app",
            "firebaseapp.com",
            "fly.dev",
            "onrender.com",
            "glitch.me",
            "blogspot.com",
            "wordpress.com",
            "tumblr.com",
            "wasabisys.com",
            "backblazeb2.com",
            "digitaloceanspaces.com",
            "storage.googleapis.com",
            "blob.core.windows.net",
            "fastly.net",
            "akamaized.net",
            "jsdelivr.net",
            "unpkg.com",
            "ngrok.io",
            "ngrok-free.app",
            "trycloudflare.com",
            "repl.co",
            "replit.dev",
            "railway.app",
            "surge.sh",
            "gitlab.io",
            "bitbucket.io",
            "deno.dev",
            "supabase.co",
            "supabase.in",
        )

        /** True iff [host] is a canonical ASCII DNS hostname (not an IPv4 or bracketed IPv6 literal). */
        fun isDnsHost(host: String): Boolean =
            !host.startsWith('[') && !isCanonicalIpv4(host) && isCredentialDnsName(host)

        /** True iff [url] is a clean HTTPS origin (no path beyond optional trailing '/', no query/fragment). */
        fun isValidSignedHttpsOrigin(url: String): Boolean {
            if ('#' in url) return false
            val dest = parse(url) ?: return false
            return dest.scheme == "https" &&
                dest.credentialOrigin != null &&
                dest.query == null &&
                dest.fragment == null &&
                (dest.path.isEmpty() || dest.path == "/")
        }
    }
}

private fun isUsableRegName(host: String): Boolean {
    if (host.isEmpty()) return false
    if (host.any { it.code < 0xa0 && !it.isAsciiLetter() && it !in '0'..'9' && it !in "-._~!$&'()*+,;=" }) return false
    val labels = host.removeSuffix(".").split('.')
    if (labels.any { it.isEmpty() }) return false
    if (host.all { it.code < 0x80 } && (host.removeSuffix(".").length > 253 || labels.any { it.length > 63 })) return false
    return true
}

private fun isCredentialDnsName(host: String): Boolean =
    host.length in 1..253 && !host.endsWith('.') && host.split('.').all { label ->
        label.length in 1..63 && label.first().isAsciiLetterOrDigit() && label.last().isAsciiLetterOrDigit() &&
            label.all { it.isAsciiLetterOrDigit() || it == '-' }
    }

private fun Char.isAsciiLetterOrDigit(): Boolean = isAsciiLetter() || this in '0'..'9'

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
