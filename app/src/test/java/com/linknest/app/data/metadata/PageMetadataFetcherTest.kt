package com.linknest.app.data.metadata

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder

class PageMetadataFetcherTest {
    @Test
    fun fetchesHtmlAndFollowsRelativeRedirects() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "https://example.com/start" to MetadataHttpResponse(302, mapOf("Location" to "/page")),
                "https://example.com/page" to MetadataHttpResponse(
                    200,
                    mapOf("Content-Type" to "text/html; charset=UTF-8"),
                    "<title>Page title</title>".toByteArray()
                )
            )
        )
        val result = fetcher(transport).fetch("https://example.com/start")

        assertTrue(result.isSuccess)
        assertEquals("Page title", result.getOrThrow().title)
        assertEquals(listOf("https://example.com/start", "https://example.com/page"), transport.requests)
    }

    @Test
    fun usesOEmbedAndFallsBackToThePageWhenItHasNoAnswer() = runBlocking {
        val video = "https://www.youtube.com/watch?v=abc"
        val channel = "https://www.youtube.com/@channel"
        val transport = FakeTransport(
            mapOf(
                oEmbed("youtube", video) to json("""{"title":"A video","author_name":"Someone","thumbnail_url":"https://i.ytimg.com/a.jpg"}"""),
                channel to html("<meta property='og:title' content='A channel'>")
            )
        )

        assertEquals(
            PageMetadata(title = "A video", description = "Someone", imageUrl = "https://i.ytimg.com/a.jpg"),
            fetcher(transport).fetch(video).getOrThrow()
        )
        assertEquals("A channel", fetcher(transport).fetch(channel).getOrThrow().title)
    }

    @Test
    fun resolvesShareLinksBeforeGivingUpOnOEmbed() = runBlocking {
        val share = "https://www.reddit.com/r/kotlin/s/xyz"
        val post = "https://www.reddit.com/r/kotlin/comments/1/a_post/"
        val transport = FakeTransport(
            mapOf(
                share to MetadataHttpResponse(301, mapOf("Location" to post)),
                post to MetadataHttpResponse(403, emptyMap()),
                oEmbed("reddit", post) to json("""{"title":"A post","author_name":null}""")
            )
        )

        assertEquals(PageMetadata(title = "A post"), fetcher(transport).fetch(share).getOrThrow())
    }

    @Test
    fun upgradesHttpLinksAndPreviewsDirectImageLinks() = runBlocking {
        val transport = FakeTransport(
            mapOf("https://example.com/cat.png" to MetadataHttpResponse(200, mapOf("Content-Type" to "image/png"), ByteArray(4)))
        )

        assertEquals(
            PageMetadata(imageUrl = "https://example.com/cat.png"),
            fetcher(transport).fetch("http://example.com/cat.png").getOrThrow()
        )
        assertEquals(4, fetcher(transport).fetchImage("https://example.com/cat.png").getOrThrow().size)
        assertFalse(fetcher(transport).fetchImage("https://example.com/missing.png").isSuccess)
    }

    @Test
    fun rejectsInvalidPrivateAndUnsupportedResponses() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "https://example.com/file" to MetadataHttpResponse(200, mapOf("Content-Type" to "application/pdf")),
                "https://example.com/private" to MetadataHttpResponse(302, mapOf("Location" to "http://127.0.0.1/admin"))
            )
        )
        val fetcher = fetcher(transport)

        assertFalse(fetcher.fetch("ftp://example.com/file").isSuccess)
        assertFalse(fetcher.fetch("http://localhost/file").isSuccess)
        assertFalse(fetcher.fetch("https://example.com/file").isSuccess)
        assertFalse(fetcher.fetch("https://example.com/private").isSuccess)
    }

    @Test
    fun handlesFailuresOversizedResponsesAndRedirectLimits() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "https://example.com/large" to MetadataHttpResponse(200, mapOf("Content-Type" to "text/html"), ByteArray(64)),
                "https://example.com/a" to MetadataHttpResponse(302, mapOf("Location" to "/b")),
                "https://example.com/b" to MetadataHttpResponse(302, mapOf("Location" to "/c")),
                "https://example.com/c" to MetadataHttpResponse(302, mapOf("Location" to "/d"))
            ),
            failures = mapOf("https://example.com/fail" to IOException("offline"))
        )
        val fetcher = fetcher(transport, maxRedirects = 2, maxResponseBytes = 32)

        assertFalse(fetcher.fetch("https://example.com/large").isSuccess)
        assertFalse(fetcher.fetch("https://example.com/fail").isSuccess)
        assertFalse(fetcher.fetch("https://example.com/a").isSuccess)
    }

    @Test
    fun rejectsMappedIpv4DocumentationBenchmarkAndMixedDnsResults() {
        val publicAddress = InetAddress.getByName("93.184.216.34")
        val policy = MetadataSecurityPolicy { host ->
            when (host) {
                "mapped-loopback" -> arrayOf(InetAddress.getByName("::ffff:127.0.0.1"))
                "mapped-private" -> arrayOf(InetAddress.getByName("::ffff:192.168.1.10"))
                "documentation" -> arrayOf(InetAddress.getByName("2001:db8::1"))
                "benchmark" -> arrayOf(InetAddress.getByName("2001:2::1"))
                "mixed" -> arrayOf(publicAddress, InetAddress.getByName("10.0.0.5"))
                else -> arrayOf(publicAddress)
            }
        }

        assertFalse(policy.validate(URI("https://mapped-loopback")).isSuccess)
        assertFalse(policy.validate(URI("https://mapped-private")).isSuccess)
        assertFalse(policy.validate(URI("https://documentation")).isSuccess)
        assertFalse(policy.validate(URI("https://benchmark")).isSuccess)
        assertFalse(policy.validate(URI("https://mixed")).isSuccess)
        assertTrue(policy.validate(URI("https://public.example")).isSuccess)
    }

    private fun html(body: String) = MetadataHttpResponse(200, mapOf("Content-Type" to "text/html"), body.toByteArray())

    private fun json(body: String) = MetadataHttpResponse(200, mapOf("Content-Type" to "application/json"), body.toByteArray())

    private fun oEmbed(site: String, url: String) =
        "https://www.$site.com/oembed?${if (site == "youtube") "format=json&" else ""}url=${URLEncoder.encode(url, "UTF-8")}"

    private class FakeTransport(
        private val responses: Map<String, MetadataHttpResponse>,
        private val failures: Map<String, Exception> = emptyMap()
    ) : MetadataHttpTransport {
        val requests = mutableListOf<String>()

        override fun get(url: URI, connectTimeoutMs: Int, readTimeoutMs: Int, maxBytes: Int): MetadataHttpResponse {
            requests += url.toString()
            failures[url.toString()]?.let { throw it }
            return responses[url.toString()] ?: MetadataHttpResponse(404, emptyMap())
        }
    }

    private fun fetcher(
        transport: MetadataHttpTransport,
        maxRedirects: Int = 3,
        maxResponseBytes: Int = 512 * 1024
    ) = DefaultPageMetadataFetcher(
        transport = transport,
        maxRedirects = maxRedirects,
        maxResponseBytes = maxResponseBytes,
        securityPolicy = MetadataSecurityPolicy { host ->
            if (host == "127.0.0.1") arrayOf(InetAddress.getByName(host))
            else arrayOf(InetAddress.getByName("93.184.216.34"))
        }
    )
}
