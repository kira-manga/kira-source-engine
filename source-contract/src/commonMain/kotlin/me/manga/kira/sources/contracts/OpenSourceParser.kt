package me.manga.kira.source.contracts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.manga.kira.source.contracts.model.OpenRepositoryMeta
import me.manga.kira.source.contracts.model.OpenSourceArtifact
import me.manga.kira.source.contracts.model.OpenSourceEntry
import me.manga.kira.source.contracts.model.OpenSourcePackage
import me.manga.kira.source.contracts.model.OpenSourceRepositoryManifest
import me.manga.kira.source.contracts.model.SourceAuthorMeta
import me.manga.kira.source.contracts.model.SourceConfig
import me.manga.kira.source.contracts.model.SourceConfigDocument

/**
 * Strict, bounded parser for open external `kira-source-engine` JSON artifacts.
 *
 * Enforces strict JSON (`isLenient = false`), raw UTF-8 byte caps, and iterative nesting depth
 * guards (`<= 32`) before decoding. Auto-detects:
 * 1. `kind == "kira-source-repo"` -> [OpenSourceArtifact.Repository]
 * 2. `kind == "kira-source"` -> [OpenSourceArtifact.SingleSource]
 * 3. `SourceConfigDocument` (`schemaVersion` / `sources`) -> [OpenSourceArtifact.Document]
 * 4. Bare [SourceConfig] (`api`) -> [OpenSourceArtifact.BareConfig]
 */
public object OpenSourceParser {
    public const val MAX_SINGLE_SOURCE_BYTES: Int = 256 * 1024
    public const val MAX_REPOSITORY_BYTES: Int = 1024 * 1024
    public const val MAX_JSON_DEPTH: Int = 32
    public const val MAX_SOURCES_PER_REPO: Int = 64

    private const val MAX_NAME_LENGTH = 80
    private const val MAX_DESCRIPTION_LENGTH = 500
    private const val MAX_LICENSE_LENGTH = 64
    private const val MAX_VERSION_LENGTH = 32
    private const val MAX_TAGS = 16
    private const val MAX_TAG_LENGTH = 32
    private const val MAX_URL_LENGTH = 2048

    private val REPO_ID_REGEX = Regex("[a-z0-9][a-z0-9._-]{2,63}")
    private val ENTRY_ID_REGEX = Regex("[a-z0-9][a-z0-9_-]{1,63}")
    private val SEMVER_REGEX = Regex("[0-9]+\\.[0-9]+\\.[0-9]+([+-][A-Za-z0-9._-]+)?")
    private val SHA256_HEX_REGEX = Regex("[0-9a-f]{64}")

