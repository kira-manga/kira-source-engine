package me.manga.kira.source.engine

/**
 * Trust posture applied by [DefaultSourceConfigValidator].
 */
public enum class SourceTrustProfile {
    /** Signed first-party catalog (default for backward compatibility). */
    TRUSTED_OFFICIAL,

    /** Untrusted external/community JSON source or repository requiring strict hardening. */
    UNTRUSTED_EXTERNAL,
}
