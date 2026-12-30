package com.sasch.cameragps.sharednew.remote.wifi

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SonyPostViewDrainTest : WifiLoggingTest() {
    private data class State(val raw: Long, val destination: Long = 0x11)
    private data class Request(val code: Int, val id: Int, val params: List<Long>)
    private data class Reply(
        val responseCode: Int = 0x2001,
        val data: ByteArray? = null,
        val declaredSize: Int? = null,
        val sendResponse: Boolean = true,
    )

    private fun number(value: Long, size: Int) = ByteArray(size) { (value ushr (it * 8)).toByte() }
    private fun string(value: String) = byteArrayOf((value.length + 1).toByte()) +
            value.flatMap { number(it.code.toLong(), 2).toList() }.toByteArray() + byteArrayOf(0, 0)

    private fun property(code: Int, value: Long, options: List<Long>? = null): ByteArray {
        val form = if (options == null) byteArrayOf(0) else {
            byteArrayOf(2) + number(options.size.toLong(), 2) +
                    options.flatMap { number(it, 2).toList() }.toByteArray() + number(0, 2)
        }
        return number(code.toLong(), 2) + number(4, 2) + byteArrayOf(0, 1) +
                number(0, 2) + number(value, 2) + form
    }

    private fun properties(state: State) = number(2, 8) +
            property(0xd215, state.raw) + property(0xd222, state.destination)

    private fun info(size: Long, filename: String = "DSC0001.JPG") =
        number(1, 4) + number(0x3801, 2) + number(0, 2) + number(size, 4) +
                ByteArray(40) + string(filename) + string("") + byteArrayOf(0, 0)

    private fun ready(
        operations: Set<Int> = setOf(
            0x9209, 0x9205, 0x1008, 0x101b, SonyPtpOperation.SDIO_CONTROL_DEVICE
        ),
        vendorVersion: Long = 310,
    ) = SonyPtpInitializationResult.Ready(
        serverVersion = "4.00",
        vendorCodeVersion = vendorVersion,
        extendedInfo = SonyExtendedDeviceInfo(
            300,
            setOf(0xd215, 0xd222),
            setOf(0xd312, 0xd313),
        ),
        deviceInfo = PtpDeviceInfo(operations),
        deviceDescription = null,
    )

    private inner class Camera : PtpIpCommandTransport {
        val replies = Channel<PtpIpPacket>(Channel.UNLIMITED)
        val requests = mutableListOf<Request>()
        val controls = mutableListOf<Pair<Int, Int>>()
        val states = mutableListOf<State>()
        val objectInfos = mutableListOf<ByteArray>()
        var stateIndex = 0
        var objectInfoIndex = 0
        var propertyHandler: ((Request, Int) -> Reply)? = null
        var objectInfoHandler: ((Request, Int) -> Reply)? = null
        var partialHandler: ((Request) -> Reply)? = null
        var controlResponse = 0x2001
        var controlHandler: ((Request, Int) -> Int)? = null
        var dropNextControlDown = false
        val destinationWrites = mutableListOf<Pair<List<Long>, ByteArray>>()
        var destinationWriteHandler: ((Request, ByteArray) -> Int)? = null
        private var pendingControl: Request? = null
        private var pendingDestination: Request? = null

        override suspend fun receive(): PtpIpPacket = replies.receive()

        override suspend fun send(packet: PtpIpPacket) {
            if (packet.type == PtpIpPacketType.END_DATA && pendingDestination != null) {
                val request = pendingDestination!!
                pendingDestination = null
                val payload = packet.body.copyOfRange(4, packet.body.size)
                destinationWrites += request.params to payload
                val response = destinationWriteHandler?.invoke(request, payload) ?: 0x2001
                respond(request, Reply(responseCode = response), includeData = false)
                return
            }
            if (packet.type == PtpIpPacketType.END_DATA && pendingControl != null) {
                val request = pendingControl!!
                pendingControl = null
                val value = packet.body[4].toInt()
                controls += request.params[0].toInt() to value
                if (dropNextControlDown && value == 2) {
                    dropNextControlDown = false
                    return
                }
                val response = controlHandler?.invoke(request, value) ?: controlResponse
                respond(request, Reply(responseCode = response), includeData = false)
                return
            }
            if (packet.type != PtpIpPacketType.OPERATION_REQUEST) return
            fun read(offset: Int, size: Int) = (0 until size).fold(0L) { value, index ->
                value or ((packet.body[offset + index].toLong() and 255) shl (index * 8))
            }

            val request = Request(
                read(4, 2).toInt(),
                read(6, 4).toInt(),
                (10 until packet.body.size step 4).map { read(it, 4) },
            )
            requests += request
            if (request.code == SonyPtpOperation.SDIO_CONTROL_DEVICE) {
                pendingControl = request
                return
            }
            if (request.code == 0x9205) {
                pendingDestination = request
                return
            }
            val reply = when (request.code) {
                0x9209 -> {
                    val index = stateIndex++
                    propertyHandler?.invoke(request, index) ?: run {
                        val state = states[minOf(index, states.lastIndex)]
                        Reply(data = properties(state))
                    }
                }

                0x1008 -> {
                    val index = objectInfoIndex++
                    objectInfoHandler?.invoke(request, index) ?: run {
                        if (objectInfos.isEmpty()) Reply(responseCode = 0x2019)
                        else Reply(data = objectInfos[minOf(index, objectInfos.lastIndex)])
                    }
                }

                0x101b -> partialHandler?.invoke(request) ?: Reply(
                    data = ByteArray(request.params[2].toInt())
                )

                else -> Reply(responseCode = 0x2019)
            }
            respond(request, reply, includeData = true)
        }

        private fun respond(request: Request, reply: Reply, includeData: Boolean) {
            if (includeData && reply.data != null && reply.responseCode == 0x2001) {
                replies.trySend(
                    PtpIpOperations.startData(
                        request.id,
                        reply.declaredSize ?: reply.data.size
                    )
                )
                replies.trySend(PtpIpOperations.endData(request.id, reply.data))
            }
            if (reply.sendResponse) {
                replies.trySend(
                    PtpIpPacket(
                        7, number(reply.responseCode.toLong(), 2) +
                                number(request.id.toLong(), 4)
                    )
                )
            }
        }
    }

    private inner class Fixture(
        scope: TestScope,
        limits: SonyPostViewDrainLimits = SonyPostViewDrainLimits(
            overallTimeoutMs = 2_000,
            firstObjectTimeoutMs = 300,
            stallTimeoutMs = 300,
            pollIntervalMs = 20,
            commandTimeoutMs = 100,
        ),
        capabilities: SonyPtpInitializationResult.Ready = ready(),
        manageDestination: Boolean = false,
        destinationState: SonyCaptureDestinationState = SonyCaptureDestinationState(),
    ) {
        val camera = Camera()
        val queue = PtpIpCommandQueue(camera, scope.backgroundScope)
        val drain = SonyPostViewDrain(
            queue,
            capabilities,
            limits,
            scope.testScheduler.timeSource,
            destinationState,
            manageDestination,
        )
        fun close() = queue.close()
    }

    private fun Fixture.requests(code: Int) = camera.requests.filter { it.code == code }

    @Test
    fun capabilityDestinationAndPropertyFailuresGateDraining() = runTest {
        val unsupported = Fixture(this, capabilities = ready(operations = setOf(0x9209, 0x1008)))
        assertEquals(SonyPostViewLeaseMode.Unsupported, unsupported.drain.acquire().mode)
        assertTrue(unsupported.camera.requests.isEmpty())
        unsupported.close()

        val cameraOnly = Fixture(this)
        cameraOnly.camera.states += State(0, 0x10)
        val lease = cameraOnly.drain.acquire()
        assertEquals(SonyPostViewLeaseMode.CameraOnly, lease.mode)
        lease.release()
        assertEquals(listOf(0x9209), cameraOnly.camera.requests.map { it.code })
        assertTrue(cameraOnly.camera.controls.isEmpty())
        cameraOnly.close()

        val destinationOnly = Fixture(this)
        destinationOnly.camera.states += State(0, 0x01)
        val destinationLease = destinationOnly.drain.acquire()
        assertEquals(SonyPostViewLeaseMode.Drain, destinationLease.mode)
        assertTrue(destinationLease.draining)
        destinationLease.release()
        assertEquals(
            listOf(0x9209, 0x9207, 0x9207),
            destinationOnly.camera.requests.map { it.code })
        assertEquals(listOf(0xd312 to 2, 0xd312 to 1), destinationOnly.camera.controls)
        destinationOnly.close()

        val rejected = Fixture(this)
        rejected.camera.propertyHandler = { _, _ -> Reply(responseCode = 0x2019) }
        val failed = rejected.drain.acquire()
        assertEquals(SonyPostViewLeaseMode.Failed, failed.mode)
        assertEquals(SonyPostViewDrainFailure.PropertyRead, failed.failure)
        rejected.close()
    }

    @Test
    fun destinationOnlyDiagnosticExperimentReadsAndDiscardsObject() = runTest {
        val fixture = Fixture(this)
        fixture.camera.states += State(0, 0x01)
        fixture.camera.states += State(0x8001, 0x01)
        fixture.camera.states += State(0, 0x01)
        fixture.camera.objectInfos += info(3)
        val lease = fixture.drain.acquire()
        assertEquals(SonyPostViewLeaseMode.Drain, lease.mode)
        assertEquals(SonyPostViewDrainResult.Drained(1, 3), lease.drainAfterCapture())
        assertEquals(listOf(listOf(POSTVIEW_HANDLE)), fixture.requests(0x1008).map { it.params })
        assertEquals(
            listOf(listOf(POSTVIEW_HANDLE, 0L, 3L)),
            fixture.requests(0x101b).map { it.params },
        )
        assertTrue(fixture.camera.requests.none { it.code == 0x1009 || it.code == 0x920c })
        lease.release()
        fixture.close()
    }

    @Test
    fun zeroAndReadyBitWithoutCountMeanNoPendingObject() = runTest {
        for (raw in listOf(0L, 0x8000L)) {
            val fixture = Fixture(this)
            fixture.camera.states += State(raw)
            fixture.camera.states += State(raw)
            val lease = fixture.drain.acquire()
            assertEquals(SonyPostViewDrainResult.Drained(0, 0), lease.drainBeforeCapture())
            assertTrue(fixture.requests(0x1008).isEmpty())
            assertTrue(fixture.requests(0x101b).isEmpty())
            lease.release()
            fixture.close()
        }
    }

    @Test
    fun processingBecomesReadyAndReadsExactBoundedChunks() = runTest {
        val fixture = Fixture(this)
        fixture.camera.states += State(1)
        fixture.camera.states += State(1)
        fixture.camera.states += State(0x8001)
        fixture.camera.states += State(0)
        fixture.camera.objectInfos += info(CHUNK + 17L)
        val lease = fixture.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Drained(1, CHUNK + 17L),
            lease.drainBeforeCapture(),
        )
        assertEquals(
            listOf(
                listOf(POSTVIEW_HANDLE, 0L, CHUNK.toLong()),
                listOf(POSTVIEW_HANDLE, CHUNK.toLong(), 17L),
            ),
            fixture.requests(0x101b).map { it.params },
        )
        assertEquals(listOf(listOf(POSTVIEW_HANDLE)), fixture.requests(0x1008).map { it.params })
        assertTrue(fixture.requests(0x9209).all { it.params == listOf(0L, 1L) })
        assertTrue(fixture.camera.requests.none {
            it.code == 0x920c || it.code == 0x1009 || it.code == 0x9205
        })
        lease.release()
        fixture.close()
    }

    @Test
    fun rawAndJpegCanShareOnePendingCount() = runTest {
        val fixture = Fixture(this)
        repeat(3) { fixture.camera.states += State(0x8001) }
        fixture.camera.states += State(0)
        fixture.camera.objectInfos += info(3, "DSC0001.ARW")
        fixture.camera.objectInfos += info(4, "DSC0001.JPG")
        val lease = fixture.drain.acquire()
        assertEquals(SonyPostViewDrainResult.Drained(2, 7), lease.drainBeforeCapture())
        assertEquals(2, fixture.requests(0x101b).size)
        lease.release()
        fixture.close()
    }

    @Test
    fun repeatedObjectStallsAfterOneDownload() = runTest {
        val fixture = Fixture(
            this,
            SonyPostViewDrainLimits(
                overallTimeoutMs = 1_000,
                firstObjectTimeoutMs = 300,
                stallTimeoutMs = 100,
                pollIntervalMs = 20,
                commandTimeoutMs = 100,
            ),
        )
        fixture.camera.states += State(0x8001)
        fixture.camera.objectInfos += info(3)
        val lease = fixture.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.RepeatedObject),
            lease.drainBeforeCapture(),
        )
        assertEquals(1, fixture.requests(0x101b).size)
        assertTrue(fixture.requests(0x1008).size > 1)
        lease.release()
        fixture.close()
    }

    @Test
    fun processingAndOverallTimeoutsAreBounded() = runTest {
        val processing = Fixture(
            this,
            SonyPostViewDrainLimits(1, 100, 100, 1_000, 300, 100, 20, 100),
        )
        processing.camera.states += State(1)
        val processingLease = processing.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ProcessingStalled),
            processingLease.drainBeforeCapture(),
        )
        processingLease.release()
        processing.close()

        val overall = Fixture(
            this,
            SonyPostViewDrainLimits(1, 100, 100, 120, 300, 5_000, 20, 100),
        )
        overall.camera.states += State(1)
        val overallLease = overall.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.OverallTimeout),
            overallLease.drainBeforeCapture(),
        )
        overallLease.release()
        overall.close()
    }

    @Test
    fun postDrainReportsWhenNoFirstObjectBecomesReady() = runTest {
        val fixture = Fixture(this)
        fixture.camera.states += State(0)
        val lease = fixture.drain.acquire()
        assertEquals(SonyPostViewDrainResult.NoObject, lease.drainAfterCapture())
        assertTrue(fixture.requests(0x1008).isEmpty())
        lease.release()
        fixture.close()
    }

    @Test
    fun postDrainExtendedBudgetCoversFirstObjectStallAndOverallTimeouts() = runTest {
        val fixture = Fixture(
            this,
            SonyPostViewDrainLimits(
                overallTimeoutMs = 120,
                firstObjectTimeoutMs = 100,
                stallTimeoutMs = 100,
                pollIntervalMs = 20,
                commandTimeoutMs = 100,
            ),
        )
        var ready = false
        var drained = false
        fixture.camera.propertyHandler = { _, _ ->
            val raw = if (drained) 0L else if (ready) 0x8001L else 1L
            Reply(data = properties(State(raw, 0x01)))
        }
        fixture.camera.objectInfos += info(3)
        fixture.camera.partialHandler = { request ->
            drained = true
            Reply(data = ByteArray(request.params[2].toInt()))
        }
        val lease = fixture.drain.acquire()
        val result = async { lease.drainAfterCapture(250) }

        advanceTimeBy(200)
        runCurrent()
        assertTrue(!result.isCompleted)

        ready = true
        advanceTimeBy(20)
        runCurrent()
        assertEquals(SonyPostViewDrainResult.Drained(1, 3), result.await())
        lease.release()
        fixture.close()
    }

    @Test
    fun objectSizeCountAndTotalByteLimitsStopBeforeMoreReads() = runTest {
        val count = Fixture(
            this,
            SonyPostViewDrainLimits(maxObjects = 1, maxObjectBytes = 100, maxTotalBytes = 100),
        )
        count.camera.states += State(0x8001)
        count.camera.objectInfos += info(3, "A.JPG")
        count.camera.objectInfos += info(3, "B.JPG")
        val countLease = count.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ObjectLimit),
            countLease.drainBeforeCapture(),
        )
        assertEquals(1, count.requests(0x1008).size)
        assertEquals(1, count.requests(0x101b).size)
        countLease.release()
        count.close()

        val tooLarge = Fixture(
            this,
            SonyPostViewDrainLimits(maxObjectBytes = 2, maxTotalBytes = 100),
        )
        tooLarge.camera.states += State(0x8001)
        tooLarge.camera.objectInfos += info(3)
        val largeLease = tooLarge.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ObjectTooLarge),
            largeLease.drainBeforeCapture(),
        )
        assertTrue(tooLarge.requests(0x101b).isEmpty())
        largeLease.release()
        tooLarge.close()

        val total = Fixture(
            this,
            SonyPostViewDrainLimits(maxObjectBytes = 100, maxTotalBytes = 5),
        )
        total.camera.states += State(0x8001)
        total.camera.objectInfos += info(3, "A.JPG")
        total.camera.objectInfos += info(3, "B.JPG")
        val totalLease = total.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ByteLimit),
            totalLease.drainBeforeCapture(),
        )
        assertEquals(1, total.requests(0x101b).size)
        totalLease.release()
        total.close()
    }

    @Test
    fun rejectedShortAndOversizedChunksAreNotRetried() = runTest {
        val handlers = listOf<(Request) -> Reply>(
            { Reply(responseCode = 0x2019) },
            { request -> Reply(data = ByteArray(request.params[2].toInt() - 1)) },
            { request ->
                val size = request.params[2].toInt()
                Reply(data = ByteArray(size), declaredSize = size + 1)
            },
        )
        val expected = listOf(
            SonyPostViewDrainFailure.ChunkRejected,
            SonyPostViewDrainFailure.InvalidChunk,
            SonyPostViewDrainFailure.ChunkRejected,
        )
        handlers.zip(expected).forEach { (handler, failure) ->
            val fixture = Fixture(this)
            fixture.camera.states += State(0x8001)
            fixture.camera.objectInfos += info(10)
            fixture.camera.partialHandler = handler
            val lease = fixture.drain.acquire()
            assertEquals(SonyPostViewDrainResult.Failed(failure), lease.drainBeforeCapture())
            assertEquals(1, fixture.requests(0x101b).size)
            assertTrue(fixture.camera.requests.none { it.code == 0x920c })
            lease.release()
            fixture.close()
        }
    }

    @Test
    fun objectInfoPropertyAndDestinationFailuresStopImmediately() = runTest {
        val objectInfo = Fixture(this)
        objectInfo.camera.states += State(0x8001)
        objectInfo.camera.objectInfoHandler = { _, _ -> Reply(responseCode = 0x2019) }
        val infoLease = objectInfo.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ObjectInfoRejected),
            infoLease.drainBeforeCapture(),
        )
        assertTrue(objectInfo.requests(0x101b).isEmpty())
        infoLease.release()
        objectInfo.close()

        val properties = Fixture(this)
        properties.camera.states += State(0x8001)
        properties.camera.propertyHandler = { request, index ->
            if (index == 0) Reply(data = properties(State(0x8001)))
            else Reply(responseCode = 0x2019)
        }
        val propertyLease = properties.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.PropertyRead),
            propertyLease.drainBeforeCapture(),
        )
        assertEquals(2, properties.requests(0x9209).size)
        propertyLease.release()
        properties.close()

        val destination = Fixture(this)
        destination.camera.states += State(0x8001, 0x11)
        destination.camera.states += State(0x8001, 0x10)
        val destinationLease = destination.drain.acquire()
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.DestinationChanged),
            destinationLease.drainBeforeCapture(),
        )
        assertTrue(destination.requests(0x1008).isEmpty())
        destinationLease.release()
        destination.close()
    }

    @Test
    fun sharedLeaseEnablesFirstAndDisablesLastOnly() = runTest {
        val fixture = Fixture(this)
        fixture.camera.states += State(0)
        val liveView = fixture.drain.acquire()
        val capture = fixture.drain.acquire()
        assertEquals(listOf(0xd312 to 2), fixture.camera.controls)
        liveView.release()
        assertEquals(listOf(0xd312 to 2), fixture.camera.controls)
        capture.release()
        assertEquals(listOf(0xd312 to 2, 0xd312 to 1), fixture.camera.controls)
        val restarted = fixture.drain.acquire()
        restarted.release()
        assertEquals(
            listOf(0xd312 to 2, 0xd312 to 1, 0xd312 to 2, 0xd312 to 1),
            fixture.camera.controls,
        )
        assertEquals(1, fixture.requests(0x9209).size, "Destination is cached per session")
        assertTrue(fixture.requests(0x9207).all { it.params == listOf(0xd312L, 1L) })
        fixture.close()
    }

    @Test
    fun overlappingAcquiresAreSerializedAcrossEnableAndCleanup() = runTest {
        val fixture = Fixture(this)
        fixture.camera.states += State(0)
        var enables = 0
        fixture.camera.controlHandler = { _, value ->
            if (value == 1) 0x2001 else {
                enables++
                if (enables == 1) 0x2019 else 0x2001
            }
        }
        val first = async { fixture.drain.acquire() }
        val second = async { fixture.drain.acquire() }
        val leases = listOf(first.await(), second.await())
        assertEquals(1, leases.count { it.mode == SonyPostViewLeaseMode.Failed })
        assertEquals(1, leases.count { it.draining })
        assertEquals(listOf(0xd312 to 2, 0xd312 to 1, 0xd312 to 2), fixture.camera.controls)
        leases.single { it.draining }.release()
        assertEquals(
            listOf(0xd312 to 2, 0xd312 to 1, 0xd312 to 2, 0xd312 to 1),
            fixture.camera.controls,
        )
        fixture.close()
    }

    @Test
    fun legacyVendorEncodingIsRetained() = runTest {
        val fixture = Fixture(this, capabilities = ready(vendorVersion = 309))
        fixture.camera.states += State(0)
        val lease = fixture.drain.acquire()
        lease.release()
        assertEquals(listOf(listOf(0L)), fixture.requests(0x9209).map { it.params })
        assertEquals(
            listOf(listOf(0xd312L), listOf(0xd312L)),
            fixture.requests(0x9207).map { it.params },
        )
        fixture.close()
    }

    @Test
    fun failedEnableCleansUpAndCloseKeepsOutstandingLeaseValid() = runTest {
        val rejected = Fixture(this)
        rejected.camera.states += State(0)
        rejected.camera.controlResponse = 0x2019
        val failed = rejected.drain.acquire()
        assertEquals(SonyPostViewLeaseMode.Failed, failed.mode)
        assertEquals(SonyPostViewDrainFailure.EnableRejected, failed.failure)
        assertEquals(listOf(0xd312 to 2, 0xd312 to 1), rejected.camera.controls)
        rejected.camera.controlResponse = 0x2001
        rejected.drain.close()
        assertEquals(listOf(0xd312 to 2, 0xd312 to 1, 0xd312 to 1), rejected.camera.controls)
        rejected.close()

        val outstanding = Fixture(this)
        outstanding.camera.states += State(0)
        val lease = outstanding.drain.acquire()
        outstanding.drain.close()
        assertEquals(listOf(0xd312 to 2, 0xd312 to 1), outstanding.camera.controls)
        lease.release()
        outstanding.drain.close()
        assertEquals(listOf(0xd312 to 2, 0xd312 to 1), outstanding.camera.controls)
        outstanding.close()
    }

    @Test
    fun cancellationDuringEnableRollsBackBeforeRethrowing() = runTest {
        val fixture = Fixture(this)
        fixture.camera.states += State(0)
        fixture.camera.dropNextControlDown = true
        val acquiring = async { fixture.drain.acquire() }
        runCurrent()
        assertEquals(listOf(0xd312 to 2), fixture.camera.controls)
        advanceTimeBy(100)
        runCurrent()
        acquiring.cancelAndJoin()
        assertTrue(acquiring.isCancelled)
        assertEquals(listOf(0xd312 to 2, 0xd312 to 1), fixture.camera.controls)
        fixture.drain.close()
        assertEquals(listOf(0xd312 to 2, 0xd312 to 1), fixture.camera.controls)
        fixture.close()
    }

    @Test
    fun commandDeadlineIncludesTimeWaitingBehindAnotherCommand() = runTest {
        val fixture = Fixture(
            this,
            SonyPostViewDrainLimits(
                overallTimeoutMs = 1_000,
                firstObjectTimeoutMs = 300,
                stallTimeoutMs = 300,
                pollIntervalMs = 20,
                commandTimeoutMs = 50,
            ),
        )
        fixture.camera.states += State(0)
        fixture.camera.objectInfoHandler = { _, _ -> Reply(sendResponse = false) }
        val blocker = launch {
            fixture.queue.executeDataIn(
                0x1008,
                listOf(1L),
                operationTimeoutMs = 5_000,
                maxDataBytes = 100,
            )
        }
        runCurrent()
        assertEquals(1, fixture.requests(0x1008).size)
        val started = testScheduler.currentTime
        val lease = fixture.drain.acquire()
        assertEquals(SonyPostViewLeaseMode.Failed, lease.mode)
        assertEquals(SonyPostViewDrainFailure.PropertyRead, lease.failure)
        assertEquals(50, testScheduler.currentTime - started)
        blocker.cancel()
        blocker.join()
        fixture.close()
    }

    @Test
    fun cancellationPropagatesWithoutFreeHandleOrChunkRetry() = runTest {
        val fixture = Fixture(
            this,
            SonyPostViewDrainLimits(
                overallTimeoutMs = 10_000,
                firstObjectTimeoutMs = 300,
                stallTimeoutMs = 300,
                pollIntervalMs = 20,
                commandTimeoutMs = 5_000,
            ),
        )
        fixture.camera.states += State(0x8001)
        fixture.camera.objectInfos += info(10)
        fixture.camera.partialHandler = { Reply(sendResponse = false) }
        val lease = fixture.drain.acquire()
        val draining = launch { lease.drainBeforeCapture() }
        runCurrent()
        assertEquals(1, fixture.requests(0x101b).size)
        draining.cancel()
        draining.join()
        assertTrue(draining.isCancelled)
        assertEquals(1, fixture.requests(0x101b).size)
        assertTrue(fixture.camera.requests.none { it.code == 0x920c })
        withContext(NonCancellable) { lease.release() }
        fixture.close()
    }

    @Test
    fun managedDestinationWritesAndRestoresWithoutPostWriteReadback() = runTest {
        val fixture = Fixture(this, manageDestination = true)
        fixture.camera.states += listOf(
            State(0, 0x11),
            State(0, 0x10), // Capture refresh.
            State(0, 0x10), // Restore current-value check.
        )
        fixture.drain.initializeDestination()
        assertTrue(fixture.drain.destinationRestoreNeeded)
        assertEquals(
            SonyPostViewLeaseMode.CameraOnly,
            fixture.drain.acquire(refreshDestination = true).mode,
        )
        fixture.drain.restoreDestination()
        assertEquals(
            listOf(number(0x10, 2).toList(), number(0x11, 2).toList()),
            fixture.camera.destinationWrites.map { it.second.toList() },
        )
        assertTrue(fixture.camera.destinationWrites.all { it.first == listOf(0xd222L) })
        assertEquals(
            listOf(0x9209, 0x9205, 0x9209, 0x9209, 0x9205),
            fixture.camera.requests.map { it.code },
        )
        fixture.close()
    }

    @Test
    fun alreadyCameraOnlyDoesNotRequireWriteCapability() = runTest {
        val fixture = Fixture(
            this,
            capabilities = ready(operations = setOf(0x9209)),
            manageDestination = true,
        )
        fixture.camera.states += listOf(State(0, 0x10), State(0, 0x10))
        fixture.drain.initializeDestination()
        assertTrue(fixture.camera.destinationWrites.isEmpty())
        assertEquals(
            SonyPostViewLeaseMode.Unsupported,
            fixture.drain.acquire(refreshDestination = true).mode,
        )
        fixture.close()
    }

    @Test
    fun rejectedDestinationWriteRollsBackOnceAndFailsOpen() = runTest {
        val fixture = Fixture(this, manageDestination = true)
        fixture.camera.states += listOf(State(0, 0x11), State(0, 0x10))
        var writes = 0
        fixture.camera.destinationWriteHandler = { _, _ -> if (++writes == 1) 0x2019 else 0x2001 }
        val failure = assertFailsWith<WifiRemoteConnectException> {
            fixture.drain.initializeDestination()
        }
        assertEquals(WifiRemoteFailure.CameraRefused, failure.failure)
        assertEquals(
            listOf(number(0x10, 2).toList(), number(0x11, 2).toList()),
            fixture.camera.destinationWrites.map { it.second.toList() },
        )
        fixture.close()
    }

    @Test
    fun acceptedWriteUsesRefreshedPolicyInsteadOfFailingOnStaleDestination() = runTest {
        val fixture = Fixture(this, manageDestination = true)
        // Every property read reports Destination Only, including a hypothetical immediate readback.
        fixture.camera.propertyHandler = { _, _ -> Reply(data = properties(State(0, 0x01))) }
        fixture.drain.initializeDestination()
        assertEquals(
            1,
            fixture.requests(0x9209).size,
            "Initialization must not read back the write"
        )
        assertEquals(1, fixture.camera.destinationWrites.size)
        assertEquals(
            number(0x10, 2).toList(),
            fixture.camera.destinationWrites.single().second.toList(),
        )
        assertTrue(fixture.drain.destinationRestoreNeeded)

        val lease = fixture.drain.acquire()
        assertEquals(SonyPostViewLeaseMode.Drain, lease.mode)
        assertEquals(0x01L, lease.destination)
        assertEquals(2, fixture.requests(0x9209).size, "Lease acquisition refreshes policy")
        assertTrue(!fixture.drain.destinationRestoreNeeded)
        lease.release()
        fixture.close()
    }

    @Test
    fun rollbackDoesNotWriteWhenCurrentDestinationIsUnknownOrChanged() = runTest {
        for (current in listOf<Long?>(null, 0x01L)) {
            val fixture = Fixture(this, manageDestination = true)
            fixture.camera.propertyHandler = { _, index ->
                when (index) {
                    0 -> Reply(data = properties(State(0, 0x11)))
                    1 -> if (current == null) Reply(responseCode = 0x2019)
                    else Reply(data = properties(State(0, current)))

                    else -> Reply(data = properties(State(0, 0x11)))
                }
            }
            fixture.camera.destinationWriteHandler = { _, _ -> 0x2019 }
            assertFailsWith<WifiRemoteConnectException> {
                fixture.drain.initializeDestination()
            }
            assertEquals(1, fixture.camera.destinationWrites.size)
            assertEquals(
                number(0x10, 2).toList(),
                fixture.camera.destinationWrites.single().second.toList(),
            )
            fixture.close()
        }
    }

    @Test
    fun destinationOptionsAreCheckedBeforeWriting() = runTest {
        val fixture = Fixture(this, manageDestination = true)
        fixture.camera.propertyHandler = { _, _ ->
            Reply(
                data = number(2, 8) + property(0xd215, 0) +
                        property(0xd222, 0x11, listOf(0x01, 0x11))
            )
        }
        val failure = assertFailsWith<WifiRemoteConnectException> {
            fixture.drain.initializeDestination()
        }
        assertEquals(WifiRemoteFailure.CameraRefused, failure.failure)
        assertTrue(fixture.camera.destinationWrites.isEmpty())
        assertEquals(1, fixture.requests(0x9209).size)
        fixture.close()
    }

    @Test
    fun observedUserDestinationChangeSuppressesRestore() = runTest {
        val state = SonyCaptureDestinationState()
        val fixture = Fixture(this, manageDestination = true, destinationState = state)
        fixture.camera.states += listOf(State(0, 0x11), State(0, 0x01))
        fixture.drain.initializeDestination()
        val lease = fixture.drain.acquire(refreshDestination = true)
        assertEquals(SonyPostViewLeaseMode.Drain, lease.mode)
        assertTrue(state.userChanged)
        assertTrue(!fixture.drain.destinationRestoreNeeded)
        lease.release()
        val writes = fixture.camera.destinationWrites.size
        val requests = fixture.camera.requests.size
        fixture.drain.restoreDestination()
        assertEquals(writes, fixture.camera.destinationWrites.size)
        assertEquals(requests, fixture.camera.requests.size)
        fixture.close()
    }

    @Test
    fun hostDestinationChangesContinueAnActiveDrain() = runTest {
        for ((first, second) in listOf(0x01L to 0x11L, 0x11L to 0x01L)) {
            val state = SonyCaptureDestinationState()
            val fixture = Fixture(this, manageDestination = true, destinationState = state)
            fixture.camera.states += listOf(
                State(0, 0x10),
                State(0, first),
                State(0x8001, first),
                State(0x8001, second),
                State(0, second),
            )
            fixture.camera.objectInfos += info(3, "A.JPG")
            fixture.camera.objectInfos += info(4, "B.JPG")
            fixture.drain.initializeDestination()
            val lease = fixture.drain.acquire(refreshDestination = true)
            assertEquals(SonyPostViewDrainResult.Drained(2, 7), lease.drainBeforeCapture())
            assertTrue(state.userChanged)
            lease.release()
            fixture.close()
        }
    }

    @Test
    fun cameraOnlyChangeStopsActiveDrainBeforeObjectRead() = runTest {
        val state = SonyCaptureDestinationState()
        val fixture = Fixture(this, manageDestination = true, destinationState = state)
        fixture.camera.states += listOf(
            State(0, 0x10), State(0, 0x01), State(0x8001, 0x10),
        )
        fixture.drain.initializeDestination()
        val lease = fixture.drain.acquire(refreshDestination = true)
        assertEquals(
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.DestinationChanged),
            lease.drainBeforeCapture(),
        )
        assertTrue(fixture.requests(0x1008).isEmpty())
        assertTrue(state.userChanged)
        assertEquals(SonyPostViewLeaseMode.CameraOnly, fixture.drain.acquire().mode)
        lease.release()
        fixture.close()
    }

    @Test
    fun restoreReadFailureDoesNotIssueAnotherWrite() = runTest {
        val fixture = Fixture(this, manageDestination = true)
        fixture.camera.propertyHandler = { _, index ->
            when (index) {
                0 -> Reply(data = properties(State(0, 0x11)))
                else -> Reply(responseCode = 0x2019)
            }
        }
        fixture.drain.initializeDestination()
        fixture.drain.restoreDestination()
        assertEquals(1, fixture.camera.destinationWrites.size)
        fixture.close()
    }

    private companion object {
        const val CHUNK = 512 * 1024
        const val POSTVIEW_HANDLE = 0xffffc001L
    }
}
