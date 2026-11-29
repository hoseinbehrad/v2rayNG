package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.IPAPIInfo
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.Locale

object SpeedtestManager {

    data class RemoteEndpointInfo(
        val country: String?,
        val ipAddress: String?,
    )

    /**
     * Measures the time taken to establish a TCP connection to a given URL and port.
     *
     * @param url The URL to connect to.
     * @param port The port to connect to.
     * @return The connection time in milliseconds, or -1 if the connection failed.
     */
    fun socketConnectTime(url: String, port: Int, timeoutMs: Int = 1500): Long {
        var socket: Socket? = null
        val start = System.currentTimeMillis()

        try {
            socket = Socket()
            socket.connect(InetSocketAddress(url, port), timeoutMs)

            return System.currentTimeMillis() - start
        } catch (e: UnknownHostException) {
            LogUtil.e(AppConfig.TAG, "Unknown host: $url", e)
        } catch (e: IOException) {
            LogUtil.e(AppConfig.TAG, "socketConnectTime IOException: ${e.message}")
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to establish socket connection to $url:$port", e)
        } finally {
            socket?.let { s ->
                try {
                    if (!s.isClosed) {
                        s.close()
                    }
                } catch (closeEx: IOException) {
                }
            }
        }
        return -1
    }

    fun getRemoteIPInfo(): RemoteEndpointInfo? {
        val url = MmkvManager.decodeSettingsString(AppConfig.PREF_IP_API_URL)
            .takeIf { !it.isNullOrBlank() } ?: AppConfig.IP_API_URL

        val proxyUsername = SettingsManager.getSocksUsername()
        val proxyPassword = SettingsManager.getSocksPassword()
        val httpPort = SettingsManager.getHttpPort()
        if (httpPort == 0) return null
        val content = HttpUtil.getUrlContent(
            UrlContentRequest(
                url = url,
                timeout = 5000,
                httpPort = httpPort,
                proxyUsername = proxyUsername,
                proxyPassword = proxyPassword
            )
        ) ?: return null
        val ipInfo = JsonUtil.fromJsonSafe(content, IPAPIInfo::class.java) ?: return null

        val ip = listOf(
            ipInfo.ip,
            ipInfo.clientIp,
            ipInfo.ip_addr,
            ipInfo.query
        ).firstOrNull { !it.isNullOrBlank() }

        val country = listOf(
            ipInfo.country_code,
            ipInfo.country,
            ipInfo.countryCode,
            ipInfo.location?.country_code
        ).firstOrNull { !it.isNullOrBlank() }

        return RemoteEndpointInfo(
            country = country,
            ipAddress = ip,
        )
    }

    /** Result of one download speed test through the local proxy. */
    data class DownloadSpeed(val mbps: Double, val bytes: Long)

    /**
     * Measures download throughput through the local proxy inbound.
     *
     * Runs a direct HTTP request to the phone's own proxy port, so the traffic is tunnelled by the
     * running core exactly like a normal app download. Timing starts with the first body chunk.
     *
     * @param url The download speed test URL.
     * @param httpPort The local proxy inbound port.
     * @param isCancelled Polled while reading so cancelling the owning coroutine stops the transfer.
     * @return The measured throughput and the number of received body bytes.
     * @throws IOException If the URL or the inbound is unusable, or the request fails.
     */
    @Throws(IOException::class)
    fun measureDownloadSpeed(
        url: String,
        httpPort: Int,
        isCancelled: () -> Boolean = { false }
    ): DownloadSpeed {
        if (url.isBlank()) {
            throw IOException("Download speed test URL is empty")
        }
        if (httpPort <= 0) {
            throw IOException("Local proxy inbound is not available")
        }

        val sample = HttpUtil.downloadThroughput(
            request = UrlContentRequest(
                url = url,
                timeout = AppConfig.DOWNLOAD_SPEED_TEST_TIMEOUT_MILLIS,
                httpPort = httpPort,
                proxyUsername = SettingsManager.getSocksUsername(),
                proxyPassword = SettingsManager.getSocksPassword()
            ),
            maxBytes = AppConfig.DOWNLOAD_SPEED_TEST_MAX_BYTES.toLong(),
            maxMillis = AppConfig.DOWNLOAD_SPEED_TEST_MAX_MILLIS,
            isCancelled = isCancelled
        )
        return DownloadSpeed(
            mbps = computeDownloadMbps(sample.bytes, sample.elapsedMillis),
            bytes = sample.bytes
        )
    }

    /**
     * Converts a received byte count and its transfer duration to decimal megabits per second.
     *
     * @param bytes The number of received body bytes.
     * @param elapsedMillis The transfer duration in milliseconds.
     * @return The throughput in Mbps, or 0.0 when the sample holds no measurement.
     */
    internal fun computeDownloadMbps(bytes: Long, elapsedMillis: Long): Double {
        if (bytes <= 0L || elapsedMillis <= 0L) {
            return 0.0
        }
        return bytes * 8.0 / elapsedMillis / 1000.0
    }

    /**
     * Formats a throughput value for display: one decimal below 100 Mbps, whole numbers above.
     * The number is locale-neutral on purpose, the unit stays in the string resource.
     *
     * @param mbps The throughput in Mbps.
     * @return The formatted magnitude, or "0" when there is no measurement.
     */
    internal fun formatMbps(mbps: Double): String {
        if (mbps <= 0.0) {
            return "0"
        }
        val pattern = if (mbps >= 100.0) "%.0f" else "%.1f"
        return String.format(Locale.US, pattern, mbps)
    }
}
