package me.manga.kira.source.engine.internal

import me.manga.kira.source.engine.HeaderTrustTier

/**
 * Frozen two-tier signed header trust policy:
 * - **Tier A (Credential)**: exact signed origins (`baseUrl`, `imageBase` HTTPS-only when base is
 *   HTTPS, and explicit exact `trustedHosts`). Receives full headers including credentials.
 * - **Tier B (Public transport)**: Tier A origins plus `trustedDomainSuffixes` (HTTPS:443,
 *   dot-bounded, >= 2 labels), `www.`/apex DNS equivalence, and HTTP->HTTPS (80->443) upgrades.
 *   Receives only non-credential headers with any `Referer` normalized to origin-only
 *   `scheme://host[:port]/`.
 *
 * No live mirror, migration history (`previousHosts`/`previousImageHosts`), `identityHosts`, or
 * response `finalUrl` may enlarge either tier.
 */
internal class SourceHeaderPolicy(
    baseUrl: String,
    imageBase: String,
    trustedHosts: List<String>,
    trustedDomainSuffixes: List<String> = emptyList(),
) {
    private val origins: Set<CredentialOrigin> = buildSet {
        val base = HttpDestination.parse(baseUrl)
        base?.credentialOrigin?.let(::add)
        HttpDestination.parse(imageBase)?.credentialOrigin
            ?.takeIf { it.scheme == "https" || base?.scheme == "http" }
            ?.let(::add)
        // Parse now into a private set, retaining no reference to the caller's mutable list.
        trustedHosts.toList().mapNotNull { HttpDestination.trustedHostOrigin(it) }.forEach(::add)
    }

    private val suffixes: Set<String> = buildSet {
        trustedDomainSuffixes.toList()
            .filter { HttpDestination.isValidDomainSuffix(it) }
            .forEach { add(it.asciiLowercase()) }
    }

    /** Tier A exact-origin authorization (credentials allowed). */
    fun isAuthorized(destination: HttpDestination): Boolean =
        destination.credentialOrigin != null && destination.credentialOrigin in origins

    /** Tier B public-transport authorization (non-credential headers + origin-only Referer). */
    fun isPublicTransportAuthorized(destination: HttpDestination): Boolean {
        val origin = destination.credentialOrigin ?: return false
        if (origin in origins) return true

        val isDns = HttpDestination.isDnsHost(origin.host)
        val wwwAlt = if (isDns) wwwEquivalentHost(origin.host) else null

        for (cred in origins) {
            // Same scheme + port with www./apex DNS equivalence.
            if (wwwAlt != null && origin.scheme == cred.scheme && origin.port == cred.port && cred.host == wwwAlt) {
                return true
            }
            // HTTP:80 -> HTTPS:443 upgrade (exact host or www./apex DNS equivalence). Never downgrades.
            if (origin.scheme == "https" && origin.port == 443 && cred.scheme == "http" && cred.port == 80) {
                if (cred.host == origin.host || (wwwAlt != null && cred.host == wwwAlt)) {
                    return true
                }
            }
        }

        // Dot-bounded HTTPS:443 domain suffixes (DNS hosts only).
        if (origin.scheme == "https" && origin.port == 443 && isDns) {
            if (suffixes.any { suffix -> origin.host == suffix || origin.host.endsWith(".$suffix") }) {
                return true
            }
        }

        return false
    }

    fun trustTierFor(destination: HttpDestination): HeaderTrustTier = when {
        isAuthorized(destination) -> HeaderTrustTier.CREDENTIAL
        isPublicTransportAuthorized(destination) -> HeaderTrustTier.PUBLIC_TRANSPORT
        else -> HeaderTrustTier.NONE
    }

    fun headersFor(destination: HttpDestination, snapshot: Map<String, String>): Map<String, String> =
        when (trustTierFor(destination)) {
            HeaderTrustTier.CREDENTIAL -> filterCredentialHeaders(snapshot)
            HeaderTrustTier.PUBLIC_TRANSPORT -> filterPublicTransportHeaders(snapshot)
            HeaderTrustTier.NONE -> emptyMap()
        }

    companion object {
        fun normalizeRefererToOrigin(referer: String): String? =
            HttpDestination.parse(referer.trim())?.originUrl()

        private fun filterCredentialHeaders(snapshot: Map<String, String>): Map<String, String> {
            if (snapshot.isEmpty()) return emptyMap()
            val filtered = LinkedHashMap<String, String>(snapshot.size)
            for ((name, value) in snapshot) {
                if (!HeaderNamePolicy.isHttpFieldName(name) ||
                    HeaderNamePolicy.isForbiddenRequestHeader(name) ||
                    !HeaderNamePolicy.isValidHeaderValue(value)
                ) {
                    continue
                }
                putCaseInsensitive(filtered, name, value)
            }
            return filtered
        }

        private fun filterPublicTransportHeaders(snapshot: Map<String, String>): Map<String, String> {
            if (snapshot.isEmpty()) return emptyMap()
            val filtered = LinkedHashMap<String, String>(snapshot.size)
            for ((name, value) in snapshot) {
                if (!HeaderNamePolicy.isHttpFieldName(name) ||
                    HeaderNamePolicy.isForbiddenRequestHeader(name) ||
                    !HeaderNamePolicy.isValidHeaderValue(value) ||
                    !HeaderNamePolicy.isPublicTransportHeader(name)
                ) {
                    continue
                }
                if (name.equals("Referer", ignoreCase = true)) {
                    val normalized = normalizeRefererToOrigin(value)
                    if (normalized != null) {
                        putCaseInsensitive(filtered, name, normalized)
                    } else {
                        filtered.keys.removeAll { it.equals(name, ignoreCase = true) }
                    }
                } else {
                    putCaseInsensitive(filtered, name, value)
                }
            }
            return filtered
        }

        private fun putCaseInsensitive(
            target: LinkedHashMap<String, String>,
            name: String,
            value: String,
        ) {
            target.keys.removeAll { it.equals(name, ignoreCase = true) }
            target[name] = value
        }

        private fun wwwEquivalentHost(host: String): String? {
            if (host.startsWith("www.")) {
                val apex = host.removePrefix("www.")
                return apex.takeIf { '.' in it }
            }
            return if ('.' in host) "www.$host" else null
        }
    }
}
