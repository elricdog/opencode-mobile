package ai.opencode.feature.media

import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID

/** A read-only set of files below one workspace root. Paths are canonical, root-relative paths. */
interface WorkspaceResourceSource {
    /** Returns null when [relativePath] is not a readable file. Implementations may throw on I/O failure. */
    suspend fun read(relativePath: String): ByteArray?

    /** A non-blocking MIME lookup for [relativePath], including any parameters supplied by the source. */
    fun mimeType(relativePath: String): String
}

/** A complete HTML document and the workspace source from which its relative resources may be read. */
data class WorkspaceHtmlDocument(
    val title: String,
    val virtualPath: String,
    val html: String,
    val source: WorkspaceResourceSource,
) {
    /** The canonical path used as the document's synthetic URL. */
    val normalizedVirtualPath: String = WorkspaceHtmlPaths.normalizeDocumentPath(virtualPath)
        ?: throw IllegalArgumentException("virtualPath must name a file below the workspace root")
}

/** Reads files through the authenticated, location-scoped OpenCode file reader. */
class ServerWorkspaceResourceSource(
    private val client: OpenCodeClient,
    private val server: OpenCodeServer,
    private val directory: String,
) : WorkspaceResourceSource {
    constructor(server: OpenCodeServer, directory: String, openCodeClient: OpenCodeClient) : this(openCodeClient, server, directory)

    init {
        require(directory.isNotBlank()) { "directory must be an explicit workspace location" }
    }

    override suspend fun read(relativePath: String): ByteArray? {
        val path = WorkspaceHtmlPaths.normalize(relativePath) ?: return null
        return client.readFileBytes(server, directory, path)
    }

    override fun mimeType(relativePath: String): String = WorkspaceHtmlPaths.mimeType(relativePath)
}

/** The private origin and document URL for one rendered document. */
internal class WorkspaceHtmlOrigin(document: WorkspaceHtmlDocument) {
    val host: String = "workspace-${UUID.randomUUID().toString().replace("-", "")}.invalid"
    val baseUrl: String = requireNotNull(WorkspaceHtmlPaths.baseUrl(host, document.normalizedVirtualPath))
}

/** Pure path handling shared by the source and the WebView request policy. */
internal object WorkspaceHtmlPaths {
    private val drivePrefix = Regex("^[A-Za-z]:")
    private val percentEscape = Regex("%[0-9A-Fa-f]{2}")

    private val mimeTypes = mapOf(
        "html" to "text/html",
        "htm" to "text/html",
        "css" to "text/css",
        "js" to "text/javascript",
        "mjs" to "text/javascript",
        "json" to "application/json",
        "map" to "application/json",
        "txt" to "text/plain",
        "xml" to "application/xml",
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "svg" to "image/svg+xml",
        "webp" to "image/webp",
        "avif" to "image/avif",
        "ico" to "image/x-icon",
        "bmp" to "image/bmp",
        "woff" to "font/woff",
        "woff2" to "font/woff2",
        "ttf" to "font/ttf",
        "otf" to "font/otf",
        "eot" to "application/vnd.ms-fontobject",
        "mp3" to "audio/mpeg",
        "wav" to "audio/wav",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "m4a" to "audio/mp4",
        "mp4" to "video/mp4",
        "webm" to "video/webm",
        "ogv" to "video/ogg",
    )

    /** Canonicalizes a path without allowing it to leave the source root. */
    fun normalize(path: String): String? {
        if (path.isEmpty() || path.startsWith('/') || path.contains('\\') ||
            path.any { it.isISOControl() || it == '?' || it == '#' } ||
            drivePrefix.containsMatchIn(path) || percentEscape.containsMatchIn(path)
        ) return null
        val normalized = mutableListOf<String>()
        for (segment in path.split('/')) {
            when {
                segment.isEmpty() -> return null
                segment == "." -> continue
                segment == ".." -> {
                    if (normalized.isEmpty()) return null
                    normalized.removeAt(normalized.lastIndex)
                }
                else -> normalized += segment
            }
        }
        return normalized.joinToString("/").ifEmpty { null }
    }

    /** Accepts the usual root-relative spelling for a document, but never an absolute file path. */
    fun normalizeDocumentPath(path: String): String? = normalize(if (path.startsWith('/')) path.substring(1) else path)

