package com.v2ray.ang.util

import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.LOOPBACK
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.UrlContentRequest
import okhttp3.Credentials
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MalformedURLException
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.concurrent.TimeUnit

object HttpUtil {

    /**
     * Converts the domain part of a URL string to its IDN (Punycode, ASCII Compatible Encoding) format.
     *
     * For example, a URL like "https://例子.中国/path" will be converted to "https://xn--fsqu00a.xn--fiqs8s/path".
     *
     * @param str The URL string to convert (can contain non-ASCII characters in the domain).
     * @return The URL string with the domain part converted to ASCII-compatible (Punycode) format.
     */
    fun toIdnUrl(str: String): String {
        val url = URL(str)
        val host = url.host
        val asciiHost = IDN.toASCII(url.host, IDN.ALLOW_UNASSIGNED)
        if (host != asciiHost) {
            return str.replace(host, asciiHost)
        } else {
            return str
        }
    }

    /**
     * Converts a Unicode domain name to its IDN (Punycode, ASCII Compatible Encoding) format.
     * If the input is an IP address or already an ASCII domain, returns the original string.
     *
     * @param domain The domain string to convert (can include non-ASCII internationalized characters).
     * @return The domain in ASCII-compatible (Punycode) format, or the original string if input is an IP or already ASCII.
     */
    fun toIdnDomain(domain: String): String {
        // Return as is if it's a pure IP address (IPv4 or IPv6)
        if (Utils.isPureIpAddress(domain)) {
            return domain
        }

        // Return as is if already ASCII (English domain or already punycode)
        if (domain.all { it.code < 128 }) {
            return domain
        }

        // Otherwise, convert to ASCII using IDN
        return IDN.toASCII(domain, IDN.ALLOW_UNASSIGNED)
    }

    /**
     * Resolves a hostname to an IP address, returns original input if it's already an IP
     *
     * @param host The hostname or IP address to resolve
     * @param ipv6Preferred Whether to prefer IPv6 addresses, defaults to false
     * @return The resolved IP address or the original input (if it's already an IP or resolution fails)
     */
    fun resolveHostToIP(host: String, ipv6Preferred: Boolean = false): List<String>? {
        try {
            // If it's already an IP address, return it as a list
            if (Utils.isPureIpAddress(host)) {
                return null
            }

            // Get all IP addresses
            val addresses = InetAddress.getAllByName(host)
            if (addresses.isEmpty()) {
                return null
            }

            // Sort addresses based on preference
            val sortedAddresses = if (ipv6Preferred) {
                addresses.sortedWith(compareByDescending { it is Inet6Address })
            } else {
                addresses.sortedWith(compareBy { it is Inet6Address })
            }

            val ipList = sortedAddresses.mapNotNull { it.hostAddress }

            LogUtil.i(AppConfig.TAG, "Resolved IPs for $host: ${ipList.joinToString()}")

            return ipList
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to resolve host to IP", e)
            return null
        }
    }


