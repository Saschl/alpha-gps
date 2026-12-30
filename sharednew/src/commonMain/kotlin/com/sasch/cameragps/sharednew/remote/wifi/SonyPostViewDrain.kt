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

internal data class SonyCaptureDestination(
    val value: Long,
    val valueBytes: Int,
    val options: List<Long>,
)

/** Shared across PTP mode switches so replacing a session cannot forget the user's original choice. */
internal class SonyCaptureDestinationState {
    var original: SonyCaptureDestination? = null
    var initialized = false
    var userChanged = false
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

    suspend fun drainAfterCapture(firstObjectTimeoutMs: Long? = null): SonyPostViewDrainResult =
        owner?.drain(this, waitForFirstObject = true, firstObjectTimeoutMs = firstObjectTimeoutMs)
            ?: SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.Unsupported)
}

/**
 * Drains Sony's fixed postview object without saving it or issuing a free-handle command.
 * Call from the owning Main.immediate scope. Destination management is explicit so diagnostic
 * users of this class retain their original read-only behavior.
 */
internal class SonyPostViewDrain(
    private val commands: PtpIpCommandQueue,
    private val capabilities: SonyPtpInitializationResult.Ready,
    private val limits: SonyPostViewDrainLimits = SonyPostViewDrainLimits(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val destinationState: SonyCaptureDestinationState = SonyCaptureDestinationState(),
    private val manageDestination: Boolean = false,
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

    private val destinationReadSupported =
        capabilities.purpose == SonySessionPurpose.RemoteShooting &&
                capabilities.deviceInfo.supports(GET_PROPERTIES) &&
                capabilities.extendedInfo.supportsProperty(SAVE_DESTINATION)

    private val destinationWriteSupported =
        destinationReadSupported && capabilities.deviceInfo.supports(SET_DESTINATION)

    /**
     * Force Camera Only once per Wi-Fi connection when supported, retaining the original value for
     * teardown. Cameras without readable destination support keep the legacy unmanaged path.
     */
    suspend fun initializeDestination() = leaseMutex.withLock {
        if (!manageDestination || !destinationReadSupported || destinationState.initialized) {
            return@withLock
        }
        val initial = readState(DESTINATION_TIMEOUT_MS, requireShootingInfo = false)
            ?: destinationFailure(
                WifiRemoteFailure.ProtocolError,
                "initial destination read failed"
            )
        val original = initial.destinationSnapshot
        destinationState.original = original
        if (original.value == CAMERA_ONLY) {
            destinationInitialized(original)
            return@withLock
        }
        if (!destinationWriteSupported) {
            destinationFailure(
                WifiRemoteFailure.CameraRefused,
                "camera does not advertise Still Image Save Destination writes",
            )
        }
        if (original.valueBytes !in 1..8 ||
            (original.options.isNotEmpty() && CAMERA_ONLY !in original.options)
        ) {
            destinationFailure(
                WifiRemoteFailure.CameraRefused,
                "camera does not offer a writable Camera Only destination " +
                        "width=${original.valueBytes} options=${original.options.size}",
            )
        }

        val writeResult = try {
            writeDestination(CAMERA_ONLY, original)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { rollbackDestination(original) }
            throw cancelled
        } catch (failure: Exception) {
            withContext(NonCancellable) { rollbackDestination(original) }
            destinationFailure(
                WifiRemoteFailure.ProtocolError,
                "destination write failed: $failure"
            )
        }
        // Temporary compatibility policy: the A6700 can acknowledge the write while an immediate
        // property read still returns the old value. Trust the operation response for now.
        if (!accepted(writeResult)) {
            withContext(NonCancellable) { rollbackDestination(original) }
            destinationFailure(
                if (writeResult is PtpIpTransactionResult.Response &&
                    writeResult.response.code != 0x2001
                ) WifiRemoteFailure.CameraRefused else WifiRemoteFailure.ProtocolError,
                "Camera Only write failed write=${writeResult.diagnosticSummary()}",
            )
        }
        destinationInitialized(original)
    }

    /** Whether teardown may need a shooting session to check/restore the original destination. */
    internal val destinationRestoreNeeded: Boolean
        get() = manageDestination && destinationState.initialized && !destinationState.userChanged &&
                destinationState.original?.let { it.value != CAMERA_ONLY } == true

    /** Best-effort restoration on orderly teardown; a newer observed camera choice always wins. */
    suspend fun restoreDestination() {
        if (!manageDestination || !destinationReadSupported) return
        withContext(NonCancellable) {
            leaseMutex.withLock {
                val original = destinationState.original
                if (!destinationState.initialized || original == null) return@withLock
                if (destinationState.userChanged) {
                    log.d { "Wi-Fi destination restore skipped; camera setting changed during session" }
                    return@withLock
                }
                val current = readState(DESTINATION_TIMEOUT_MS, requireShootingInfo = false)
                if (current == null) {
                    log.w { "Wi-Fi destination restore skipped; current value could not be read" }
                    return@withLock
                }
                if (current.destination != CAMERA_ONLY) {
                    destinationState.userChanged = true
                    log.d {
                        "Wi-Fi destination restore skipped; camera now uses " +
                                "0x${current.destination.toString(16)}"
                    }
                    return@withLock
                }
                if (original.value == CAMERA_ONLY) {
                    destinationState.initialized = false
                    return@withLock
                }
                if (original.valueBytes !in 1..8 ||
                    (original.options.isNotEmpty() && original.value !in original.options)
                ) {
                    destinationState.initialized = false
                    log.w { "Wi-Fi destination restore skipped; original value is not writable" }
                    return@withLock
                }
                val write = writeDestination(original.value, original, mandatory = true)
                destinationState.initialized = false
                if (accepted(write)) {
                    destination = original.value
                    policy = if (capabilitiesSupported) policyFor(original.value)
                    else SonyPostViewLeaseMode.Unsupported
                    log.d { "Wi-Fi destination restore accepted for 0x${original.value.toString(16)}" }
                } else {
                    log.w {
                        "Wi-Fi destination restore unconfirmed write=${write.diagnosticSummary()}"
                    }
                }
            }
        }
    }

    private fun destinationInitialized(original: SonyCaptureDestination) {
        destinationState.initialized = true
        destinationState.userChanged = false
        destination = CAMERA_ONLY
        policy = if (capabilitiesSupported) SonyPostViewLeaseMode.CameraOnly
        else SonyPostViewLeaseMode.Unsupported
        log.d {
            "Wi-Fi destination initialized original=0x${original.value.toString(16)} " +
                    "requested=0x${CAMERA_ONLY.toString(16)} width=${original.valueBytes}"
        }
    }

    private suspend fun rollbackDestination(original: SonyCaptureDestination) {
        try {
            val current = readState(DESTINATION_TIMEOUT_MS, requireShootingInfo = false)
            when (current?.destination) {
                original.value -> return
                CAMERA_ONLY -> Unit // Only the app-forced value is safe to roll back.
                else -> {
                    log.w {
                        "Wi-Fi destination rollback skipped; current value is unknown or changed: " +
                                current?.destination?.toString(16)
                    }
                    return
                }
            }
            val write = writeDestination(original.value, original, mandatory = true)
            if (!accepted(write)) {
                log.w { "Wi-Fi destination rollback unconfirmed write=${write.diagnosticSummary()}" }
            } else {
                log.d { "Wi-Fi destination rollback accepted for 0x${original.value.toString(16)}" }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            log.w { "Wi-Fi destination rollback failed: $failure" }
        }
    }

    private fun destinationFailure(failure: WifiRemoteFailure, detail: String): Nothing {
        log.w { "Wi-Fi destination initialization rejected: $detail" }
        throw WifiRemoteConnectException(failure)
    }

    // Managed leases refresh for policy selection, not to verify or roll back an accepted write.
    // Missing destination read support disables management rather than rejecting the session.
    suspend fun acquire(refreshDestination: Boolean = manageDestination): SonyPostViewLease =
        leaseMutex.withLock {
            if (manageDestination && destinationReadSupported && refreshDestination && !closed) {
                val state = readState(requireShootingInfo = capabilitiesSupported)
                    ?: return@withLock failed(SonyPostViewDrainFailure.PropertyRead)
                observeDestinationLocked(state.destination)
                log.d {
                    "Wi-Fi postview destination refresh=0x${state.destination.toString(16)} " +
                            "raw=0x${state.raw.toString(16)} count=${state.count} ready=${state.ready}"
                }
            }
            acquireLocked()
        }

    /** Called with [leaseMutex] held. */
    private fun observeDestinationLocked(value: Long) {
        destination = value
        policy = if (capabilitiesSupported) policyFor(value) else SonyPostViewLeaseMode.Unsupported
        if (manageDestination && destinationState.initialized && value != CAMERA_ONLY) {
            destinationState.userChanged = true
        }
    }

    private fun policyFor(value: Long) = when (value) {
        HOST_ONLY, HOST_AND_CAMERA -> SonyPostViewLeaseMode.Drain
        CAMERA_ONLY -> SonyPostViewLeaseMode.CameraOnly
        else -> SonyPostViewLeaseMode.Failed
    }

    /** Called with [leaseMutex] held, including across property/control suspension. */
    private suspend fun acquireLocked(): SonyPostViewLease {
        if (closed) return failed(SonyPostViewDrainFailure.Closed)
        if (policy == null) {
            if (!capabilitiesSupported) {
                policy = SonyPostViewLeaseMode.Unsupported
            } else {
                val state = readState()
                    ?: return failed(SonyPostViewDrainFailure.PropertyRead)
                observeDestinationLocked(state.destination)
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

    /** A stale Camera Only preview must not disable a newer Drain lease. */
    internal suspend fun disableLegacyFallback(context: String) = leaseMutex.withLock {
        if (!closed && holders == 0) {
            // Keep the check and command atomic with capture lease acquisition.
            withContext(NonCancellable) { disable(context) }
        } else if (!closed) {
            log.d { "Wi-Fi postview legacy disable $context skipped; drain lease active" }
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
        firstObjectTimeoutMs: Long? = null,
    ): SonyPostViewDrainResult {
        val firstObjectTimeout = firstObjectTimeoutMs ?: limits.firstObjectTimeoutMs
        require(firstObjectTimeout > 0)
        val overallTimeout = limits.overallTimeoutMs +
                (firstObjectTimeout - limits.firstObjectTimeoutMs).coerceAtLeast(0)
        val unavailable = leaseMutex.withLock {
            when {
                closed -> SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.Closed)
                !lease.draining || (!manageDestination && lease.destination != destination) ->
                    SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.Unsupported)

                else -> null
            }
        }
        if (unavailable != null) return unavailable
        return try {
            withTimeout(overallTimeout.milliseconds) {
                drainLoop(waitForFirstObject, lease.destination!!, firstObjectTimeout)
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
        firstObjectTimeoutMs: Long,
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
                started.elapsedNow() >= firstObjectTimeoutMs.milliseconds
            ) {
                log.d { "Wi-Fi postview no object after ${firstObjectTimeoutMs}ms" }
                return SonyPostViewDrainResult.NoObject
            }

            val state = readState()
                ?: return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.PropertyRead)
            if (state.destination != expectedDestination) {
                if (manageDestination) {
                    leaseMutex.withLock {
                        observeDestinationLocked(state.destination)
                        // Any observed change, including back to Camera Only, suppresses restore.
                        destinationState.userChanged = true
                    }
                }
                log.w {
                    "Wi-Fi postview destination changed " +
                            "expected=0x${expectedDestination.toString(16)} " +
                            "actual=0x${state.destination.toString(16)} raw=0x${
                                state.raw.toString(
                                    16
                                )
                            }"
                }
                // Host-only and host+camera both need the same discard drain. Camera Only means
                // the user changed the policy underneath this lease, so its result is uncertain.
                if (!manageDestination || state.destination == CAMERA_ONLY) {
                    return SonyPostViewDrainResult.Failed(SonyPostViewDrainFailure.DestinationChanged)
                }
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
                val timeoutMs = if (waitForFirstObject && objects == 0) {
                    maxOf(limits.stallTimeoutMs, firstObjectTimeoutMs)
                } else {
                    limits.stallTimeoutMs
                }
                if (lastProgress.elapsedNow() >= timeoutMs.milliseconds) {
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

    private suspend fun readState(
        timeoutMs: Long = limits.commandTimeoutMs,
        requireShootingInfo: Boolean = true,
    ): SonyPostViewState? {
        val params =
            if ((capabilities.vendorCodeVersion ?: 0) >= 310) listOf(0L, 1L) else listOf(0L)
        val result = dataIn(GET_PROPERTIES, params, PROPERTY_BYTES, timeoutMs)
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
        val destinationProperty = properties[SAVE_DESTINATION]?.takeIf { it.enabled }
        val saveDestination = destinationProperty?.value
        if ((requireShootingInfo && raw !in 0L..0xffffL) ||
            saveDestination !in 0L..0xffffL
        ) {
            log.w { "Wi-Fi postview invalid properties raw=$raw destination=$saveDestination" }
            return null
        }
        if (saveDestination !in setOf(HOST_ONLY, CAMERA_ONLY, HOST_AND_CAMERA)) {
            log.w { "Wi-Fi postview unknown destination=$saveDestination raw=$raw" }
            return null
        }
        return SonyPostViewState(
            raw ?: 0L,
            saveDestination!!,
            SonyCaptureDestination(
                saveDestination,
                destinationProperty.valueBytes,
                destinationProperty.options,
            ),
        )
    }

    private suspend fun writeDestination(
        value: Long,
        original: SonyCaptureDestination,
        mandatory: Boolean = false,
    ): PtpIpTransactionResult {
        val payload = ByteArray(original.valueBytes) { (value ushr (8 * it)).toByte() }
        val result = commands.executeDataOut(
            SET_DESTINATION,
            listOf(SAVE_DESTINATION.toLong()),
            payload,
            operationTimeoutMs = DESTINATION_TIMEOUT_MS,
            mandatory = mandatory,
        )
        log.d {
            "Wi-Fi destination write=0x${value.toString(16)} width=${original.valueBytes} " +
                    "mandatory=$mandatory ${result.diagnosticSummary()}"
        }
        return result
    }

    /** The queue deadline includes waiting; a timed-out waiter is never retried automatically. */
    private suspend fun dataIn(
        code: Int,
        params: List<Long>,
        maxDataBytes: Int,
        timeoutMs: Long = limits.commandTimeoutMs,
    ) = commands.executeDataIn(
        code,
        params,
        operationTimeoutMs = timeoutMs,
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

    private data class SonyPostViewState(
        val rawValue: Long,
        val destination: Long,
        val destinationSnapshot: SonyCaptureDestination,
    ) {
        val raw: Long get() = rawValue
        val count: Long get() = rawValue and 0x7fff
        val ready: Boolean get() = count > 0 && rawValue and 0x8000 != 0L
    }

    private data class ObjectIdentity(val filename: String, val size: Long, val raw: Long)

    private companion object {
        const val GET_OBJECT_INFO = 0x1008
        const val GET_PARTIAL_OBJECT = 0x101b
        const val GET_PROPERTIES = 0x9209
        const val SET_DESTINATION = 0x9205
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
        const val DESTINATION_TIMEOUT_MS = 3_000L
    }
}
