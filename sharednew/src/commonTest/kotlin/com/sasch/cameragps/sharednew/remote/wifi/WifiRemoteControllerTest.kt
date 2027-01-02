package com.sasch.cameragps.sharednew.remote.wifi

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import com.diamondedge.logging.FixedLogLevel
import com.diamondedge.logging.KmLogging
import com.diamondedge.logging.Logger
import com.diamondedge.logging.PrintLogger
import com.sasch.cameragps.sharednew.bluetooth.session.CameraSessionRegistry
import com.sasch.cameragps.sharednew.remote.BulbExposure
import com.sasch.cameragps.sharednew.remote.BulbPhase
import com.sasch.cameragps.sharednew.remote.BulbTimerState
import com.sasch.cameragps.sharednew.remote.SelfTimerSoundPlayer
import com.sasch.cameragps.sharednew.remote.ShutterControls
import com.sasch.cameragps.sharednew.ui.remote.WifiRemoteViewModel
import com.sasch.cameragps.sharednew.ui.remote.viewerPhotoPreview
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WifiRemoteControllerTest : WifiLoggingTest() {
    private class PreviewBitmap(override val width: Int = 1600, override val height: Int = 800) :
        ImageBitmap {
        override val colorSpace = ColorSpaces.Srgb
        override val hasAlpha = false
        override val config = ImageBitmapConfig.Argb8888
        override fun prepareToDraw() = Unit
        override fun readPixels(
            buffer: IntArray, startX: Int, startY: Int, width: Int,
            height: Int, bufferOffset: Int, stride: Int
        ) = Unit
    }

    private class Sound : SelfTimerSoundPlayer {
        var enabled = true
        var plays = 0
        override fun isEnabled(): Boolean = enabled
        override fun play() { plays++ }
    }

    private class Connection : WifiRemoteConnection {
        override val cameraName = "Test camera"
        override val canCapture = true
        override val canCaptureBulb = true
        override suspend fun captureBulb(exposure: BulbExposure): WifiCaptureStatus {
            captures++
            try {
                exposure.hold()
                exposure.phase(BulbPhase.Processing)
                return result.await()
            } finally {
                cleanup += "bulb"
            }
        }
        override val canTransferImages = true
        override var canConvertHeif = true
        private var catalog = emptyList<WifiCameraCapture>()
        var browsing = false
        var downloads = 0
        var photos = listOf(WifiCameraPhoto(42L, "DSC.JPG", 100L, "image/jpeg", ""))
        val thumbnailRequests = mutableListOf<Long>()
        var thumbnailImage: ImageBitmap? = null
        val screenPreviewRequests = mutableListOf<Long>()
        var screenPreviewGate: CompletableDeferred<Unit>? = null
        var screenPreviewImage: ImageBitmap? = PreviewBitmap()
        var ignorePreviewCancellation = false
        var failScreenPreview = false
        val unavailablePreviews = mutableSetOf<Long>()
        val failingPreviews = mutableSetOf<Long>()
        val pageRequests = mutableListOf<Int>()
        var pageGate: CompletableDeferred<Unit>? = null
        var failAtOffset: Int? = null
        var failPage = false
        val downloadedHandles = mutableListOf<Long>()
        val downloadedFormats = mutableListOf<WifiPhotoDownloadFormat>()
        var failBrowserExit = false
        val downloadResult = CompletableDeferred<WifiImageTransferState>()
        var downloadResults: Channel<WifiImageTransferState>? = null
        var afterDownload: (() -> Unit)? = null
        override suspend fun openPhotoBrowser(dateRange: PhotoDateRange?): CameraPhotoPage {
            browsing = true
            cleanup += "browse"
            catalog = groupCameraPhotos(photos.filter { dateRange?.containsCaptureDate(it.capturedAt) != false })
            return cameraPhotoPage(catalog, 0)
        }

        override suspend fun photoPage(offset: Int): CameraPhotoPage {
            pageRequests += offset
            pageGate?.await()
            check(!failPage && offset != failAtOffset)
            return cameraPhotoPage(catalog, offset)
        }

        override suspend fun photoThumbnail(handle: Long): ImageBitmap? {
            thumbnailRequests += handle
            return thumbnailImage
        }

        override suspend fun photoPreview(handle: Long): ImageBitmap? {
            screenPreviewRequests += handle
            val gate = screenPreviewGate
            if (ignorePreviewCancellation) withContext(NonCancellable) { gate?.await() }
            else gate?.await()
            check(!failScreenPreview && handle !in failingPreviews)
            return screenPreviewImage.takeUnless { handle in unavailablePreviews }
        }

        override suspend fun downloadPhoto(
            handle: Long,
            format: WifiPhotoDownloadFormat,
            onProgress: (WifiImageTransferState) -> Unit
        ): WifiImageTransferState {
            downloads++
            downloadedHandles += handle
            downloadedFormats += format
            return try {
                val filename = photos.first { it.handle == handle }.filename
                onProgress(
                    WifiImageTransferState(
                        if (format == WifiPhotoDownloadFormat.Jpeg) WifiImageTransferStatus.Converting
                        else WifiImageTransferStatus.Downloading,
                        filename, bytesReceived = 20, totalBytes = 100
                    )
                )
                (downloadResults?.receive() ?: downloadResult.await()).copy(filename = filename)
                    .also { afterDownload?.invoke() }
            } finally {
                cleanup += "download"
            }
        }

        override suspend fun closePhotoBrowser() {
            if (!browsing) return
            check(!failBrowserExit)
            cleanup += "browse-close"
            browsing = false
        }
        var prepareTimeoutMs = 5_000L
        override val prepareToDisconnectTimeoutMs: Long get() = prepareTimeoutMs
        var prepareGate: CompletableDeferred<Unit>? = null
        override suspend fun prepareToDisconnect() {
            prepareGate?.await()
            closePhotoBrowser()
        }
        val cleanup = mutableListOf<String>()
        val losses = Channel<Unit>(Channel.CONFLATED)
        var result = CompletableDeferred<WifiCaptureStatus>()
        var captures = 0
        var shutdownEnabled = false
        var previewStarts = 0
        var liveFrames = Channel<ImageBitmap>(Channel.CONFLATED)
        override val images: Flow<ImageBitmap> = flow {
            previewStarts++
            try {
                for (frame in liveFrames) emit(frame)
            } finally {
                cleanup += "preview"
            }
        }
        override val lost = losses.receiveAsFlow()
        var reportFocusing = false
        override suspend fun capture(onFocusing: (Boolean) -> Unit): WifiCaptureStatus {
            captures++
            if (reportFocusing) onFocusing(true)
            return try { result.await() } finally { cleanup += "capture" }
        }
        var reportConfirmation = false
        override suspend fun captureWithConfirmation(
            onFocusing: (Boolean) -> Unit,
            onConfirmed: () -> Unit,
        ): WifiCaptureStatus {
            if (!reportConfirmation) return capture(onFocusing)
            captures++
            if (reportFocusing) onFocusing(true)
            onConfirmed()
            return try {
                result.await()
            } finally {
                cleanup += "capture"
            }
        }
        var selfTimerCapability: WifiSelfTimerCapability? = null
        var selfTimerReads = 0
        val selfTimerWrites = mutableListOf<Int>()
        var selfTimerWritesAccepted = true
        override suspend fun readSelfTimer(): WifiSelfTimerCapability? {
            selfTimerReads++
            return selfTimerCapability
        }

        override suspend fun setSelfTimer(seconds: Int): Boolean {
            selfTimerWrites += seconds
            return selfTimerWritesAccepted
        }
        override suspend fun close() { cleanup += "connection" }
        override suspend fun turnOffWifi(): WifiShutdownStatus {
            if (!shutdownEnabled) return WifiShutdownStatus.NotRequested
            cleanup += "wifi-off"
            return WifiShutdownStatus.Requested
        }
    }

    private fun pagedConnection() = Connection().apply {
        photos = (0 until SonyImageTransfer.PAGE_SIZE + 2).flatMap { index ->
            listOf(
                WifiCameraPhoto(
                    index * 2L,
                    "$index.JPG",
                    100,
                    "image/jpeg",
                    "",
                    captureId = "photo:$index"
                ),
                WifiCameraPhoto(
                    index * 2L + 1,
                    "$index.ARW",
                    100,
                    "image/x-sony-arw",
                    "",
                    captureId = "photo:$index"
                ),
            )
        }
    }

    @Test
    fun blankAddressUsesManualConnectorWithoutBluetoothSetup() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        var receivedHost: String? = null
        val connector = object : WifiRemoteConnector {
            override val supportsAddressDiscovery = true
            override suspend fun open(host: String, scope: CoroutineScope): WifiRemoteConnection {
                receivedHost = host
                return connection
            }
        }
        val controller = WifiRemoteController(
            backgroundScope, registry, connector, {}, {},
            automaticConnector = { _, _, _ -> error("Unexpected Bluetooth setup") },
        )
        assertTrue(controller.supportsAddressDiscovery)
        controller.connect("camera", "  ")
        runCurrent()
        assertEquals("", receivedHost)
        assertEquals(WifiRemotePhase.Ready, registry.get("camera")?.wifiRemote?.phase)
        controller.closeAndJoin()
    }

    @Test
    fun viewerLoadsPairedJpegScreenPreviewOnDemandWithoutReplacingGridThumbnails() = runTest {
        val connection = pagedConnection()
        connection.thumbnailImage = PreviewBitmap(160, 80)
        val controller = WifiRemoteController(
            backgroundScope,
            CameraSessionRegistry(),
            { _, _ -> connection },
            {},
            {})
        val model = WifiRemoteViewModel("camera", controller)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        assertTrue(connection.screenPreviewRequests.isEmpty())
        assertTrue(connection.thumbnailRequests.isEmpty())
        val thumbnail = controller.photoThumbnail("camera", 77L)
        assertEquals(160, thumbnail!!.width)
        connection.screenPreviewGate = CompletableDeferred()
        model.openPhoto("photo:38")
        runCurrent()
        assertEquals(listOf(76L), connection.screenPreviewRequests)
        assertTrue(controller.photoPreview.value!!.loading)
        assertNull(controller.photoPreview.value!!.image)
        connection.screenPreviewGate!!.complete(Unit)
        runCurrent()
        assertEquals(1600, controller.photoPreview.value!!.image!!.width)
        assertFalse(controller.photoPreview.value!!.loading)
        assertSame(thumbnail, controller.photoThumbnail("camera", 77L))
        model.viewPhotoAt(38)
        runCurrent()
        assertEquals(listOf(76L), connection.screenPreviewRequests)
        model.closePhoto()
        assertNull(controller.photoPreview.value)
        controller.closeAndJoin()
    }

    @Test
    fun swipingWaitsForTheIncomingPreviewEvenIfItsThumbnailIsUnavailable() {
        val missed = WifiPhotoPreview(3L, loading = false)
        val previous = WifiPhotoPreview(0L, PreviewBitmap(), loading = false)
        assertTrue(viewerPhotoPreview(2L, null, missed).loading)
        val incoming = viewerPhotoPreview(2L, previous, missed)
        assertNull(incoming.image)
        assertTrue(incoming.loading)
        assertTrue(viewerPhotoPreview(2L, WifiPhotoPreview(2L), missed).loading)

        val fullMiss = WifiPhotoPreview(2L, loading = false)
        assertTrue(viewerPhotoPreview(2L, fullMiss, WifiPhotoPreview(3L)).loading)
        assertFalse(viewerPhotoPreview(2L, fullMiss, missed).loading)
        val small = missed.copy(image = PreviewBitmap(160, 80))
        assertSame(small.image, viewerPhotoPreview(2L, previous, small).image)
        val full = fullMiss.copy(image = PreviewBitmap())
        assertSame(full.image, viewerPhotoPreview(2L, full, small).image)
    }

    @Test
    fun visibleThumbnailRetriesOnceAndOnlySuccessfulReadsEnterTheCache() = runTest {
        val connection = pagedConnection()
        val controller = WifiRemoteController(
            backgroundScope,
            CameraSessionRegistry(),
            { _, _ -> connection },
            {},
            {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()

        val visible = async { controller.photoThumbnail("camera", 1L) }
        runCurrent()
        assertFalse(visible.isCompleted)
        connection.thumbnailImage = PreviewBitmap(160, 80)
        assertSame(connection.thumbnailImage, visible.await())
        assertSame(connection.thumbnailImage, controller.photoThumbnail("camera", 1L))
        assertEquals(listOf(1L, 1L), connection.thumbnailRequests)

        connection.thumbnailImage = null
        assertNull(controller.photoThumbnail("camera", 3L))
        connection.thumbnailImage = PreviewBitmap(160, 80)
        assertSame(connection.thumbnailImage, controller.photoThumbnail("camera", 3L))
        assertEquals(listOf(1L, 1L, 3L, 3L, 3L), connection.thumbnailRequests)

        connection.thumbnailImage = null
        val offscreen = launch { controller.photoThumbnail("camera", 5L) }
        runCurrent()
        offscreen.cancel()
        advanceTimeBy(1.seconds)
        assertEquals(1, connection.thumbnailRequests.count { it == 5L })
        controller.closeAndJoin()
    }

    @Test
    fun swipingDiscardsLatePreviewAndFailureKeepsBrowserUsable() = runTest {
        val connection = pagedConnection()
        val registry = CameraSessionRegistry()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        connection.unavailablePreviews += 0L
        val delayed = CompletableDeferred<Unit>()
        connection.screenPreviewGate = delayed
        connection.ignorePreviewCancellation = true
        model.openPhoto("photo:0")
        runCurrent()
        connection.screenPreviewGate = null
        model.viewPhotoAt(1)
        runCurrent()
        assertEquals(2L, controller.photoPreview.value!!.handle)
        delayed.complete(Unit)
        runCurrent()
        assertEquals(2L, controller.photoPreview.value!!.handle)
        connection.failScreenPreview = true
        model.viewPhotoAt(2)
        runCurrent()
        assertNull(controller.photoPreview.value!!.image)
        assertFalse(controller.photoPreview.value!!.loading)
        assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.failed)
        model.viewPhotoAt(2)
        runCurrent()
        assertEquals(listOf(0L, 2L, 4L, 5L), connection.screenPreviewRequests)
        controller.closeAndJoin()
        assertNull(controller.photoPreview.value)
    }

    @Test
    fun downloadCancelsPendingPreviewAndPageChangeClearsIt() = runTest {
        val connection = pagedConnection()
        val controller = WifiRemoteController(
            backgroundScope,
            CameraSessionRegistry(),
            { _, _ -> connection },
            {},
            {})
        val model = WifiRemoteViewModel("camera", controller)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        connection.screenPreviewGate = CompletableDeferred()
        model.openPhoto("photo:0")
        runCurrent()
        controller.downloadPhoto("camera", 1L)
        runCurrent()
        assertNull(controller.photoPreview.value)
        model.viewPhotoAt(1)
        runCurrent()
        assertEquals(listOf(0L), connection.screenPreviewRequests)
        connection.downloadResult.complete(WifiImageTransferState(WifiImageTransferStatus.Saved))
        connection.screenPreviewGate = null
        runCurrent()
        model.viewPhotoAt(1)
        runCurrent()
        assertEquals(2L, controller.photoPreview.value!!.handle)
        model.viewPhotoAt(40)
        runCurrent()
        assertNull(controller.photoPreview.value)
        model.viewPhotoAt(40)
        runCurrent()
        assertEquals(80L, controller.photoPreview.value!!.handle)
        controller.closeAndJoin()
    }

    @Test
    fun photoViewerCrossesPageBoundariesInBothDirectionsAndBackReturnsToGrid() = runTest {
        val registry = CameraSessionRegistry()
        val connection = pagedConnection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        model.openPhoto("photo:38")
        assertEquals(38, model.viewedPhotoIndex)
        model.viewPhotoAt(39)
        assertEquals(39, model.viewedPhotoIndex)
        assertTrue(connection.pageRequests.isEmpty())
        connection.pageGate = CompletableDeferred()
        model.viewPhotoAt(40)
        runCurrent()
        assertEquals(40, model.viewedPhotoIndex)
        assertEquals(listOf(40), connection.pageRequests)
        assertEquals(40, registry.get("camera")!!.wifiRemote.photoBrowser.loadedCaptures)
        assertEquals(
            40, groupCameraPhotos(registry.get("camera")!!.wifiRemote.photoBrowser.photos).size,
            "Keep earlier photos available during append"
        )
        model.viewPhotoAt(40)
        assertEquals(listOf(40), connection.pageRequests)
        connection.pageGate!!.complete(Unit)
        runCurrent()
        assertEquals(42, registry.get("camera")!!.wifiRemote.photoBrowser.loadedCaptures)
        assertEquals(
            (0..41).map { "photo:$it" },
            groupCameraPhotos(registry.get("camera")!!.wifiRemote.photoBrowser.photos).map { it.id })
        model.viewPhotoAt(41)
        model.viewPhotoAt(42)
        assertEquals(41, model.viewedPhotoIndex, "Stop at the end of the catalog")
        assertEquals(listOf(40), connection.pageRequests)
        model.viewPhotoAt(40)
        model.viewPhotoAt(39)
        runCurrent()
        assertEquals(listOf(40), connection.pageRequests, "Earlier photos stay loaded")
        assertEquals(
            39,
            model.viewedPhotoIndex,
            "Returning to the previous page selects its last capture"
        )
        assertEquals(42, registry.get("camera")!!.wifiRemote.photoBrowser.loadedCaptures)
        model.navigateBack { error("Viewer must return to grid") }
        assertNull(model.viewedPhotoIndex)
        assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        assertEquals(1, connection.previewStarts)
        model.navigateBack { error("Grid must return to live view") }
        runCurrent()
        assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        assertEquals(2, connection.previewStarts)
        controller.closeAndJoin()
    }

    @Test
    fun dateBatchIncludesUnseenPagesAndRetriesWithoutDownloadingPartialResults() = runTest {
        val registry = CameraSessionRegistry()
        val date = LocalDate(2026, 11, 24)
        val range = PhotoDateRange(date, date)
        val connection = Connection().apply {
            photos = (0L..83L).flatMap { id ->
                val timestamp = if (id == 0L) "20261123T235959" else "20261124T000000"
                listOf(
                    WifiCameraPhoto(2 * id, "$id.JPG", 100, "image/jpeg", timestamp, captureId = "$id"),
                    WifiCameraPhoto(2 * id + 1, "$id.ARW", 100, "image/x-sony-arw", timestamp, captureId = "$id")
                )
            }
            downloadResult.complete(WifiImageTransferState(WifiImageTransferStatus.Saved))
        }
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        fun browser() = registry.get("camera")!!.wifiRemote.photoBrowser
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera", range)
        runCurrent()
        assertEquals(40, browser().loadedCaptures)
        controller.downloadPhoto("camera", 2)
        runCurrent()

        connection.failAtOffset = 80
        controller.loadMorePhotos("camera", allMatchingDates = true)
        runCurrent()
        assertTrue(browser().failed)
        assertTrue(browser().hasMore)
        assertEquals(40, browser().loadedCaptures)
        assertEquals(listOf(2L), connection.downloadedHandles)

        connection.failAtOffset = null
        controller.loadMorePhotos("camera", allMatchingDates = true)
        runCurrent()
        assertFalse(browser().hasMore)
        assertEquals(83, browser().loadedCaptures)
        assertEquals(listOf(40, 80, 40, 80), connection.pageRequests)
        assertTrue(connection.thumbnailRequests.isEmpty())
        val downloads = photoBatchDownloads(groupCameraPhotos(browser().photos),
            setOf(WifiPhotoBatchFormat.Jpeg, WifiPhotoBatchFormat.Raw), browser().savedDownloads, false)
        controller.downloadPhotos("camera", downloads)
        runCurrent()
        assertEquals((2L..167L).toList(), connection.downloadedHandles)

        controller.browsePhotos("camera")
        runCurrent()
        assertEquals(range, browser().dateRange)
        assertEquals(83, browser().totalObjects)
        assertEquals(40, browser().loadedCaptures)
        controller.browsePhotos("camera", null)
        runCurrent()
        assertNull(browser().dateRange)
        assertEquals(84, browser().totalObjects)
        controller.closeAndJoin()
    }

    @Test
    fun gridAppendsOncePreservesSelectionAndRefreshRestartsAtTheBeginning() = runTest {
        val registry = CameraSessionRegistry()
        val connection = pagedConnection().apply { thumbnailImage = PreviewBitmap(160, 80) }
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        model.togglePhotoSelection("photo:1")
        connection.pageGate = CompletableDeferred()
        repeat(2) { controller.loadMorePhotos("camera") }
        runCurrent()
        assertEquals(listOf(40), connection.pageRequests)
        connection.pageGate!!.complete(Unit)
        runCurrent()
        model.reconcilePhotoSelection()
        assertEquals(setOf("photo:1"), model.selectedPhotoIds)
        model.togglePhotoSelection("photo:41")
        assertEquals(setOf("photo:1", "photo:41"), model.selectedPhotoIds)
        controller.loadMorePhotos("camera")
        runCurrent()
        assertEquals(listOf(40), connection.pageRequests)
        assertTrue(connection.thumbnailRequests.isEmpty())
        controller.photoThumbnail("camera", 3)
        controller.photoThumbnail("camera", 3)
        assertEquals(listOf(3L), connection.thumbnailRequests)
        controller.browsePhotos("camera")
        runCurrent()
        model.reconcilePhotoSelection()
        assertEquals(setOf("photo:1"), model.selectedPhotoIds)
        assertEquals(40, registry.get("camera")!!.wifiRemote.photoBrowser.loadedCaptures)
        controller.photoThumbnail("camera", 3)
        assertEquals(listOf(3L, 3L), connection.thumbnailRequests)
        controller.closeAndJoin()
    }

    @Test
    fun catalogErrorsAndTimeoutsReachTheErrorLoggerOnceAndUserCancellationIsSilent() = runTest {
        val errors = mutableListOf<Pair<String, Throwable?>>()
        KmLogging.setLoggers(object : Logger by PrintLogger(FixedLogLevel(false)) {
            override fun isLoggingError() = true
            override fun error(tag: String, msg: String, t: Throwable?) {
                errors += msg to t
            }
        })
        val registry = CameraSessionRegistry()
        val catalogError = IllegalArgumentException("Camera catalog did not advance")
        var stall = false
        val connection = object : WifiRemoteConnection by Connection() {
            override suspend fun openPhotoBrowser(dateRange: PhotoDateRange?): CameraPhotoPage {
                if (stall) withTimeout(1.seconds) { awaitCancellation() }
                throw catalogError
            }
        }
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.failed)
        assertEquals("Failed to open the photo catalog over Wi-Fi", errors.single().first)
        assertSame(catalogError, errors.single().second)

        stall = true
        controller.browsePhotos("camera")
        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.failed)
        assertEquals(2, errors.size)
        assertIs<TimeoutCancellationException>(errors.last().second)

        controller.browsePhotos("camera")
        runCurrent()
        controller.cancelPhotoOperation("camera")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        controller.closeAndJoin()
        assertEquals(2, errors.size)
    }

    @Test
    fun failedViewerPageRetainsCurrentPhotosAndCanBeRetried() = runTest {
        val registry = CameraSessionRegistry()
        val connection = pagedConnection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        val originalPage = registry.get("camera")!!.wifiRemote.photoBrowser.photos
        model.openPhoto("photo:39")
        connection.failPage = true
        model.viewPhotoAt(40)
        runCurrent()
        val failed = registry.get("camera")!!.wifiRemote.photoBrowser
        assertTrue(failed.failed)
        assertFalse(failed.loading)
        assertEquals(originalPage, failed.photos)
        assertEquals(40, failed.loadedCaptures)
        assertEquals(40, model.viewedPhotoIndex)
        connection.failPage = false
        model.viewPhotoAt(40)
        runCurrent()
        assertEquals(listOf(40, 40), connection.pageRequests)
        assertEquals(42, registry.get("camera")!!.wifiRemote.photoBrowser.loadedCaptures)
        assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.failed)
        controller.closeAndJoin()
        model.reconcilePhotoSelection()
        assertNull(model.viewedPhotoIndex)
    }

    @Test
    fun viewerDoesNotTurnPagesDuringDownloadAndSelectionTapsDoNotOpenIt() = runTest {
        val registry = CameraSessionRegistry()
        val connection = pagedConnection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        model.togglePhotoSelection("photo:0")
        model.openPhoto("photo:0")
        assertNull(model.viewedPhotoIndex)
        model.clearPhotoSelection()
        model.openPhoto("photo:0")
        model.viewPhotoAt(-1)
        assertEquals(0, model.viewedPhotoIndex)
        controller.downloadPhoto("camera", 0)
        runCurrent()
        model.viewPhotoAt(39)
        assertEquals(
            39,
            model.viewedPhotoIndex,
            "Viewing loaded photos remains available during download"
        )
        model.viewPhotoAt(40)
        assertEquals(39, model.viewedPhotoIndex)
        assertTrue(connection.pageRequests.isEmpty())
        controller.cancelPhotoOperation("camera")
        runCurrent()
        connection.pageGate = CompletableDeferred()
        model.viewPhotoAt(40)
        runCurrent()
        model.navigateBack { error("Viewer must return to grid while a page loads") }
        assertNull(model.viewedPhotoIndex)
        connection.pageGate!!.complete(Unit)
        runCurrent()
        model.reconcilePhotoSelection()
        assertNull(model.viewedPhotoIndex, "Completing a page load must not reopen the viewer")
        assertEquals(42, registry.get("camera")!!.wifiRemote.photoBrowser.loadedCaptures)
        controller.closeAndJoin()
    }

    private class ManualSetup(private val connection: Connection) : WifiManualSetupConnector {
        val credentials = CameraWifiCredentials("DIRECT-camera", "secret-pass", null)
        var preparations = 0
        var opens = 0
        var prepareGate: CompletableDeferred<Unit>? = null
        var openGate: CompletableDeferred<Unit>? = null
        var missingCredentials = false
        var openFailure: WifiRemoteFailure? = null
        override suspend fun prepare(identifier: String): CameraWifiCredentials? {
            preparations++
            prepareGate?.await()
            return credentials.takeUnless { missingCredentials }
        }

        override suspend fun open(
            credentials: CameraWifiCredentials,
            scope: kotlinx.coroutines.CoroutineScope
        ): WifiRemoteConnection {
            assertTrue(credentials === this.credentials)
            opens++
            openGate?.await()
            openFailure?.let { throw WifiRemoteConnectException(it) }
            return connection
        }
    }

    @Test
    fun manualSetupSurvivesWifiSettingsAndWaitsForExplicitConfirmation() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val setup = ManualSetup(connection)
        val controls = mutableListOf<String>()
        val controller = WifiRemoteController(
            backgroundScope,
            registry,
            { _, _ -> error("Must detect the camera network") },
            { controls += "claim" },
            { controls += "release" },
            manualSetupConnector = setup
        )
        assertFalse(controller.supportsAutomaticConnection)
        assertTrue(controller.supportsManualSetup)
        controller.continueManualConnection("camera")
        controller.prepareManualConnection("camera")
        runCurrent()
        val waiting = registry.get("camera")!!.wifiRemote
        assertEquals(WifiRemotePhase.AwaitingManualNetwork, waiting.phase)
        assertEquals("DIRECT-camera", waiting.manualNetwork?.ssid)
        assertEquals("secret-pass", waiting.manualNetwork?.password)
        assertFalse(waiting.toString().contains("secret-pass"))
        assertFalse(waiting.toString().contains("DIRECT-camera"))
        controller.prepareManualConnection("camera")
        controller.continueManualConnection("other-camera")
        advanceTimeBy(30.seconds)
        runCurrent()
        assertEquals(1, setup.preparations)
        assertEquals(0, setup.opens)
        assertEquals(listOf("claim"), controls)
        assertEquals("CAMERA", controller.owner.value)

        controller.continueManualConnection("camera")
        assertEquals(WifiRemotePhase.OpeningSession, registry.get("camera")!!.wifiRemote.phase)
        controller.continueManualConnection("camera")
        runCurrent()
        assertEquals(1, setup.opens)
        assertEquals(WifiRemotePhase.Ready, registry.get("camera")!!.wifiRemote.phase)
        assertNull(registry.get("camera")!!.wifiRemote.manualNetwork)
        controller.closeAndJoin()
        assertNull(controller.owner.value)
        assertEquals(listOf("claim", "release"), controls)
        assertTrue("connection" in connection.cleanup)
    }

    @Test
    fun closingManualSetupClearsCredentialsAndReleasesControlsWithoutOpeningSockets() = runTest {
        val registry = CameraSessionRegistry()
        val setup = ManualSetup(Connection())
        var releases = 0
        val controller = WifiRemoteController(
            backgroundScope,
            registry,
            { _, _ -> error("Not manual IP entry") },
            {},
            { releases++ },
            manualSetupConnector = setup
        )
        controller.prepareManualConnection("camera")
        runCurrent()
        controller.closeAndJoin("camera")
        assertEquals(0, setup.opens)
        assertEquals(1, releases)
        assertNull(controller.owner.value)
        assertNull(registry.get("camera")?.wifiRemote?.manualNetwork)
        controller.continueManualConnection("camera")
        runCurrent()
        assertEquals(0, setup.opens)
    }

    @Test
    fun failedManualJoinClearsCredentialsAndAllowsAnotherPreparation() = runTest {
        val registry = CameraSessionRegistry()
        val setup =
            ManualSetup(Connection()).apply { openFailure = WifiRemoteFailure.JoinCameraWifi }
        val controller = WifiRemoteController(
            backgroundScope,
            registry,
            { _, _ -> error("Not manual IP entry") },
            {},
            {},
            manualSetupConnector = setup
        )
        controller.prepareManualConnection("camera")
        runCurrent()
        controller.continueManualConnection("camera")
        runCurrent()
        assertEquals(WifiRemoteFailure.JoinCameraWifi, registry.get("camera")!!.wifiRemote.failure)
        assertNull(registry.get("camera")!!.wifiRemote.manualNetwork)
        assertNull(controller.owner.value)
        controller.prepareManualConnection("camera")
        runCurrent()
        assertEquals(2, setup.preparations)
        assertEquals(
            WifiRemotePhase.AwaitingManualNetwork,
            registry.get("camera")!!.wifiRemote.phase
        )
        controller.closeAndJoin()
    }

    @Test
    fun unsuccessfulBluetoothPreparationDoesNotOfferManualJoin() = runTest {
        val registry = CameraSessionRegistry()
        val setup = ManualSetup(Connection()).apply { missingCredentials = true }
        var releases = 0
        val controller = WifiRemoteController(
            backgroundScope,
            registry,
            { _, _ -> error("Not manual IP entry") },
            {},
            { releases++ },
            manualSetupConnector = setup
        )
        controller.prepareManualConnection("camera")
        runCurrent()
        assertEquals(
            WifiRemoteFailure.CameraSetupFailed,
            registry.get("camera")!!.wifiRemote.failure
        )
        assertNull(registry.get("camera")!!.wifiRemote.manualNetwork)
        assertEquals(0, setup.opens)
        assertEquals(1, releases)
        assertNull(controller.owner.value)
    }

    @Test
    fun preparationAndSessionOpeningWaitUntilExplicitlyCancelled() = runTest {
        val registry = CameraSessionRegistry()
        val setup = ManualSetup(Connection()).apply { prepareGate = CompletableDeferred() }
        val controller = WifiRemoteController(
            backgroundScope,
            registry,
            { _, _ -> error("Not manual IP entry") },
            {},
            {},
            manualSetupConnector = setup
        )
        controller.prepareManualConnection("camera")
        runCurrent()
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals("CAMERA", controller.owner.value)
        controller.closeAndJoin()
        assertNull(controller.owner.value)
        setup.prepareGate = null
        setup.openGate = CompletableDeferred()
        controller.prepareManualConnection("camera")
        runCurrent()
        controller.continueManualConnection("camera")
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals("CAMERA", controller.owner.value)
        controller.closeAndJoin()
        assertEquals(1, setup.opens)
        assertNull(controller.owner.value)
        assertNull(registry.get("camera")?.wifiRemote?.manualNetwork)
    }

    @Test
    fun sessionStaysOpenUntilExplicitlyDisconnected() = runTest {
        val connection = Connection().apply { shutdownEnabled = true }
        val registry = CameraSessionRegistry()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals("CAMERA", controller.owner.value)
        assertEquals(WifiRemotePhase.Ready, registry.get("camera")!!.wifiRemote.phase)
        assertEquals(1, connection.previewStarts)
        assertTrue(connection.cleanup.isEmpty())
        controller.closeAndJoin()
        assertNull(controller.owner.value)
        assertEquals(listOf("preview", "wifi-off", "connection"), connection.cleanup)
    }

    @Test
    fun backFromGalleryResumesPreviewBeforeLeavingTheRemoteScreen() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        var exits = 0
        val close = { exits++; controller.disconnect("camera") }
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()

        model.navigateBack(close)
        runCurrent()

        assertEquals(0, exits)
        assertEquals("CAMERA", controller.owner.value)
        assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        assertEquals(2, connection.previewStarts)
        assertFalse("connection" in connection.cleanup)

        model.navigateBack(close)
        runCurrent()
        assertEquals(1, exits)
        assertTrue("connection" in connection.cleanup)
    }

    @Test
    fun backFromFullScreenOnlyShrinksThePreview() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        model.expandPreview()
        assertFalse(model.fullScreenPreview)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        model.expandPreview()
        assertFalse(model.fullScreenPreview, "Wait for a live preview before expanding")
        registry.updateWifiRemote("CAMERA", registry.get("camera")!!.wifiRemote.copy(
            hasLiveView = true, preview = WifiPreviewStatus.Streaming))
        model.expandPreview()
        assertTrue(model.fullScreenPreview)

        model.navigateBack { error("Minimizing must not exit remote shooting") }
        runCurrent()

        assertFalse(model.fullScreenPreview)
        assertEquals("CAMERA", controller.owner.value)
        assertEquals(1, connection.previewStarts)
        assertTrue(connection.cleanup.isEmpty())
        controller.closeAndJoin()
    }

    @Test
    fun backDuringDownloadDoesNotDisconnectOrLeaveTheGallery() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        controller.downloadPhoto("camera", 42L)
        runCurrent()

        model.navigateBack { error("Busy gallery must not exit remote shooting") }
        runCurrent()

        assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        assertTrue(registry.get("camera")!!.wifiRemote.imageTransfer.busy)
        assertFalse("connection" in connection.cleanup)
        controller.cancelPhotoOperation("camera")
        runCurrent()
        model.navigateBack { error("Gallery must return to live view") }
        runCurrent()
        assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        assertEquals(2, connection.previewStarts)
        controller.closeAndJoin()
    }

    @Test
    fun fourSecondCaptureResumesInterruptedLiveViewOnTheSameSession() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        var opens = 0
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> opens++; connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        connection.liveFrames.send(PreviewBitmap())
        runCurrent()
        assertEquals(WifiPreviewStatus.Streaming, registry.get("camera")!!.wifiRemote.preview)

        assertTrue(controller.capture("camera"))
        connection.liveFrames.close()
        connection.liveFrames = Channel(Channel.CONFLATED)
        runCurrent()
        advanceTimeBy(4.seconds)
        assertEquals(WifiPreviewStatus.Paused, registry.get("camera")!!.wifiRemote.preview)
        assertNull(controller.image.value)
        assertEquals(1, connection.previewStarts)

        connection.result.complete(WifiCaptureStatus.Captured)
        val freshFrame = PreviewBitmap()
        connection.liveFrames.send(freshFrame)
        runCurrent()
        assertSame(freshFrame, controller.image.value)
        assertEquals(WifiPreviewStatus.Streaming, registry.get("camera")!!.wifiRemote.preview)
        assertEquals(2, connection.previewStarts)
        assertEquals(1, connection.captures)
        assertEquals(1, opens)
        controller.closeAndJoin()
    }

    @Test
    fun frameTimeoutAfterCaptureConfirmationRecoversWhenCameraIsReady() = runTest {
        val registry = CameraSessionRegistry()
        val camera = Connection()
        var attempts = 0
        val connection = object : WifiRemoteConnection by camera {
            override val images = flow {
                when (++attempts) {
                    1 -> {
                        emit(PreviewBitmap())
                        withTimeout(10.seconds) { awaitCancellation() }
                    }
                    2 -> throw SonyLiveViewHttpStatus(503)
                    else -> emitAll(camera.images)
                }
            }
        }
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertTrue(controller.capture("camera"))
        advanceTimeBy(4.seconds)
        camera.result.complete(WifiCaptureStatus.Captured)
        runCurrent()
        advanceTimeBy(6.seconds)
        runCurrent()
        assertEquals(WifiPreviewStatus.Paused, registry.get("camera")!!.wifiRemote.preview)
        val freshFrame = PreviewBitmap()
        camera.liveFrames.send(freshFrame)
        advanceTimeBy(3.seconds)
        assertSame(freshFrame, controller.image.value)
        assertEquals(3, attempts)
        assertEquals(1, camera.captures)
        controller.closeAndJoin()
    }

    @Test
    fun disconnectWhilePreviewWaitsForCaptureCancelsRecovery() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        connection.liveFrames.send(PreviewBitmap())
        runCurrent()
        assertTrue(controller.capture("camera"))
        connection.liveFrames.close()
        advanceTimeBy(4.seconds)
        assertEquals(WifiPreviewStatus.Paused, registry.get("camera")!!.wifiRemote.preview)
        controller.closeAndJoin()
        advanceTimeBy(60.seconds)
        assertEquals(1, connection.previewStarts)
        assertNull(controller.owner.value)
    }

    @Test
    fun timedBulbResumesLiveFramesOnTheSameConnectionAfterProcessing() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        var opens = 0
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> opens++; connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        connection.liveFrames.send(PreviewBitmap())
        runCurrent()
        fun preview() = registry.get("camera")!!.wifiRemote.preview
        assertEquals(WifiPreviewStatus.Streaming, preview())

        assertTrue(controller.startBulbTimer("camera", 15))
        runCurrent()
        assertEquals(listOf("preview"), connection.cleanup)
        assertEquals(WifiPreviewStatus.Paused, preview())
        assertNull(controller.image.value)
        advanceTimeBy(15.seconds)
        runCurrent()
        assertEquals(BulbPhase.Processing, registry.get("camera")!!.bulbTimer.phase)
        advanceTimeBy(12.seconds)
        assertEquals(WifiPreviewStatus.Paused, preview())
        assertEquals(1, connection.previewStarts)

        connection.result.complete(WifiCaptureStatus.Captured)
        runCurrent()
        assertEquals(WifiPreviewStatus.Waiting, preview())
        val freshFrame = PreviewBitmap()
        connection.liveFrames.send(freshFrame)
        runCurrent()
        assertEquals(freshFrame, controller.image.value)
        assertEquals(WifiPreviewStatus.Streaming, preview())
        assertEquals(WifiCaptureStatus.Captured, registry.get("camera")!!.wifiRemote.capture)
        assertEquals(2, connection.previewStarts)
        assertEquals(1, opens)
        assertEquals(1, connection.captures)
        controller.closeAndJoin()
    }

    @Test
    fun stoppingBulbDuringTheSelfTimerResumesPreviewWithoutFiring() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        connection.liveFrames.send(PreviewBitmap())
        runCurrent()
        controller.selectSelfTimer("camera", 600)
        runCurrent()
        assertTrue(controller.startBulbTimer("camera", 30))
        runCurrent()
        fun state() = registry.get("camera")!!.wifiRemote
        assertTrue(state().selfTimer.pending)
        assertEquals(WifiPreviewStatus.Paused, state().preview)

        controller.stopBulbTimer("camera")
        runCurrent()
        assertEquals(WifiCaptureStatus.Idle, state().capture)
        assertEquals(BulbPhase.Idle, registry.get("camera")!!.bulbTimer.phase)
        assertEquals(WifiSelfTimerState(seconds = 600), state().selfTimer)
        val frame = PreviewBitmap()
        connection.liveFrames.send(frame)
        runCurrent()
        assertSame(frame, controller.image.value)
        assertEquals(WifiPreviewStatus.Streaming, state().preview)
        advanceTimeBy(600.seconds)
        runCurrent()
        assertEquals(0, connection.captures)
        assertTrue(controller.capture("camera"))
        controller.closeAndJoin()
    }

    @Test
    fun networkLossDuringBulbClosesTheSessionWithoutRestartingPreview() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertTrue(controller.startBulbTimer("camera", 30))
        runCurrent()
        connection.losses.send(Unit)
        runCurrent()
        assertEquals(listOf("preview", "bulb", "connection"), connection.cleanup)
        assertEquals(1, connection.previewStarts)
        assertEquals(WifiRemoteFailure.NetworkLost, registry.get("camera")!!.wifiRemote.failure)
        assertNull(controller.owner.value)
    }

    @Test
    fun bulbBlocksCaptureAndBrowsingUntilStopAndProcessingComplete() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertTrue(controller.startBulbTimer("camera", 30))
        runCurrent()
        controller.capture("camera")
        controller.browsePhotos("camera")
        assertFalse(controller.startBulbTimer("camera", 5))
        assertEquals(1, connection.captures)
        assertFalse(connection.browsing)
        controller.stopBulbTimer("camera")
        controller.stopBulbTimer("camera")
        runCurrent()
        assertEquals(BulbPhase.Processing, registry.get("camera")!!.bulbTimer.phase)
        assertFalse(controller.startBulbTimer("camera", 5))
        connection.result.complete(WifiCaptureStatus.Captured)
        runCurrent()
        assertEquals(BulbPhase.Finished, registry.get("camera")!!.bulbTimer.phase)
        assertEquals(1, connection.cleanup.count { it == "bulb" })
        assertEquals(2, connection.previewStarts)
        controller.closeAndJoin()
    }

    @Test
    fun heldShutterKeepsTheOneHourLimitAndCanBeReleasedEarly() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val shutter: ShutterControls = controller
        controller.connect("camera", "127.0.0.1")
        runCurrent()

        assertTrue(shutter.startBulbHold("camera"))
        runCurrent()
        assertEquals(3600, registry.get("camera")!!.bulbTimer.remainingSeconds)
        assertFalse(shutter.capture("camera"))
        shutter.stopBulbTimer("camera")
        runCurrent()
        assertEquals(BulbPhase.Processing, registry.get("camera")!!.bulbTimer.phase)
        connection.result.complete(WifiCaptureStatus.Captured)
        runCurrent()
        assertEquals(BulbPhase.Finished, registry.get("camera")!!.bulbTimer.phase)
        controller.closeAndJoin()
    }

    @Test
    fun wifiCannotTakeOverAnActiveBluetoothBulbTimer() = runTest {
        val registry = CameraSessionRegistry()
        registry.upsert("camera") {
            it.copy(
                bulbTimer = BulbTimerState(
                    BulbPhase.Exposing, 5
                )
            )
        }
        val controller = WifiRemoteController(
            backgroundScope, registry,
            { _, _ -> error("Must not connect during exposure") }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertNull(controller.owner.value)
    }

    @Test
    fun disconnectFinishesCaptureAndPreviewCleanupBeforeClosingConnection() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, { connection.cleanup += "ble" })
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertEquals(WifiRemotePhase.Ready, registry.get("camera")?.wifiRemote?.phase)
        val shutter: ShutterControls = controller
        assertTrue(shutter.capture("camera"))
        assertFalse(shutter.capture("camera"))
        runCurrent()
        assertEquals(1, connection.captures)
        controller.disconnect("camera")
        runCurrent()
        assertEquals(setOf("preview", "capture"), connection.cleanup.take(2).toSet())
        assertEquals(listOf("connection", "ble"), connection.cleanup.takeLast(2))
        assertNull(controller.owner.value)
        assertNull(registry.get("camera"))
    }

    @Test
    fun networkFailureSurvivesCleanupAndSuccessfulRetryClearsGuidance() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        var fail = true
        var releases = 0
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ ->
            if (fail) throw WifiRemoteConnectException(WifiRemoteFailure.NetworkConnectionFailed)
            connection
        }, {}, { releases++ })
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertEquals(
            WifiRemoteFailure.NetworkConnectionFailed,
            registry.get("camera")!!.wifiRemote.failure
        )
        assertEquals(1, releases)
        assertNull(controller.owner.value)

        fail = false
        controller.connect("camera", "127.0.0.1")
        assertNull(registry.get("camera")!!.wifiRemote.failure)
        runCurrent()
        assertEquals(WifiRemotePhase.Ready, registry.get("camera")!!.wifiRemote.phase)
        controller.closeAndJoin()
    }

    @Test
    fun failedOpenCanRetryAndNeverCreatesDuplicateSessions() = runTest {
        val registry = CameraSessionRegistry()
        var opens = 0
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ ->
            opens++
            throw WifiRemoteConnectException(WifiRemoteFailure.JoinCameraWifi)
        }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertEquals(WifiRemoteFailure.JoinCameraWifi, registry.get("camera")?.wifiRemote?.failure)
        assertNull(controller.owner.value)
        controller.connect("camera", "127.0.0.1")
        controller.connect("other", "127.0.0.1")
        runCurrent()
        assertEquals(2, opens)
        assertNull(registry.get("other"))
    }

    @Test
    fun focusingBlocksDuplicatePressAndSurfacesUnconfirmedResult() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection().apply { reportFocusing = true }
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertTrue(controller.capture("camera"))
        runCurrent()
        assertEquals(WifiCaptureStatus.Focusing, registry.get("camera")!!.wifiRemote.capture)
        assertFalse(controller.capture("camera"))
        connection.result.complete(WifiCaptureStatus.FocusUnconfirmed)
        runCurrent()
        assertEquals(
            WifiCaptureStatus.FocusUnconfirmed,
            registry.get("camera")!!.wifiRemote.capture
        )
        assertEquals(1, connection.captures)
        controller.closeAndJoin()
    }

    @Test
    fun drainingConfirmationBlocksAnotherShutterAndPreservesFinalFailure() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection().apply { reportConfirmation = true }
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertTrue(controller.capture("camera"))
        runCurrent()
        assertEquals(WifiCaptureStatus.Draining, registry.get("camera")!!.wifiRemote.capture)
        assertTrue(registry.get("camera")!!.wifiRemote.capture.active)
        assertFalse(controller.capture("camera"))
        assertEquals(1, connection.captures)
        connection.result.complete(WifiCaptureStatus.Uncertain)
        runCurrent()
        assertEquals(WifiCaptureStatus.Uncertain, registry.get("camera")!!.wifiRemote.capture)
        assertFalse(registry.get("camera")!!.wifiRemote.capture.active)
        controller.closeAndJoin()
    }

    @Test
    fun connectionPrepareTimeoutIsHonoredDuringDisconnect() = runTest {
        val registry = CameraSessionRegistry()
        val gate = CompletableDeferred<Unit>()
        val connection = Connection().apply {
            prepareTimeoutMs = 10_000L
            prepareGate = gate
        }
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        val closing = async { controller.closeAndJoin() }
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(!closing.isCompleted, "The connection's longer prepare budget must be used")
        gate.complete(Unit)
        closing.await()
        assertTrue(connection.cleanup.contains("connection"))
    }

    @Test
    fun captureConfirmationDisappearsAfterThreeSeconds() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        connection.liveFrames.send(PreviewBitmap())
        runCurrent()
        controller.capture("camera")
        connection.result.complete(WifiCaptureStatus.Captured)
        runCurrent()
        val nextFrame = PreviewBitmap()
        connection.liveFrames.send(nextFrame)
        runCurrent()
        assertSame(nextFrame, controller.image.value)
        advanceTimeBy(2.seconds)
        assertEquals(WifiCaptureStatus.Captured, registry.get("camera")!!.wifiRemote.capture)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(WifiCaptureStatus.Idle, registry.get("camera")!!.wifiRemote.capture)
        assertEquals(WifiRemotePhase.Ready, registry.get("camera")!!.wifiRemote.phase)
        assertEquals(1, connection.previewStarts)
        controller.closeAndJoin()
    }

    @Test
    fun oldConfirmationTimerCannotClearANewerShotOrItsResult() = runTest {
        for (pending in listOf(false, true)) {
            val registry = CameraSessionRegistry()
            val connection = Connection()
            val controller =
                WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
            controller.connect("camera", "127.0.0.1")
            runCurrent()
            controller.capture("camera")
            connection.result.complete(WifiCaptureStatus.Captured)
            runCurrent()
            advanceTimeBy(2.seconds)
            connection.result = CompletableDeferred()
            controller.capture("camera")
            if (!pending) connection.result.complete(WifiCaptureStatus.Captured)
            runCurrent()
            advanceTimeBy(2.seconds)
            runCurrent()
            assertEquals(
                if (pending) WifiCaptureStatus.Shooting else WifiCaptureStatus.Captured,
                registry.get("camera")!!.wifiRemote.capture,
            )
            if (pending) {
                connection.result.complete(WifiCaptureStatus.Captured)
                runCurrent()
                advanceTimeBy(2.seconds)
                assertEquals(
                    WifiCaptureStatus.Captured,
                    registry.get("camera")!!.wifiRemote.capture
                )
            }
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(WifiCaptureStatus.Idle, registry.get("camera")!!.wifiRemote.capture)
            controller.closeAndJoin()
        }
    }

    @Test
    fun reportsConfirmedCaptureAndClosesOnNetworkLossWithoutRetry() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.capture("camera")
        runCurrent()
        connection.result.complete(WifiCaptureStatus.Captured)
        runCurrent()
        assertEquals(WifiCaptureStatus.Captured, registry.get("camera")?.wifiRemote?.capture)
        connection.losses.send(Unit)
        runCurrent()
        assertEquals(WifiRemoteFailure.NetworkLost, registry.get("camera")?.wifiRemote?.failure)
        assertEquals(1, connection.captures)
        assertNull(controller.owner.value)
    }

    @Test
    fun cancellationWhileOpeningReleasesBleOwnership() = runTest {
        var released = false
        val controller = WifiRemoteController(backgroundScope, CameraSessionRegistry(), { _, _ -> awaitCancellation() },
            {}, { released = true })
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.closeAndJoin()
        assertTrue(released)
        assertNull(controller.owner.value)
    }

    @Test
    fun cancellationBeforeDispatchDoesNotLeaveBusyOwner() = runTest {
        val controller = WifiRemoteController(backgroundScope, CameraSessionRegistry(), { _, _ -> awaitCancellation() }, {}, {})
        controller.connect("camera", "127.0.0.1")
        controller.disconnect()
        runCurrent()
        assertNull(controller.owner.value)
    }

    @Test
    fun automaticApprovalUsesSessionStateAndExcludesAnotherAttempt() = runTest {
        val registry = CameraSessionRegistry()
        var attempts = 0
        var released = false
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> error("Not manual") }, {},
            { released = true }, WifiAutomaticConnector { id, _, onPhase ->
                assertEquals("CAMERA", id)
                attempts++
                onPhase(WifiRemotePhase.AwaitingNetworkApproval)
                awaitCancellation()
            })
        controller.connectAutomatically("camera")
        runCurrent()
        assertEquals(WifiRemotePhase.AwaitingNetworkApproval, registry.get("camera")?.wifiRemote?.phase)
        controller.connectAutomatically("other")
        controller.connect("other", "127.0.0.1")
        controller.capture("camera")
        assertEquals(1, attempts)
        controller.closeAndJoin()
        assertTrue(released)
        assertNull(controller.owner.value)
    }

    @Test
    fun disconnectRequestsWifiOffAfterPreviewCleanupAndBeforeClosingSockets() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection().apply { shutdownEnabled = true }
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.closeAndJoin()
        assertEquals(listOf("preview", "wifi-off", "connection"), connection.cleanup)
        assertEquals(WifiShutdownStatus.Requested, registry.get("camera")?.wifiRemote?.wifiShutdown)
    }

    @Test
    fun connectionLossDoesNotAttemptWifiShutdown() = runTest {
        val connection = Connection().apply { shutdownEnabled = true }
        val controller = WifiRemoteController(
            backgroundScope,
            CameraSessionRegistry(),
            { _, _ -> connection },
            {},
            {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        connection.losses.send(Unit)
        runCurrent()
        assertFalse("wifi-off" in connection.cleanup)
    }

    @Test
    fun browserPausesPreviewBlocksCaptureAndPreventsDuplicateDownloads() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        controller.capture("camera")
        runCurrent()
        assertEquals(listOf("preview", "browse"), connection.cleanup)
        assertEquals(0, connection.captures)
        controller.downloadPhoto("camera", 42L)
        controller.downloadPhoto("camera", 42L)
        runCurrent()
        assertEquals(1, connection.downloads)
        connection.downloadResult.complete(
            WifiImageTransferState(
                WifiImageTransferStatus.Saved,
                "DSC.JPG"
            )
        )
        runCurrent()
        controller.downloadPhoto("camera", 42L)
        runCurrent()
        assertEquals(1, connection.downloads)
        assertEquals(setOf(WifiPhotoDownload(42)), registry.get("camera")?.wifiRemote?.photoBrowser?.savedDownloads)
        controller.leavePhotoBrowser("camera")
        runCurrent()
        assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        controller.closeAndJoin()
        assertEquals(
            listOf("browse-close", "preview", "connection"),
            connection.cleanup.takeLast(3)
        )
    }

    @Test
    fun navigatingPhotosClearsSavedMessagesButRetainsDownloadedFiles() = runTest {
        val registry = CameraSessionRegistry()
        val connection = pagedConnection().apply {
            downloadResult.complete(WifiImageTransferState(WifiImageTransferStatus.Saved))
        }
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        model.openPhoto("photo:0")
        controller.downloadPhoto("camera", 0L)
        runCurrent()
        assertEquals("0.JPG", registry.get("camera")!!.wifiRemote.imageTransfer.filename)
        model.viewPhotoAt(0)
        controller.clearPhotoTransferResult("other-camera")
        assertEquals(
            WifiImageTransferStatus.Saved,
            registry.get("camera")!!.wifiRemote.imageTransfer.status
        )
        model.viewPhotoAt(1)
        assertEquals(WifiImageTransferState(), registry.get("camera")!!.wifiRemote.imageTransfer)
        controller.downloadPhoto("camera", 2L)
        runCurrent()
        assertEquals(
            WifiImageTransferStatus.Saved,
            registry.get("camera")!!.wifiRemote.imageTransfer.status
        )
        model.closePhoto()
        assertEquals(WifiImageTransferState(), registry.get("camera")!!.wifiRemote.imageTransfer)
        controller.downloadPhoto("camera", 4L)
        runCurrent()
        model.openPhoto("photo:3")
        assertEquals(WifiImageTransferState(), registry.get("camera")!!.wifiRemote.imageTransfer)
        assertEquals(
            setOf(WifiPhotoDownload(0L), WifiPhotoDownload(2L), WifiPhotoDownload(4L)),
            registry.get("camera")!!.wifiRemote.photoBrowser.savedDownloads,
        )
        controller.downloadPhoto("camera", 0L)
        runCurrent()
        assertEquals(3, connection.downloads)
        controller.closeAndJoin()
    }

    @Test
    fun eachDownloadConfirmationGetsItsOwnTimeoutAndKeepsSavedFiles() = runTest {
        val registry = CameraSessionRegistry()
        val connection = pagedConnection().apply {
            // Two different handles can have the same filename on the card.
            photos = photos.map { it.copy(filename = "DSC.JPG") }
            downloadResult.complete(WifiImageTransferState(WifiImageTransferStatus.Saved))
        }
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        fun state() = registry.get("camera")!!.wifiRemote
        fun startConfirmationTimer() {
            val result = state().imageTransfer
            launch { model.dismissDownloadConfirmationAfter(result, 4.seconds) }
        }

        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        controller.downloadPhoto("camera", 0L)
        runCurrent()
        startConfirmationTimer()
        advanceTimeBy(2.seconds)
        controller.downloadPhoto("camera", 2L)
        runCurrent()
        startConfirmationTimer()
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(WifiImageTransferStatus.Saved, state().imageTransfer.status)
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(WifiImageTransferState(), state().imageTransfer)
        assertEquals(setOf(WifiPhotoDownload(0L), WifiPhotoDownload(2L)), state().photoBrowser.savedDownloads)

        controller.downloadPhotos("camera", listOf(WifiPhotoDownload(4L), WifiPhotoDownload(6L)))
        runCurrent()
        assertEquals(2, state().imageTransfer.completedFiles)
        startConfirmationTimer()
        advanceTimeBy(4.seconds)
        runCurrent()
        assertEquals(WifiImageTransferState(), state().imageTransfer)
        assertEquals(4, state().photoBrowser.savedDownloads.size)
        controller.closeAndJoin()
    }

    @Test
    fun clearingResultsPreservesDownloadsAndConversionsInProgress() = runTest {
        for (format in WifiPhotoDownloadFormat.entries) {
            val registry = CameraSessionRegistry()
            val connection = Connection().apply {
                photos = listOf(
                    WifiCameraPhoto(
                        42L,
                        "PHOTO.HIF",
                        100L,
                        "image/heif",
                        "",
                        captureId = "photo"
                    )
                )
            }
            val controller =
                WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
            val model = WifiRemoteViewModel("camera", controller)
            controller.connect("camera", "127.0.0.1")
            runCurrent()
            controller.browsePhotos("camera")
            runCurrent()
            controller.downloadPhoto("camera", 42L, format)
            runCurrent()
            val progress = registry.get("camera")!!.wifiRemote.imageTransfer
            assertTrue(progress.busy)
            controller.clearPhotoTransferResult("camera")
            model.openPhoto("photo")
            model.closePhoto()
            assertEquals(progress, registry.get("camera")!!.wifiRemote.imageTransfer)
            connection.downloadResult.complete(WifiImageTransferState(WifiImageTransferStatus.Saved))
            runCurrent()
            controller.clearPhotoTransferResult("camera")
            assertEquals(
                WifiImageTransferState(),
                registry.get("camera")!!.wifiRemote.imageTransfer
            )
            assertEquals(
                setOf(WifiPhotoDownload(42L, format)),
                registry.get("camera")!!.wifiRemote.photoBrowser.savedDownloads
            )
            controller.closeAndJoin()
        }
    }

    @Test
    fun pairedCapturesPreferCompanionPreviewsAndDownloadEachSelectedFormatIndependently() =
        runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection().apply {
            thumbnailImage = PreviewBitmap(160, 80)
            photos = listOf(
                WifiCameraPhoto(42, "ONE.HIF", 100, "image/heif", "", captureId = "one"),
                WifiCameraPhoto(43, "ONE.ARW", 100, "image/x-sony-arw", "", captureId = "one"),
                WifiCameraPhoto(44, "TWO.JPG", 100, "image/jpeg", "", captureId = "two"),
                WifiCameraPhoto(45, "TWO.ARW", 100, "image/x-sony-arw", "", captureId = "two"),
                WifiCameraPhoto(46, "THREE.HIF", 100, "image/heif", "", captureId = "three"),
            )
        }
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        groupCameraPhotos(connection.photos).forEach { controller.photoThumbnail("camera", it.thumbnail.handle) }
        assertEquals(listOf(43L, 45L, 46L), connection.thumbnailRequests)
            controller.showPhotoPreview("camera", 42L)
            runCurrent()
            controller.showPhotoPreview("camera", 44L)
            runCurrent()
            assertEquals(listOf(42L, 44L), connection.screenPreviewRequests)
        connection.downloadResult.complete(WifiImageTransferState(WifiImageTransferStatus.Saved))
        controller.downloadPhoto("camera", 42)
        runCurrent()
        assertEquals(setOf(WifiPhotoDownload(42)), registry.get("camera")!!.wifiRemote.photoBrowser.savedDownloads)
        controller.downloadPhoto("camera", 43)
        runCurrent()
        assertEquals(listOf(42L, 43L), connection.downloadedHandles)
        assertEquals(setOf(WifiPhotoDownload(42), WifiPhotoDownload(43)), registry.get("camera")!!.wifiRemote.photoBrowser.savedDownloads)
        controller.closeAndJoin()
    }

    @Test
    fun heifPairsFallBackToRawWhenCompanionPreviewIsMissingOrThrows() = runTest {
        for (throws in listOf(false, true)) {
            val connection = Connection().apply {
                photos = listOf(
                    WifiCameraPhoto(42, "ONE.HIF", 100, "image/heif", "", captureId = "one"),
                    WifiCameraPhoto(43, "ONE.ARW", 100, "image/x-sony-arw", "", captureId = "one"),
                )
                thumbnailImage = PreviewBitmap(160, 80)
                if (throws) failingPreviews += 42L else unavailablePreviews += 42L
            }
            val controller = WifiRemoteController(
                backgroundScope,
                CameraSessionRegistry(),
                { _, _ -> connection },
                {},
                {})
            val model = WifiRemoteViewModel("camera", controller)
            controller.connect("camera", "127.0.0.1")
            runCurrent()
            controller.browsePhotos("camera")
            runCurrent()
            val thumbnail = controller.photoThumbnail("camera", 43L)
            assertEquals(listOf(43L), connection.thumbnailRequests)
            assertEquals(160, thumbnail!!.width)
            model.openPhoto("one")
            runCurrent()
            assertEquals(listOf(42L, 43L), connection.screenPreviewRequests)
            assertEquals(42L, controller.photoPreview.value!!.handle)
            assertEquals(connection.screenPreviewImage, controller.photoPreview.value!!.image)
            assertFalse(controller.photoPreview.value!!.loading)
            assertSame(thumbnail, controller.photoThumbnail("camera", 43L))
            controller.closeAndJoin()
        }
    }

    @Test
    fun unavailableHeifAndRawPreviewsKeepTheRawGalleryThumbnail() = runTest {
        val connection = Connection().apply {
            photos = listOf(
                WifiCameraPhoto(42, "ONE.HIF", 100, "image/heif", "", captureId = "one"),
                WifiCameraPhoto(43, "ONE.ARW", 100, "image/x-sony-arw", "", captureId = "one"),
            )
            thumbnailImage = PreviewBitmap(160, 80)
            unavailablePreviews += listOf(42L, 43L)
        }
        val registry = CameraSessionRegistry()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        controller.showPhotoPreview("camera", 42L)
        runCurrent()
        assertEquals(listOf(42L, 43L), connection.screenPreviewRequests)
        assertNull(controller.photoPreview.value!!.image)
        assertFalse(controller.photoPreview.value!!.loading)
        val capture =
            groupCameraPhotos(registry.get("camera")!!.wifiRemote.photoBrowser.photos).single()
        assertEquals(
            connection.thumbnailImage,
            controller.photoThumbnail("camera", capture.thumbnail.handle)
        )
        assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.failed)
        controller.closeAndJoin()
    }

    @Test
    fun jpegCopiesAndOriginalsHaveIndependentSavedStateAndRejectUnsupportedConversions() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection().apply {
            photos = listOf(
                WifiCameraPhoto(42, "ONE.HIF", 100, "image/heif", ""),
                WifiCameraPhoto(43, "TWO.JPG", 100, "image/jpeg", ""),
            )
            downloadResult.complete(WifiImageTransferState(WifiImageTransferStatus.Saved))
        }
        val controller = WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        controller.downloadPhoto("camera", 43, WifiPhotoDownloadFormat.Jpeg)
        assertEquals(0, connection.downloads)
        controller.downloadPhoto("camera", 42, WifiPhotoDownloadFormat.Jpeg)
        runCurrent()
        controller.downloadPhoto("camera", 42, WifiPhotoDownloadFormat.Jpeg)
        runCurrent()
        assertEquals(1, connection.downloads)
        controller.downloadPhoto("camera", 42)
        runCurrent()
        assertEquals(listOf(WifiPhotoDownloadFormat.Jpeg, WifiPhotoDownloadFormat.Original), connection.downloadedFormats)
        assertEquals(setOf(WifiPhotoDownload(42), WifiPhotoDownload(42, WifiPhotoDownloadFormat.Jpeg)),
            registry.get("camera")!!.wifiRemote.photoBrowser.savedDownloads)
        controller.closeAndJoin()

        connection.canConvertHeif = false
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        controller.downloadPhoto("camera", 42, WifiPhotoDownloadFormat.Jpeg)
        runCurrent()
        assertEquals(2, connection.downloads)
        controller.closeAndJoin()
    }

    private fun batchConnection() = Connection().apply {
        photos = listOf(
            WifiCameraPhoto(42, "ONE.HIF", 100, "image/heif", "", captureId = "one"),
            WifiCameraPhoto(43, "ONE.ARW", 100, "image/x-sony-arw", "", captureId = "one"),
            WifiCameraPhoto(44, "TWO.JPG", 100, "image/jpeg", "", captureId = "two"),
            WifiCameraPhoto(
                45,
                "LARGE.ARW",
                600_000_000,
                "image/x-sony-arw",
                "",
                downloadable = false
            ),
        )
        downloadResults = Channel(Channel.UNLIMITED)
    }

    @Test
    fun batchDownloadsRunSequentiallyAndTrackProgressAcrossConversions() = runTest {
        val registry = CameraSessionRegistry()
        val connection = batchConnection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        val batch = listOf(
            WifiPhotoDownload(43),
            WifiPhotoDownload(42, WifiPhotoDownloadFormat.Jpeg),
            WifiPhotoDownload(44)
        )
        controller.downloadPhotos(
            "camera", batch + listOf(
                batch.first(), WifiPhotoDownload(999),
                WifiPhotoDownload(45), WifiPhotoDownload(44, WifiPhotoDownloadFormat.Jpeg)
            )
        )
        runCurrent()
        assertEquals(listOf(43L), connection.downloadedHandles)
        assertEquals(3, registry.get("camera")!!.wifiRemote.imageTransfer.totalFiles)
        controller.downloadPhotos("camera", batch)
        controller.leavePhotoBrowser("camera")
        runCurrent()
        assertEquals(1, connection.downloads)
        assertTrue(connection.browsing)

        connection.downloadResults!!.send(WifiImageTransferState(WifiImageTransferStatus.Saved))
        runCurrent()
        val converting = registry.get("camera")!!.wifiRemote.imageTransfer
        assertEquals(1, converting.completedFiles)
        assertEquals(3, converting.totalFiles)
        assertEquals(WifiImageTransferStatus.Converting, converting.status)
        assertTrue(converting.busy)
        assertEquals(listOf(43L, 42L), connection.downloadedHandles)
        connection.downloadResults!!.send(WifiImageTransferState(WifiImageTransferStatus.Saved))
        runCurrent()
        assertEquals(2, registry.get("camera")!!.wifiRemote.imageTransfer.completedFiles)
        connection.downloadResults!!.send(WifiImageTransferState(WifiImageTransferStatus.Saved))
        runCurrent()
        val finished = registry.get("camera")!!.wifiRemote
        assertEquals(WifiImageTransferStatus.Saved, finished.imageTransfer.status)
        assertEquals(3, finished.imageTransfer.completedFiles)
        assertEquals(batch.toSet(), finished.photoBrowser.savedDownloads)
        controller.downloadPhotos("camera", batch)
        runCurrent()
        assertEquals(3, connection.downloads)
        controller.closeAndJoin()
    }

    @Test
    fun cancellingBatchKeepsCompletedFilesAndRetrySkipsThem() = runTest {
        val registry = CameraSessionRegistry()
        val connection = batchConnection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        val batch = listOf(WifiPhotoDownload(42), WifiPhotoDownload(43), WifiPhotoDownload(44))
        controller.downloadPhotos("camera", batch)
        runCurrent()
        connection.downloadResults!!.send(WifiImageTransferState(WifiImageTransferStatus.Saved))
        runCurrent()
        controller.cancelPhotoOperation("camera")
        runCurrent()
        val cancelled = registry.get("camera")!!.wifiRemote
        assertEquals(WifiImageTransferStatus.Cancelled, cancelled.imageTransfer.status)
        assertEquals(1, cancelled.imageTransfer.completedFiles)
        assertEquals(3, cancelled.imageTransfer.totalFiles)
        assertEquals(setOf(batch.first()), cancelled.photoBrowser.savedDownloads)
        assertEquals(listOf(42L, 43L), connection.downloadedHandles)
        assertEquals("CAMERA", controller.owner.value)

        controller.downloadPhotos("camera", batch)
        runCurrent()
        assertEquals(2, registry.get("camera")!!.wifiRemote.imageTransfer.totalFiles)
        repeat(2) {
            connection.downloadResults!!.send(WifiImageTransferState(WifiImageTransferStatus.Saved))
            runCurrent()
        }
        assertEquals(listOf(42L, 43L, 43L, 44L), connection.downloadedHandles)
        assertEquals(batch.toSet(), registry.get("camera")!!.wifiRemote.photoBrowser.savedDownloads)
        controller.closeAndJoin()
    }

    @Test
    fun cancellationAfterSavingAFileDoesNotStartTheNextDownload() = runTest {
        val registry = CameraSessionRegistry()
        val connection = batchConnection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        connection.afterDownload = { controller.cancelPhotoOperation("camera") }
        controller.downloadPhotos("camera", listOf(WifiPhotoDownload(42), WifiPhotoDownload(43)))
        runCurrent()
        connection.downloadResults!!.send(WifiImageTransferState(WifiImageTransferStatus.Saved))
        runCurrent()
        val cancelled = registry.get("camera")!!.wifiRemote
        assertEquals(listOf(42L), connection.downloadedHandles)
        assertEquals(setOf(WifiPhotoDownload(42)), cancelled.photoBrowser.savedDownloads)
        assertEquals(1, cancelled.imageTransfer.completedFiles)
        assertEquals(WifiImageTransferStatus.Cancelled, cancelled.imageTransfer.status)
        controller.closeAndJoin()
    }

    @Test
    fun failedConversionStopsTheBatchWithoutLosingCompletedFiles() = runTest {
        val registry = CameraSessionRegistry()
        val connection = batchConnection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        controller.downloadPhotos(
            "camera", listOf(
                WifiPhotoDownload(43),
                WifiPhotoDownload(42, WifiPhotoDownloadFormat.Jpeg), WifiPhotoDownload(44)
            )
        )
        runCurrent()
        connection.downloadResults!!.send(WifiImageTransferState(WifiImageTransferStatus.Saved))
        runCurrent()
        connection.downloadResults!!.send(WifiImageTransferState(WifiImageTransferStatus.ConversionFailed))
        runCurrent()
        val failed = registry.get("camera")!!.wifiRemote
        assertEquals(WifiImageTransferStatus.ConversionFailed, failed.imageTransfer.status)
        assertEquals(1, failed.imageTransfer.completedFiles)
        assertEquals(3, failed.imageTransfer.totalFiles)
        assertEquals(setOf(WifiPhotoDownload(43)), failed.photoBrowser.savedDownloads)
        assertEquals(listOf(43L, 42L), connection.downloadedHandles)
        assertFalse(failed.imageTransfer.busy)
        controller.closeAndJoin()
    }

    @Test
    fun selectionGroupsPairsAndBackClearsSelectionBeforeLeavingGallery() = runTest {
        val connection = batchConnection()
        val registry = CameraSessionRegistry()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        val model = WifiRemoteViewModel("camera", controller)
        model.togglePhotoSelection("one")
        assertTrue(model.selectedPhotoIds.isEmpty())
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        model.togglePhotoSelection("one")
        model.togglePhotoSelection("two")
        model.togglePhotoSelection("missing")
        assertEquals(setOf("one", "two"), model.selectedPhotoIds)
        model.reconcilePhotoSelection()
        assertEquals(
            setOf("one", "two"),
            model.selectedPhotoIds,
            "Recreating the screen preserves selection"
        )
        model.togglePhotoSelection("one")
        assertEquals(setOf("two"), model.selectedPhotoIds)
        val current = registry.get("camera")!!.wifiRemote
        registry.updateWifiRemote(
            "camera", current.copy(
                photoBrowser = current.photoBrowser.copy(
                    photos = current.photoBrowser.photos.filterNot { it.captureId == "two" })
            )
        )
        model.reconcilePhotoSelection()
        assertTrue(model.selectedPhotoIds.isEmpty(), "Removed photos must not stay selected")
        registry.updateWifiRemote("camera", current)
        model.selectAllPhotos()
        assertEquals(setOf("one", "two", "file:45"), model.selectedPhotoIds)
        controller.downloadPhoto("camera", 42)
        runCurrent()
        model.togglePhotoSelection("one")
        assertEquals(3, model.selectedPhotoIds.size, "Selection stays stable while downloading")
        controller.cancelPhotoOperation("camera")
        runCurrent()
        model.navigateBack { error("Selection must not exit remote shooting") }
        assertTrue(model.selectedPhotoIds.isEmpty())
        assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        model.togglePhotoSelection("one")
        model.togglePhotoSelection("one")
        assertTrue(model.selectedPhotoIds.isEmpty())
        model.navigateBack { error("Gallery must return to live view") }
        runCurrent()
        assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        controller.closeAndJoin()
    }

    @Test
    fun disconnectAbortsDownloadBeforeLeavingBrowseModeAndTurningOffWifi() = runTest {
        val connection = Connection().apply { shutdownEnabled = true }
        val controller = WifiRemoteController(
            backgroundScope,
            CameraSessionRegistry(),
            { _, _ -> connection },
            {},
            {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        controller.downloadPhoto("camera", 42L)
        runCurrent()
        controller.closeAndJoin()
        assertEquals(
            listOf("download", "browse-close", "wifi-off", "connection"),
            connection.cleanup.takeLast(4)
        )
        assertNull(controller.photoThumbnail("camera", 42L))
    }

    @Test
    fun cancelledDownloadKeepsConnectionAndFailedModeExitDoesNotRestartPreview() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.browsePhotos("camera")
        runCurrent()
        controller.downloadPhoto("camera", 42L)
        runCurrent()
        controller.cancelPhotoOperation("camera")
        runCurrent()
        assertEquals(
            WifiImageTransferStatus.Cancelled,
            registry.get("camera")?.wifiRemote?.imageTransfer?.status
        )
        assertEquals(WifiRemotePhase.Ready, registry.get("camera")?.wifiRemote?.phase)
        connection.failBrowserExit = true
        controller.leavePhotoBrowser("camera")
        runCurrent()
        assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.failed)
        controller.capture("camera")
        assertEquals(0, connection.captures)
        connection.failBrowserExit = false
        controller.closeAndJoin()
        assertEquals(1, connection.cleanup.count { it == "preview" })
    }

    @Test
    fun readySessionShowsTheSelfTimerTheCameraAlreadyRuns() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection().apply {
            selfTimerCapability = WifiSelfTimerCapability(listOf(2, 5, 10), 5)
        }
        val sound = Sound()
        val controller = WifiRemoteController(
            backgroundScope, registry, { _, _ -> connection }, {}, {},
            selfTimerSound = sound, selfTimerTimeSource = testScheduler.timeSource
        )
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        val timer = { registry.get("camera")!!.wifiRemote.selfTimer }
        assertEquals(1, connection.selfTimerReads)
        assertEquals(listOf(2, 5, 10), timer().cameraSeconds)
        assertEquals(5, timer().seconds)
        assertTrue(timer().usesCamera)
        // The camera runs its own delay, so the shutter request goes out without a phone countdown.
        assertTrue(controller.capture("camera"))
        runCurrent()
        assertEquals(1, connection.captures)
        assertTrue(connection.selfTimerWrites.isEmpty())
        assertEquals(0, timer().countingDown)
        assertEquals(0, sound.plays)
        controller.closeAndJoin()
    }

    @Test
    fun appCountdownHoldsTheShutterUntilItRunsOut() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.selectSelfTimer("camera", 5)
        runCurrent()
        assertTrue(connection.selfTimerWrites.isEmpty())
        assertEquals(WifiSelfTimerState(seconds = 5), registry.get("camera")!!.wifiRemote.selfTimer)
        assertTrue(controller.capture("camera"))
        runCurrent()
        assertEquals(0, connection.captures)
        assertEquals(5, registry.get("camera")!!.wifiRemote.selfTimer.countingDown)
        assertEquals(WifiCaptureStatus.Shooting, registry.get("camera")!!.wifiRemote.capture)
        assertFalse(controller.capture("camera"))
        assertFalse(controller.startBulbTimer("camera", 5))
        controller.selectSelfTimer("camera", 10)
        runCurrent()
        assertEquals(5, registry.get("camera")!!.wifiRemote.selfTimer.seconds)
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(0, connection.captures)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, connection.captures)
        assertEquals(0, registry.get("camera")!!.wifiRemote.selfTimer.countingDown)
        controller.closeAndJoin()
    }

    @Test
    fun appCountdownSoundFollowsThePreferenceAndStopsOnCancellation() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val sound = Sound()
        val controller = WifiRemoteController(
            backgroundScope, registry, { _, _ -> connection }, {}, {},
            selfTimerSound = sound, selfTimerTimeSource = testScheduler.timeSource
        )
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.selectSelfTimer("camera", 3)
        runCurrent()
        assertTrue(controller.capture("camera"))
        runCurrent()
        assertEquals(1, sound.plays)
        advanceTimeBy(200)
        runCurrent()
        assertEquals(1, sound.plays)

        sound.enabled = false
        advanceTimeBy(800)
        runCurrent()
        assertEquals(1, sound.plays)
        sound.enabled = true
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, sound.plays)

        controller.stopSelfTimer("camera")
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(3, sound.plays)
        assertEquals(0, connection.captures)
        controller.closeAndJoin()
    }

    @Test
    fun cancellingTheCountdownLeavesTheShutterIdleAndKeepsTheDelay() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection()
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.selectSelfTimer("camera", 8)
        runCurrent()
        assertTrue(controller.capture("camera"))
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        controller.stopSelfTimer("camera")
        runCurrent()
        assertEquals(0, connection.captures)
        assertEquals(WifiCaptureStatus.Idle, registry.get("camera")!!.wifiRemote.capture)
        assertEquals(0, registry.get("camera")!!.wifiRemote.selfTimer.countingDown)
        assertEquals(8, registry.get("camera")!!.wifiRemote.selfTimer.seconds)
        controller.capture("camera")
        runCurrent()
        assertEquals(0, connection.captures)
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(1, connection.captures)
        controller.closeAndJoin()
    }

    @Test
    fun delaysTheCameraOffersGoToItsDriveModeAndClearWhenReplaced() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection().apply {
            selfTimerCapability = WifiSelfTimerCapability(listOf(2, 5, 10), 0)
        }
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.selectSelfTimer("camera", 5)
        runCurrent()
        assertEquals(listOf(5), connection.selfTimerWrites)
        assertEquals(
            WifiSelfTimerState(listOf(2, 5, 10), 5, usesCamera = true),
            registry.get("camera")!!.wifiRemote.selfTimer
        )
        assertTrue(controller.capture("camera"))
        runCurrent()
        assertEquals(1, connection.captures)
        connection.result.complete(WifiCaptureStatus.Captured)
        runCurrent()
        // A delay the camera does not list needs its own timer cleared and counted down here.
        controller.selectSelfTimer("camera", 7)
        runCurrent()
        assertEquals(listOf(5, 0), connection.selfTimerWrites)
        assertEquals(7, registry.get("camera")!!.wifiRemote.selfTimer.seconds)
        assertFalse(registry.get("camera")!!.wifiRemote.selfTimer.usesCamera)
        assertTrue(controller.capture("camera"))
        runCurrent()
        assertEquals(1, connection.captures)
        advanceTimeBy(7_000)
        runCurrent()
        assertEquals(2, connection.captures)
        controller.closeAndJoin()
    }

    @Test
    fun aCameraThatDeclinesTheDelayIsCountedDownByTheApp() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection().apply {
            selfTimerCapability = WifiSelfTimerCapability(listOf(5), 0)
            selfTimerWritesAccepted = false
        }
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        controller.selectSelfTimer("camera", 5)
        runCurrent()
        assertEquals(listOf(5), connection.selfTimerWrites)
        assertEquals(
            WifiSelfTimerState(listOf(5), 5),
            registry.get("camera")!!.wifiRemote.selfTimer
        )
        assertTrue(controller.capture("camera"))
        runCurrent()
        assertEquals(0, connection.captures)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, connection.captures)
        controller.closeAndJoin()
    }

    @Test
    fun aCameraThatWillNotGiveItsTimerBackStaysCameraControlled() = runTest {
        val registry = CameraSessionRegistry()
        val connection = Connection().apply {
            selfTimerCapability = WifiSelfTimerCapability(listOf(2, 5, 10), 10)
            selfTimerWritesAccepted = false
        }
        val controller =
            WifiRemoteController(backgroundScope, registry, { _, _ -> connection }, {}, {})
        controller.connect("camera", "127.0.0.1")
        runCurrent()
        assertEquals(10, registry.get("camera")!!.wifiRemote.selfTimer.seconds)
        controller.selectSelfTimer("camera", 3)
        runCurrent()
        assertEquals(listOf(0), connection.selfTimerWrites)
        // Counting down here as well would delay twice, so the camera delay stays visible.
        assertEquals(10, registry.get("camera")!!.wifiRemote.selfTimer.seconds)
        assertTrue(registry.get("camera")!!.wifiRemote.selfTimer.usesCamera)
        controller.closeAndJoin()
    }

}
