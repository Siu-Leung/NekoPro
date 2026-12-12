package io.nekohasekai.sagernet.ui

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: String = "",
) : Comparable<SemVer> {

    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (preRelease == other.preRelease) return 0
        if (preRelease.isEmpty()) return 1
        if (other.preRelease.isEmpty()) return -1
        return comparePreRelease(preRelease, other.preRelease)
    }

    companion object {
        private val SEMVER_REGEX = Regex("""(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?""")

        fun parseOrNull(raw: String?): SemVer? {
            if (raw.isNullOrBlank()) return null
            val match = SEMVER_REGEX.find(raw.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            return SemVer(major, minor, patch, match.groupValues[4])
        }

        private fun comparePreRelease(a: String, b: String): Int {
            val partsA = a.split('.')
            val partsB = b.split('.')
            val count = minOf(partsA.size, partsB.size)
            for (i in 0 until count) {
                val pa = partsA[i]
                val pb = partsB[i]
                if (pa == pb) continue
                val na = pa.toIntOrNull()
                val nb = pb.toIntOrNull()
                return when {
                    na != null && nb != null -> na.compareTo(nb)
                    na != null -> -1
                    nb != null -> 1
                    else -> pa.compareTo(pb)
                }
            }
            return partsA.size.compareTo(partsB.size)
        }
    }
}

data class AppReleaseInfo(
    val tagName: String,
    val displayName: String,
    val releaseUrl: String,
    val version: SemVer,
)

object AppUpdatePolicy {
    const val REPOSITORY_OWNER = "Siu-Leung"
    const val REPOSITORY_NAME = "NekoPro"
    const val RELEASES_PAGE_URL = "https://github.com/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases"
    const val LATEST_RELEASE_WEB_URL = "https://github.com/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases/latest"
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases/latest"

    private const val GITHUB_HOST = "github.com"
    private const val ALLOWED_RELEASE_PATH_PREFIX = "/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases/"
    private val ALLOWED_ASSET_HOST_SUFFIXES = listOf(".github.com", ".githubusercontent.com")
    private val ENCODED_TRAVERSAL_REGEX = Regex("""%(?:2[eEfF]|5[cC])""")
    private val SAFE_REPO_SLUG_REGEX = Regex("""^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$""")
    private val SAFE_TAG_SEGMENT_REGEX = Regex("""^[A-Za-z0-9._+-]{1,128}$""")
    private val SHA256_HEX_REGEX = Regex("""^[0-9a-fA-F]{64}$""")

    /**
     * Checks whether [rawPath] contains literal or percent-encoded path traversal segments.
     */
    private fun containsPathTraversal(rawPath: String): Boolean {
        if (rawPath.contains('\\') || ENCODED_TRAVERSAL_REGEX.containsMatchIn(rawPath)) {
            return true
        }
        return rawPath.split('/').any { segment -> segment == ".." || segment == "." }
    }