    fun mimeType(path: String): String {
        val normalized = normalize(path) ?: return "application/octet-stream"
        val extension = normalized.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return mimeTypes[extension] ?: "application/octet-stream"
    }

    fun isHtmlMime(mimeType: String): Boolean =
        mimeType.substringBefore(';').trim().equals("text/html", ignoreCase = true)

    /** Builds the synthetic document URL; its path is the document's canonical virtual path. */
    fun baseUrl(host: String, virtualPath: String): String? {
        val path = normalize(virtualPath) ?: return null
        return try {
            URI("https", null, host, -1, "/$path", null, null).toASCIIString()
        } catch (_: Exception) {
            null
        }
    }

    /** Maps only this exact synthetic HTTPS origin to a canonical source path. */
    fun pathFromUrl(url: String, expectedHost: String): String? {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            uri.host == null || !uri.host.equals(expectedHost, ignoreCase = true) ||
            uri.port != -1 || uri.userInfo != null
        ) return null
        val rawPath = uri.rawPath ?: return null
        if (!rawPath.startsWith('/') || rawPath.length == 1) return null
        val decoded = mutableListOf<String>()
        for (segment in rawPath.substring(1).split('/')) {
            val value = try {
                URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")
            } catch (_: Exception) {
                return null
            }
            // An encoded separator is not a path separator; rejecting it avoids parser differentials.
            if (value.contains('/') || value.contains('\\')) return null
            decoded += value
        }
        return normalize(decoded.joinToString("/"))
    }

    /** Whether a main-frame URL stays on this renderer's synthetic origin. */
    fun isConfinedNavigationUrl(url: String, expectedHost: String): Boolean =
        pathFromUrl(url, expectedHost) != null

    /** Resolves an HTML reference against the synthetic document URL and applies the same origin policy. */
    fun resolveReference(baseUrl: String, reference: String, expectedHost: String): String? {
        val base = try {
            URI(baseUrl)
        } catch (_: Exception) {
            return null
        }
        val ref = try {
            URI(reference)
        } catch (_: Exception) {
            return null
        }
        if (!ref.isAbsolute && !ref.rawPath.orEmpty().startsWith('/') && escapesWorkspaceRoot(base, ref)) return null
        val resolved = if (ref.isAbsolute) ref else base.resolve(ref)
        return pathFromUrl(resolved.toString(), expectedHost)
    }

    private fun escapesWorkspaceRoot(base: URI, ref: URI): Boolean {
        val baseParts = base.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        var depth = (baseParts.size - 1).coerceAtLeast(0)
        for (segment in ref.rawPath.orEmpty().split('/')) {
            val decoded = try {
                URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")
            } catch (_: Exception) {
                return true
            }
            if (decoded.contains('/') || decoded.contains('\\')) return true
            when (decoded) {
                "", "." -> Unit
                ".." -> {
                    if (depth == 0) return true
                    depth--
                }
                else -> depth++
            }
        }
        return false
    }
}

/** The policy is also sent as a response header; the meta element protects string-loaded HTML too. */
internal object WorkspaceHtmlCsp {
    const val POLICY: String =
        "default-src 'none'; " +
            "script-src 'self' 'unsafe-inline'; " +
            "style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data:; " +
            "font-src 'self' data:; " +
            "media-src 'self' data:; " +
            "connect-src 'none'; " +
            "frame-src 'none'; " +
            "frame-ancestors 'none'; " +
            "child-src 'none'; " +
            "object-src 'none'; " +
            "form-action 'none'; " +
            "base-uri 'none'; " +
            "worker-src 'none'; " +
            "manifest-src 'none'"

    fun inject(html: String): String {
        val meta = "<meta http-equiv=\"Content-Security-Policy\" content=\"$POLICY\">"
        val end = doctypeEnd(html)
        return if (end == null) meta + html else html.substring(0, end) + meta + html.substring(end)
    }

    private fun doctypeEnd(html: String): Int? {
        val start = Regex("^\\s*<!doctype", RegexOption.IGNORE_CASE).find(html)?.range?.first ?: return null
        var quote: Char? = null
        for (index in start until html.length) {
            val char = html[index]
            if (quote != null) {
                if (char == quote) quote = null
            } else when (char) {
                '"', '\'' -> quote = char
                '>' -> return index + 1
            }
        }
        return null
    }
}
