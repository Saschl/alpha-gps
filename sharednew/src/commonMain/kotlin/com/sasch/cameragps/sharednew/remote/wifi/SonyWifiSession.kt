package com.sasch.cameragps.sharednew.remote.wifi

import androidx.compose.ui.graphics.ImageBitmap
import com.diamondedge.logging.logging
import com.sasch.cameragps.sharednew.remote.BulbExposure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The platform supplies network mechanics; Sony session behavior is shared. */
internal suspend fun openSonyWifiSession(
    connections: PtpIpConnectionFactory,
    scope: CoroutineScope,
    host: String,
    http: SonyLiveViewHttpTransport,
    imageStore: CameraImageStore,
    decodeThumbnail: (ByteArray) -> ImageBitmap?,
    decodePreview: (ByteArray) -> ImageBitmap?,
    networkLost: Flow<Unit> = emptyFlow(),
    releaseNetwork: () -> Unit = {},
): WifiRemoteConnection {
    val connection = SonyWifiConnection(
        connections, scope, host, http, imageStore,
        decodeThumbnail, decodePreview, networkLost, releaseNetwork
    )
    try {
        connection.open()
        return connection
    } catch (failure: Throwable) {
        withContext(NonCancellable) { connection.close() }
        throw failure
    }
}

/** Main-confined. A mode change owns both PTP channels, but keeps the camera network lease. */
private class SonyWifiConnection(
    private val connections: PtpIpConnectionFactory,
    scope: CoroutineScope,
    private val host: String,
    private val http: SonyLiveViewHttpTransport,
    private val store: CameraImageStore,
    private val decodeThumbnail: (ByteArray) -> ImageBitmap?,
    private val decodePreview: (ByteArray) -> ImageBitmap?,
    networkLost: Flow<Unit>,
    private val releaseNetwork: () -> Unit,
) : WifiRemoteConnection {
    private val log = logging("SonyWifiSession")

    // Kept alive through caller cancellation so CloseSession can still use its command queue.
    private val protocolScope = CoroutineScope(scope.coroutineContext + SupervisorJob())
    private val clientGuid = Random.nextBytes(16)
    private val disconnected = MutableStateFlow(false)
    private var current: Session? = null
    private var lossMonitor: Job? = null
    private var separateTransfer = false
    private var closed = false
    private var name = ""

    private inner class Session(
        val ptp: PtpIpOpenedSession,
        val ready: SonyPtpInitializationResult.Ready,
        val scope: CoroutineScope,
    ) {
        val transfer = SonyImageTransfer(
            ptp.commands,
            ready,
            decodeThumbnail,
            decodePreview,
            store
        )
        val postview = SonyPostViewDrain(ptp.commands, ready)
        val shutter = SonyPtpShutter(ptp.commands, ready, ptp.events)
        val selfTimer = SonySelfTimer(ptp.commands, ready)
        val preview = SonyLiveViewStream(ptp.commands, ready, ptp.events, http, postview = postview)
        val endpoint = SonyLiveViewEndpointResolver(ptp.commands, ready)

        suspend fun close() {
            try {
                try {
                    postview.close()
                } finally {
                    ptp.close()
                }
            } finally {
                scope.cancel()
            }
        }
    }

    suspend fun open() {
        replaceSession(SonySessionPurpose.RemoteShooting)
        val session = checkNotNull(current)
        name = session.ptp.camera.cameraName
        separateTransfer = session.ready.supportsSeparateTransferSession
    }

    override val cameraName: String get() = name
    override val canTransferImages: Boolean get() = separateTransfer || current?.transfer?.supported == true
    override val canConvertHeif: Boolean get() = store.canConvertHeif
    override val photoHandlesSurviveModeSwitch: Boolean get() = !separateTransfer
    override val canCapture: Boolean
        get() = current?.ready?.let { ready ->
            ready.purpose == SonySessionPurpose.RemoteShooting &&
                    ready.deviceInfo.supports(SonyPtpOperation.SDIO_CONTROL_DEVICE) &&
                    ready.extendedInfo.supportsControl(SonyPtpControlCode.HALF_PRESS) &&
                    ready.extendedInfo.supportsControl(SonyPtpControlCode.FULL_PRESS)
        } == true
    override val lost: Flow<Unit> = merge(networkLost, disconnected.filter { it }.map { })

    override suspend fun openPhotoBrowser(dateRange: PhotoDateRange?): CameraPhotoPage {
        if (separateTransfer && current?.ready?.purpose != SonySessionPurpose.ImageTransfer) {
            replaceSession(SonySessionPurpose.ImageTransfer)
        }
        return checkNotNull(current).transfer.openBrowser(dateRange)
    }

    override suspend fun photoPage(offset: Int) = checkNotNull(current).transfer.page(offset)
    override suspend fun photoThumbnail(handle: Long) =
        checkNotNull(current).transfer.thumbnail(handle)

    override suspend fun photoPreview(handle: Long) = checkNotNull(current).transfer.preview(handle)
    override suspend fun downloadPhoto(
        handle: Long, format: WifiPhotoDownloadFormat,
        onProgress: (WifiImageTransferState) -> Unit
    ) =
        checkNotNull(current).transfer.download(handle, format, onProgress)

    override suspend fun closePhotoBrowser() {
        current?.transfer?.closeBrowser()
        if (separateTransfer && current?.ready?.purpose != SonySessionPurpose.RemoteShooting) {
            replaceSession(SonySessionPurpose.RemoteShooting)
        }
    }

    override suspend fun prepareToDisconnect() {
        current?.transfer?.closeBrowser()
    }

    override val images = flow {
        val session = checkNotNull(current)
        check(session.ready.purpose == SonySessionPurpose.RemoteShooting)
        log.d { "Wi-Fi live view resolving camera endpoint" }
        emitAll(session.preview.images(session.endpoint.resolve(host)))
    }

    override val canCaptureBulb: Boolean get() = canCapture

    override suspend fun captureBulb(exposure: BulbExposure): WifiCaptureStatus =
        captureWithBulb(exposure)

    override suspend fun capture(onFocusing: (Boolean) -> Unit) = captureWithBulb(null, onFocusing)

    override suspend fun readSelfTimer() = current?.selfTimer?.read()
    override suspend fun setSelfTimer(seconds: Int) =
        current?.selfTimer?.select(seconds) == true

    private suspend fun captureWithBulb(
        exposure: BulbExposure?,
        onFocusing: (Boolean) -> Unit = {}
    ): WifiCaptureStatus {
        if (!canCapture) return WifiCaptureStatus.Rejected
        val captureStarted = TimeSource.Monotonic.markNow()
        val session = checkNotNull(current)
        val lease = session.postview.acquire()
        log.d {
            "Wi-Fi capture postview mode=${lease.mode} " +
                    "destination=${lease.destination?.toString(16)}"
        }
        if (lease.mode == SonyPostViewLeaseMode.Failed) {
            log.w {
                "Wi-Fi capture not started; postview initialization failed: ${lease.failure} " +
                        "elapsedMs=${captureStarted.elapsedNow().inWholeMilliseconds}"
            }
            return WifiCaptureStatus.Rejected
        }
        if (!lease.draining) {
            val result = captureWithShutter(session, exposure, onFocusing)
            val status = result.toWifiStatus()
            log.d {
                "Wi-Fi capture completed mode=${lease.mode} result=$result status=$status " +
                        "elapsedMs=${captureStarted.elapsedNow().inWholeMilliseconds}"
            }
            return status
        }

        try {
            when (val drained = lease.drainBeforeCapture()) {
                is SonyPostViewDrainResult.Drained -> log.d {
                    "Wi-Fi pre-capture postview drain complete; objects=${drained.objects} bytes=${drained.bytes}"
                }

                else -> {
                    log.w {
                        "Wi-Fi capture not started; pre-capture postview drain failed: $drained " +
                                "elapsedMs=${captureStarted.elapsedNow().inWholeMilliseconds}"
                    }
                    return WifiCaptureStatus.Rejected
                }
            }
            var postDrain: SonyPostViewDrainResult? = null
            val result = captureWithShutter(session, exposure, onFocusing) {
                val drained = lease.drainAfterCapture()
                postDrain = drained
                // A failed drain makes the camera state uncertain now; do not wait for an event
                // timeout or issue another shutter command.
                drained !is SonyPostViewDrainResult.Failed
            }
            val status = result.toWifiStatus()
            val finalStatus = when (val drained = postDrain) {
                is SonyPostViewDrainResult.Failed -> {
                    log.w { "Wi-Fi post-capture drain failed; shutter state is uncertain: ${drained.reason}" }
                    WifiCaptureStatus.Uncertain
                }

                SonyPostViewDrainResult.NoObject -> {
                    log.w { "Wi-Fi post-capture found no object; shutter result=$result status=$status" }
                    if (status == WifiCaptureStatus.Captured) WifiCaptureStatus.Uncertain else status
                }

                is SonyPostViewDrainResult.Drained -> {
                    log.d {
                        "Wi-Fi post-capture drain complete; objects=${drained.objects} " +
                                "bytes=${drained.bytes}"
                    }
                    status
                }

                else -> status
            }
            log.d {
                "Wi-Fi capture completed result=$result postDrain=$postDrain " +
                        "status=$finalStatus elapsedMs=${captureStarted.elapsedNow().inWholeMilliseconds}"
            }
            return finalStatus
        } finally {
            withContext(NonCancellable) { lease.release() }
        }
    }

    private suspend fun captureWithShutter(
        session: Session,
        exposure: BulbExposure?,
        onFocusing: (Boolean) -> Unit,
        afterExposure: (suspend () -> Boolean)? = null,
    ) = session.shutter.captureStill(
        exposure,
        session.selfTimer.selectedSeconds,
        afterExposure,
        onFocusing,
    )

    private fun SonyPtpCaptureResult.toWifiStatus() = when (this) {
        SonyPtpCaptureResult.FocusUnconfirmed -> WifiCaptureStatus.FocusUnconfirmed
        SonyPtpCaptureResult.CaptureEventObserved -> WifiCaptureStatus.Captured
        SonyPtpCaptureResult.StoppedBeforeExposure -> WifiCaptureStatus.Idle
        is SonyPtpCaptureResult.Rejected, SonyPtpCaptureResult.Unsupported -> WifiCaptureStatus.Rejected
        else -> WifiCaptureStatus.Uncertain
    }

    override suspend fun turnOffWifi(): WifiShutdownStatus = current?.let {
        SonyWifiShutdown(it.ptp.commands, it.ready).request()
    } ?: WifiShutdownStatus.Unavailable

    private suspend fun replaceSession(purpose: SonySessionPurpose) {
        check(!closed)
        log.i { "Wi-Fi PTP switching to $purpose" }
        // Detach before closing: an intentional EOF must not tear down the network owner.
        val previous = current
        current = null
        withContext(NonCancellable) {
            try {
                lossMonitor?.cancelAndJoin()
            } finally {
                lossMonitor = null
                previous?.close()
            }
        }
        currentCoroutineContext().ensureActive()
        val sessionScope =
            CoroutineScope(protocolScope.coroutineContext + SupervisorJob(protocolScope.coroutineContext[Job]))
        var opened: PtpIpOpenedSession? = null
        try {
            val session = withTimeout(45.seconds) {
                val ptp =
                    PtpIpSessionOpener(connections, sessionScope).open(clientGuid, "Alpha GPS")
                        ?: throw WifiRemoteConnectException(WifiRemoteFailure.CameraUnavailable)
                opened = ptp
                val ready = when (val init = ptp.initializeSony(purpose)) {
                    is SonyPtpInitializationResult.Ready -> init
                    is SonyPtpInitializationResult.Rejected -> {
                        log.w { "Wi-Fi Sony initialization rejected: $init" }
                        throw WifiRemoteConnectException(WifiRemoteFailure.CameraRefused)
                    }

                    else -> {
                        log.w { "Wi-Fi Sony initialization failed: $init" }
                        throw WifiRemoteConnectException(WifiRemoteFailure.ProtocolError)
                    }
                }
                log.i { "Wi-Fi Sony initialized: $ready" }
                Session(ptp, ready, sessionScope)
            }
            current = session
            lossMonitor = protocolScope.launch(start = CoroutineStart.UNDISPATCHED) {
                session.ptp.events.isClosed.first { it }
                if (current === session && !closed) disconnected.value = true
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try {
                    opened?.close()
                } finally {
                    sessionScope.cancel()
                }
            }
            throw failure
        }
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        val session = current
        current = null
        withContext(NonCancellable) {
            lossMonitor?.cancelAndJoin()
            try { session?.close() }
            finally { protocolScope.cancel(); releaseNetwork() }
        }
    }
}
