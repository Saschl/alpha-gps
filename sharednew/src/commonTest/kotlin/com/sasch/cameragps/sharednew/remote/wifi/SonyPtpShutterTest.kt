package com.sasch.cameragps.sharednew.remote.wifi

import com.sasch.cameragps.sharednew.remote.BulbExposure
import com.sasch.cameragps.sharednew.remote.BulbPhase
import com.sasch.cameragps.sharednew.remote.BulbTimerState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SonyPtpShutterTest : WifiLoggingTest() {
    private class Transport : PtpIpCommandTransport {
        val sent = mutableListOf<PtpIpPacket>()
        val replies = Channel<PtpIpPacket>(Channel.UNLIMITED)
        var onSend: ((PtpIpPacket) -> Unit)? = null
        override suspend fun send(packet: PtpIpPacket) { sent += packet; onSend?.invoke(packet) }
        override suspend fun receive(): PtpIpPacket = replies.receive()
        fun response(id: Int, code: Int = 0x2001) {
            replies.trySend(PtpIpPacket(7, byteArrayOf(code.toByte(), (code ushr 8).toByte(),
                id.toByte(), 0, 0, 0)))
        }
    }

    private fun ready(): SonyPtpInitializationResult.Ready = SonyPtpInitializationResult.Ready(
        serverVersion = "4.00", vendorCodeVersion = 310,
        extendedInfo = SonyExtendedDeviceInfo(1, emptySet(), setOf(0xd2c1, 0xd2c2)),
        deviceInfo = PtpDeviceInfo(setOf(SonyPtpOperation.SDIO_CONTROL_DEVICE)),
        deviceDescription = null,
    )

    private fun meteredCamera() = ready().copy(
        extendedInfo = SonyExtendedDeviceInfo(
            1,
            setOf(0x500a, 0xd213, 0xd20d),
            setOf(0xd2c1, 0xd2c2)
        ),
        deviceInfo = PtpDeviceInfo(setOf(SonyPtpOperation.SDIO_CONTROL_DEVICE, 0x9209)),
    )

    private fun Transport.meter(
        id: Int,
        indication: Int,
        mode: Int = 2,
        speed: Int = 0x10064,
    ) {
        fun number(value: Int, size: Int) = ByteArray(size) { (value ushr (8 * it)).toByte() }
        fun property(code: Int, value: Int) = number(code, 2) + byteArrayOf(6, 0, 0, 1) +
                ByteArray(4) + number(value, 4) + byteArrayOf(0)

        val data = byteArrayOf(3) + ByteArray(7) + property(0x500a, mode) +
                property(0xd213, indication) + property(0xd20d, speed)
        replies.trySend(PtpIpOperations.startData(id, data.size))
        replies.trySend(PtpIpOperations.endData(id, data))
        response(id)
    }

    @Test
    fun shutterSpeedAllowsProcessingAndLongExposureNr() {
        fun timeout(raw: Long?) = SonyCaptureReading(speed = raw).confirmationMs(99_000)
        assertEquals(5_010L, timeout(0x10064))
        assertEquals(5_900L, timeout((9L shl 16) or 10))
        assertEquals(7_000L, timeout((10L shl 16) or 10))
        assertEquals(9_000L, timeout((20L shl 16) or 10))
        assertEquals(21_000L, timeout((80L shl 16) or 10))
        assertEquals(65_000L, timeout((300L shl 16) or 10))
        for (raw in listOf(null, 0L, 0x10000L, 0xffffffffL)) assertEquals(99_000L, timeout(raw))
    }

    @Test
    fun longExposureNoiseReductionKeepsConfirmationOpenForSecondExposure() = runTest {
        val transport = Transport()
        val connection = TestEventConnection()
        val monitor = PtpIpEventMonitor(connection, backgroundScope)
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, meteredCamera(), monitor, halfPressHoldMs = 0)
        transport.response(1)
        transport.meter(2, 2, mode = 1, speed = (80 shl 16) or 10)
        (3..5).forEach(transport::response)
        var budget: Long? = null
        val result = async {
            shutter.captureStill(
                cameraDelaySeconds = 10,
                afterExposure = { timeoutMs ->
                    budget = timeoutMs
                    true
                },
            )
        }
        runCurrent()
        advanceTimeBy(23_000)
        runCurrent()
        assertTrue(!result.isCompleted, "The second 8-second exposure is still running")
        advanceTimeBy(3_000)
        connection.captured()
        runCurrent()
        assertEquals(SonyPtpCaptureResult.CaptureEventObserved, result.await())
        assertEquals(26_000L, testScheduler.currentTime)
        assertEquals(31_000L, budget)
        assertEquals(
            listOf(2, 2, 1, 1),
            transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() },
        )
        queue.close()
        monitor.close()
    }

    @Test
    fun lowContrastIsOnlyAHintAndTimerExtendsConfirmation() = runTest {
        for (confirmed in listOf(false, true)) {
            val transport = Transport()
            val connection = TestEventConnection()
            val monitor = PtpIpEventMonitor(connection, backgroundScope)
            val queue = PtpIpCommandQueue(transport, backgroundScope)
            val shutter = SonyPtpShutter(queue, meteredCamera(), monitor, halfPressHoldMs = 0)
            transport.response(1)
            transport.meter(2, 0x103)
            (3..5).forEach(transport::response)
            val result = async { shutter.captureStill(cameraDelaySeconds = 2) }
            advanceTimeBy(6_000)
            assertTrue(!result.isCompleted)
            if (confirmed) connection.captured()
            assertEquals(
                if (confirmed) SonyPtpCaptureResult.CaptureEventObserved
                else SonyPtpCaptureResult.FocusUnconfirmed, result.await()
            )
            assertEquals(5, transport.sent.count { it.type == PtpIpPacketType.OPERATION_REQUEST })
            queue.close()
            monitor.close()
        }
    }

    @Test
    fun unlockedSingleAfWaitsForFreshLockBeforePressing() = runTest {
        val transport = Transport()
        val connection = TestEventConnection()
        val monitor = PtpIpEventMonitor(connection, backgroundScope)
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, meteredCamera(), monitor)
        transport.response(1)
        transport.meter(2, 1)
        transport.meter(3, 2)
        (4..6).forEach(transport::response)
        val progress = mutableListOf<Boolean>()
        val result = async { shutter.captureStill(onFocusing = { progress += it }) }
        runCurrent()
        assertEquals(listOf(true), progress)
        connection.packets.trySend(PtpIpPacket(8, byteArrayOf(3, 0xc2.toByte(), 0, 0, 0, 0)))
        advanceTimeBy(101)
        assertEquals(listOf(true, false), progress)
        connection.captured()
        assertEquals(SonyPtpCaptureResult.CaptureEventObserved, result.await())
        queue.close()
        monitor.close()
    }

    @Test
    fun manualFocusIgnoresStaleLowContrastAndStillUsesMeasuredSpeed() = runTest {
        val transport = Transport()
        val monitor = PtpIpEventMonitor(TestEventConnection(), backgroundScope)
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, meteredCamera(), monitor, halfPressHoldMs = 0)
        transport.response(1)
        transport.meter(2, 3, mode = 1)
        (3..5).forEach(transport::response)
        val result = shutter.captureStill { assertTrue(!it) }
        assertEquals(SonyPtpCaptureResult.Uncertain, result)
        assertEquals(5010L, testScheduler.currentTime)
        queue.close()
        monitor.close()
    }

    @Test
    fun ordinaryCaptureAcceptsConfirmationAfterLongExposureNrFallback() = runTest {
        val transport = Transport()
        val eventConnection = TestEventConnection()
        val monitor = PtpIpEventMonitor(eventConnection, backgroundScope)
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready(), monitor, halfPressHoldMs = 0)
        (1..4).forEach(transport::response)
        val result = async { shutter.captureStill() }
        advanceTimeBy(64_000)
        eventConnection.captured()
        assertEquals(SonyPtpCaptureResult.CaptureEventObserved, result.await())
        assertEquals(64_000L, testScheduler.currentTime)
        queue.close()
        monitor.close()
    }

    @Test
    fun bulbHoldsPastOrdinaryCaptureTimeoutThenWaitsForProcessing() = runTest {
        val transport = Transport()
        val eventConnection = TestEventConnection()
        val monitor = PtpIpEventMonitor(eventConnection, backgroundScope)
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready(), monitor)
        val states = mutableListOf<BulbTimerState>()
        val bulb = BulbExposure(45, states::add, testScheduler.timeSource)
        (1..4).forEach(transport::response)
        val result = async { shutter.captureStill(bulb) }
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(
            listOf(2, 2),
            transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() })
        advanceTimeBy(45_000)
        runCurrent()
        assertEquals(
            listOf(2, 2, 1, 1),
            transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() })
        assertEquals(BulbPhase.Processing, states.last().phase)
        advanceTimeBy(5000)
        eventConnection.captured()
        runCurrent()
        assertEquals(SonyPtpCaptureResult.CaptureEventObserved, result.await())
        queue.close()
        monitor.close()
    }

    @Test
    fun bulbCameraDelayPrecedesExposureCountdownAndRelease() = runTest {
        val transport = Transport()
        val eventConnection = TestEventConnection()
        val monitor = PtpIpEventMonitor(eventConnection, backgroundScope)
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready(), monitor, halfPressHoldMs = 0)
        val states = mutableListOf<BulbTimerState>()
        val bulb = BulbExposure(30, states::add, testScheduler.timeSource)
        (1..4).forEach(transport::response)
        var budget: Long? = null
        fun buttonValues() = transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() }

        val result = async {
            shutter.captureStill(
                bulb = bulb,
                cameraDelaySeconds = 10,
                afterExposure = { timeoutMs ->
                    budget = timeoutMs
                    false
                },
            )
        }
        runCurrent()
        assertEquals(BulbPhase.Starting, states.last().phase)
        assertEquals(listOf(2, 2), buttonValues())

        advanceTimeBy(9_000)
        runCurrent()
        assertEquals(BulbPhase.Starting, states.last().phase)
        assertEquals(listOf(2, 2), buttonValues())

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(BulbTimerState(BulbPhase.Exposing, 30), states.last())
        advanceTimeBy(29_000)
        runCurrent()
        assertEquals(listOf(2, 2), buttonValues())

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(2, 2, 1, 1), buttonValues())
        assertEquals(SonyPtpCaptureResult.Uncertain, result.await())
        assertEquals(60_000L, budget)
        queue.close()
        monitor.close()
    }

    @Test
    fun bulbStopBeforeFullPressDoesNotTakeAPhoto() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val bulb = BulbExposure(30, {}, testScheduler.timeSource)
        (1..2).forEach(transport::response)
        val result = async { SonyPtpShutter(queue, ready()).captureStill(bulb) }
        runCurrent()
        bulb.stop()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(SonyPtpCaptureResult.StoppedBeforeExposure, result.await())
        assertEquals(
            listOf(2, 1),
            transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() })
        queue.close()
    }

    @Test
    fun bulbStopReleasesEarlyOnlyOnce() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val bulb = BulbExposure(30, {}, testScheduler.timeSource)
        (1..4).forEach(transport::response)
        val result = async { SonyPtpShutter(queue, ready()).captureStill(bulb) }
        advanceTimeBy(1000)
        bulb.stop()
        bulb.stop()
        runCurrent()
        assertEquals(SonyPtpCaptureResult.Submitted, result.await())
        assertEquals(
            listOf(2, 2, 1, 1),
            transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() })
        queue.close()
    }

    @Test
    fun bulbCancellationWhileExposingReleasesBothButtons() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        (1..4).forEach(transport::response)
        val result = async {
            SonyPtpShutter(queue, ready()).captureStill(
                BulbExposure(30, {})
            )
        }
        advanceTimeBy(1000)
        result.cancel()
        runCurrent()
        result.join()
        assertEquals(
            listOf(2, 2, 1, 1),
            transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() })
        queue.close()
    }

    @Test
    fun sendsOneFullPressAndReleasesInReverseOrder() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready())
        (1..4).forEach(transport::response)
        val result = async { shutter.captureStill() }
        runCurrent()
        assertEquals(3, transport.sent.size)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(SonyPtpCaptureResult.Submitted, result.await())
        assertEquals(12, transport.sent.size)
        assertEquals(listOf(0xd2c1, 0xd2c2, 0xd2c2, 0xd2c1),
            transport.sent.filter { it.type == 6 }.map { packet ->
                val body = packet.body
                (body[10].toInt() and 0xff) or ((body[11].toInt() and 0xff) shl 8)
            })
        assertEquals(listOf(2, 2, 1, 1), transport.sent.filter { it.type == 12 }
            .map { it.body[4].toInt() })
        queue.close()
    }

    @Test
    fun rejectsUnsupportedControlsWithoutSendingAnything() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val noFullPress = ready().copy(extendedInfo = SonyExtendedDeviceInfo(1, emptySet(), setOf(0xd2c1)))
        assertEquals(SonyPtpCaptureResult.Unsupported, SonyPtpShutter(queue, noFullPress).captureStill())
        assertTrue(transport.sent.isEmpty())
        queue.close()
    }

    @Test
    fun lostFullReleaseStillSendsHalfReleaseWithoutRetryingFullPress() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready())
        transport.response(1)
        transport.response(2)
        val result = async { shutter.captureStill() }
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(9, transport.sent.size)
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(12, transport.sent.size)
        transport.response(4)
        runCurrent()
        assertEquals(SonyPtpCaptureResult.Uncertain, result.await())
        assertEquals(listOf(2, 2, 1, 1), transport.sent.filter { it.type == 12 }
            .map { it.body[4].toInt() })
        queue.close()
    }

    @Test
    fun subscribesBeforeFullPressAndReportsCaptureEvent() = runTest {
        val transport = Transport()
        val eventConnection = TestEventConnection()
        val monitor = PtpIpEventMonitor(eventConnection, backgroundScope)
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready(), monitor)
        transport.onSend = { packet ->
            if (packet.type == 6 && packet.body[6].toInt() == 2) eventConnection.captured()
        }
        (1..4).forEach(transport::response)
        val result = async { shutter.captureStill() }
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(SonyPtpCaptureResult.CaptureEventObserved, result.await())
        queue.close()
        monitor.close()
    }

    @Test
    fun cancellationDuringHalfPressReleasesWithoutTakingPhoto() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready())
        transport.response(1)
        transport.response(2)
        val result = async { shutter.captureStill() }
        runCurrent()
        assertEquals(SonyPtpCaptureResult.Busy, shutter.captureStill())
        result.cancel()
        runCurrent()
        result.join()
        assertEquals(listOf(2, 1), transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() })
        assertTrue(transport.sent.filter { it.type == 6 }.all { it.body[10] == 0xc1.toByte() })
        queue.close()
    }

    @Test
    fun postExposureCallbackRunsAfterReleasesAndCanFinishUncertain() = runTest {
        val transport = Transport()
        val eventConnection = TestEventConnection()
        val monitor = PtpIpEventMonitor(eventConnection, backgroundScope)
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready(), monitor)
        (1..4).forEach(transport::response)
        var callbacks = 0
        val result = shutter.captureStill(afterExposure = { _ ->
            callbacks++
            assertEquals(
                listOf(2, 2, 1, 1),
                transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() },
            )
            false
        })
        assertEquals(SonyPtpCaptureResult.Uncertain, result)
        assertEquals(1, callbacks)
        assertTrue(testScheduler.currentTime < 35_000, "Pending event child must not delay failure")
        queue.close()
        monitor.close()
    }

    @Test
    fun uncertainFullPressRunsCallbackWithoutAnotherShutterSequence() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready())
        transport.response(1)
        transport.onSend = { packet ->
            if (packet.type == 12 && packet.body[4].toInt() == 1) {
                val id = (0..3).fold(0) { value, index ->
                    value or ((packet.body[index].toInt() and 255) shl (index * 8))
                }
                transport.response(id)
            }
        }
        var callbacks = 0
        val result = shutter.captureStill(afterExposure = { _ ->
            callbacks++
            assertEquals(
                listOf(2, 2, 1, 1),
                transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() },
            )
            false
        })
        assertEquals(SonyPtpCaptureResult.Uncertain, result)
        assertEquals(1, callbacks)
        assertTrue(testScheduler.currentTime >= 15_000, "Full press must actually time out")
        assertEquals(
            listOf(0xd2c1, 0xd2c2, 0xd2c2, 0xd2c1),
            transport.sent.filter { it.type == 6 }.map { packet ->
                (packet.body[10].toInt() and 0xff) or
                        ((packet.body[11].toInt() and 0xff) shl 8)
            },
        )
        queue.close()
    }

    @Test
    fun uncertainBulbFullPressRetainsUnconsumedCameraDelayBudget() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready(), halfPressHoldMs = 0)
        val bulb = BulbExposure(30, {}, testScheduler.timeSource)
        transport.response(1)
        transport.onSend = { packet ->
            if (packet.type == 12 && packet.body[4].toInt() == 1) {
                val id = (0..3).fold(0) { value, index ->
                    value or ((packet.body[index].toInt() and 255) shl (index * 8))
                }
                transport.response(id)
            }
        }
        var budget: Long? = null
        val result = shutter.captureStill(
            bulb = bulb,
            cameraDelaySeconds = 10,
            afterExposure = { timeoutMs ->
                budget = timeoutMs
                false
            },
        )
        assertEquals(SonyPtpCaptureResult.Uncertain, result)
        assertEquals(40_000L, budget)
        assertEquals(
            listOf(0xd2c1, 0xd2c2, 0xd2c2, 0xd2c1),
            transport.sent.filter { it.type == 6 }.map { packet ->
                (packet.body[10].toInt() and 0xff) or
                        ((packet.body[11].toInt() and 0xff) shl 8)
            },
        )
        queue.close()
    }

    @Test
    fun stopDuringBulbCameraDelayRetainsOnlyRemainingDelayBudget() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready(), halfPressHoldMs = 0)
        val bulb = BulbExposure(30, {}, testScheduler.timeSource)
        (1..4).forEach(transport::response)
        var budget: Long? = null
        val result = async {
            shutter.captureStill(
                bulb = bulb,
                cameraDelaySeconds = 10,
                afterExposure = { timeoutMs ->
                    budget = timeoutMs
                    false
                },
            )
        }
        runCurrent()
        advanceTimeBy(5_000)
        bulb.stop()
        runCurrent()
        assertEquals(SonyPtpCaptureResult.Uncertain, result.await())
        assertEquals(35_000L, budget)
        queue.close()
    }

    @Test
    fun postExposureBudgetIncludesExposureAndCameraDelay() = runTest {
        for ((bulbSeconds, expectedBudget) in listOf(null to 75_000L, 30 to 60_000L)) {
            val transport = Transport()
            val eventConnection = TestEventConnection()
            val monitor = PtpIpEventMonitor(eventConnection, backgroundScope)
            val queue = PtpIpCommandQueue(transport, backgroundScope)
            val shutter = SonyPtpShutter(queue, ready(), monitor, halfPressHoldMs = 0)
            (1..4).forEach(transport::response)
            val bulb = bulbSeconds?.let { BulbExposure(it, {}, testScheduler.timeSource) }
            var budget: Long? = null
            val result = async {
                shutter.captureStill(
                    bulb = bulb,
                    cameraDelaySeconds = 10,
                    afterExposure = { timeoutMs ->
                        budget = timeoutMs
                        false
                    },
                )
            }

            runCurrent()
            if (bulb != null) {
                advanceTimeBy(40_000)
                runCurrent()
            }

            assertEquals(SonyPtpCaptureResult.Uncertain, result.await())
            assertEquals(expectedBudget, budget)
            queue.close()
            monitor.close()
        }
    }

    @Test
    fun confirmationIsEarlyWhileCaptureStaysBusyUntilDrainFinishes() = runTest {
        for (drainAccepted in listOf(true, false)) {
            val transport = Transport()
            val eventConnection = TestEventConnection()
            val monitor = PtpIpEventMonitor(eventConnection, backgroundScope)
            val queue = PtpIpCommandQueue(transport, backgroundScope)
            val shutter = SonyPtpShutter(queue, ready(), monitor, halfPressHoldMs = 0)
            (1..4).forEach(transport::response)
            val drain = CompletableDeferred<Boolean>()
            var confirmations = 0
            val result = async {
                shutter.captureStill(
                    afterExposure = { _ -> drain.await() },
                    onConfirmed = { confirmations++ },
                )
            }
            runCurrent()
            eventConnection.captured()
            runCurrent()
            assertEquals(1, confirmations)
            assertTrue(!result.isCompleted, "Drain must still own the capture operation")
            assertEquals(SonyPtpCaptureResult.Busy, shutter.captureStill())
            drain.complete(drainAccepted)
            assertEquals(
                if (drainAccepted) SonyPtpCaptureResult.CaptureEventObserved
                else SonyPtpCaptureResult.Uncertain,
                result.await(),
            )
            assertEquals(1, confirmations)
            queue.close()
            monitor.close()
        }
    }

    @Test
    fun backloggedPressTimeoutStillEmitsMandatoryRelease() = runTest {
        val transport = Transport()
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val shutter = SonyPtpShutter(queue, ready())
        val blocker = async { queue.executeDataIn(0x1001, operationTimeoutMs = 14_000) }
        val result = async { shutter.captureStill() }
        runCurrent()
        assertEquals(1, transport.sent.size)
        advanceTimeBy(14_000)
        runCurrent()
        assertEquals(PtpIpTransactionResult.Uncertain, blocker.await())
        assertEquals(listOf(2), transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() })
        advanceTimeBy(1_000)
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf(2), transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() })
        advanceTimeBy(11_000)
        runCurrent()
        assertEquals(
            listOf(2, 1),
            transport.sent.filter { it.type == 12 }.map { it.body[4].toInt() },
            "Release must be emitted after the active press worker times out",
        )
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(SonyPtpCaptureResult.Uncertain, result.await())
        assertEquals(1, transport.sent.filter { it.type == 12 && it.body[4].toInt() == 2 }.size)
        assertTrue(transport.sent.filter { it.type == 6 && it.body.size >= 18 }.none { packet ->
            val code = (packet.body[10].toInt() and 0xff) or
                    ((packet.body[11].toInt() and 0xff) shl 8)
            code == 0xd2c2
        })
        queue.close()
    }
}
