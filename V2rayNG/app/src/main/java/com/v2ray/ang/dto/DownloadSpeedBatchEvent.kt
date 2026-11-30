package com.v2ray.ang.dto

sealed class DownloadSpeedBatchEvent {

    /** Progress update after one server finished, formatted as finished over total. */
    data class Progress(val text: String) : DownloadSpeedBatchEvent()

    /**
     * One server result is available.
     *
     * @param mbps The reported throughput, negative when the test failed.
     * @param errorMessage What failed; logged only, because the list shows the failure mark.
     */
    data class Result(
        val guid: String,
        val mbps: Double,
        val errorMessage: String = "",
    ) : DownloadSpeedBatchEvent()

    /** Every server of the batch was measured, or the run was cancelled. */
    data object Finish : DownloadSpeedBatchEvent()
}
