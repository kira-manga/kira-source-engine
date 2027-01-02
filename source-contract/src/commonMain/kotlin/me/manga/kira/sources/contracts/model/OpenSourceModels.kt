package me.manga.kira.source.contracts.model

import kotlinx.serialization.Serializable

/** Author or maintainer attribution for an open external source or repository. */
@Serializable
public data class SourceAuthorMeta(
    public val name: String,
    public val url: String = "",
)

/** Metadata describing a community/open external `kira-source-engine` JSON repository. */
@Serializable
public data class OpenRepositoryMeta(
    public val id: String,
    public val name: String,
    public val description: String = "",
    public val homepageUrl: String = "",
    public val maintainer: SourceAuthorMeta,
    public val license: String = "",
    public val revision: Long = 1L,
    public val updatedAt: String? = null,
    public val minEngineVersion: String? = null,
)

/**
 * One source entry inside an [OpenSourceRepositoryManifest] or [OpenSourcePackage].
 *
 * Exactly one of [config] (inline) or [configUrl] (linked, paired with a lowercase 64-hex [sha256])
 * must be provided.
 */
@Serializable
public data class OpenSourceEntry(
    public val id: String,
    public val version: String,
    public val author: SourceAuthorMeta,
    public val nsfw: Boolean = false,
    public val tags: List<String> = emptyList(),
    public val minEngineVersion: String? = null,
    public val changelog: String = "",
    public val config: SourceConfig? = null,
    public val configUrl: String? = null,
    public val sha256: String? = null,
)

/** Multi-source open repository manifest (`kind = "kira-source-repo"`, `formatVersion = 1`). */
@Serializable
public data class OpenSourceRepositoryManifest(
    public val formatVersion: Int = SUPPORTED_FORMAT_VERSION,
    public val kind: String = KIND,
    public val repo: OpenRepositoryMeta,
    public val sources: List<OpenSourceEntry> = emptyList(),
) {
    public companion object {
        public const val SUPPORTED_FORMAT_VERSION: Int = 1
        public const val KIND: String = "kira-source-repo"
    }
}

/** Single-source open package (`kind = "kira-source"`, `formatVersion = 1`). */
@Serializable
public data class OpenSourcePackage(
    public val formatVersion: Int = SUPPORTED_FORMAT_VERSION,
    public val kind: String = KIND,
    public val source: OpenSourceEntry,
) {
    public companion object {
        public const val SUPPORTED_FORMAT_VERSION: Int = 1
        public const val KIND: String = "kira-source"
    }
}

/**
 * Typed result of auto-detecting an open external JSON artifact via
 * [me.manga.kira.source.contracts.OpenSourceParser].
 */
public sealed interface OpenSourceArtifact {
    public data class Repository(public val manifest: OpenSourceRepositoryManifest) : OpenSourceArtifact

    public data class SingleSource(public val pkg: OpenSourcePackage) : OpenSourceArtifact

    public data class Document(public val document: SourceConfigDocument) : OpenSourceArtifact

    public data class BareConfig(public val config: SourceConfig) : OpenSourceArtifact
}
