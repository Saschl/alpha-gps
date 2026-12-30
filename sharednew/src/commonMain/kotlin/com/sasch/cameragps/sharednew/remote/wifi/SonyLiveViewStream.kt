package com.sasch.cameragps.sharednew.remote.wifi

import androidx.compose.ui.graphics.ImageBitmap
import com.diamondedge.logging.logging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.compose.resources.decodeToImageBitmap
import kotlin.time.Duration.Companion.milliseconds

internal interface SonyLiveViewByteStream {
    /** Each chunk is owned by the caller and bounded to 64 KiB. Null means EOF. */
    suspend fun read(): ByteArray?
    suspend fun close()
}

internal fun interface SonyLiveViewHttpTransport {
    suspend fun open(endpoint: SonyLiveViewEndpoint): SonyLiveViewByteStream
}

internal class SonyLiveViewHttpStatus(val status: Int) : Exception("Live-view HTTP status $status")

/** Collect on the session's Main.immediate scope. Leaving collection releases preview controls. */
internal class SonyLiveViewStream(
    private val commands: PtpIpCommandQueue,
    private val capabilities: SonyPtpInitializationResult.Ready,
    private val events: PtpIpEventMonitor,
    private val http: SonyLiveViewHttpTransport,
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val postview: SonyPostViewDrain? = null,
) {
    private val log = logging()
    private var collecting = false

    fun images(endpoint: SonyLiveViewEndpoint): Flow<ImageBitmap> = frames(endpoint).map { frame ->
        withContext(decodeDispatcher) {
            frame.imageBytes.decodeToImageBitmap().also {
                require(it.width == frame.width && it.height == frame.height) { "Invalid decoded image size" }
            }
        }
    }

    fun frames(endpoint: SonyLiveViewEndpoint): Flow<SonyLiveViewFrame> = flow {
        coroutineScope {
            check(!collecting) { "Live view is already running" }
            val enableControls = capabilities.isRemoteWithTransfer
            require(!enableControls || (capabilities.deviceInfo.supports(SonyPtpOperation.SDIO_CONTROL_DEVICE) &&
                capabilities.extendedInfo.supportsControl(SonyPtpControlCode.LIVE_VIEW_ENABLE))) {
                "Camera does not advertise live view"
            }
            collecting = true
            var stream: SonyLiveViewByteStream? = null
            var postviewLease: SonyPostViewLease? = null
            var postviewDisableAttempted = false
            var liveviewAttempted = false
            val eventWatcher = launch {
                events.isClosed.first { it }
                error("Live-view event channel closed")
            }
            try {
                postviewLease = postview?.acquire()
                if (enableControls && capabilities.extendedInfo.supportsControl(POSTVIEW_ENABLE) &&
                    (postview == null ||
                            postviewLease?.mode == SonyPostViewLeaseMode.Unsupported ||
                            postviewLease?.mode == SonyPostViewLeaseMode.CameraOnly)
                ) {
                    postviewDisableAttempted = true
                    // Fallback for cameras without a safe drain policy. This never changes d222.
                    if (postview == null) control(POSTVIEW_ENABLE, false, mandatory = true)
                    else postview.disableLegacyFallback("before live view")
                }
                if (enableControls) {
                    liveviewAttempted = true
                    check(accepted(control(SonyPtpControlCode.LIVE_VIEW_ENABLE, true))) { "Live-view enable failed" }
                }
                log.d { "Wi-Fi live view opening HTTP stream; enableControls=$enableControls" }
                val opened = openWithRetry(endpoint)
                stream = opened
                log.d { "Wi-Fi live-view HTTP ready; waiting for first frame" }
                val decoder = SonyLiveViewFrameDecoder()
                while (true) {
                    val frames = withTimeout(10_000.milliseconds) {
                        var decoded = emptyList<SonyLiveViewFrame>()
                        while (decoded.isEmpty()) {
                            val chunk = opened.read() ?: error("Live-view stream closed")
                            require(chunk.isNotEmpty() && chunk.size <= 64 * 1024) { "Invalid live-view chunk" }
                            decoded = withContext(decodeDispatcher) { decoder.feed(chunk) }
                        }
                        decoded
                    }
                    for (frame in frames) emit(frame)
                }
            } finally {
                eventWatcher.cancel()
                withContext(NonCancellable) {
                    try {
                        stream?.close()
                    } finally {
                        try {
                            if (liveviewAttempted) control(
                                SonyPtpControlCode.LIVE_VIEW_ENABLE,
                                false,
                                mandatory = true
                            )
                        } finally {
                            try {
                                if (postviewDisableAttempted) {
                                    if (postview == null) control(
                                        POSTVIEW_ENABLE,
                                        false,
                                        mandatory = true
                                    )
                                    else postview.disableLegacyFallback("after live view")
                                }
                            } finally {
                                try {
                                    postviewLease?.release()
                                } finally {
                                    collecting = false
                                }
                            }
                        }
                    }
                }
            }
        }
    }.buffer(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private suspend fun openWithRetry(endpoint: SonyLiveViewEndpoint): SonyLiveViewByteStream {
        var opened: SonyLiveViewByteStream? = null
        try {
            return withTimeout(15_000.milliseconds) {
                repeat(3) { attempt ->
                    try {
                        val stream = http.open(endpoint)
                        opened = stream
                        return@withTimeout stream
                    } catch (failure: SonyLiveViewHttpStatus) {
                        log.w { "Wi-Fi live-view HTTP attempt=${attempt + 1} status=${failure.status}" }
                        if (failure.status != 503 || attempt == 2) throw failure
                        delay(500.milliseconds)
                    }
                }
                error("Live-view open failed")
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { opened?.close() }
            throw failure
        }
    }

    private suspend fun control(
        code: Int,
        down: Boolean,
        mandatory: Boolean = false,
    ): PtpIpTransactionResult {
        val params = if ((capabilities.vendorCodeVersion ?: 0) >= 310) listOf(code.toLong(), 1L)
        else listOf(code.toLong())
        return commands.executeDataOut(SonyPtpOperation.SDIO_CONTROL_DEVICE, params,
            byteArrayOf(if (down) 2 else 1, 0), operationTimeoutMs = 3_000,
            mandatory = mandatory
        ).also {
            log.d { "Wi-Fi live-view control=0x${code.toString(16)} enabled=$down ${it.diagnosticSummary()}" }
        }
    }

    private fun accepted(result: PtpIpTransactionResult) =
        result is PtpIpTransactionResult.Response && result.response.code == 0x2001

    private companion object { const val POSTVIEW_ENABLE = 0xd312 }
}