    /**
     * Validates that [url] strictly points to an official NekoPro GitHub release page
     * over HTTPS with no userinfo, custom port, or path traversal bypasses.
     */
    fun isAllowedReleaseUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        if (url.trim() != url || url.any { it.isWhitespace() || it.isISOControl() }) {
            return false
        }
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme != "https" || uri.host != GITHUB_HOST || uri.port != -1 || uri.rawUserInfo != null) {
            return false
        }
        val rawPath = uri.rawPath ?: return false
        if (containsPathTraversal(rawPath)) return false
        val normalizedPath = uri.normalize().rawPath ?: return false
        return normalizedPath.startsWith(ALLOWED_RELEASE_PATH_PREFIX)
    }

    /**
     * Validates that a GitHub release asset `browser_download_url` uses HTTPS on a trusted
     * GitHub download host without embedded credentials or path traversal segments.
     */
    fun isAllowedAssetDownloadUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        if (url.trim() != url || url.any { it.isWhitespace() || it.isISOControl() }) {
            return false
        }
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme != "https" || uri.rawUserInfo != null) return false
        val host = uri.host?.lowercase() ?: return false
        val isTrustedHost = host == GITHUB_HOST || ALLOWED_ASSET_HOST_SUFFIXES.any { host.endsWith(it) }
        if (!isTrustedHost) return false
        val rawPath = uri.rawPath ?: return false
        return rawPath.startsWith("/") && !containsPathTraversal(rawPath)
    }

    /**
     * Returns `true` when an error message from `api.github.com` indicates unauthenticated
     * HTTP 403/429 API rate limiting where `github.com/<owner>/<repo>/releases/latest` 302
     * redirect resolution can safely recover without consuming REST API quota.
     */
    fun isGitHubApiRateLimitedError(error: Throwable?): Boolean {
        val msg = error?.message.orEmpty()
        return msg.contains("rate limit", ignoreCase = true) ||
            msg.contains("HTTP 403", ignoreCase = true) ||
            msg.contains("HTTP 429", ignoreCase = true)
    }

    /**
     * Extracts a verified release tag for `owner/repo` from a redirected
     * `https://github.com/<owner>/<repo>/releases/tag/<tag>` URL (or fallback HTML `<meta>` / link).
     */
    fun extractReleaseTagForRepo(
        repo: String,
        finalUrl: String?,
        htmlSnippet: String? = null,
    ): String? {
        if (!SAFE_REPO_SLUG_REGEX.matches(repo)) return null
        val prefix = "/$repo/releases/tag/"
        val trimmedUrl = finalUrl?.trim().orEmpty()
        if (trimmedUrl.isNotEmpty()) {
            val uri = runCatching { URI(trimmedUrl) }.getOrNull()
            if (uri != null && uri.scheme == "https" && uri.host == GITHUB_HOST &&
                uri.port == -1 && uri.rawUserInfo == null
            ) {
                val rawPath = uri.rawPath.orEmpty()
                if (!containsPathTraversal(rawPath) && rawPath.startsWith(prefix)) {
                    val rawTag = rawPath.removePrefix(prefix).substringBefore('/').trim()
                    val decoded = runCatching { URLDecoder.decode(rawTag, "UTF-8") }.getOrNull().orEmpty()
                    if (SAFE_TAG_SEGMENT_REGEX.matches(decoded) && decoded != "." && decoded != "..") {
                        return decoded
                    }
                }
            }
        }
        val html = htmlSnippet?.take(131072).orEmpty()
        if (html.isNotEmpty()) {
            val escapedRepo = Regex.escape(repo)
            val tagMatch = Regex("""/$escapedRepo/releases/tag/([A-Za-z0-9._+-]{1,128})""").find(html)
            val candidate = tagMatch?.groupValues?.getOrNull(1).orEmpty()
            if (SAFE_TAG_SEGMENT_REGEX.matches(candidate) && candidate != "." && candidate != "..") {
                return candidate
            }
        }
        return null
    }

    /**
     * Builds a validated direct release asset download URL on `github.com` for rate-limit fallback.
     */
    fun buildDirectReleaseAssetDownloadUrl(repo: String, tagName: String, fileName: String): String {
        require(SAFE_REPO_SLUG_REGEX.matches(repo)) { "Invalid GitHub repository slug: $repo" }
        require(SAFE_TAG_SEGMENT_REGEX.matches(tagName) && tagName != "." && tagName != "..") {
            "Invalid GitHub release tag: $tagName"
        }
        val encodedTag = URLEncoder.encode(tagName, "UTF-8").replace("+", "%20")
        val encodedFile = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        val url = "https://github.com/$repo/releases/download/$encodedTag/$encodedFile"
        require(isAllowedAssetDownloadUrl(url)) { "Constructed asset download URL failed validation" }
        return url
    }

    /**
     * Parses a `.sha256sum` sidecar file (`<64-hex>  <filename>` or bare `<64-hex>`) and returns
     * the lowercase 64-character SHA-256 hex digest matching [expectedFileName].
     */
    fun parseSha256Sidecar(content: String?, expectedFileName: String): String? {
        if (content.isNullOrBlank()) return null
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(Regex("""\s+"""), limit = 2)
            val hash = parts[0].trim()
            if (!SHA256_HEX_REGEX.matches(hash)) continue
            if (parts.size == 1) return hash.lowercase()
            val target = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (target == expectedFileName) {
                return hash.lowercase()
            }
        }
        return null
    }

    /**
     * Fallback release parser when `api.github.com` returns 403/429 rate-limit errors: resolves
     * `https://github.com/Siu-Leung/NekoPro/releases/latest` -> `/releases/tag/<tag>`.
     */
    fun parseLatestReleaseFromWebRedirect(finalUrl: String?, htmlSnippet: String? = null): AppReleaseInfo {
        val repo = "$REPOSITORY_OWNER/$REPOSITORY_NAME"
        val tagName = extractReleaseTagForRepo(repo, finalUrl, htmlSnippet)
            ?: error("Unable to resolve latest release tag from GitHub redirect")
        val version = SemVer.parseOrNull(tagName)
            ?: error("Unable to parse release version: $tagName")
        val encodedTag = URLEncoder.encode(tagName, "UTF-8").replace("+", "%20")
        val candidateUrl = "https://github.com/$repo/releases/tag/$encodedTag"
        val safeUrl = if (isAllowedReleaseUrl(candidateUrl)) candidateUrl else RELEASES_PAGE_URL
        return AppReleaseInfo(
            tagName = tagName,
            displayName = "Neko Pro $tagName",
            releaseUrl = safeUrl,
            version = version,
        )
    }

    fun parseLatestRelease(jsonText: String): AppReleaseInfo {
        val parsed = JsonParser.parseString(jsonText)
        if (!parsed.isJsonObject) {
            error("Invalid release response")
        }
        val root = parsed.asJsonObject
        val tagName = root.stringOrEmpty("tag_name")
        val name = root.stringOrEmpty("name")
        if (tagName.isEmpty() && name.isEmpty()) {
            val apiMessage = root.stringOrEmpty("message")
            error(apiMessage.ifEmpty { "Release response missing version info" })
        }
        if (root.booleanOrFalse("draft")) {
            error("Latest release is a draft")
        }
        val displayName = name.ifEmpty { tagName }
        val version = SemVer.parseOrNull(tagName) ?: SemVer.parseOrNull(name)
            ?: error("Unable to parse release version: $displayName")
        val rawUrl = root.stringOrEmpty("html_url")
        val releaseUrl = if (isAllowedReleaseUrl(rawUrl)) rawUrl else RELEASES_PAGE_URL
        return AppReleaseInfo(
            tagName = tagName.ifEmpty { displayName },
            displayName = displayName,
            releaseUrl = releaseUrl,
            version = version,
        )
    }

    fun isUpdateAvailable(currentVersionRaw: String, remoteVersion: SemVer): Boolean {
        val current = SemVer.parseOrNull(currentVersionRaw) ?: return false
        return remoteVersion > current
    }

    private fun JsonObject.stringOrEmpty(key: String): String {
        val element = get(key) ?: return ""
        if (element.isJsonNull || !element.isJsonPrimitive) return ""
        return element.asString.trim()
    }

    private fun JsonObject.booleanOrFalse(key: String): Boolean {
        val element = get(key) ?: return false
        if (element.isJsonNull || !element.isJsonPrimitive) return false
        return runCatching { element.asBoolean }.getOrDefault(false)
    }
}
