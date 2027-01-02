package com.sasch.cameragps.sharednew.remote.wifi

import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.ui.graphics.ImageBitmap
import com.diamondedge.logging.logging
import com.sasch.cameragps.sharednew.bluetooth.BleSessionPhase
import com.sasch.cameragps.sharednew.bluetooth.session.CameraSessionRegistry
import com.sasch.cameragps.sharednew.remote.BulbExposure
import com.sasch.cameragps.sharednew.remote.BulbPhase
import com.sasch.cameragps.sharednew.remote.SelfTimerControls
import com.sasch.cameragps.sharednew.remote.SelfTimerDelay
import com.sasch.cameragps.sharednew.remote.SelfTimerSoundPlayer
import com.sasch.cameragps.sharednew.remote.ShutterControls
import com.sasch.cameragps.sharednew.remote.bulbDurationSeconds
import com.sasch.cameragps.sharednew.remote.selfTimerDurationSeconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val previewRetryDelays = listOf(
    500.milliseconds, 1.seconds, 2.seconds, 4.seconds, 8.seconds, 15.seconds, 30.seconds
)

internal interface WifiRemoteConnection {
    val cameraName: String
    val canCapture: Boolean
    val canCaptureBulb: Boolean get() = false
    suspend fun captureBulb(exposure: BulbExposure): WifiCaptureStatus = WifiCaptureStatus.Rejected
    suspend fun captureBulbWithConfirmation(
        exposure: BulbExposure,
        onConfirmed: () -> Unit = {},
    ): WifiCaptureStatus = captureBulb(exposure)
    val canTransferImages: Boolean get() = false
    val canConvertHeif: Boolean get() = false
    val photoHandlesSurviveModeSwitch: Boolean get() = true
    suspend fun openPhotoBrowser(dateRange: PhotoDateRange? = null): CameraPhotoPage = error("Photo browsing unavailable")
    suspend fun photoPage(offset: Int): CameraPhotoPage = error("Photo browsing unavailable")
    suspend fun photoThumbnail(handle: Long): ImageBitmap? = null
    suspend fun photoPreview(handle: Long): ImageBitmap? = null
    suspend fun downloadPhoto(
        handle: Long,
        format: WifiPhotoDownloadFormat,
        onProgress: (WifiImageTransferState) -> Unit
    ): WifiImageTransferState =
        WifiImageTransferState(WifiImageTransferStatus.Failed)

    suspend fun closePhotoBrowser() {}

    /** End transfer mode and restore camera state before Wi-Fi shutdown. */
    val prepareToDisconnectTimeoutMs: Long get() = 5_000
    suspend fun prepareToDisconnect() = closePhotoBrowser()
    val images: Flow<ImageBitmap>
    val lost: Flow<Unit>
    suspend fun capture(onFocusing: (Boolean) -> Unit = {}): WifiCaptureStatus
    suspend fun captureWithConfirmation(
        onFocusing: (Boolean) -> Unit = {},
        onConfirmed: () -> Unit = {},
    ): WifiCaptureStatus = capture(onFocusing)

    /** Delays this camera runs by itself plus the one it uses now; null when it cannot say. */
    suspend fun readSelfTimer(): WifiSelfTimerCapability? = null

    /** Selects the camera's own delay; 0 turns it off. */
    suspend fun setSelfTimer(seconds: Int): Boolean = false
    suspend fun turnOffWifi(): WifiShutdownStatus = WifiShutdownStatus.NotRequested
    suspend fun close()
}

internal fun interface WifiRemoteConnector {
    val supportsAddressDiscovery: Boolean get() = false

    /** A blank host requests address discovery when supported. */
    suspend fun open(host: String, scope: CoroutineScope): WifiRemoteConnection
}

internal fun interface WifiAutomaticConnector {
    suspend fun open(identifier: String, scope: CoroutineScope, onPhase: (WifiRemotePhase) -> Unit): WifiRemoteConnection
}

internal interface WifiManualSetupConnector {
    suspend fun prepare(identifier: String): CameraWifiCredentials?
    suspend fun open(
        credentials: CameraWifiCredentials,
        scope: CoroutineScope
    ): WifiRemoteConnection
}

internal class WifiRemoteConnectException(
    val failure: WifiRemoteFailure,
    cause: Throwable? = null
) :
    Exception("Wi-Fi remote connection failed", cause)

