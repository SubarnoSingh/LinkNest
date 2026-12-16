package com.linknest.app.data.metadata

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI

class UrlConnectionMetadataTransport : MetadataHttpTransport {
    override fun get(url: URI, connectTimeoutMs: Int, readTimeoutMs: Int, maxBytes: Int): MetadataHttpResponse {
        val connection = (url.toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            requestMethod = "GET"
            useCaches = false
            doInput = true
            setRequestProperty("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,image/*;q=0.8,*/*;q=0.5")
            // Leave Accept-Encoding unset: Android then handles gzip itself, and Amazon and Medium reject uncompressed requests.
            setRequestProperty("User-Agent", "LinkNest/1.0 (+offline-first bookmark metadata)")
        }
        return try {
            val status = connection.responseCode
            val headers = connection.headerFields
                .filterKeys { it != null }
                .mapKeys { it.key.orEmpty() }
                .mapValues { it.value.firstOrNull().orEmpty() }
            val body = if (status in 200..299) readBounded(connection.inputStream, maxBytes) else ByteArray(0)
            MetadataHttpResponse(status, headers, body)
        } finally {
            connection.disconnect()
        }
    }

    /** Stops at [maxBytes]: preview tags sit near the top, so a cut-off page is still useful. */
    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        input.use { stream ->
            val output = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (total < maxBytes) {
                val count = stream.read(buffer, 0, minOf(buffer.size, maxBytes - total))
                if (count == -1) break
                total += count
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }
}
