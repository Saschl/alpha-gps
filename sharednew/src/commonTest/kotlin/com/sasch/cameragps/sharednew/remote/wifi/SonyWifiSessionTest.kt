package com.sasch.cameragps.sharednew.remote.wifi

import com.sasch.cameragps.sharednew.bluetooth.session.CameraSessionRegistry
import com.sasch.cameragps.sharednew.remote.BulbExposure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class SonyWifiSessionTest : WifiLoggingTest() {
    private fun number(n: Long, size: Int) = ByteArray(size) { (n ushr (it * 8)).toByte() }
    private fun string(s: String) = byteArrayOf((s.length + 1).toByte()) +
            s.flatMap { number(it.code.toLong(), 2).toList() }.toByteArray() + byteArrayOf(0, 0)

    private inner class Camera : PtpIpConnectionFactory {
        var version = "3.00"
        var mediaServer = "Enable"
        var vendorOpen = true
        var initialTransfer = false
        var contentCatalog = false
        var rejectCatalog = false
        var mtpMetadata = false
        var rejectOpenSession = 0
        var blockOpenSession = 0
        var rejectExit = false
        var releaseCount = 0
        var previewOpened = 0
        var previewClosed = 0
        val channels = mutableListOf<Peer>()
        val operations = mutableListOf<Triple<Int, Int, List<Long>>>()
        val saved = mutableListOf<Byte>()
        var committed = false
        var drainCapable = false
        var saveDestination = 0x10L
        val destinationWrites = mutableListOf<Triple<Int, Int, ByteArray>>()
        var rejectDestinationWrite = false
        var blockNextPostviewChunk = false
        var postviewChunkGate: CompletableDeferred<Unit>? = null
        var drainObjectSize = 3L
        var rejectDrainObject = false
        var rejectPostviewChunk = false
        var rejectFullPress = false
        var emitCaptureEvent = true
        val drainStates = mutableListOf<Pair<Long, Long>>()
        var drainStateIndex = 0
        var drainStateHandler: ((Int) -> Pair<Long, Long>)? = null
        var onPostviewChunk: (() -> Unit)? = null
        val controlValues = mutableListOf<Triple<Int, Int, Int>>()

        inner class Peer(val session: Int, val event: Boolean) : PtpIpPacketConnection {
            val replies = Channel<PtpIpPacket>(Channel.UNLIMITED)
            var closed = false
            private var mode: Long? = null
            private var pendingControl: Triple<Int, Int, List<Long>>? = null
            private var pendingDestination: Triple<Int, Int, List<Long>>? = null
            override suspend fun receive() = replies.receive()
            override suspend fun close() {
                closed = true; replies.close()
            }

            override suspend fun send(packet: PtpIpPacket) {
                if (packet.type == 1) {
                    replies.send(
                        PtpIpPacket(
                            2, number(session.toLong(), 4) + ByteArray(16) +
                                    byteArrayOf(67, 0, 0, 0) + number(0x10000, 4)
                        )
                    )
                    return
                }
                if (packet.type == 3) {
                    replies.send(PtpIpPacket(4, byteArrayOf())); return
                }
                fun read(at: Int, size: Int) = (0 until size).fold(0L) { n, i ->
                    n or ((packet.body[at + i].toLong() and 255) shl (8 * i))
                }
                if (packet.type == 12 && pendingDestination != null) {
                    val (destinationSession, _, destinationParams) = pendingDestination!!
                    pendingDestination = null
                    val payload = packet.body.copyOfRange(4, packet.body.size)
                    destinationWrites += Triple(
                        destinationSession, destinationParams[0].toInt(), payload
                    )
                    if (!rejectDestinationWrite) {
                        saveDestination = payload.indices.fold(0L) { value, index ->
                            value or ((payload[index].toLong() and 255) shl (8 * index))
                        }
                    }
                    replies.send(
                        PtpIpPacket(
                            7,
                            number(if (rejectDestinationWrite) 0x2019 else 0x2001, 2) +
                                    number(read(0, 4), 4)
                        )
                    )
                    return
                }
                if (packet.type == 12 && pendingControl != null) {
                    val (controlSession, _, controlParams) = pendingControl!!
                    pendingControl = null
                    val controlCode = controlParams[0].toInt()
                    val value = read(4, 1).toInt()
                    controlValues += Triple(controlSession, controlCode, value)
                    val rejected = controlCode == 0xd2c2 && value == 2 && rejectFullPress
                    replies.send(
                        PtpIpPacket(
                            7, number(if (rejected) 0x2019 else 0x2001, 2) +
                                    number(read(0, 4), 4)
                        )
                    )
                    if (!rejected && controlCode == 0xd2c2 && value == 2 && emitCaptureEvent) {
                        channels.first { it.event }.replies.trySend(
                            PtpIpPacket(
                                8,
                                byteArrayOf(0x0d, 0x40) + ByteArray(4)
                            )
                        )
                    }
                    return
                }
                if (packet.type != 6) return
                val code = read(4, 2).toInt()
                val id = read(6, 4).toInt()
                val params = (10 until packet.body.size step 4).map { read(it, 4) }
                operations += Triple(session, code, params)
                if (code == SonyPtpOperation.SDIO_CONTROL_DEVICE) {
                    pendingControl = Triple(session, code, params)
                    return
                }
                if (code == 0x9205) {
                    pendingDestination = Triple(session, code, params)
                    return
                }
                if (code == 0x9210 && session == blockOpenSession) return
                val rejected = (code == 0x9210 && session == rejectOpenSession) ||
                        (code == 0x923c && rejectCatalog) ||
                        (code == 0x9212 && params[1] == 0L && rejectExit) ||
                        (code == 0x1008 && params == listOf(0xffffc001L) && rejectDrainObject) ||
                        (code == 0x101b && rejectPostviewChunk)
                if (code == 0x101b && blockNextPostviewChunk) {
                    blockNextPostviewChunk = false
                    postviewChunkGate?.await()
                }
                if (code == 0x9210 && !rejected) mode = params[1]
                val data: ByteArray? = when (code) {
                    0x1001 -> {
                        val ops =
                            listOf(0x1001, 0x1002, 0x1003, 0x9201, 0x9202, 0x9207, 0x9209, 0x923a) +
                                    (if (vendorOpen) listOf(0x9210) else emptyList()) +
                                    (if (contentCatalog) listOf(0x923c, 0x923d) else emptyList()) +
                                    (if (drainCapable) listOf(
                                        0x9205,
                                        0x1008,
                                        0x101b
                                    ) else emptyList()) +
                                    (if (initialTransfer || mode == 1L) listOf(
                                        0x1004, 0x1007, 0x9211, 0x9212,
                                        if (mtpMetadata) 0x9805 else 0x1008
                                    ) else emptyList())
                        byteArrayOf(100, 0, 6, 0, 0, 0, 1, 0, 1, 0, 0, 0, 0) +
                                number(ops.size.toLong(), 4) + ops.flatMap {
                            number(
                                it.toLong(),
                                2
                            ).toList()
                        }.toByteArray()
                    }

                    0x923a -> if (params.single() == 1L) {
                        "<X_ScalarWebAPI_LiveView_URL>http://192.168.1.1/live</X_ScalarWebAPI_LiveView_URL>".encodeToByteArray()
                    } else {
                        ("<Device><X_ServerVersion>$version</X_ServerVersion>" +
                                "<X_PTP_MediaServerSupport>$mediaServer</X_PTP_MediaServerSupport></Device>").encodeToByteArray()
                    }

                    0x9201 -> ByteArray(8)
                    0x9202 -> {
                        val controls = buildList {
                            add(0xd2c1); add(0xd2c2)
                            if (contentCatalog) {
                                add(0xd30f); add(0xd313)
                            }
                            if (drainCapable) {
                                add(0xd312); add(0xd313)
                            }
                        }.distinct()
                        val properties = buildList {
                            add(0xd295)
                            if (drainCapable) {
                                add(0xd215); add(0xd222)
                            }
                        }
                        number(300, 2) + number(properties.size.toLong(), 4) +
                                properties.flatMap { number(it.toLong(), 2).toList() }
                                    .toByteArray() +
                                number(controls.size.toLong(), 4) +
                                controls.flatMap { number(it.toLong(), 2).toList() }.toByteArray()
                    }

                    0x923c -> ByteArray(140) + number(1, 4) + number(0, 4)

                    0x9209 -> {
                        fun property(code: Int, value: Long) = number(code.toLong(), 2) +
                                number(4, 2) + byteArrayOf(0, 1) + number(0, 2) +
                                number(value, 2) + byteArrayOf(0)

                        val preparation = property(0xd295, 1)
                        if (!drainCapable) number(1, 8) + preparation else {
                            val index = drainStateIndex++
                            val state =
                                drainStateHandler?.invoke(index) ?: if (drainStates.isEmpty()) {
                                    0L to saveDestination
                                } else {
                                    drainStates[minOf(index, drainStates.lastIndex)]
                                }
                            number(3, 8) + preparation + property(0xd215, state.first) +
                                    property(0xd222, state.second)
                        }
                    }

                    0x1004 -> number(1, 4) + number(1, 4)
                    0x1007 -> number(1, 4) + number(7, 4)
                    0x1008 -> {
                        val postview = params == listOf(0xffffc001L)
                        number(1, 4) + number(0x3801, 2) + number(0, 2) +
                                number(if (postview) drainObjectSize else 3, 4) + ByteArray(40) +
                                string(if (postview) "POSTVIEW.JPG" else "DSC0007.JPG") +
                                byteArrayOf(0, 0, 0)
                    }

                    0x101b -> ByteArray(params[2].toInt()).also {
                        if (!rejected) onPostviewChunk?.invoke()
                    }

                    0x9805 -> {
                        fun prop(code: Long, kind: Long, value: ByteArray) =
                            number(7, 4) + number(code, 2) + number(kind, 2) + value
                        number(3, 4) + prop(0xdc02, 4, number(0x3801, 2)) +
                                prop(0xdc04, 8, number(3, 8)) + prop(
                            0xdc07,
                            0xffff,
                            string("DSC0007.JPG")
                        )
                    }

                    0x9211 -> byteArrayOf(1, 2, 3)
                    else -> null
                }
                if (data != null && !rejected) {
                    replies.send(PtpIpOperations.startData(id, data.size))
                    replies.send(PtpIpOperations.endData(id, data))
                }
                replies.send(
                    PtpIpPacket(
                        7,
                        number(if (rejected) 0x2019 else 0x2001, 2) + number(id.toLong(), 4)
                    )
                )
            }
        }

        override suspend fun connect(): PtpIpPacketConnection {
            if (channels.size % 2 == 0) assertTrue(
                channels.all { it.closed },
                "Old sockets must close before reconnect"
            )
            return Peer(channels.size / 2 + 1, channels.size % 2 == 1).also { channels += it }
        }

        suspend fun open(
            scope: CoroutineScope,
            manageDestination: Boolean = false,
            timeSource: TimeSource = TimeSource.Monotonic,
        ): WifiRemoteConnection = openSonyWifiSession(
            this, scope, "192.168.1.1", {
                previewOpened++
                object : SonyLiveViewByteStream {
                    override suspend fun read(): ByteArray? = awaitCancellation()
                    override suspend fun close() {
                        previewClosed++
                    }
                }
            }, {
                object : CameraImageDestination {
                    override suspend fun write(bytes: ByteArray) {
                        saved += bytes.toList()
                    }

                    override suspend fun commit() {
                        committed = true
                    }

                    override suspend fun abort() {}
                }
            }, { null }, { null }, releaseNetwork = { releaseCount++ },
            manageDestination = manageDestination,
            timeSource = timeSource,
        )

        fun openModes() = operations.filter { it.second == 0x9210 }.map { it.third }
        fun sendCaptureEvent() {
            channels.first { it.event }.replies.trySend(
                PtpIpPacket(8, byteArrayOf(0x0d, 0x40) + ByteArray(4))
            )
        }

        fun destinationWriteValues() = destinationWrites.map { write ->
            write.third.indices.fold(0L) { value, index ->
                value or ((write.third[index].toLong() and 255) shl (8 * index))
            }
        }

        fun useDrainStates(vararg states: Pair<Long, Long>) {
            drainStates.clear()
            drainStates += states
            drainStateIndex = 0
        }
    }

    private fun managedCamera(destination: Long = 0x11L) = Camera().apply {
        version = "4.00"
        drainCapable = true
        saveDestination = destination
    }

    @Test
    fun switchesBothChannelsDownloadsAndReturnsToRemoteWithoutReleasingNetwork() = runTest {
        for (mtp in listOf(false, true)) {
            val camera = Camera().apply { mtpMetadata = mtp }
            val connection = camera.open(backgroundScope)
            var lost = false
            val watch = backgroundScope.launch { connection.lost.first(); lost = true }
            try {
                assertTrue(
                    connection.canTransferImages,
                    "Remote session need not advertise transfer operations"
                )
                assertTrue(connection.canCapture)
                val page = connection.openPhotoBrowser()
                assertEquals("DSC0007.JPG", page.photos.single().filename)
                assertFalse(connection.canCapture)
                assertEquals(
                    WifiImageTransferStatus.Saved,
                    connection.downloadPhoto(7, WifiPhotoDownloadFormat.Original) {}.status
                )
                assertEquals(listOf<Byte>(1, 2, 3), camera.saved)
                assertTrue(camera.committed)
                connection.openPhotoBrowser() // Refresh reuses transfer session.
                assertEquals(4, camera.channels.size)
                connection.closePhotoBrowser()
                assertTrue(connection.canCapture)
                assertEquals(
                    listOf(listOf(1L, 0L), listOf(1L, 1L), listOf(1L, 0L)),
                    camera.openModes()
                )
                assertEquals(0, camera.releaseCount)
                runCurrent()
                assertFalse(lost)
                assertEquals(
                    listOf(2L, 0L, 0L),
                    camera.operations.last { it.second == 0x9212 }.third
                )
            } finally {
                watch.cancel(); connection.close()
            }
            connection.close()
            assertTrue(camera.channels.all { it.closed })
            assertEquals(1, camera.releaseCount)
        }
    }

    @Test
    fun versionFourKeepsCombinedSessionAndLegacyWithoutMediaServerKeepsStandardSession() = runTest {
        for ((version, media) in listOf(
            "4.00" to "Enable",
            "4.00" to "Disable",
            "2.00" to "Enable",
            "3.00" to "Disable"
        )) {
            val camera = Camera().apply {
                this.version = version; mediaServer = media; initialTransfer = true
            }
            val connection = camera.open(backgroundScope)
            try {
                connection.openPhotoBrowser()
                connection.closePhotoBrowser()
                assertEquals(2, camera.channels.size)
                assertEquals(
                    if (version == "4.00") listOf(listOf(1L, 2L)) else emptyList(),
                    camera.openModes()
                )
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun combinedSessionCanRetryCardReadAndResumeLiveViewWithoutSwitchingModes() = runTest {
        val camera = Camera().apply {
            version = "4.00"
            initialTransfer = true
            contentCatalog = true
            rejectCatalog = true
        }
        val registry = CameraSessionRegistry()
        val controller = WifiRemoteController(backgroundScope, registry, { _, scope -> camera.open(scope) }, {}, {})
        controller.connect("camera", "192.168.1.1")
        runCurrent()
        assertEquals(1, camera.previewOpened)
        controller.browsePhotos("camera")
        runCurrent()
        assertEquals(1, camera.previewClosed)
        assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.failed)
        camera.rejectCatalog = false
        controller.browsePhotos("camera")
        runCurrent()
        val browser = registry.get("camera")!!.wifiRemote.photoBrowser
        assertTrue(browser.open)
        assertFalse(browser.failed)
        assertFalse(browser.loading)
        assertEquals(2, camera.operations.count { it.second == 0x923c })
        controller.leavePhotoBrowser("camera")
        runCurrent()
        assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.open)
        assertEquals(2, camera.previewOpened)
        assertEquals(listOf(listOf(1L, 2L)), camera.openModes())
        assertTrue(camera.operations.none { it.second == 0x9212 || it.second == 0x9207 && it.third.first() == 0xd30fL })
        assertEquals(0, camera.releaseCount)
        controller.closeAndJoin()
    }

    @Test
    fun separateTransferRequiresMediaServerAndVendorSessionCapabilities() = runTest {
        for ((media, vendor) in listOf(
            "Disable" to true,
            "Unknown" to true,
            "" to true,
            "Enable" to false
        )) {
            val camera = Camera().apply { mediaServer = media; vendorOpen = vendor }
            val connection = camera.open(backgroundScope)
            try {
                assertFalse(connection.canTransferImages); assertTrue(camera.openModes().isEmpty())
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun rejectedTransferSessionCanReturnToShootingAndRetry() = runTest {
        val camera = Camera().apply { rejectOpenSession = 2 }
        val connection = camera.open(backgroundScope)
        try {
            assertFailsWith<WifiRemoteConnectException> { connection.openPhotoBrowser() }
            assertTrue(camera.channels.all { it.closed })
            assertFalse(connection.canCapture)
            connection.closePhotoBrowser()
            assertTrue(connection.canCapture)
            connection.openPhotoBrowser()
            assertEquals(listOf(1L, 1L), camera.openModes().last())
        } finally {
            connection.close()
        }
        assertEquals(1, camera.releaseCount)
    }

    @Test
    fun failedExitDoesNotRestartShootingAndCanBeRetried() = runTest {
        val camera = Camera()
        val connection = camera.open(backgroundScope)
        try {
            connection.openPhotoBrowser()
            camera.rejectExit = true
            assertFailsWith<IllegalStateException> { connection.closePhotoBrowser() }
            assertFalse(connection.canCapture)
            assertEquals(4, camera.channels.size)
            camera.rejectExit = false
            connection.closePhotoBrowser()
            assertTrue(connection.canCapture)
        } finally {
            connection.close()
        }
    }

    @Test
    fun cancelledTransferOpenClosesPartialSessionAndAllowsReturn() = runTest {
        val camera = Camera().apply { blockOpenSession = 2 }
        val connection = camera.open(backgroundScope)
        try {
            val browse = launch { connection.openPhotoBrowser() }
            runCurrent()
            assertEquals(listOf(1L, 1L), camera.openModes().last())
            browse.cancelAndJoin()
            assertTrue(camera.channels.all { it.closed })
            assertEquals(0, camera.releaseCount)
            connection.closePhotoBrowser()
            assertTrue(connection.canCapture)
        } finally {
            connection.close()
        }
    }

    @Test
    fun rejectedReturnLeavesBrowserRecoverableWithoutStaleRemoteControls() = runTest {
        val camera = Camera().apply { rejectOpenSession = 3 }
        val connection = camera.open(backgroundScope)
        try {
            connection.openPhotoBrowser()
            assertFailsWith<WifiRemoteConnectException> { connection.closePhotoBrowser() }
            assertFalse(connection.canCapture)
            assertTrue(camera.channels.all { it.closed })
            connection.closePhotoBrowser()
            assertTrue(connection.canCapture)
            assertEquals(listOf(1L, 0L), camera.openModes().last())
        } finally {
            connection.close()
        }
    }

    @Test
    fun timedOutTransferOpenClosesSocketsAndDoesNotReleaseNetworkUntilDisconnect() = runTest {
        val camera = Camera().apply { blockOpenSession = 2 }
        val connection = camera.open(backgroundScope)
        try {
            assertFailsWith<WifiRemoteConnectException> { connection.openPhotoBrowser() }
            assertTrue(camera.channels.all { it.closed })
            assertEquals(0, camera.releaseCount)
            connection.prepareToDisconnect()
            assertEquals(4, camera.channels.size)
        } finally {
            connection.close()
        }
        assertEquals(1, camera.releaseCount)
    }

    @Test
    fun failedInitialSessionReleasesNetworkExactlyOnce() = runTest {
        val camera = Camera().apply { rejectOpenSession = 1 }
        assertFailsWith<WifiRemoteConnectException> { camera.open(backgroundScope) }
        assertTrue(camera.channels.all { it.closed })
        assertEquals(1, camera.releaseCount)
    }

    @Test
    fun realLossInTransferSessionIsReported() = runTest {
        val camera = Camera()
        val connection = camera.open(backgroundScope)
        try {
            connection.openPhotoBrowser()
            val loss = async { connection.lost.first() }
            camera.channels.last().replies.close()
            loss.await()
        } finally {
            connection.close()
        }
        assertTrue(camera.channels.all { it.closed })
    }

    @Test
    fun controllerStopsPreviewRestartsAfterReturnAndDoesNotReconnectDuringDisconnect() = runTest {
        val camera = Camera()
        val registry = CameraSessionRegistry()
        val controller = WifiRemoteController(
            backgroundScope, registry,
            { _, scope -> camera.open(scope) }, {}, {})
        try {
            controller.connect("camera", "192.168.1.1")
            runCurrent()
            assertEquals(1, camera.previewOpened)
            controller.browsePhotos("camera")
            runCurrent()
            assertEquals(1, camera.previewClosed)
            assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.open)
            controller.downloadPhoto("camera", 7)
            runCurrent()
            assertTrue(registry.get("camera")!!.wifiRemote.photoBrowser.savedDownloads.isNotEmpty())
            controller.leavePhotoBrowser("camera")
            runCurrent()
            assertEquals(2, camera.previewOpened)
            assertFalse(registry.get("camera")!!.wifiRemote.photoBrowser.open)
            assertTrue(
                registry.get("camera")!!.wifiRemote.photoBrowser.savedDownloads.isEmpty(),
                "Saved markers must not apply to reused handles in another MTP session"
            )
            controller.browsePhotos("camera")
            runCurrent()
            assertEquals(8, camera.channels.size)
        } finally {
            controller.closeAndJoin()
        }
        assertEquals(8, camera.channels.size, "Disconnect must not reopen remote mode")
        assertTrue(camera.channels.all { it.closed })
        assertEquals(1, camera.releaseCount)
    }

    @Test
    fun automaticDrainWrapsExactlyOneShutterSequence() = runTest {
        for (destination in listOf(0x11L, 0x01L)) {
            val camera = Camera().apply {
                version = "4.00"
                drainCapable = true
                saveDestination = destination
                drainStates += listOf(
                    0L to destination,
                    0L to destination,
                    0x8001L to destination,
                    0L to destination,
                )
            }
            val connection = camera.open(backgroundScope)
            try {
                assertEquals(WifiCaptureStatus.Captured, connection.capture())
                assertEquals(1, camera.controlValues.count { it.second == 0xd2c2 && it.third == 2 })
                assertEquals(4, camera.drainStateIndex)
                assertEquals(1, camera.operations.count { it.second == 0x1008 })
                assertEquals(1, camera.operations.count { it.second == 0x101b })
                assertEquals(0xd312, camera.controlValues.first().second)
                assertEquals(2, camera.controlValues.first().third)
                assertTrue(camera.controlValues.indexOfFirst { it.second == 0xd2c1 } > 0)
                assertEquals(0xd312, camera.controlValues.last().second)
                assertEquals(1, camera.controlValues.last().third)
                assertTrue(camera.operations.none { it.second == 0x920c || it.second == 0x9205 })
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun failedPreDrainRejectsCaptureWithoutAnyShutterPress() = runTest {
        val camera = Camera().apply {
            version = "4.00"
            drainCapable = true
            saveDestination = 0x11
            rejectDrainObject = true
            drainStates += listOf(0L to 0x11L, 0x8001L to 0x11L)
        }
        val connection = camera.open(backgroundScope)
        try {
            assertEquals(WifiCaptureStatus.Rejected, connection.capture())
            assertTrue(camera.controlValues.none { it.second == 0xd2c1 || it.second == 0xd2c2 })
            assertEquals(2, camera.drainStateIndex)
            assertEquals(1, camera.operations.count { it.second == 0x1008 })
            assertTrue(camera.operations.none { it.second == 0x101b })
        } finally {
            connection.close()
        }
    }

    @Test
    fun failedPostDrainIsUncertainAndDoesNotRetryShutterOrChunk() = runTest {
        val camera = Camera().apply {
            version = "4.00"
            drainCapable = true
            saveDestination = 0x11
            rejectPostviewChunk = true
            emitCaptureEvent = false
            drainStates += listOf(
                0L to 0x11L,
                0L to 0x11L,
                0x8001L to 0x11L,
            )
        }
        val connection = camera.open(backgroundScope)
        try {
            assertEquals(WifiCaptureStatus.Uncertain, connection.capture())
            assertTrue(
                testScheduler.currentTime < 35_000,
                "Post-drain failure must cancel event wait"
            )
            assertEquals(1, camera.controlValues.count { it.second == 0xd2c2 && it.third == 2 })
            assertEquals(1, camera.operations.count { it.second == 0x101b })
            assertEquals(3, camera.drainStateIndex)
            assertTrue(camera.operations.none { it.second == 0x920c })
        } finally {
            connection.close()
        }
    }

    @Test
    fun captureEventWithoutPostviewObjectIsUncertain() = runTest {
        val camera = Camera().apply {
            version = "4.00"
            drainCapable = true
            saveDestination = 0x11
            drainStates += listOf(0L to 0x11L, 0L to 0x11L)
        }
        val connection = camera.open(backgroundScope)
        try {
            assertEquals(WifiCaptureStatus.Uncertain, connection.capture())
            assertEquals(1, camera.controlValues.count { it.second == 0xd2c2 && it.third == 2 })
            assertTrue(camera.operations.none { it.second == 0x1008 || it.second == 0x101b })
        } finally {
            connection.close()
        }
    }

    @Test
    fun nonDrainingConfigurationsKeepExistingCapturePath() = runTest {
        for ((drainCapable, destination) in listOf(
            false to 0x10L,
            true to 0x10L,
        )) {
            val camera = Camera().apply {
                version = "4.00"
                this.drainCapable = drainCapable
                saveDestination = destination
            }
            val connection = camera.open(backgroundScope)
            try {
                val started = testScheduler.currentTime
                assertEquals(WifiCaptureStatus.Captured, connection.capture())
                assertTrue(testScheduler.currentTime - started < 35_000)
                assertEquals(1, camera.controlValues.count { it.second == 0xd2c2 && it.third == 2 })
                assertEquals(if (drainCapable) 1 else 0, camera.drainStateIndex)
                assertTrue(camera.operations.none { it.second == 0x1008 || it.second == 0x101b })
                assertTrue(camera.controlValues.none { it.second == 0xd312 })
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun missingDestinationPropertyKeepsLegacyPathWhenManagementIsEnabled() = runTest {
        val camera = Camera().apply {
            version = "4.00"
            drainCapable = false
        }
        val connection = camera.open(backgroundScope, manageDestination = true)
        try {
            assertTrue(connection.canCapture)
            assertEquals(WifiCaptureStatus.Captured, connection.capture())
            assertEquals(0, camera.drainStateIndex)
            assertTrue(camera.destinationWrites.isEmpty())
            assertTrue(camera.operations.none { it.second == 0x1008 || it.second == 0x101b })

            connection.prepareToDisconnect()
            assertTrue(camera.destinationWrites.isEmpty())
        } finally {
            connection.close()
        }
    }

    @Test
    fun definiteFullPressRejectionDoesNotPostDrainOrRetry() = runTest {
        val camera = Camera().apply {
            version = "4.00"
            drainCapable = true
            saveDestination = 0x11
            rejectFullPress = true
            emitCaptureEvent = false
            drainStates += listOf(0L to 0x11L, 0L to 0x11L)
        }
        val connection = camera.open(backgroundScope)
        try {
            assertEquals(WifiCaptureStatus.Rejected, connection.capture())
            assertEquals(1, camera.controlValues.count { it.second == 0xd2c2 && it.third == 2 })
            assertEquals(2, camera.drainStateIndex)
            assertTrue(camera.operations.none { it.second == 0x1008 || it.second == 0x101b })
        } finally {
            connection.close()
        }
    }

    @Test
    fun managedDestinationStartsCameraOnlyAndRestoresOnOrderlyDisconnect() = runTest {
        val camera = managedCamera()
        val connection = camera.open(backgroundScope, manageDestination = true)
        try {
            assertEquals(listOf(0x10L), camera.destinationWriteValues())
            assertEquals(0x10L, camera.saveDestination)
            assertEquals(WifiCaptureStatus.Captured, connection.capture())
            assertTrue(camera.operations.none { it.second == 0x1008 || it.second == 0x101b })
            connection.prepareToDisconnect()
            assertEquals(listOf(0x10L, 0x11L), camera.destinationWriteValues())
            assertEquals(0x11L, camera.saveDestination)
        } finally {
            connection.close()
        }
    }

    @Test
    fun nonDrainingCaptureAlsoInvokesConfirmationCallback() = runTest {
        val camera = managedCamera(0x10L)
        val connection = camera.open(backgroundScope, manageDestination = true)
        try {
            var confirmations = 0
            assertEquals(
                WifiCaptureStatus.Captured,
                connection.captureWithConfirmation(onConfirmed = { confirmations++ }),
            )
            assertEquals(1, confirmations)
            assertTrue(camera.operations.none { it.second == 0x1008 || it.second == 0x101b })
        } finally {
            connection.close()
        }
    }

    @Test
    fun managedDestinationIsRefreshedBeforeEveryCapture() = runTest {
        val camera = managedCamera(0x10L)
        val connection = camera.open(backgroundScope, manageDestination = true)
        try {
            assertEquals(WifiCaptureStatus.Captured, connection.capture())
            assertTrue(camera.operations.none { it.second == 0x1008 || it.second == 0x101b })

            camera.saveDestination = 0x11L
            camera.useDrainStates(
                0L to 0x11L,
                0L to 0x11L,
                0x8001L to 0x11L,
                0L to 0x11L,
            )
            assertEquals(WifiCaptureStatus.Captured, connection.capture())
            assertEquals(1, camera.operations.count { it.second == 0x1008 })
            assertEquals(1, camera.operations.count { it.second == 0x101b })

            camera.saveDestination = 0x10L
            camera.useDrainStates()
            assertEquals(WifiCaptureStatus.Captured, connection.capture())
            assertEquals(1, camera.operations.count { it.second == 0x1008 })
            assertEquals(1, camera.operations.count { it.second == 0x101b })
            assertEquals(3, camera.controlValues.count { it.second == 0xd2c2 && it.third == 2 })
        } finally {
            connection.close()
        }
    }

    @Test
    fun managedDestinationDoesNotRestoreObservedUserChoice() = runTest {
        val camera = managedCamera()
        val connection = camera.open(backgroundScope, manageDestination = true)
        try {
            camera.saveDestination = 0x01L
            camera.useDrainStates(
                0L to 0x01L,
                0L to 0x01L,
                0x8001L to 0x01L,
                0L to 0x01L,
            )
            assertEquals(WifiCaptureStatus.Captured, connection.capture())
            connection.prepareToDisconnect()
            assertEquals(listOf(0x10L), camera.destinationWriteValues())
            assertEquals(0x01L, camera.saveDestination)
        } finally {
            connection.close()
        }
    }

    @Test
    fun managedDestinationSurvivesPhotoBrowserModeSwitches() = runTest {
        for (disconnectFromBrowser in listOf(false, true)) {
            val camera = managedCamera().apply { version = "3.00" }
            val connection = camera.open(backgroundScope, manageDestination = true)
            try {
                connection.openPhotoBrowser()
                if (!disconnectFromBrowser) connection.closePhotoBrowser()
                val modesBeforePrepare = camera.openModes().size
                connection.prepareToDisconnect()
                assertEquals(
                    modesBeforePrepare + if (disconnectFromBrowser) 1 else 0,
                    camera.openModes().size,
                )
                assertEquals(listOf(1L, 0L), camera.openModes().last())
                assertEquals(listOf(0x10L, 0x11L), camera.destinationWriteValues())
                assertEquals(0x11L, camera.saveDestination)
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun managedBrowserDisconnectDoesNotReopenWhenNoRestoreIsNeeded() = runTest {
        val camera = managedCamera(0x10L).apply { version = "3.00" }
        val connection = camera.open(backgroundScope, manageDestination = true)
        try {
            connection.openPhotoBrowser()
            val modesBeforePrepare = camera.openModes().size
            connection.prepareToDisconnect()
            assertEquals(modesBeforePrepare, camera.openModes().size)
            assertTrue(camera.destinationWrites.isEmpty())
            assertEquals(0x10L, camera.saveDestination)
        } finally {
            connection.close()
        }
    }

    @Test
    fun delayedPostviewSurvivesLongBulbExposureInDestinationOnlyMode() = runTest {
        val camera = managedCamera()
        val connection = camera.open(
            backgroundScope,
            manageDestination = true,
            timeSource = testScheduler.timeSource,
        )
        try {
            camera.emitCaptureEvent = false
            camera.saveDestination = 0x01L
            var ready = false
            var drained = false
            camera.drainStateHandler = {
                val raw = if (drained) 0L else if (ready) 0x8001L else 0L
                raw to 0x01L
            }
            camera.onPostviewChunk = { drained = true }
            val bulb = BulbExposure(30, {}, testScheduler.timeSource)
            var confirmations = 0
            val result = async {
                connection.captureBulbWithConfirmation(bulb) { confirmations++ }
            }

            runCurrent()
            advanceTimeBy(500)
            runCurrent()
            advanceTimeBy(30_000)
            runCurrent()
            advanceTimeBy(40_000)
            runCurrent()

            ready = true
            camera.sendCaptureEvent()
            advanceTimeBy(100)
            runCurrent()

            assertEquals(1, confirmations)
            assertEquals(WifiCaptureStatus.Captured, result.await())
            assertEquals(1, camera.operations.count { it.second == 0x101b })
        } finally {
            connection.close()
        }
    }

    @Test
    fun managedDrainConfirmsEarlyAndPreservesFinalResult() = runTest {
        for (rejectChunk in listOf(false, true)) {
            val camera = managedCamera()
            val connection = camera.open(backgroundScope, manageDestination = true)
            val gate = CompletableDeferred<Unit>()
            camera.postviewChunkGate = gate
            try {
                camera.saveDestination = 0x01L
                camera.useDrainStates(
                    0L to 0x01L,
                    0L to 0x01L,
                    0x8001L to 0x01L,
                    0L to 0x01L,
                )
                camera.rejectPostviewChunk = rejectChunk
                camera.blockNextPostviewChunk = true
                var confirmations = 0
                val result = async {
                    connection.captureWithConfirmation(onConfirmed = { confirmations++ })
                }
                runCurrent()
                advanceTimeBy(500)
                runCurrent()
                assertEquals(1, confirmations)
                assertTrue(!result.isCompleted, "Capture must remain busy during the chunk read")
                assertEquals(1, camera.controlValues.count { it.second == 0xd2c2 && it.third == 2 })
                gate.complete(Unit)
                assertEquals(
                    if (rejectChunk) WifiCaptureStatus.Uncertain else WifiCaptureStatus.Captured,
                    result.await(),
                )
                assertEquals(1, camera.controlValues.count { it.second == 0xd2c2 && it.third == 2 })
            } finally {
                gate.complete(Unit)
                connection.close()
            }
        }
    }
}
