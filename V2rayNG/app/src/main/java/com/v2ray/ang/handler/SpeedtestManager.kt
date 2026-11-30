package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.IPAPIInfo
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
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
     * @throws IOException If the URL or the inbound is unusable, the request fails, or the
     * received data is too small or too short to be a measurement.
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

        val dataCapBytes = SettingsManager.getDownloadSpeedTestDataCapBytes()
        val sample = HttpUtil.downloadThroughput(
            request = UrlContentRequest(
                url = url,
                timeout = AppConfig.DOWNLOAD_SPEED_TEST_TIMEOUT_MILLIS,
                httpPort = httpPort,
                proxyUsername = SettingsManager.getSocksUsername(),
                proxyPassword = SettingsManager.getSocksPassword()
            ),
            maxBytes = dataCapBytes,
            maxMillis = AppConfig.DOWNLOAD_SPEED_TEST_MAX_MILLIS,
            isCancelled = isCancelled
        )
        requireValidDownloadSample(sample, dataCapBytes)
        return DownloadSpeed(
            mbps = computeDownloadMbps(sample.bytes, sample.elapsedMillis),
            bytes = sample.bytes
        )
    }

    /** Result of one batch download speed test: the reported throughput and received bytes. */
    data class PeakDownloadSpeed(val mbps: Double, val bytes: Long)

    /**
     * Measures download throughput for the batch test through the loopback inbound of the
     * per-server core started by [com.v2ray.ang.service.DownloadSpeedBatchWorker].
     *
     * The reported value is the larger of the best complete 1-second window and the
     * whole-transfer average: a run that ends before one window completes still has a real
     * average, and one stalled window must not hide it.
     *
     * @param url The download speed test URL.
     * @param httpPort The loopback SOCKS inbound port of the per-server core.
     * @param isCancelled Polled while reading so cancelling the owning coroutine stops the transfer.
     * @return The reported throughput and the number of received body bytes.
     * @throws IOException If the URL or the inbound is unusable, the request fails, or the
     * received data is too small or too short to be a measurement.
     */
    @Throws(IOException::class)
    fun measureDownloadSpeedPeak(
        url: String,
        httpPort: Int,
        isCancelled: () -> Boolean = { false }
    ): PeakDownloadSpeed {
        if (url.isBlank()) {
            throw IOException("Download speed test URL is empty")
        }
        if (httpPort <= 0) {
            throw IOException("Local proxy inbound is not available")
        }

        val dataCapBytes = SettingsManager.getDownloadSpeedTestDataCapBytes()
        val sample = HttpUtil.downloadThroughput(
            request = UrlContentRequest(
                url = url,
                timeout = AppConfig.DOWNLOAD_SPEED_TEST_TIMEOUT_MILLIS,
                httpPort = httpPort
            ),
            maxBytes = dataCapBytes,
            maxMillis = AppConfig.DOWNLOAD_SPEED_TEST_MAX_MILLIS,
            isCancelled = isCancelled,
            proxyType = Proxy.Type.SOCKS
        )
        requireValidDownloadSample(sample, dataCapBytes)
        return PeakDownloadSpeed(
            mbps = resolveDownloadMbps(sample.bytes, sample.elapsedMillis, sample.peakMbps),
            bytes = sample.bytes
        )
    }

    /**
     * Chooses the throughput to report for one batch sample.
     *
     * @param bytes The number of received body bytes.
     * @param elapsedMillis The transfer duration in milliseconds.
     * @param peakMbps The best complete sampling window, or 0.0 when none completed.
     * @return The larger of the peak window throughput and the whole-transfer average, so a
     * stalled window cannot hide a valid average.
     */
    internal fun resolveDownloadMbps(bytes: Long, elapsedMillis: Long, peakMbps: Double): Double =
        maxOf(peakMbps, computeDownloadMbps(bytes, elapsedMillis))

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
     * Whether a sample still describes the measured link.
     *
     * Fewer than [AppConfig.DOWNLOAD_SPEED_TEST_MIN_BYTES] received bytes are an error page or a
     * truncated body, not a speed. A transfer shorter than
     * [AppConfig.DOWNLOAD_SPEED_TEST_MIN_MILLIS] cannot fill a sampling window, so it counts only
     * when it read the whole configured data cap, which is a real result of a fast link.
     *
     * @param sample The measured sample.
     * @param dataCapBytes The data cap the transfer was allowed to read.
     * @return true when the sample may be reported as a measured speed.
     */
    internal fun isDownloadSampleValid(sample: HttpUtil.ThroughputSample, dataCapBytes: Long): Boolean {
        if (sample.bytes < AppConfig.DOWNLOAD_SPEED_TEST_MIN_BYTES) {
            return false
        }
        return sample.elapsedMillis >= AppConfig.DOWNLOAD_SPEED_TEST_MIN_MILLIS ||
            sample.bytes >= dataCapBytes
    }

    /**
     * Rejects a sample that would only report a placeholder as a measured speed.
     *
     * @param sample The measured sample.
     * @param dataCapBytes The data cap the transfer was allowed to read.
     * @throws IOException If the sample is too small or too short to be a measurement.
     */
    @Throws(IOException::class)
    private fun requireValidDownloadSample(sample: HttpUtil.ThroughputSample, dataCapBytes: Long) {
        if (isDownloadSampleValid(sample, dataCapBytes)) {
            return
        }
        LogUtil.w(
            AppConfig.TAG,
            "Download speed test rejected the sample: bytes=${sample.bytes}, elapsedMillis=${sample.elapsedMillis}, dataCapBytes=$dataCapBytes"
        )
        throw IOException("Received too little data to measure the speed")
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
