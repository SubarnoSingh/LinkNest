package com.linknest.app.data.metadata

import com.linknest.app.domain.UrlUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.Locale

class DefaultPageMetadataFetcher(
    private val transport: MetadataHttpTransport = UrlConnectionMetadataTransport(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxRedirects: Int = 5,
    private val connectTimeoutMs: Int = 4_000,
    private val readTimeoutMs: Int = 5_000,
    // YouTube and Pinterest only emit their preview tags 0.8-1.4 MB into the page.
    private val maxResponseBytes: Int = 2 * 1024 * 1024,
    private val maxImageBytes: Int = 8 * 1024 * 1024,
    private val securityPolicy: MetadataSecurityPolicy = MetadataSecurityPolicy()
) : PageMetadataFetcher {
    override suspend fun fetch(url: String): Result<PageMetadata> = attempt(url) { start ->
        oEmbed(start) ?: run {
            val (pageUrl, response) = get(start, maxResponseBytes)
            // Share links (reddit.com/r/x/s/..., vm.tiktok.com/...) only reveal the post after redirecting.
            (if (pageUrl != start) oEmbed(pageUrl) else null) ?: parsePage(pageUrl, response)
        }
    }

    override suspend fun fetchImage(url: String): Result<ByteArray> = attempt(url) { start ->
        val (_, response) = get(start, maxImageBytes)
        requireSuccess(response)
        if (response.body.size >= maxImageBytes) throw MetadataFetchException("The preview image is too large.")
        response.body
    }

    private suspend fun <T> attempt(url: String, block: (URI) -> T): Result<T> = withContext(ioDispatcher) {
        try {
            val normalized = UrlUtils.normalize(url) ?: throw MetadataFetchException("The URL is invalid.")
            Result.success(block(URI(normalized.canonical)))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(MetadataFetchException(error.message ?: "The webpage could not be loaded."))
        }
    }

    /** Follows redirects, checking every hop, and returns the final URL with its response. */
    private fun get(start: URI, maxBytes: Int): Pair<URI, MetadataHttpResponse> {
        var current = start
        repeat(maxRedirects + 1) {
            securityPolicy.validate(current).getOrThrow()
            // Android blocks cleartext traffic for this app, so request http links over https.
            if (current.scheme.equals("http", ignoreCase = true)) current = URI("https" + current.toString().drop(4))
            val response = transport.get(current, connectTimeoutMs, readTimeoutMs, maxBytes)
            if (response.statusCode !in 300..399) return current to response
            val location = response.header("Location")
                ?: throw MetadataFetchException("The webpage redirect was missing a destination.")
            current = runCatching { current.resolve(location) }.getOrElse {
                throw MetadataFetchException("The webpage redirect was invalid.")
            }
        }
        throw MetadataFetchException("Too many redirects.")
    }

    private fun requireSuccess(response: MetadataHttpResponse) {
        if (response.statusCode !in 200..299) {
            throw MetadataFetchException("The webpage returned HTTP ${response.statusCode}.")
        }
    }

    private fun parsePage(pageUrl: URI, response: MetadataHttpResponse): PageMetadata {
        requireSuccess(response)
        if (response.body.size > maxResponseBytes) throw MetadataFetchException("The webpage response is too large.")
        val contentType = response.header("Content-Type")
        if (contentType != null && contentType.startsWith("image/", true)) {
            return PageMetadata(imageUrl = HtmlMetadataParser.resolvePublicWebUrl(pageUrl, pageUrl.toString()))
        }
        if (contentType != null && !contentType.contains("text/html", true) && !contentType.contains("application/xhtml+xml", true)) {
            throw MetadataFetchException("The response is not HTML.")
        }
        return HtmlMetadataParser.parse(response.body.toString(charsetFrom(contentType)), pageUrl)
    }

    /** Official preview endpoints for sites whose pages are huge or sit behind a bot check. Null means "use the page". */
    private fun oEmbed(url: URI): PageMetadata? {
        val host = url.host.orEmpty().lowercase(Locale.US)
        val endpoint = oEmbedEndpoints.entries.firstOrNull { host == it.key || host.endsWith(".${it.key}") }?.value ?: return null
        return runCatching {
            val (base, response) = get(URI(endpoint + URLEncoder.encode(url.toString(), "UTF-8")), maxResponseBytes)
            val json = JSONObject(response.body.toString(Charsets.UTF_8))
            fun text(key: String) = (json.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
            PageMetadata(
                title = text("title")?.take(HtmlMetadataParser.MAX_TITLE_LENGTH),
                description = text("author_name"),
                imageUrl = text("thumbnail_url")?.let { HtmlMetadataParser.resolvePublicWebUrl(base, it) }
            )
        }.getOrNull()?.takeIf { it.title != null }
    }

    private fun charsetFrom(contentType: String?): Charset {
        val name = contentType?.let { Regex("charset\\s*=\\s*([^;]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.getOrNull(1) }
            ?.trim()
            ?.trim('"', '\'')
            .orEmpty()
        return runCatching { if (name.isBlank()) Charsets.UTF_8 else Charset.forName(name) }.getOrDefault(Charsets.UTF_8)
    }

    private companion object {
        val oEmbedEndpoints = mapOf(
            "youtube.com" to "https://www.youtube.com/oembed?format=json&url=",
            "youtu.be" to "https://www.youtube.com/oembed?format=json&url=",
            "reddit.com" to "https://www.reddit.com/oembed?url=",
            "tiktok.com" to "https://www.tiktok.com/oembed?url="
        )
    }
}
