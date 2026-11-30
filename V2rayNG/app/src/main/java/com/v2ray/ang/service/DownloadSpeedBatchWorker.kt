package com.v2ray.ang.service

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.dto.DownloadSpeedBatchEvent
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import libv2ray.CoreController
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Worker that measures the download speed of every server of one group.
 *
 * Each server gets its own core controller and its own loopback SOCKS port, so a slow profile
 * cannot block the rest of the list and the running service is never restarted or reconfigured.
 * The batch is strictly sequential and stays on one thread, which keeps every native start/stop
 * pair ordered and lets the loop be stopped by the thread that started it.
 *
 * @param guids The servers to measure, in list order.
 * @param onEvent Receives progress, results, and the final finish event.
 */
internal class DownloadSpeedBatchWorker(
    private val context: Context,
    private val guids: List<String>,
    private val onEvent: (DownloadSpeedBatchEvent) -> Unit,
) {
    private val job = SupervisorJob()
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(job + dispatcher + CoroutineName("DownloadSpeedBatchWorker"))

    fun start() {
        scope.launch {
            try {
                runBatch()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Download speed batch stopped unexpectedly", error)
            } finally {
                close()
            }
        }
    }

    fun cancel() {
        job.cancel()
    }

    private suspend fun runBatch() {
        val url = SettingsManager.getDownloadSpeedTestUrl()
        val controller = CoreNativeManager.newCoreController()
        val isCancelled = { !scope.isActive }
        var finished = 0
        for (guid in guids) {
            if (!currentCoroutineContext().isActive) break
            onEvent(measure(controller, guid, url, isCancelled))
            finished++
            onEvent(DownloadSpeedBatchEvent.Progress("$finished / ${guids.size}"))
        }
        if (currentCoroutineContext().isActive) {
            onEvent(DownloadSpeedBatchEvent.Finish)
        }
    }

    private fun measure(
        controller: CoreController,
        guid: String,
        url: String,
        isCancelled: () -> Boolean,
    ): DownloadSpeedBatchEvent.Result {
        val port = try {
            Utils.findRandomFreePort()
        } catch (error: IOException) {
            LogUtil.e(AppConfig.TAG, "Download speed batch found no free port", error)
            return failure(guid, error.message.orEmpty())
        }

        val config = CoreConfigManager.getV2rayConfig4DownloadSpeedBatch(context, guid, port)
        if (!config.status) {
            return failure(guid, config.errorMessage)
        }

        return try {
            controller.startLoop(config.content, 0)
            if (!controller.isRunning) {
                failure(guid, "Core failed to start")
            } else {
                val speed = SpeedtestManager.measureDownloadSpeedPeak(url, port, isCancelled)
                if (speed.bytes <= 0L || speed.mbps <= 0.0) {
                    failure(guid, "no data received")
                } else {
                    DownloadSpeedBatchEvent.Result(guid, speed.mbps)
                }
            }
        } catch (error: Exception) {
            failure(guid, error.message.orEmpty(), error)
        } finally {
            stopLoop(controller)
        }
    }

    /**
     * Failures reach the list only as a negative value, so the reason is logged with the server
     * GUID and the failed phase and never shown as prose.
     */
    private fun failure(
        guid: String,
        reason: String,
        error: Throwable? = null,
    ): DownloadSpeedBatchEvent.Result {
        val message = "Download speed batch: measurement failed, server=$guid, reason=$reason"
        if (error != null) {
            LogUtil.e(AppConfig.TAG, message, error)
        } else {
            LogUtil.w(AppConfig.TAG, message)
        }
        return DownloadSpeedBatchEvent.Result(guid, AppConfig.DOWNLOAD_SPEED_TEST_FAILED_MBPS, reason)
    }

    private fun stopLoop(controller: CoreController) {
        try {
            controller.stopLoop()
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "Download speed batch failed to stop the core loop", error)
        }
    }

    private fun close() {
        try {
            dispatcher.close()
        } catch (_: Throwable) {
            // ignore
        }
    }
}
