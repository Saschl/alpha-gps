package com.sasch.cameragps.sharednew.remote.wifi

import com.diamondedge.logging.logging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal enum class SonyPostViewLeaseMode { Unsupported, CameraOnly, Drain, Failed }

internal enum class SonyPostViewDrainFailure {
    Unsupported,
    Closed,
    PropertyRead,
    DestinationChanged,
    EnableRejected,
    ObjectLimit,
    ByteLimit,
    ObjectInfoRejected,
    EmptyObject,
    ObjectTooLarge,
    ProcessingStalled,
    RepeatedObject,
    ChunkRejected,
    InvalidChunk,
    OverallTimeout,
}

internal sealed interface SonyPostViewDrainResult {
    data class Drained(val objects: Int, val bytes: Long) : SonyPostViewDrainResult
    data object NoObject : SonyPostViewDrainResult
    data class Failed(val reason: SonyPostViewDrainFailure) : SonyPostViewDrainResult
}

internal data class SonyPostViewDrainLimits(
    val maxObjects: Int = 64,
    val maxObjectBytes: Long = 512L * 1024 * 1024,
    val maxTotalBytes: Long = 1024L * 1024 * 1024,
    val overallTimeoutMs: Long = 120_000,
    val firstObjectTimeoutMs: Long = 30_000,
    val stallTimeoutMs: Long = 30_000,
    val pollIntervalMs: Long = 100,
    val commandTimeoutMs: Long = 15_000,
) {
    init {
        require(maxObjects > 0)
        require(maxObjectBytes > 0 && maxTotalBytes > 0)
        require(overallTimeoutMs > 0 && firstObjectTimeoutMs > 0 && stallTimeoutMs > 0)
        require(pollIntervalMs > 0 && commandTimeoutMs > 0)
    }
}

/** A main-confined lease shared by live view and capture. Only Drain leases own a reference. */
internal class SonyPostViewLease internal constructor(
    private val owner: SonyPostViewDrain?,
    val mode: SonyPostViewLeaseMode,
    val destination: Long? = null,
    val failure: SonyPostViewDrainFailure? = null,
) {
    private var released = false
    val draining: Boolean get() = mode == SonyPostViewLeaseMode.Drain

    suspend fun release() {
        if (released) return
        released = true
        owner?.release()
    }

    suspend fun drainBeforeCapture(): SonyPostViewDrainResult =
        owner?.drain(this, waitForFirstObject = false)
            ?: SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.Unsupported)

    suspend fun drainAfterCapture(): SonyPostViewDrainResult =
        owner?.drain(this, waitForFirstObject = true)
            ?: SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.Unsupported)
}

/**
 * Drains Sony's fixed postview object without saving it or issuing a free-handle command.
 * Call from the owning Main.immediate scope. Changing save destination requires reconnecting.
 */
