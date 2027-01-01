package me.manga.kira.source.engine

import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.engine.internal.HeaderNamePolicy
import me.manga.kira.source.engine.internal.HttpDestination
import me.manga.kira.source.engine.internal.SourceHeaderPolicy

/**
 * Trust tier assigned to a destination URL by [HostTrustPolicy].
 */
public enum class HeaderTrustTier {
    /** Destination is untrusted; no source headers may be sent. */
    NONE,

    /**
     * Destination is authorized for Tier B public transport headers only (`User-Agent`, origin-only
     * `Referer`, `Accept`, etc.). All Tier A credential headers are stripped.
     */
    PUBLIC_TRANSPORT,

    /**
     * Destination matches an exact signed credential origin (`baseUrl`, HTTPS `imageBase`, or exact
     * `trustedHosts`); full source headers may be sent.
     */
    CREDENTIAL,
}

/**
 * Public, reusable two-tier header trust policy backed by the engine's exact destination confinement
 * rules. Intended for direct reuse by mobile image loaders (`kira-app`) and backend validators/proxies
 * (`Kira-backend`) so every layer enforces identical Tier A / Tier B boundaries.
 */
public class HostTrustPolicy public constructor(
    baseUrl: String,
    imageBase: String = "",
    trustedHosts: List<String> = emptyList(),
    trustedDomainSuffixes: List<String> = emptyList(),
) {
    private val delegate: SourceHeaderPolicy = SourceHeaderPolicy(
        baseUrl = baseUrl,
        imageBase = imageBase,
        trustedHosts = trustedHosts,
        trustedDomainSuffixes = trustedDomainSuffixes,
    )

    public constructor(config: SourceConfig) : this(
        baseUrl = config.baseUrl,
        imageBase = config.imageBase,
        trustedHosts = config.trustedHosts,
        trustedDomainSuffixes = config.trustedDomainSuffixes,
    )

    public fun trustTierFor(url: String): HeaderTrustTier {
        val destination = HttpDestination.parse(url) ?: return HeaderTrustTier.NONE
        return delegate.trustTierFor(destination)
    }

    public fun isCredentialAuthorized(url: String): Boolean =
        trustTierFor(url) == HeaderTrustTier.CREDENTIAL

    public fun isPublicTransportAuthorized(url: String): Boolean =
        trustTierFor(url) != HeaderTrustTier.NONE

    public fun headersFor(url: String, headers: Map<String, String>): Map<String, String> {
        val destination = HttpDestination.parse(url) ?: return emptyMap()
        return delegate.headersFor(destination, headers)
    }

    public companion object {
        public fun fromConfig(config: SourceConfig): HostTrustPolicy = HostTrustPolicy(config)

        public fun isCredentialHeader(name: String): Boolean =
            HeaderNamePolicy.isCredentialHeader(name)

        public fun normalizeRefererToOrigin(referer: String): String? =
            SourceHeaderPolicy.normalizeRefererToOrigin(referer)

        public fun isValidDomainSuffix(suffix: String): Boolean =
            HttpDestination.isValidDomainSuffix(suffix)
    }
}
