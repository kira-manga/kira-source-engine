package me.manga.kira.source.contracts

/**
 * Deterministic namespace helper isolating untrusted external source identities (`ext:<repoId>:<rawApi>`)
 * from first-party signed catalogs and sibling external repositories.
 */
public object OpenSourceNamespace {
    public const val EXTERNAL_PREFIX: String = "ext:"

    private val REPO_ID_REGEX = Regex("[a-z0-9][a-z0-9._-]{1,63}")
    private val RAW_API_REGEX = Regex("[A-Za-z0-9._-]{1,64}")

    public fun isValidRepoId(repoId: String): Boolean =
        repoId.matches(REPO_ID_REGEX) && ".." !in repoId

    public fun isValidRawApi(rawApi: String): Boolean =
        rawApi.matches(RAW_API_REGEX) &&
            rawApi != "." &&
            rawApi != ".." &&
            !rawApi.startsWith(EXTERNAL_PREFIX, ignoreCase = true)

    public fun isExternalApi(api: String): Boolean =
        api.startsWith(EXTERNAL_PREFIX, ignoreCase = true)

    public fun namespacedApi(repoId: String, rawApi: String): String {
        require(isValidRepoId(repoId)) { "Invalid external repoId" }
        require(isValidRawApi(rawApi)) { "Invalid external rawApi" }
        return "$EXTERNAL_PREFIX$repoId:$rawApi"
    }

    public fun namespacedApiOrNull(repoId: String, rawApi: String): String? =
        if (isValidRepoId(repoId) && isValidRawApi(rawApi)) {
            "$EXTERNAL_PREFIX$repoId:$rawApi"
        } else {
            null
        }

    public fun repoIdOf(api: String): String? {
        if (!api.startsWith(EXTERNAL_PREFIX)) return null
        val rest = api.substring(EXTERNAL_PREFIX.length)
        val sep = rest.indexOf(':')
        if (sep <= 0 || sep == rest.lastIndex) return null
        val repoId = rest.substring(0, sep)
        val rawApi = rest.substring(sep + 1)
        return if (isValidRepoId(repoId) && isValidRawApi(rawApi)) repoId else null
    }

    public fun rawApiOf(api: String): String? {
        if (!api.startsWith(EXTERNAL_PREFIX)) return null
        val rest = api.substring(EXTERNAL_PREFIX.length)
        val sep = rest.indexOf(':')
        if (sep <= 0 || sep == rest.lastIndex) return null
        val repoId = rest.substring(0, sep)
        val rawApi = rest.substring(sep + 1)
        return if (isValidRepoId(repoId) && isValidRawApi(rawApi)) rawApi else null
    }
}
