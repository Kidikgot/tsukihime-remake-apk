package app.tsukihime.remaster.allages

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/**
 * Serves the unpacked Tsukihime Remaster web build directly from APK `assets/www/`
 * over the secure origin `https://appassets.androidplatform.net/`.
 *
 * Capabilities matching `launchers/server/local_server.py`:
 * - Exact MIME types for `.wasm` (WebAssembly), `.opus`/`.ogg`, `.m4a`, `.webp`, `.mjs`, `.json`, etc.
 * - Zero-copy `AssetFileDescriptor` streaming + HTTP 206 Partial Content (`Range: bytes=start-end`)
 *   for uncompressed audio/video/image assets.
 * - SPA History API routing fallback (`wouter` extension-less routes fall back to `www/index.html`).
 * - Instant local 404 responses for missing optional assets (preventing external DNS timeouts).
 */
class SpaAssetServer(context: Context) {

    companion object {
        const val VIRTUAL_HOST = "appassets.androidplatform.net"
        const val BASE_ORIGIN = "https://$VIRTUAL_HOST"
        private const val ASSET_ROOT = "www"

        private val EXTRA_MIMES = mapOf(
            "html" to "text/html; charset=utf-8",
            "htm" to "text/html; charset=utf-8",
            "js" to "application/javascript; charset=utf-8",
            "mjs" to "application/javascript; charset=utf-8",
            "cjs" to "application/javascript; charset=utf-8",
            "css" to "text/css; charset=utf-8",
            "json" to "application/json; charset=utf-8",
            "webmanifest" to "application/manifest+json; charset=utf-8",
            "txt" to "text/plain; charset=utf-8",
            "csv" to "text/csv; charset=utf-8",
            "xml" to "application/xml; charset=utf-8",
            "wasm" to "application/wasm",
            "opus" to "audio/ogg",
            "ogg" to "audio/ogg",
            "oga" to "audio/ogg",
            "m4a" to "audio/mp4",
            "mp3" to "audio/mpeg",
            "wav" to "audio/wav",
            "flac" to "audio/flac",
            "aac" to "audio/aac",
            "webp" to "image/webp",
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "gif" to "image/gif",
            "svg" to "image/svg+xml",
            "ico" to "image/x-icon",
            "avif" to "image/avif",
            "mp4" to "video/mp4",
            "webm" to "video/webm",
            "woff2" to "font/woff2",
            "woff" to "font/woff",
            "ttf" to "font/ttf",
            "otf" to "font/otf",
            "thfull" to "application/json; charset=utf-8",
            "thweb" to "application/json; charset=utf-8"
        )
    }

    private val assetManager: AssetManager = context.applicationContext.assets