    private val strictJson = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    public fun parse(
        raw: String,
        maxBytes: Int = MAX_REPOSITORY_BYTES,
        maxDepth: Int = MAX_JSON_DEPTH,
    ): SourceEngineResult<OpenSourceArtifact> {
        if (!JsonSafetyGuard.isSafeJsonInput(raw, maxBytes, maxDepth)) {
            return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        }
        val rawByteCount = raw.encodeToByteArray().size
        return try {
            val element = strictJson.parseToJsonElement(raw)
            val root = element as? JsonObject
                ?: return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)

            if ("kind" in root) {
                val kindPrimitive = root["kind"] as? JsonPrimitive
                val kind = if (kindPrimitive != null && kindPrimitive.isString) kindPrimitive.content else null
                when (kind) {
                    OpenSourceRepositoryManifest.KIND -> {
                        val manifest = strictJson.decodeFromJsonElement(OpenSourceRepositoryManifest.serializer(), root)
                        if (!isValidRepositoryManifest(manifest)) {
                            SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                        } else {
                            SourceEngineResult.Success(OpenSourceArtifact.Repository(manifest))
                        }
                    }
                    OpenSourcePackage.KIND -> {
                        if (rawByteCount > minOf(maxBytes, MAX_SINGLE_SOURCE_BYTES)) {
                            return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                        }
                        val pkg = strictJson.decodeFromJsonElement(OpenSourcePackage.serializer(), root)
                        if (!isValidSourcePackage(pkg)) {
                            SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                        } else {
                            SourceEngineResult.Success(OpenSourceArtifact.SingleSource(pkg))
                        }
                    }
                    else -> SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                }
            } else if ("sources" in root || "schemaVersion" in root) {
                val doc = strictJson.decodeFromJsonElement(SourceConfigDocument.serializer(), root)
                if (doc.schemaVersion != 1 || doc.sources.size > MAX_SOURCES_PER_REPO) {
                    SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                } else {
                    SourceEngineResult.Success(OpenSourceArtifact.Document(doc))
                }
            } else if ("api" in root) {
                if (rawByteCount > minOf(maxBytes, MAX_SINGLE_SOURCE_BYTES)) {
                    return SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                }
                val config = strictJson.decodeFromJsonElement(SourceConfig.serializer(), root)
                SourceEngineResult.Success(OpenSourceArtifact.BareConfig(config))
            } else {
                SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
            }
        } catch (_: Exception) {
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
        }
    }

    public fun parseRepository(
        raw: String,
        maxBytes: Int = MAX_REPOSITORY_BYTES,
        maxDepth: Int = MAX_JSON_DEPTH,
    ): SourceEngineResult<OpenSourceRepositoryManifest> =
        when (val result = parse(raw, maxBytes = maxBytes, maxDepth = maxDepth)) {
            is SourceEngineResult.Success -> {
                val artifact = result.value
                if (artifact is OpenSourceArtifact.Repository) {
                    SourceEngineResult.Success(artifact.manifest)
                } else {
                    SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                }
            }
            is SourceEngineResult.Failure -> result
        }

    public fun parsePackage(
        raw: String,
        maxBytes: Int = MAX_SINGLE_SOURCE_BYTES,
        maxDepth: Int = MAX_JSON_DEPTH,
    ): SourceEngineResult<OpenSourcePackage> =
        when (val result = parse(raw, maxBytes = maxBytes, maxDepth = maxDepth)) {
            is SourceEngineResult.Success -> {
                val artifact = result.value
                if (artifact is OpenSourceArtifact.SingleSource) {
                    SourceEngineResult.Success(artifact.pkg)
                } else {
                    SourceEngineResult.Failure(SourceEngineError.InvalidResponse)
                }
            }
            is SourceEngineResult.Failure -> result
        }

    private fun isValidRepositoryManifest(manifest: OpenSourceRepositoryManifest): Boolean {
        if (manifest.formatVersion != OpenSourceRepositoryManifest.SUPPORTED_FORMAT_VERSION) return false
        if (manifest.kind != OpenSourceRepositoryManifest.KIND) return false
        if (manifest.sources.size > MAX_SOURCES_PER_REPO) return false
        if (!isValidRepoMeta(manifest.repo)) return false
        val seenIds = HashSet<String>(manifest.sources.size)
        for (entry in manifest.sources) {
            if (!isValidEntry(entry)) return false
            if (!seenIds.add(entry.id)) return false
        }
        return true
    }

    private fun isValidSourcePackage(pkg: OpenSourcePackage): Boolean {
        if (pkg.formatVersion != OpenSourcePackage.SUPPORTED_FORMAT_VERSION) return false
        if (pkg.kind != OpenSourcePackage.KIND) return false
        return isValidEntry(pkg.source)
    }

    private fun isValidRepoMeta(meta: OpenRepositoryMeta): Boolean {
        if (!meta.id.matches(REPO_ID_REGEX) || ".." in meta.id) return false
        if (meta.name.isBlank() || meta.name.length > MAX_NAME_LENGTH) return false
        if (meta.description.length > MAX_DESCRIPTION_LENGTH) return false
        if (meta.homepageUrl.isNotEmpty() && !isValidHttpsUrl(meta.homepageUrl)) return false
        if (!isValidAuthor(meta.maintainer)) return false
        if (meta.license.length > MAX_LICENSE_LENGTH) return false
        if (meta.revision < 0L) return false
        if (meta.minEngineVersion != null && !isValidVersionString(meta.minEngineVersion)) return false
        return true
    }

    private fun isValidAuthor(author: SourceAuthorMeta): Boolean {
        if (author.name.isBlank() || author.name.length > MAX_NAME_LENGTH) return false
        if (author.url.isNotEmpty() && !isValidHttpsUrl(author.url)) return false
        return true
    }

    private fun isValidEntry(entry: OpenSourceEntry): Boolean {
        if (!entry.id.matches(ENTRY_ID_REGEX)) return false
        if (!isValidVersionString(entry.version)) return false
        if (!isValidAuthor(entry.author)) return false
        if (entry.tags.size > MAX_TAGS || entry.tags.any { it.isBlank() || it.length > MAX_TAG_LENGTH }) return false
        if (entry.minEngineVersion != null && !isValidVersionString(entry.minEngineVersion)) return false
        if (entry.changelog.length > MAX_DESCRIPTION_LENGTH) return false

        val hasConfig = entry.config != null
        val hasConfigUrl = entry.configUrl != null
        if (hasConfig == hasConfigUrl) return false

        if (hasConfigUrl) {
            val url = entry.configUrl!!
            if (!isValidConfigUrl(url)) return false
            val sha = entry.sha256 ?: return false
            if (!sha.matches(SHA256_HEX_REGEX)) return false
        } else {
            val sha = entry.sha256
            if (sha != null && !sha.matches(SHA256_HEX_REGEX)) return false
        }
        return true
    }

    private fun isValidVersionString(version: String): Boolean =
        version.length <= MAX_VERSION_LENGTH && version.matches(SEMVER_REGEX)

    private fun isValidHttpsUrl(url: String): Boolean =
        url.length <= MAX_URL_LENGTH &&
            url.startsWith("https://", ignoreCase = true) &&
            isValidSourceBaseUrl(url)

    private fun isValidConfigUrl(url: String): Boolean {
        if (url.isBlank() || url.length > MAX_URL_LENGTH) return false
        if (url.any { it.isWhitespace() || it.code <= 0x20 || it.code in 0x7F..0x9F || it in "\\\"<>^`{|}" }) {
            return false
        }
        if ('#' in url) return false
        val schemeSep = url.indexOf("://")
        return if (schemeSep >= 0) {
            url.startsWith("https://", ignoreCase = true) && sourceBaseUrlHost(url) != null
        } else {
            !url.startsWith("//") && ':' !in url.substringBefore('/').substringBefore('?')
        }
    }
}
