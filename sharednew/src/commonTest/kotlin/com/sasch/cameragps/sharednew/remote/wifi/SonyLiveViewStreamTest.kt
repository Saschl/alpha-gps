package com.sasch.cameragps.sharednew.remote.wifi

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SonyLiveViewStreamTest : WifiLoggingTest() {
    private fun number(value: Long, size: Int) = ByteArray(size) { (value ushr (it * 8)).toByte() }
    private fun property(code: Int, value: Long) = number(code.toLong(), 2) + number(4, 2) +
            byteArrayOf(0, 1) + number(0, 2) + number(value, 2) + byteArrayOf(0)

    private inner class Camera : PtpIpCommandTransport {
        val events = TestEventConnection()
        val responses = Channel<PtpIpPacket>(Channel.UNLIMITED)
        val controls = mutableListOf<Pair<Int, Int>>()
        var code = 0
        var rejectEnable = false
        var rejectNextPostviewEnable = false
        var destination: Long? = null
        override suspend fun send(packet: PtpIpPacket) {
            if (packet.type == 6) {
                val operation = (packet.body[4].toInt() and 0xff) or
                        ((packet.body[5].toInt() and 0xff) shl 8)
                if (operation == 0x9209 && destination != null) {
                    val id = (0..3).fold(0L) { value, index ->
                        value or ((packet.body[6 + index].toLong() and 255) shl (index * 8))
                    }.toInt()
                    val data = number(2, 8) + property(0xd215, 0) + property(0xd222, destination!!)
                    responses.trySend(PtpIpOperations.startData(id, data.size))
                    responses.trySend(PtpIpOperations.endData(id, data))
                    responses.trySend(PtpIpPacket(7, number(0x2001, 2) + number(id.toLong(), 4)))
                } else {
                    code = (packet.body[10].toInt() and 0xff) or
                            ((packet.body[11].toInt() and 0xff) shl 8)
                }
            }
            if (packet.type == 12) {
                val value = packet.body[4].toInt()
                controls += code to value
                if (code == 0xd312 && value == 2) events.packets.trySend(PtpIpPacket(8,
                    byteArrayOf(0x22, 0xc2.toByte(), 0, 0, 0, 0, 0x12, 0xd3.toByte(), 7, 0x92.toByte(), 1, 0, 0, 0)))
                val response = when {
                    rejectEnable && code == 0xd313 && value == 2 -> 0x2019
                    rejectNextPostviewEnable && code == 0xd312 && value == 2 -> {
                        rejectNextPostviewEnable = false
                        0x2019
                    }

                    else -> 0x2001
                }
                responses.trySend(PtpIpPacket(7, byteArrayOf(response.toByte(), (response ushr 8).toByte()) +
                    packet.body.copyOfRange(0, 4)))
            }
        }
        override suspend fun receive() = responses.receive()
    }

    private class Stream : SonyLiveViewByteStream {
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        var closed = false
        override suspend fun read() = chunks.receiveCatching().getOrNull()
        override suspend fun close() { closed = true }
        fun frame() {
            val jpeg = testJpeg()
            chunks.trySend(byteArrayOf(16, 0, 0, 0, (jpeg.size + 34).toByte(), 0, 0, 0) +
                ByteArray(8) + jpeg + ByteArray(34))
        }
    }

    private inner class Fixture(
        scope: TestScope,
        version: String? = "4.00",
        controls: Set<Int> = setOf(0xd312, 0xd313),
        drain: Boolean = false,
        destination: Long = 0x11,
        manageDestination: Boolean = false,
        http: SonyLiveViewHttpTransport,
    ) {
        val camera = Camera().apply { this.destination = if (drain) destination else null }
        val queue = PtpIpCommandQueue(camera, scope.backgroundScope)
        val monitor = PtpIpEventMonitor(camera.events, scope.backgroundScope)
        val capabilities = SonyPtpInitializationResult.Ready(
            version, 310,
            SonyExtendedDeviceInfo(300, if (drain) setOf(0xd215, 0xd222) else emptySet(), controls),
            PtpDeviceInfo(buildSet {
                if (controls.isNotEmpty()) add(SonyPtpOperation.SDIO_CONTROL_DEVICE)
                if (drain) {
                    add(0x9209); add(0x1008); add(0x101b)
                }
            }), null
        )
        val postview = if (drain) SonyPostViewDrain(
            queue, capabilities, manageDestination = manageDestination
        ) else null
        val preview = SonyLiveViewStream(
            queue, capabilities, monitor, http,
            StandardTestDispatcher(scope.testScheduler), postview
        )
        fun close() { queue.close(); monitor.close() }
    }

    private val endpoint = SonyLiveViewEndpoint.fromUrl("http://127.0.0.1/live", "127.0.0.1")

    @Test
    fun legacySessionsStreamWithoutEnableCommandsEvenWhenAdvertised() = runTest {
        for (version in listOf(null, "3.00")) {
            for (controls in listOf(emptySet(), setOf(0xd312, 0xd313))) {
                val stream = Stream().apply { frame() }
                val fixture = Fixture(this, version, controls) { stream }
                assertContentEquals(testJpeg(), fixture.preview.frames(endpoint).first().imageBytes)
                assertTrue(stream.closed)
                assertTrue(fixture.camera.controls.isEmpty())
                fixture.close()
            }
        }
    }

    @Test
    fun modernSessionWithoutEnableControlDoesNotFallBackToLegacyStartup() = runTest {
        var opens = 0
        val fixture = Fixture(this, controls = emptySet()) { opens++; Stream() }
        assertFailsWith<IllegalArgumentException> { fixture.preview.frames(endpoint).first() }
        assertEquals(0, opens)
        assertTrue(fixture.camera.controls.isEmpty())
        fixture.close()
    }

    @Test
    fun legacyCancellationAndEventLossCloseStreamWithoutDisableCommands() = runTest {
        for (eventLoss in listOf(false, true)) {
            val stream = Stream()
            val fixture = Fixture(this, version = "3.00", controls = emptySet()) { stream }
            val reading = async { runCatching { fixture.preview.frames(endpoint).first() } }
            runCurrent()
            if (eventLoss) fixture.camera.events.close() else reading.cancel()
            runCurrent()
            reading.join()
            if (eventLoss) assertTrue(reading.await().isFailure)
            assertTrue(stream.closed)
            assertTrue(fixture.camera.controls.isEmpty())
            fixture.close()
        }
    }

    @Test
    fun retriesOnlyHttpAndReleasesControlsAfterReceivingFrame() = runTest {
        val stream = Stream().apply { frame() }
        var attempts = 0
        val fixture = Fixture(this) {
            attempts++
            if (attempts == 1) throw SonyLiveViewHttpStatus(503)
            stream
        }
        val frame = fixture.preview.frames(endpoint).first()
        assertContentEquals(testJpeg(), frame.imageBytes)
        assertEquals(2, attempts)
        assertTrue(stream.closed)
        assertEquals(
            listOf(0xd312 to 1, 0xd313 to 2, 0xd313 to 1, 0xd312 to 1),
            fixture.camera.controls
        )
        fixture.close()
    }

    @Test
    fun eventLossClosesHttpAndReleasesControls() = runTest {
        val stream = Stream()
        val fixture = Fixture(this) { stream }
        val outcome = async { runCatching { fixture.preview.frames(endpoint).first() } }
        runCurrent()
        fixture.camera.events.close()
        runCurrent()
        assertTrue(outcome.await().isFailure)
        assertTrue(stream.closed)
        assertEquals(listOf(0xd313 to 1, 0xd312 to 1), fixture.camera.controls.takeLast(2))
        fixture.close()
    }

    @Test
    fun rejectedEnableDoesNotOpenHttpAndStillDisablesControls() = runTest {
        var opens = 0
        val fixture = Fixture(this) { opens++; Stream() }
        fixture.camera.rejectEnable = true
        assertFailsWith<IllegalStateException> { fixture.preview.frames(endpoint).first() }
        assertEquals(0, opens)
        assertEquals(listOf(0xd313 to 1, 0xd312 to 1), fixture.camera.controls.takeLast(2))
        fixture.close()
    }

    @Test
    fun cancellationWhileWaitingForFrameCleansUpAndAllowsRestart() = runTest {
        val stream = Stream()
        val fixture = Fixture(this) { stream }
        val reading = async { fixture.preview.frames(endpoint).first() }
        runCurrent()
        reading.cancel()
        runCurrent()
        reading.join()
        assertTrue(stream.closed)
        stream.frame()
        assertEquals(640, fixture.preview.frames(endpoint).first().width)
        fixture.close()
    }

    @Test
    fun partialFrameCannotKeepPreviewAliveIndefinitely() = runTest {
        val stream = Stream().apply { chunks.trySend(byteArrayOf(16)) }
        val fixture = Fixture(this) { stream }
        val reading = async { runCatching { fixture.preview.frames(endpoint).first() } }
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(reading.await().isFailure)
        assertTrue(stream.closed)
        fixture.close()
    }

    @Test
    fun hostDrainLeaseEnablesPostviewAcrossPreviewRestarts() = runTest {
        for (destination in listOf(0x11L, 0x01L)) {
            val stream = Stream()
            val fixture = Fixture(this, drain = true, destination = destination) { stream }
            val expected = listOf(
                0xd312 to 2,
                0xd313 to 2,
                0xd313 to 1,
                0xd312 to 1,
            )
            repeat(2) {
                stream.frame()
                assertContentEquals(testJpeg(), fixture.preview.frames(endpoint).first().imageBytes)
            }
            assertEquals(expected + expected, fixture.camera.controls)
            fixture.close()
        }
    }

    @Test
    fun cameraOnlyKeepsTemporaryPostviewDisableFallback() = runTest {
        val stream = Stream().apply { frame() }
        val fixture = Fixture(this, drain = true, destination = 0x10L) { stream }
        assertContentEquals(testJpeg(), fixture.preview.frames(endpoint).first().imageBytes)
        assertEquals(
            listOf(0xd312 to 1, 0xd313 to 2, 0xd313 to 1, 0xd312 to 1),
            fixture.camera.controls,
        )
        fixture.close()
    }

    @Test
    fun staleCameraOnlyPreviewCannotDisableNewDrainLease() = runTest {
        val stream = Stream()
        val fixture = Fixture(
            this, drain = true, destination = 0x10L, manageDestination = true
        ) { stream }
        val oldPreview = async { runCatching { fixture.preview.frames(endpoint).first() } }
        runCurrent()
        assertEquals(listOf(0xd312 to 1, 0xd313 to 2), fixture.camera.controls)

        fixture.camera.destination = 0x01L
        val capture = fixture.postview!!.acquire(refreshDestination = true)
        assertEquals(SonyPostViewLeaseMode.Drain, capture.mode)
        assertEquals(0xd312 to 2, fixture.camera.controls.last())

        oldPreview.cancel()
        runCurrent()
        oldPreview.join()
        assertEquals(
            listOf(
                0xd312 to 1,
                0xd313 to 2,
                0xd312 to 2,
                0xd313 to 1,
            ),
            fixture.camera.controls,
            "Stale Camera Only cleanup must not disable the capture's Drain lease",
        )

        capture.release()
        assertEquals(0xd312 to 1, fixture.camera.controls.last())
        fixture.close()
    }

    @Test
    fun previewCleanupDoesNotDisablePostviewHeldByCapture() = runTest {
        val stream = Stream().apply { frame() }
        val fixture = Fixture(this, drain = true) { stream }
        val capture = fixture.postview!!.acquire()
        assertContentEquals(testJpeg(), fixture.preview.frames(endpoint).first().imageBytes)
        assertEquals(
            listOf(0xd312 to 2, 0xd313 to 2, 0xd313 to 1),
            fixture.camera.controls,
        )
        capture.release()
        assertEquals(0xd312 to 1, fixture.camera.controls.last())
        fixture.close()
    }

    @Test
    fun failedPreviewAcquireCannotDisableLaterCaptureLease() = runTest {
        val stream = Stream()
        val fixture = Fixture(this, drain = true) { stream }
        fixture.camera.rejectNextPostviewEnable = true
        val reading = async { runCatching { fixture.preview.frames(endpoint).first() } }
        runCurrent()
        assertEquals(
            listOf(0xd312 to 2, 0xd312 to 1, 0xd313 to 2),
            fixture.camera.controls,
        )
        val capture = fixture.postview!!.acquire()
        assertEquals(SonyPostViewLeaseMode.Drain, capture.mode)
        reading.cancel()
        runCurrent()
        reading.join()
        assertEquals(
            listOf(
                0xd312 to 2,
                0xd312 to 1,
                0xd313 to 2,
                0xd312 to 2,
                0xd313 to 1,
            ),
            fixture.camera.controls,
        )
        capture.release()
        assertEquals(0xd312 to 1, fixture.camera.controls.last())
        assertTrue(stream.closed)
        fixture.close()
    }
}