    fun handleRequest(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url ?: return null
        if (!url.scheme.equals("https", ignoreCase = true) ||
            !url.host.equals(VIRTUAL_HOST, ignoreCase = true)
        ) {
            // Let WebView natively handle blob:, data:, about:, etc.
            return null
        }

        if (request.method.equals("OPTIONS", ignoreCase = true)) {
            return WebResourceResponse(
                "text/plain",
                "utf-8",
                204,
                "No Content",
                baseHeaders(),
                ByteArrayInputStream(ByteArray(0))
            )
        }

        val cleanRelPath = normalizePath(url.path)
        val targetAssetPath = if (cleanRelPath.isEmpty()) {
            "$ASSET_ROOT/index.html"
        } else {
            "$ASSET_ROOT/$cleanRelPath"
        }

        val rangeHeader = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Range", ignoreCase = true) }
            ?.value

        // 1. Try direct AssetFileDescriptor (works for all uncompressed media/wasm files & supports HTTP 206 Range)
        try {
            val afd = assetManager.openFd(targetAssetPath)
            return serveFromAssetFd(targetAssetPath, afd, rangeHeader)
        } catch (_: FileNotFoundException) {
            // Either compressed inside APK (e.g. .html, .js, .css, .json) or does not exist
        } catch (_: IOException) {
            // Fall through to streaming open
        }

        // 2. Try standard streaming AssetManager.open (works for compressed text/code assets)
        try {
            val stream = assetManager.open(targetAssetPath, AssetManager.ACCESS_STREAMING)
            val mime = guessMimeType(targetAssetPath)
            val headers = baseHeaders().apply {
                put("Cache-Control", cacheControlFor(targetAssetPath))
            }
            return WebResourceResponse(
                stripCharset(mime),
                extractCharset(mime),
                200,
                "OK",
                headers,
                stream
            )
        } catch (_: IOException) {
            // File genuinely does not exist at targetAssetPath
        }

        // 3. Directory index check (e.g. /subpath/ -> www/subpath/index.html)
        if (cleanRelPath.isNotEmpty() && !lastSegmentHasExtension(cleanRelPath)) {
            val subIndex = "$ASSET_ROOT/$cleanRelPath/index.html"
            try {
                val stream = assetManager.open(subIndex, AssetManager.ACCESS_STREAMING)
                val headers = baseHeaders().apply {
                    put("Cache-Control", "no-cache")
                }
                return WebResourceResponse("text/html", "utf-8", 200, "OK", headers, stream)
            } catch (_: IOException) {
                // Fall through to SPA root index.html fallback
            }

            // 4. SPA History API route fallback (wouter routes like /saves, /config, /flowchart, /gallery)
            try {
                val indexStream = assetManager.open("$ASSET_ROOT/index.html", AssetManager.ACCESS_STREAMING)
                val headers = baseHeaders().apply {
                    put("Cache-Control", "no-cache")
                }
                return WebResourceResponse("text/html", "utf-8", 200, "OK", headers, indexStream)
            } catch (_: IOException) {
                // Even index.html is missing
            }
        }

        // 5. Explicit 404 response so WebView never falls back to external network DNS lookup
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            404,
            "Not Found",
            baseHeaders(),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun serveFromAssetFd(
        assetPath: String,
        afd: AssetFileDescriptor,
        rangeHeader: String?
    ): WebResourceResponse {
        val totalLength = afd.length
        val mime = guessMimeType(assetPath)
        val baseMime = stripCharset(mime)
        val charset = extractCharset(mime)

        if (!rangeHeader.isNullOrBlank() && totalLength > 0 &&
            rangeHeader.startsWith("bytes=", ignoreCase = true)
        ) {
            val rangeSpec = rangeHeader.substring(6).trim().split(",")[0].trim()
            val dashIdx = rangeSpec.indexOf('-')
            if (dashIdx >= 0) {
                val startPart = rangeSpec.substring(0, dashIdx).trim()
                val endPart = rangeSpec.substring(dashIdx + 1).trim()

                var start: Long
                var end: Long

                try {
                    if (startPart.isEmpty()) {
                        // Suffix range: bytes=-500
                        val suffixLen = endPart.toLong()
                        start = (totalLength - suffixLen).coerceAtLeast(0L)
                        end = totalLength - 1L
                    } else {
                        start = startPart.toLong()
                        end = if (endPart.isEmpty()) {
                            totalLength - 1L
                        } else {
                            endPart.toLong().coerceAtMost(totalLength - 1L)
                        }
                    }
                } catch (_: NumberFormatException) {
                    start = 0L
                    end = totalLength - 1L
                }

                if (start < 0L || start >= totalLength || start > end) {
                    try {
                        afd.close()
                    } catch (_: IOException) {
                    }
                    val headers = baseHeaders().apply {
                        put("Content-Range", "bytes */$totalLength")
                    }
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        416,
                        "Range Not Satisfiable",
                        headers,
                        ByteArrayInputStream(ByteArray(0))
                    )
                }

                val sliceLength = end - start + 1L
                val rawStream = afd.createInputStream()
                skipFully(rawStream, start)
                val boundedStream = BoundedInputStream(rawStream, sliceLength)

                val headers = baseHeaders().apply {
                    put("Accept-Ranges", "bytes")
                    put("Content-Range", "bytes $start-$end/$totalLength")
                    put("Content-Length", sliceLength.toString())
                    put("Cache-Control", cacheControlFor(assetPath))
                }
                return WebResourceResponse(
                    baseMime,
                    charset,
                    206,
                    "Partial Content",
                    headers,
                    boundedStream
                )
            }
        }

        val stream = afd.createInputStream()
        val headers = baseHeaders().apply {
            put("Accept-Ranges", "bytes")
            if (totalLength >= 0L) {
                put("Content-Length", totalLength.toString())
            }
            put("Cache-Control", cacheControlFor(assetPath))
        }
        return WebResourceResponse(baseMime, charset, 200, "OK", headers, stream)
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val toRead = minOf(remaining, scratch.size.toLong()).toInt()
                val read = input.read(scratch, 0, toRead)
                if (read < 0) break
                remaining -= read.toLong()
            }
        }
    }

    private fun normalizePath(rawPath: String?): String {
        if (rawPath.isNullOrEmpty() || rawPath == "/") return ""
        val segments = mutableListOf<String>()
        for (part in rawPath.split('/')) {
            if (part.isEmpty() || part == ".") continue
            if (part == "..") {
                if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
            } else {
                segments.add(part)
            }
        }
        return segments.joinToString("/")
    }

    private fun lastSegmentHasExtension(cleanPath: String): Boolean {
        val lastSlash = cleanPath.lastIndexOf('/')
        val lastSegment = if (lastSlash >= 0) cleanPath.substring(lastSlash + 1) else cleanPath
        val dotIdx = lastSegment.lastIndexOf('.')
        return dotIdx > 0 && dotIdx < lastSegment.length - 1
    }

    private fun guessMimeType(path: String): String {
        val dot = path.lastIndexOf('.')
        val ext = if (dot >= 0 && dot < path.length - 1) {
            path.substring(dot + 1).lowercase(Locale.ROOT)
        } else {
            ""
        }
        EXTRA_MIMES[ext]?.let { return it }
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        return "application/octet-stream"
    }

    private fun stripCharset(mime: String): String {
        val semi = mime.indexOf(';')
        return if (semi >= 0) mime.substring(0, semi).trim() else mime
    }

    private fun extractCharset(mime: String): String? {
        val marker = "charset="
        val idx = mime.indexOf(marker, ignoreCase = true)
        return if (idx >= 0) mime.substring(idx + marker.length).trim() else null
    }

    private fun cacheControlFor(assetPath: String): String {
        return if (assetPath.endsWith("/index.html") || assetPath.endsWith(".html")) {
            "no-cache"
        } else {
            "public, max-age=31536000, immutable"
        }
    }

    private fun baseHeaders(): MutableMap<String, String> {
        return mutableMapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
            "Access-Control-Allow-Headers" to "Range, Content-Type, Accept"
        )
    }

    /**
     * Wraps an InputStream to return at most [maxBytes] bytes for HTTP 206 Range responses,
     * closing the underlying stream when finished or closed.
     */
    private class BoundedInputStream(
        delegate: InputStream,
        private var remaining: Long
    ) : FilterInputStream(delegate) {

        override fun read(): Int {
            if (remaining <= 0L) return -1
            val result = super.read()
            if (result >= 0) remaining--
            return result
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val maxToRead = minOf(len.toLong(), remaining).toInt()
            val count = super.read(b, off, maxToRead)
            if (count > 0) remaining -= count.toLong()
            return count
        }

        override fun available(): Int {
            return minOf(super.available().toLong(), remaining).toInt()
        }
    }
}
