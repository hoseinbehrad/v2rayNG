package com.v2ray.ang.dto

import java.io.Serializable

/**
 * Result of one download speed test, sent from the core daemon to the UI.
 *
 * @param guid The tested server GUID.
 * @param mbps The measured throughput in Mbps, or a negative value when the test failed.
 * @param errorMessage The failure description, empty on success.
 */
data class DownloadSpeedTestResult(
    val guid: String,
    val mbps: Double,
    val errorMessage: String = "",
) : Serializable