data class WifiPhotoPreview(
    val handle: Long,
    val image: ImageBitmap? = null,
    val loading: Boolean = true
)

/** App-owned, Main.immediate-confined. Images stay separate from per-camera session state. */
class WifiRemoteController internal constructor(
    private val scope: CoroutineScope,
    private val registry: CameraSessionRegistry,
    private val connector: WifiRemoteConnector,
    private val claimControls: suspend (String) -> Unit,
    private val releaseControls: (String) -> Unit,
    private val automaticConnector: WifiAutomaticConnector? = null,
    private val manualSetupConnector: WifiManualSetupConnector? = null,
    private val selfTimerSound: SelfTimerSoundPlayer? = null,
    private val selfTimerTimeSource: TimeSource = TimeSource.Monotonic,
) : ShutterControls, SelfTimerControls {
    private val log = logging()
    private var attempt = 0
    val supportsAutomaticConnection get() = automaticConnector != null
    val supportsManualSetup get() = manualSetupConnector != null
    val supportsAddressDiscovery get() = connector.supportsAddressDiscovery
    val sessions = registry.sessions
    private val _image = MutableStateFlow<ImageBitmap?>(null)
    val image = _image.asStateFlow()
    private val _owner = MutableStateFlow<String?>(null)
    val owner = _owner.asStateFlow()
    private var job: Job? = null
    private var thumbnailCache = linkedMapOf<Long, ImageBitmap>()
    private val _photoPreview = MutableStateFlow<WifiPhotoPreview?>(null)
    val photoPreview = _photoPreview.asStateFlow()
    private var photoPreviewJob: Job? = null
    private var sessionScope: CoroutineScope? = null
    private var activeConnection: WifiRemoteConnection? = null
    private var previewJob: Job? = null
    private var photoJob: Job? = null
    private var captureRequests: Channel<CaptureRequest>? = null
    private var bulbExposure: BulbExposure? = null
    private var selfTimerDelay: SelfTimerDelay? = null
    private var manualJoin: CompletableDeferred<Unit>? = null

    /** One queued shutter request plus any delay the phone still has to count down for it. */
    private class CaptureRequest(val exposure: BulbExposure?, val countdown: SelfTimerDelay?)

    fun connect(identifier: String, host: String) {
        start(identifier, WifiRemotePhase.OpeningSession) { _, sessionScope ->
            connector.open(host.trim(), sessionScope)
        }
    }

    fun connectAutomatically(identifier: String) {
        val automatic = automaticConnector ?: return
        start(identifier, WifiRemotePhase.PreparingCamera) { id, sessionScope ->
            automatic.open(id, sessionScope) { phase ->
                log.i { "Wi-Fi remote attempt=$attempt phase=$phase" }
                if (registry.get(id)?.wifiRemote?.phase != WifiRemotePhase.Closing) {
                    registry.updateWifiRemote(id, WifiRemoteState(phase = phase))
                }
            }
        }
    }

    fun prepareManualConnection(identifier: String) {
        val setup = manualSetupConnector ?: return
        start(identifier, WifiRemotePhase.PreparingCamera) { id, sessionScope ->
            val credentials = setup.prepare(id)
                ?: throw WifiRemoteConnectException(WifiRemoteFailure.CameraSetupFailed)
            currentCoroutineContext().ensureActive()
            val joined = CompletableDeferred<Unit>()
            manualJoin = joined
            try {
                registry.updateWifiRemote(
                    id, WifiRemoteState(
                        phase = WifiRemotePhase.AwaitingManualNetwork, manualNetwork = credentials
                    )
                )
                log.i { "Wi-Fi remote attempt=$attempt waiting for manual network join" }
                joined.await()
                setup.open(credentials, sessionScope)
            } finally {
                manualJoin = null
            }
        }
    }

    fun continueManualConnection(identifier: String) {
        if (_owner.value.equals(identifier, true) &&
            registry.get(identifier)?.wifiRemote?.phase == WifiRemotePhase.AwaitingManualNetwork
        ) {
            registry.updateWifiRemote(
                identifier,
                WifiRemoteState(phase = WifiRemotePhase.OpeningSession)
            )
            manualJoin?.complete(Unit)
        }
    }

    private fun start(identifier: String, phase: WifiRemotePhase,
                      open: suspend (String, CoroutineScope) -> WifiRemoteConnection) {
        if (registry.get(identifier)?.bulbTimer?.active == true) return
        if (job != null) {
            log.w { "Wi-Fi remote connect ignored: previous attempt=$attempt is still active or closing" }
            return
        }
        attempt++
        log.i { "Wi-Fi remote attempt=$attempt starting phase=$phase" }
        val id = identifier.uppercase()
        if (registry.get(id) == null) registry.upsert(id) { it.copy(phase = BleSessionPhase.Disconnected) }
        _owner.value = id
        _image.value = null
        registry.updateWifiRemote(id, WifiRemoteState(phase = phase))
        var entered = false
        val connecting = scope.launch(start = CoroutineStart.LAZY) {
            entered = true
            runSession(id, open)
        }
        job = connecting
        connecting.invokeOnCompletion {
            if (!entered && job === connecting) {
                registry.updateWifiRemote(id, WifiRemoteState())
                _owner.value = null
                job = null
            }
        }
        connecting.start()
    }

    override fun capture(identifier: String): Boolean = requestCapture(identifier, null)

    override fun startBulbTimer(identifier: String, seconds: Int): Boolean {
        require(seconds in bulbDurationSeconds)
        if (activeConnection?.canCaptureBulb != true) return false
        val exposure = BulbExposure(seconds, { state ->
            registry.updateIfPresent(identifier) { it.copy(bulbTimer = state) }
        })
        return requestCapture(identifier, exposure)
    }

    override fun stopBulbTimer(identifier: String) {
        if (!_owner.value.equals(identifier, true)) return
        val exposure = bulbExposure ?: return
        exposure.stop()
        selfTimerDelay?.stop()
    }

    private fun requestCapture(identifier: String, exposure: BulbExposure?): Boolean {
        val id = identifier.uppercase()
        val state = registry.get(id)?.wifiRemote ?: return false
        if (_owner.value != id || state.phase != WifiRemotePhase.Ready || !state.canCaptureStill ||
            state.capture.active || state.photoBrowser.open || photoJob != null
        ) return false
        // A delay the camera owns is already set there; only an app delay has to be counted here.
        val countdown = state.selfTimer.takeIf { it.seconds > 0 && !it.usesCamera }
            ?.let {
                SelfTimerDelay(
                    seconds = it.seconds,
                    publish = { left: Int -> publishCountdown(id, left) },
                    timeSource = selfTimerTimeSource,
                    onTick = {
                        try {
                            selfTimerSound?.let { sound ->
                                if (sound.isEnabled()) sound.play()
                            }
                        } catch (error: Exception) {
                            log.w(error) { "Wi-Fi self-timer sound failed" }
                        }
                    },
                )
            }
        registry.updateWifiRemote(
            id,
            state.copy(
                capture = WifiCaptureStatus.Shooting,
                imageTransfer = WifiImageTransferState()
            )
        )
        bulbExposure = exposure
        selfTimerDelay = countdown
        exposure?.phase(BulbPhase.Starting)
        if (captureRequests?.trySend(CaptureRequest(exposure, countdown))?.isSuccess != true) {
            registry.updateWifiRemote(id, state)
            bulbExposure = null
            selfTimerDelay = null
            exposure?.phase(BulbPhase.Failed)
            return false
        }
        return true
    }

    override fun selectSelfTimer(identifier: String, seconds: Int) {
        require(seconds in 0..selfTimerDurationSeconds.last) { "Unsupported self timer delay" }
        val id = identifier.uppercase()
        val state = registry.get(id)?.wifiRemote ?: return
        val connection = activeConnection ?: return
        if (_owner.value != id || state.phase != WifiRemotePhase.Ready || state.selfTimer.pending ||
            state.capture.active || state.photoBrowser.open || photoJob != null
        ) return
        val onCamera = seconds in state.selfTimer.cameraSeconds
        scope.launch {
            var usesCamera = onCamera
            if (onCamera) {
                if (!writeSelfTimer(connection, seconds)) {
                    log.w { "Wi-Fi remote attempt=$attempt camera declined $seconds seconds; counting it down in the app" }
                    usesCamera = false
                }
            } else if (state.selfTimer.usesCamera) {
                // The camera still runs its own delay, so counting one down here would delay twice.
                if (!writeSelfTimer(connection, 0))
                    log.w { "Wi-Fi remote attempt=$attempt camera kept its own self timer" }
                else updateReady(id) {
                    it.copy(selfTimer = it.selfTimer.copy(
                        seconds = seconds, usesCamera = false, countingDown = 0
                    ))
                }
                return@launch
            }
            updateReady(id) {
                it.copy(selfTimer = it.selfTimer.copy(
                    seconds = seconds, usesCamera = usesCamera, countingDown = 0
                ))
            }
        }
    }

    override fun stopSelfTimer(identifier: String) {
        if (_owner.value.equals(identifier, true)) selfTimerDelay?.stop()
    }

    private suspend fun writeSelfTimer(connection: WifiRemoteConnection, seconds: Int): Boolean = try {
        connection.setSelfTimer(seconds)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun publishCountdown(id: String, seconds: Int) {
        updateReady(id) { it.copy(selfTimer = it.selfTimer.copy(countingDown = seconds)) }
    }

    fun browsePhotos(
        identifier: String,
        dateRange: PhotoDateRange? = registry.get(identifier)?.wifiRemote?.photoBrowser?.dateRange,
    ) = loadPhotos(identifier, offset = null, dateRange = dateRange)

    fun loadMorePhotos(identifier: String, allMatchingDates: Boolean = false) {
        val browser = registry.get(identifier)?.wifiRemote?.photoBrowser ?: return
        if (!browser.open || !browser.hasMore || browser.loading) return
        if (allMatchingDates && browser.dateRange == null) return
        loadPhotos(identifier, browser.loadedCaptures, browser.dateRange, allMatchingDates)
    }

    private fun loadPhotos(identifier: String, offset: Int?, dateRange: PhotoDateRange?, allPages: Boolean = false) {
        val operation = if (offset == null) "open the photo catalog" else "load a photo page"
        photoWork(identifier, operation, { state ->
            val browser = if (offset == null) WifiPhotoBrowserState(
                savedDownloads = state.photoBrowser.savedDownloads, dateRange = dateRange
            ) else state.photoBrowser
            state.copy(photoBrowser = browser.copy(open = true, loading = true, failed = false))
        }) { id, connection ->
            var page = if (offset == null) {
                previewJob?.cancelAndJoin()
                previewJob = null
                _image.value = null
                thumbnailCache = linkedMapOf()
                updateReady(id) { it.copy(hasLiveView = false) }
                connection.openPhotoBrowser(dateRange)
            } else connection.photoPage(offset)
            var nextOffset = offset ?: 0
            val photos = mutableListOf<WifiCameraPhoto>()
            while (true) {
                val count = groupCameraPhotos(page.photos).size
                check(page.offset == nextOffset && (count > 0 || !page.hasMore)) { "Invalid camera photo page" }
                photos += page.photos
                nextOffset += count
                if (!allPages || !page.hasMore) break
                currentCoroutineContext().ensureActive()
                page = connection.photoPage(nextOffset)
            }
            updateReady(id) {
                it.copy(photoBrowser = it.photoBrowser.copy(
                    photos = it.photoBrowser.photos + photos,
                    loadedCaptures = nextOffset,
                    totalObjects = page.totalObjects,
                    hasMore = page.hasMore
                ))
            }
        }
    }

    internal suspend fun photoThumbnail(identifier: String, handle: Long): ImageBitmap? {
        val connection = activeConnection ?: return null
        val cache = thumbnailCache
        repeat(2) { attempt ->
            val state = registry.get(identifier)?.wifiRemote ?: return null
            if (cache !== thumbnailCache || !_owner.value.equals(identifier, true) ||
                !state.photoBrowser.open || state.imageTransfer.busy
            ) return null
            cache.remove(handle)?.let { image ->
                cache[handle] = image
                return image
            }
            val image = try {
                connection.photoThumbnail(handle)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (attempt == 1) log.w(failure) { "Wi-Fi photo thumbnail unavailable" }
                null
            }
            currentCoroutineContext().ensureActive()
            if (cache !== thumbnailCache) return null
            if (image != null) {
                cache[handle] = image
                if (cache.size > 24) cache.remove(cache.keys.first())
                return image
            }
            if (attempt == 0) delay(250.milliseconds)
        }
        return null
    }

    fun showPhotoPreview(identifier: String, handle: Long) {
        val id = identifier.uppercase()
        val state = registry.get(id)?.wifiRemote ?: return
        val connection = activeConnection ?: return
        val parent = sessionScope ?: return
        val capture = groupCameraPhotos(state.photoBrowser.photos)
            .firstOrNull { it.preview.handle == handle } ?: return
        if (_owner.value != id || state.phase != WifiRemotePhase.Ready ||
            !state.photoBrowser.open || state.imageTransfer.busy ||
            _photoPreview.value?.handle == handle
        ) return
        clearPhotoPreview(id)
        _photoPreview.value = WifiPhotoPreview(handle)
        photoPreviewJob = parent.launch {
            var image: ImageBitmap? = null
            for (photo in capture.previewCandidates) {
                currentCoroutineContext().ensureActive()
                image = try {
                    connection.photoPreview(photo.handle)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    log.w { "${photo.formatLabel} preview failed: ${failure.message}" }
                    null
                }
                currentCoroutineContext().ensureActive()
                if (image != null) break
                log.d { "${photo.formatLabel} preview unavailable; trying remaining capture formats" }
            }
            currentCoroutineContext().ensureActive()
            _photoPreview.value = WifiPhotoPreview(handle, image, loading = false)
            if (image == null) log.d { "Camera screen preview unavailable; retaining thumbnail" }
        }
    }

    fun clearPhotoPreview(identifier: String) {
        if (!_owner.value.equals(identifier, true)) return
        photoPreviewJob?.cancel()
        photoPreviewJob = null
        _photoPreview.value = null
    }

    fun downloadPhoto(identifier: String, handle: Long, format: WifiPhotoDownloadFormat = WifiPhotoDownloadFormat.Original) {
        downloadPhotos(identifier, listOf(WifiPhotoDownload(handle, format)))
    }

    fun downloadPhotos(identifier: String, downloads: List<WifiPhotoDownload>) {
        val state = registry.get(identifier)?.wifiRemote ?: return
        if (!state.photoBrowser.open) return
        val photos = state.photoBrowser.photos.associateBy { it.handle }
        val pending = downloads.distinct().filter { download ->
            val photo = photos[download.handle]
            photo != null && photo.downloadable && download !in state.photoBrowser.savedDownloads &&
                    (download.format == WifiPhotoDownloadFormat.Original ||
                            (state.canConvertHeif && photo.mimeType == "image/heif"))
        }
        if (pending.isEmpty()) return
        photoWork(
            identifier,
            "download photos",
            {
                it.copy(
                    imageTransfer = WifiImageTransferState(
                        WifiImageTransferStatus.Downloading,
                        totalFiles = pending.size
                    )
                )
            }) { id, connection ->
            // Publish immutable snapshots without copying the whole set for every file in a date range.
            val savedDownloads = mutableStateSetOf<WifiPhotoDownload>().apply { addAll(state.photoBrowser.savedDownloads) }
            for ((index, download) in pending.withIndex()) {
                currentCoroutineContext().ensureActive()
                updateReady(id) {
                    it.copy(
                        imageTransfer = WifiImageTransferState(
                            WifiImageTransferStatus.Downloading,
                            filename = photos.getValue(download.handle).filename,
                            completedFiles = index, totalFiles = pending.size
                        )
                    )
                }
                val result =
                    connection.downloadPhoto(download.handle, download.format) { progress ->
                        updateReady(id) {
                            it.copy(
                                imageTransfer = progress.copy(
                                    completedFiles = index,
                                    totalFiles = pending.size
                                )
                            )
                        }
                    }
                val saved = result.status == WifiImageTransferStatus.Saved
                if (saved) savedDownloads.add(download)
                updateReady(id) {
                    it.copy(
                        imageTransfer = result.copy(
                            status = if (saved && index < pending.lastIndex) WifiImageTransferStatus.Downloading else result.status,
                            completedFiles = index + if (saved) 1 else 0, totalFiles = pending.size
                        ),
                        photoBrowser = it.photoBrowser.copy(savedDownloads = savedDownloads.toSet())
                    )
                }
                if (!saved) break
            }
        }
    }

    fun leavePhotoBrowser(identifier: String) {
        photoWork(
            identifier,
            "close the photo browser",
            {
                it.copy(
                    photoBrowser = it.photoBrowser.copy(
                        loading = true,
                        failed = false
                    )
                )
            }) { id, connection ->
            clearPhotoPreview(id)
            previewJob?.cancelAndJoin()
            previewJob = null
            connection.closePhotoBrowser()
            thumbnailCache = linkedMapOf()
            updateReady(id) {
                it.copy(
                    photoBrowser = WifiPhotoBrowserState(
                        savedDownloads =
                            if (connection.photoHandlesSurviveModeSwitch) it.photoBrowser.savedDownloads else emptySet()
                    ),
                    canCaptureStill = connection.canCapture,
                    canTransferImages = connection.canTransferImages,
                    imageTransfer = WifiImageTransferState()
                )
            }
            startPreview(id, connection, sessionScope!!)
        }
    }

    fun cancelPhotoOperation(identifier: String) {
        if (_owner.value.equals(identifier, true)) photoJob?.cancel()
    }

    fun clearPhotoTransferResult(identifier: String) {
        if (!_owner.value.equals(identifier, true)) return
        updateReady(identifier.uppercase()) {
            if (it.imageTransfer.busy) it else it.copy(imageTransfer = WifiImageTransferState())
        }
    }

    fun imageStoragePermissionDenied(identifier: String) {
        updateReady(identifier.uppercase()) {
            it.copy(
                imageTransfer = WifiImageTransferState(
                    WifiImageTransferStatus.PermissionDenied
                )
            )
        }
    }

    private fun photoWork(
        identifier: String,
        operation: String,
        starting: (WifiRemoteState) -> WifiRemoteState,
        action: suspend (String, WifiRemoteConnection) -> Unit
    ) {
        val id = identifier.uppercase()
        val state = registry.get(id)?.wifiRemote ?: return
        val connection = activeConnection ?: return
        val parent = sessionScope ?: return
        if (_owner.value != id || state.phase != WifiRemotePhase.Ready || !state.canTransferImages ||
            state.capture.active || photoJob != null
        ) return
        photoPreviewJob?.cancel()
        photoPreviewJob = null
        _photoPreview.value =
            _photoPreview.value?.takeIf { it.image != null }?.copy(loading = false)
        registry.updateWifiRemote(id, starting(state))
        val work = parent.launch(start = CoroutineStart.LAZY) {
            try {
                action(id, connection)
            } catch (failure: Exception) {
                parent.coroutineContext.ensureActive()
                val cancelled = !isActive || (failure is CancellationException && failure !is TimeoutCancellationException)
                if (!cancelled) log.e(failure) { "Failed to $operation over Wi-Fi" }
                updateReady(id) {
                    it.copy(
                        photoBrowser = it.photoBrowser.copy(failed = !cancelled || it.photoBrowser.loading),
                        imageTransfer = if (it.imageTransfer.busy) it.imageTransfer.copy(
                            status = if (cancelled) WifiImageTransferStatus.Cancelled else WifiImageTransferStatus.Failed
                        ) else it.imageTransfer
                    )
                }
            } finally {
                updateReady(id) { it.copy(photoBrowser = it.photoBrowser.copy(loading = false)) }
            }
        }
        photoJob = work
        work.invokeOnCompletion {
            if (photoJob === work) {
                photoJob = null
                updateReady(id) {
                    it.copy(
                        photoBrowser = it.photoBrowser.copy(loading = false),
                        imageTransfer = if (it.imageTransfer.busy) it.imageTransfer.copy(
                            status = WifiImageTransferStatus.Cancelled
                        ) else it.imageTransfer
                    )
                }
            }
        }
        work.start()
    }

    fun disconnect(identifier: String? = null) {
        val id = _owner.value ?: return
        if (identifier != null && !id.equals(identifier, true)) return
        log.i { "Wi-Fi remote attempt=$attempt disconnect requested" }
        registry.updateWifiRemote(id, WifiRemoteState(phase = WifiRemotePhase.Closing))
        job?.cancel()
    }

    suspend fun closeAndJoin(identifier: String? = null) {
        if (identifier != null && !_owner.value.equals(identifier, true)) return
        val closing = job
        disconnect(identifier)
        closing?.join()
    }

    fun permissionDenied(identifier: String) {
        if (job != null) return
        if (registry.get(identifier) == null) registry.upsert(identifier) { it.copy(phase = BleSessionPhase.Disconnected) }
        registry.updateWifiRemote(identifier, WifiRemoteState(WifiRemotePhase.Failed, WifiRemoteFailure.NetworkPermissionDenied))
    }

    private suspend fun runSession(id: String, open: suspend (String, CoroutineScope) -> WifiRemoteConnection) {
        var connection: WifiRemoteConnection? = null
        var failure: WifiRemoteFailure? = null
        var shutdown = WifiShutdownStatus.NotRequested
        try {
            log.d { "Wi-Fi remote attempt=$attempt claiming BLE remote controls" }
            claimControls(id)
            log.d { "Wi-Fi remote attempt=$attempt BLE remote controls claimed" }
            coroutineScope {
                val opened = open(id, this)
                connection = opened
                log.i { "Wi-Fi remote attempt=$attempt ready; starting live view" }
                val requests = Channel<CaptureRequest>(Channel.RENDEZVOUS)
                captureRequests = requests
                registry.updateWifiRemote(id, WifiRemoteState(phase = WifiRemotePhase.Ready,
                    canCaptureStill = opened.canCapture, cameraName = opened.cameraName,
                    canCaptureBulb = opened.canCaptureBulb,
                    canTransferImages = opened.canTransferImages,
                    canConvertHeif = opened.canConvertHeif
                )
                )
                launch {
                    opened.lost.first()
                    throw WifiRemoteConnectException(WifiRemoteFailure.NetworkLost)
                }
                sessionScope = this
                activeConnection = opened
                startPreview(id, opened, this)
                launch {
                    // The camera may already be set to a self timer; the control has to show that.
                    opened.readSelfTimer()?.let { camera ->
                        updateReady(id) {
                            it.copy(selfTimer = it.selfTimer.copy(
                                cameraSeconds = camera.cameraSeconds,
                                seconds = camera.selectedSeconds,
                                usesCamera = camera.selectedSeconds > 0,
                            ))
                        }
                    }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    var confirmationTimer: Job? = null
                    for (request in requests) {
                        confirmationTimer?.cancel()
                        val exposure = request.exposure
                        if (exposure != null) {
                            previewJob?.cancelAndJoin()
                            updateReady(id) { it.copy(hasLiveView = false, preview = WifiPreviewStatus.Paused) }
                        }
                        val countdownCancelled = request.countdown?.countDown() == false
                        selfTimerDelay = null
                        val result = if (countdownCancelled) {
                            WifiCaptureStatus.Idle
                        } else try {
                            if (exposure != null) opened.captureBulbWithConfirmation(
                                exposure,
                                onConfirmed = {
                                    updateReady(id) { it.copy(capture = WifiCaptureStatus.Draining) }
                                },
                            )
                            else opened.captureWithConfirmation(
                                onFocusing = { focusing ->
                                    updateReady(id) {
                                        it.copy(capture = if (focusing) WifiCaptureStatus.Focusing else WifiCaptureStatus.Shooting)
                                    }
                                },
                                onConfirmed = {
                                    updateReady(id) { it.copy(capture = WifiCaptureStatus.Draining) }
                                },
                            )
                        } catch (cancelled: CancellationException) {
                            exposure?.phase(BulbPhase.Uncertain)
                            throw cancelled
                        }
                        catch (_: Exception) { WifiCaptureStatus.Uncertain }
                        if (exposure != null) startPreview(id, opened, this@coroutineScope)
                        exposure?.phase(
                            when (result) {
                                WifiCaptureStatus.Idle -> BulbPhase.Idle
                                WifiCaptureStatus.Captured -> BulbPhase.Finished
                                WifiCaptureStatus.Rejected -> BulbPhase.Failed
                                else -> BulbPhase.Uncertain
                            }
                        )
                        bulbExposure = null
                        updateReady(id) { it.copy(capture = result) }
                        confirmationTimer = if (result == WifiCaptureStatus.Captured) launch {
                            delay(3.seconds)
                            updateReady(id) {
                                if (it.capture == WifiCaptureStatus.Captured) it.copy(capture = WifiCaptureStatus.Idle)
                                else it
                            }
                        } else null
                    }
                }
                awaitCancellation()
            }
        } catch (cancelled: CancellationException) {
            log.d { "Wi-Fi remote attempt=$attempt cancelled" }
            throw cancelled
        } catch (failed: WifiRemoteConnectException) {
            failure = failed.failure
            log.w { "Wi-Fi remote attempt=$attempt failed: $failure" }
        } catch (failed: Exception) {
            failure = WifiRemoteFailure.ProtocolError
            log.w { "Wi-Fi remote attempt=$attempt failed: ${failed.message}" }
        }
        finally {
            bulbExposure?.phase(BulbPhase.Uncertain)
            bulbExposure = null
            selfTimerDelay = null
            sessionScope = null
            activeConnection = null
            previewJob = null
            photoJob = null
            photoPreviewJob = null
            _photoPreview.value = null
            thumbnailCache = linkedMapOf()
            captureRequests?.close()
            captureRequests = null
            withContext(NonCancellable) {
                try {
                    if (failure == null) {
                        try {
                            withTimeoutOrNull(connection?.prepareToDisconnectTimeoutMs ?: 5_000) {
                                connection?.prepareToDisconnect()
                            }
                        } catch (_: Exception) { /* Socket closure also ends transfer mode. */
                        }
                    }
                    if (connection != null && failure == null && registry.get(id)?.wifiRemote?.phase == WifiRemotePhase.Closing) {
                        shutdown = try {
                            connection.turnOffWifi()
                        } catch (_: Exception) {
                            WifiShutdownStatus.Unconfirmed
                        }
                    }
                } finally {
                    try {
                        connection?.close()
                    } catch (_: Exception) { /* Best-effort socket teardown. */
                    } finally {
                        _image.value = null
                        registry.updateWifiRemote(
                            id, if (failure == null) WifiRemoteState(wifiShutdown = shutdown)
                            else WifiRemoteState(WifiRemotePhase.Failed, failure)
                        )
                        releaseControls(id)
                        _owner.value = null
                        job = null
                        log.i { "Wi-Fi remote attempt=$attempt cleanup complete; failure=$failure shutdown=$shutdown" }
                    }
                }
            }
        }
    }

    private fun startPreview(id: String, connection: WifiRemoteConnection, parent: CoroutineScope) {
        updateReady(id) { it.copy(hasLiveView = false, preview = WifiPreviewStatus.Waiting) }
        previewJob = parent.launch {
            // Only recover an interrupted stream or a preview that overlapped a capture.
            var nextRetry = previewRetryDelays.size
            while (true) {
                val hadFrames = collectPreview(id, connection)
                currentCoroutineContext().ensureActive()
                if (hadFrames || registry.get(id)?.wifiRemote?.capture?.active == true) {
                    nextRetry = 0
                }
                val retryDelay = previewRetryDelays.getOrNull(nextRetry) ?: break
                nextRetry++
                updateReady(id) { it.copy(hasLiveView = false, preview = WifiPreviewStatus.Paused) }
                delay(retryDelay)
                sessions.first {
                    val state = it[id]?.wifiRemote
                    state?.phase == WifiRemotePhase.Ready && !state.photoBrowser.open &&
                            !state.capture.active
                }
            }
            updateReady(id) { it.copy(hasLiveView = false, preview = WifiPreviewStatus.Failed) }
        }
    }

    private suspend fun collectPreview(id: String, connection: WifiRemoteConnection): Boolean {
        var receivedFrame = false
        log.d { "Wi-Fi live view starting" }
        try {
            connection.images.collect { image ->
                if (!receivedFrame) {
                    log.i { "Wi-Fi live view first image ${image.width}x${image.height}" }
                    receivedFrame = true
                }
                _image.value = image
                updateReady(id) { it.copy(hasLiveView = true, preview = WifiPreviewStatus.Streaming) }
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            log.w { "Wi-Fi live view timed out: ${cancelled.message}" }
        } catch (failure: Exception) {
            log.w { "Wi-Fi live view failed: ${failure.message}" }
        } finally {
            log.i { "Wi-Fi live view stopped; receivedFrame=$receivedFrame" }
            _image.value = null
        }
        return receivedFrame
    }

    private fun updateReady(id: String, update: (WifiRemoteState) -> WifiRemoteState) {
        val state = registry.get(id)?.wifiRemote ?: return
        if (state.phase == WifiRemotePhase.Ready) registry.updateWifiRemote(id, update(state))
    }
}