internal class SonyPostViewDrain(
    private val commands: PtpIpCommandQueue,
    private val capabilities: SonyPtpInitializationResult.Ready,
    private val limits: SonyPostViewDrainLimits = SonyPostViewDrainLimits(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val log = logging()
    private val leaseMutex = Mutex()
    private var policy: SonyPostViewLeaseMode? = null
    private var destination: Long? = null
    private var holders = 0
    private var mayBeEnabled = false
    private var closed = false

    private val capabilitiesSupported =
        capabilities.purpose == SonySessionPurpose.RemoteShooting &&
                listOf(GET_PROPERTIES, GET_OBJECT_INFO, GET_PARTIAL_OBJECT).all {
                    capabilities.deviceInfo.supports(it)
                } &&
                capabilities.extendedInfo.supportsProperty(SHOOTING_FILE_INFO) &&
                capabilities.extendedInfo.supportsProperty(SAVE_DESTINATION)

    private val postviewControl =
        capabilities.isRemoteWithTransfer &&
                capabilities.deviceInfo.supports(SonyPtpOperation.SDIO_CONTROL_DEVICE) &&
                capabilities.extendedInfo.supportsControl(POSTVIEW_ENABLE)

    suspend fun acquire(): SonyPostViewLease = leaseMutex.withLock { acquireLocked() }

    /** Called with [leaseMutex] held, including across property/control suspension. */
    private suspend fun acquireLocked(): SonyPostViewLease {
        if (closed) return failed(SonyPostViewDrainFailure.Closed)
        if (policy == null) {
            if (!capabilitiesSupported) {
                policy = SonyPostViewLeaseMode.Unsupported
            } else {
                val state = readState()
                    ?: return failed(SonyPostViewDrainFailure.PropertyRead)
                destination = state.destination
                policy = when (state.destination) {
                    // Diagnostic experiment: test whether host retrieval clears Destination Only
                    // captures. The object may be the sole copy, so this is not a safe long-term policy.
                    HOST_ONLY -> SonyPostViewLeaseMode.Drain
                    CAMERA_ONLY -> SonyPostViewLeaseMode.CameraOnly
                    HOST_AND_CAMERA -> SonyPostViewLeaseMode.Drain
                    else -> return failed(SonyPostViewDrainFailure.PropertyRead)
                }
                log.d {
                    "Wi-Fi postview policy mode=$policy " +
                            "destination=0x${state.destination.toString(16)} " +
                            "raw=0x${state.raw.toString(16)} count=${state.count} ready=${state.ready}"
                }
            }
        }
        if (policy != SonyPostViewLeaseMode.Drain) {
            return SonyPostViewLease(null, policy!!, destination)
        }
        if (holders == 0 && postviewControl) {
            // An uncertain or cancelled enable may have acted, so it needs disable rollback.
            mayBeEnabled = true
            val enabled = try {
                control(true)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { disable("after cancelled enable") }
                throw cancelled
            }
            if (!accepted(enabled)) {
                withContext(NonCancellable) { disable("after rejected enable") }
                return failed(SonyPostViewDrainFailure.EnableRejected)
            }
        }
        holders++
        return SonyPostViewLease(this, SonyPostViewLeaseMode.Drain, destination)
    }

    suspend fun close() = leaseMutex.withLock {
        if (closed) return@withLock
        closed = true
        // Keep the count valid for leases whose owners clean up after session close.
        if (mayBeEnabled && postviewControl) {
            withContext(NonCancellable) { disable("during close") }
        }
    }

    internal suspend fun release() = leaseMutex.withLock {
        check(holders > 0) { "Unbalanced postview lease" }
        holders--
        if (holders == 0 && postviewControl && !closed) {
            withContext(NonCancellable) { disable("after last lease") }
        }
    }

    private suspend fun disable(context: String) {
        val result = control(false, mandatory = true)
        if (accepted(result)) mayBeEnabled = false
        else log.w { "Wi-Fi postview disable $context failed: ${result.diagnosticSummary()}" }
    }

    private fun failed(reason: SonyPostViewDrainFailure) =
        SonyPostViewLease(null, SonyPostViewLeaseMode.Failed, destination, reason)

    internal suspend fun drain(
        lease: SonyPostViewLease,
        waitForFirstObject: Boolean,
    ): SonyPostViewDrainResult {
        val unavailable = leaseMutex.withLock {
            when {
                closed -> SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.Closed)
                !lease.draining || lease.destination != destination ->
                    SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.Unsupported)

                else -> null
            }
        }
        if (unavailable != null) return unavailable
        return try {
            withTimeout(limits.overallTimeoutMs.milliseconds) {
                drainLoop(waitForFirstObject, lease.destination!!)
            }
        } catch (timeout: TimeoutCancellationException) {
            // Do not turn cancellation of the owning capture/session into a drain result.
            currentCoroutineContext().ensureActive()
            SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.OverallTimeout)
        }
    }

    private suspend fun drainLoop(
        waitForFirstObject: Boolean,
        expectedDestination: Long,
    ): SonyPostViewDrainResult {
        val started = timeSource.markNow()
        var lastProgress = started
        var previousRaw: Long? = null
        var lastObject: ObjectIdentity? = null
        var objects = 0
        var totalBytes = 0L
        while (true) {
            val now = timeSource.markNow()
            if (waitForFirstObject && objects == 0 &&
                started.elapsedNow() >= limits.firstObjectTimeoutMs.milliseconds
            ) {
                log.d { "Wi-Fi postview no object after ${limits.firstObjectTimeoutMs}ms" }
                return SonyPostViewDrainResult.NoObject
            }

            val state = readState()
                ?: return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.PropertyRead)
            if (state.destination != expectedDestination) {
                log.w {
                    "Wi-Fi postview destination changed " +
                            "expected=0x${expectedDestination.toString(16)} " +
                            "actual=0x${state.destination.toString(16)} raw=0x${
                                state.raw.toString(
                                    16
                                )
                            }"
                }
                return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.DestinationChanged)
            }
            if (state.raw != previousRaw) {
                log.d {
                    "Wi-Fi postview state raw=0x${state.raw.toString(16)} " +
                            "count=${state.count} ready=${state.ready} " +
                            "destination=0x${state.destination.toString(16)} " +
                            "waitForFirst=$waitForFirstObject"
                }
                previousRaw = state.raw
                lastProgress = now
            }
            if (state.count == 0L) {
                if (!waitForFirstObject || objects > 0) {
                    return SonyPostViewDrainResult.Drained(objects, totalBytes)
                }
                delay(limits.pollIntervalMs.milliseconds)
                continue
            }
            if (!state.ready) {
                if (lastProgress.elapsedNow() >= limits.stallTimeoutMs.milliseconds) {
                    return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ProcessingStalled)
                }
                delay(limits.pollIntervalMs.milliseconds)
                continue
            }
            if (objects >= limits.maxObjects) {
                return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ObjectLimit)
            }

            val info = readObjectInfo()
                ?: return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ObjectInfoRejected)
            if (info.size <= 0L) {
                return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.EmptyObject)
            }
            if (info.size > limits.maxObjectBytes) {
                return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ObjectTooLarge)
            }
            if (totalBytes > limits.maxTotalBytes - info.size) {
                return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.ByteLimit)
            }
            val identity = ObjectIdentity(info.filename, info.size, state.raw)
            if (identity == lastObject) {
                if (lastProgress.elapsedNow() >= limits.stallTimeoutMs.milliseconds) {
                    return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.RepeatedObject)
                }
                delay(limits.pollIntervalMs.milliseconds)
                continue
            }

            val chunkFailure = discardObject(info.size)
            if (chunkFailure != null) {
                return SonyPostViewDrainResult.Failed(chunkFailure)
            }
            objects++
            totalBytes += info.size
            lastObject = identity
            lastProgress = timeSource.markNow()
            previousRaw = state.raw
            log.d { "Wi-Fi postview discarded object=$objects bytes=$totalBytes" }
        }
    }

    /** Returns a failure instead of retrying a rejected, short, oversized, or uncertain chunk. */
    private suspend fun discardObject(size: Long): SonyPostViewDrainFailure? {
        var offset = 0L
        var chunkIndex = 0
        while (offset < size) {
            val requested = minOf(CHUNK_BYTES.toLong(), size - offset).toInt()
            val result = dataIn(
                GET_PARTIAL_OBJECT,
                listOf(POSTVIEW_HANDLE, offset, requested.toLong()),
                requested,
            )
            if (result !is PtpIpTransactionResult.Response || result.response.code != 0x2001) {
                log.w {
                    "Wi-Fi postview chunk failed index=$chunkIndex offset=$offset " +
                            "requested=$requested ${result.diagnosticSummary()}"
                }
                return SonyPostViewDrainFailure.ChunkRejected
            }
            val data = result.data
            if (data == null || data.size != requested) {
                log.w {
                    "Wi-Fi postview invalid chunk index=$chunkIndex offset=$offset " +
                            "requested=$requested actual=${data?.size}"
                }
                return SonyPostViewDrainFailure.InvalidChunk
            }
            if (chunkIndex == 0 || chunkIndex % 16 == 0 || requested < CHUNK_BYTES) {
                log.d {
                    "Wi-Fi postview chunk index=$chunkIndex offset=$offset " +
                            "requested=$requested actual=${data.size}"
                }
            }
            // Deliberately discard each bounded chunk; never accumulate a whole postview image.
            offset += data.size
            chunkIndex++
        }
        return null
    }

    private suspend fun readObjectInfo(): SonyImageInfo? {
        val result = dataIn(GET_OBJECT_INFO, listOf(POSTVIEW_HANDLE), OBJECT_INFO_BYTES)
        if (result !is PtpIpTransactionResult.Response || result.response.code != 0x2001) {
            log.w { "Wi-Fi postview ObjectInfo failed: ${result.diagnosticSummary()}" }
            return null
        }
        val data = result.data ?: return null
        return try {
            SonyImageInfo.parse(data).also {
                log.d {
                    "Wi-Fi postview ObjectInfo datasetBytes=${data.size} objectBytes=${it.size}"
                }
            }
        } catch (_: IllegalArgumentException) {
            log.w { "Wi-Fi postview ObjectInfo dataset rejected bytes=${data.size}" }
            null
        } catch (_: IllegalStateException) {
            log.w { "Wi-Fi postview ObjectInfo dataset rejected bytes=${data.size}" }
            null
        }
    }

    private suspend fun readState(): SonyPostViewState? {
        val params =
            if ((capabilities.vendorCodeVersion ?: 0) >= 310) listOf(0L, 1L) else listOf(0L)
        val result = dataIn(GET_PROPERTIES, params, PROPERTY_BYTES)
        if (result !is PtpIpTransactionResult.Response || result.response.code != 0x2001) {
            log.w { "Wi-Fi postview property read failed: ${result.diagnosticSummary()}" }
            return null
        }
        val data = result.data ?: return null
        val properties = try {
            SonyCameraProperties.parse(
                data,
                capabilities.extendedInfo.controlCodes,
                setOf(SHOOTING_FILE_INFO, SAVE_DESTINATION),
            )
        } catch (_: IllegalArgumentException) {
            log.w { "Wi-Fi postview property dataset rejected bytes=${data.size}" }
            return null
        } catch (_: IllegalStateException) {
            log.w { "Wi-Fi postview property dataset rejected bytes=${data.size}" }
            return null
        }
        val raw = properties[SHOOTING_FILE_INFO]?.takeIf { it.enabled }?.value
        val saveDestination = properties[SAVE_DESTINATION]?.takeIf { it.enabled }?.value
        if (raw !in 0L..0xffffL || saveDestination !in 0L..0xffffL) {
            log.w { "Wi-Fi postview invalid properties raw=$raw destination=$saveDestination" }
            return null
        }
        if (saveDestination !in setOf(HOST_ONLY, CAMERA_ONLY, HOST_AND_CAMERA)) {
            log.w { "Wi-Fi postview unknown destination=$saveDestination raw=$raw" }
            return null
        }
        return SonyPostViewState(raw!!, saveDestination!!)
    }

    /** The queue deadline includes waiting; a timed-out waiter is never retried automatically. */
    private suspend fun dataIn(
        code: Int,
        params: List<Long>,
        maxDataBytes: Int,
    ) = commands.executeDataIn(
        code,
        params,
        operationTimeoutMs = limits.commandTimeoutMs,
        maxDataBytes = maxDataBytes,
    )

    private suspend fun control(down: Boolean, mandatory: Boolean = false): PtpIpTransactionResult {
        val params = if ((capabilities.vendorCodeVersion ?: 0) >= 310) {
            listOf(POSTVIEW_ENABLE.toLong(), 1L)
        } else listOf(POSTVIEW_ENABLE.toLong())
        val result = commands.executeDataOut(
            SonyPtpOperation.SDIO_CONTROL_DEVICE,
            params,
            byteArrayOf(if (down) 2 else 1, 0),
            operationTimeoutMs = CONTROL_TIMEOUT_MS,
            mandatory = mandatory,
        )
        log.d {
            "Wi-Fi postview control down=$down mandatory=$mandatory ${result.diagnosticSummary()}"
        }
        return result
    }

    private fun accepted(result: PtpIpTransactionResult) =
        result is PtpIpTransactionResult.Response && result.response.code == 0x2001

    private data class SonyPostViewState(val rawValue: Long, val destination: Long) {
        val raw: Long get() = rawValue
        val count: Long get() = rawValue and 0x7fff
        val ready: Boolean get() = count > 0 && rawValue and 0x8000 != 0L
    }

    private data class ObjectIdentity(val filename: String, val size: Long, val raw: Long)

    private companion object {
        const val GET_OBJECT_INFO = 0x1008
        const val GET_PARTIAL_OBJECT = 0x101b
        const val GET_PROPERTIES = 0x9209
        const val SHOOTING_FILE_INFO = 0xd215
        const val SAVE_DESTINATION = 0xd222
        const val POSTVIEW_ENABLE = 0xd312
        const val POSTVIEW_HANDLE = 0xffffc001L
        const val HOST_ONLY = 0x01L
        const val CAMERA_ONLY = 0x10L
        const val HOST_AND_CAMERA = 0x11L
        const val CHUNK_BYTES = 512 * 1024
        const val OBJECT_INFO_BYTES = 64 * 1024
        const val PROPERTY_BYTES = 1024 * 1024
        const val CONTROL_TIMEOUT_MS = 3_000L
    }
}