    /**
     * Retrieves the content of a URL as a string.
     *
     * @param url The URL to fetch content from.
     * @param timeout The timeout value in milliseconds.
     * @param httpPort The HTTP port to use.
     * @return The content of the URL as a string.
     */
    fun getUrlContent(request: UrlContentRequest): String? {
        val url = request.url ?: return null
        val client = buildOkHttpClient(request.timeout, request.httpPort, request.proxyUsername, request.proxyPassword, followRedirects = true)
        val requestBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Connection", "close")
        if (request.httpPort != 0 && !request.proxyUsername.isNullOrBlank() && !request.proxyPassword.isNullOrBlank()) {
            requestBuilder.header("Proxy-Authorization", Credentials.basic(request.proxyUsername, request.proxyPassword))
        }
        try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    LogUtil.w(AppConfig.TAG, "Failed to get URL content, code=${response.code}")
                    return null
                }
                return response.body?.string()
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to get URL content", e)
        }
        return null
    }

    /**
     * Retrieves the content of a URL as a string with a custom User-Agent header.
     *
     * @param url The URL to fetch content from.
     * @param timeout The timeout value in milliseconds.
     * @param httpPort The HTTP port to use.
     * @param onResponseHeaders Receives the headers of the successful response that produced the returned content.
     * @return The content of the URL as a string.
     * @throws IOException If an I/O error occurs.
     */
    @Throws(IOException::class)
    fun getUrlContentWithUserAgent(
        request: UrlContentRequest,
        onResponseHeaders: ((Headers) -> Unit)? = null
    ): String {
        var currentUrl = request.url
        var redirects = 0
        val maxRedirects = 3

        // Store origin
        val originalUrl = requireNotNull(request.url).toHttpUrl()
        val headersMap = JsonUtil.parseHeadersToMap(request.requestHeaders)

        while (redirects++ < maxRedirects) {
            if (currentUrl == null) continue
            val client = buildOkHttpClient(request.timeout, request.httpPort, request.proxyUsername, request.proxyPassword, followRedirects = false)
            val finalUserAgent = if (request.userAgent.isNullOrBlank()) {
                "v2rayNG/${BuildConfig.VERSION_NAME}"
            } else {
                request.userAgent
            }
            val requestBuilder = Request.Builder()
                .url(currentUrl)
                .get()
                .header("User-agent", finalUserAgent)
                .header("Connection", "close")

            val targetUrl = currentUrl.toHttpUrl()
            val sameOrigin =
                targetUrl.scheme == originalUrl.scheme &&
                targetUrl.host == originalUrl.host &&
                targetUrl.port == originalUrl.port

            if (sameOrigin) {
                applyEmbeddedBasicAuthHeader(currentUrl, requestBuilder)

                for ((key, value) in headersMap) {
                    LogUtil.d(AppConfig.TAG, "Adding custom header: $key")
                    try {
                        requestBuilder.header(key, value)
                    } catch (_: IllegalArgumentException) {
                    }
                }
            }
            client.newCall(requestBuilder.build()).execute().use { response ->
                when {
                    response.isRedirect -> {
                        val location = response.header("Location")
                        if (location.isNullOrEmpty()) {
                            throw IOException("Redirect location not found")
                        }
                        val nextUrl = resolveLocation(currentUrl, location)
                            ?.toHttpUrlOrNull()
                            ?: throw IOException("Failed to resolve redirect location")

                        if (targetUrl.isHttps && !nextUrl.isHttps) {
                            throw IOException("HTTPS to HTTP redirect is not allowed")
                        }

                        currentUrl = nextUrl.toString()
                        continue
                    }

                    response.isSuccessful -> {
                        onResponseHeaders?.invoke(response.headers)
                        return response.body?.string() ?: ""
                    }

                    else -> {
                        throw IOException("Request failed with status code ${response.code}")
                    }
                }
            }
        }
        throw IOException("Too many redirects")
    }

    private fun applyEmbeddedBasicAuthHeader(rawUrl: String, requestBuilder: Request.Builder) {
        val parsed = runCatching { URL(rawUrl) }.getOrNull() ?: return
        parsed.userInfo?.let { userInfo ->
            val colon = userInfo.indexOf(':')
            val user = runCatching {
                Utils.decodeURIComponent(if (colon >= 0) userInfo.substring(0, colon) else userInfo)
            }.getOrDefault(if (colon >= 0) userInfo.substring(0, colon) else userInfo)
            val pass = runCatching {
                Utils.decodeURIComponent(if (colon >= 0) userInfo.substring(colon + 1) else "")
            }.getOrDefault(if (colon >= 0) userInfo.substring(colon + 1) else "")
            requestBuilder.header("Authorization", Credentials.basic(user, pass))
        }
    }

    private fun buildOkHttpClient(
        timeout: Int,
        httpPort: Int,
        proxyUsername: String?,
        proxyPassword: String?,
        followRedirects: Boolean,
        proxyType: Proxy.Type = Proxy.Type.HTTP
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)

        if (httpPort != 0) {
            builder.proxy(Proxy(proxyType, InetSocketAddress(LOOPBACK, httpPort)))
            // SOCKS authentication is negotiated by the socket itself, not by a request header.
            if (proxyType == Proxy.Type.HTTP && !proxyUsername.isNullOrBlank() && !proxyPassword.isNullOrBlank()) {
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) {
                        null
                    } else {
                        response.request.newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(proxyUsername, proxyPassword))
                            .build()
                    }
                }
            }
        }

        return builder.build()
    }

    private fun resolveLocation(baseUrl: String, raw: String): String? {
        return try {
            val locUri = URI(raw)
            val baseUri = URI(baseUrl)
            val resolved = if (locUri.isAbsolute) locUri else baseUri.resolve(locUri)
            resolved.toURL().toString()
        } catch (_: Exception) {
            try {
                URL(raw).toString()
            } catch (_: MalformedURLException) {
                try {
                    URL(URL(baseUrl), raw).toString()
                } catch (_: MalformedURLException) {
                    null
                }
            }
        }
    }

    fun downloadToFile(
        request: UrlContentRequest,
        targetFile: File
    ): Boolean {
        val url = request.url ?: return false
        val client = buildOkHttpClient(request.timeout, request.httpPort, request.proxyUsername, request.proxyPassword, followRedirects = true)
        val requestBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Connection", "close")
        if (request.httpPort != 0 && !request.proxyUsername.isNullOrBlank() && !request.proxyPassword.isNullOrBlank()) {
            requestBuilder.header("Proxy-Authorization", Credentials.basic(request.proxyUsername, request.proxyPassword))
        }

        return try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    LogUtil.w(AppConfig.TAG, "Failed to download file, code=${response.code}, url=$url")
                    return false
                }
                val body = response.body ?: return false
                body.byteStream().use { input ->
                    targetFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                true
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to download file: $url", e)
            false
        }
    }

    /**
     * Received byte count, transfer duration, and best full-window throughput of one sample.
     *
     * @param bytes The number of received body bytes.
     * @param elapsedMillis The transfer duration in milliseconds.
     * @param peakMbps The throughput of the fastest complete sampling window, or 0.0 when the
     * transfer was too short to fill one.
     */
    data class ThroughputSample(
        val bytes: Long,
        val elapsedMillis: Long,
        val peakMbps: Double = 0.0,
    )

    /**
     * Reads the body of a URL through the configured proxy and samples the transfer.
     *
     * Timing starts with the first body chunk, so proxy and TLS handshakes do not deflate the
     * measured throughput. Reading stops at [maxBytes], after [maxMillis] of transfer, when
     * [isCancelled] reports a cancelled owner, or at the end of the body.
     *
     * @param request The request to read; its `timeout` bounds every connect and read operation.
     * @param maxBytes The maximum number of body bytes to read.
     * @param maxMillis The maximum transfer duration in milliseconds.
     * @param isCancelled Polled before every chunk so a cancelled coroutine stops reading.
     * @param proxyType The local inbound protocol; SOCKS is used for the batch test inbound.
     * @return The received byte count, transfer duration, and peak window throughput.
     * @throws IOException If the request fails or the response is not successful.
     */
    @Throws(IOException::class)
    fun downloadThroughput(
        request: UrlContentRequest,
        maxBytes: Long,
        maxMillis: Long,
        isCancelled: () -> Boolean = { false },
        proxyType: Proxy.Type = Proxy.Type.HTTP,
    ): ThroughputSample {
        val url = requireNotNull(request.url) { "Download speed test URL is empty" }
        val client = buildOkHttpClient(
            request.timeout,
            request.httpPort,
            request.proxyUsername,
            request.proxyPassword,
            followRedirects = true,
            proxyType = proxyType
        )
        val requestBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Connection", "close")
        if (request.httpPort != 0 && proxyType == Proxy.Type.HTTP && !request.proxyUsername.isNullOrBlank() && !request.proxyPassword.isNullOrBlank()) {
            requestBuilder.header("Proxy-Authorization", Credentials.basic(request.proxyUsername, request.proxyPassword))
        }

        client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Request failed with status code ${response.code}")
            }
            val body = response.body ?: throw IOException("Response body is empty")
            val peakWindowNanos = AppConfig.DOWNLOAD_SPEED_TEST_PEAK_WINDOW_MILLIS * 1_000_000L
            val maxNanos = maxMillis * 1_000_000L
            var total = 0L
            var startedNanos = 0L
            var windowStartNanos = 0L
            var windowBytes = 0L
            var peakWindowBytesPerSecond = 0L
            val buffer = ByteArray(THROUGHPUT_BUFFER_SIZE)
            body.byteStream().use { input ->
                while (total < maxBytes) {
                    if (isCancelled()) break
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    val now = System.nanoTime()
                    if (startedNanos == 0L) {
                        startedNanos = now
                        windowStartNanos = now
                    }
                    total += read
                    windowBytes += read
                    val windowNanos = now - windowStartNanos
                    if (windowNanos >= peakWindowNanos) {
                        // Only complete windows count, so a trailing burst cannot win the peak.
                        val bytesPerSecond = windowBytes * 1_000_000_000L / maxOf(1L, windowNanos)
                        peakWindowBytesPerSecond = maxOf(peakWindowBytesPerSecond, bytesPerSecond)
                        windowStartNanos = now
                        windowBytes = 0L
                    }
                    if (now - startedNanos >= maxNanos) break
                }
            }
            if (startedNanos == 0L) return ThroughputSample(0L, 0L)
            val elapsedNanos = System.nanoTime() - startedNanos
            return ThroughputSample(
                bytes = total,
                elapsedMillis = maxOf(1L, elapsedNanos / 1_000_000L),
                peakMbps = peakWindowBytesPerSecond * 8.0 / 1_000_000_000.0,
            )
        }
    }

    private const val THROUGHPUT_BUFFER_SIZE = 64 * 1024
}
