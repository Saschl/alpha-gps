package com.sasch.cameragps.sharednew.remote.wifi

import com.diamondedge.logging.logging
import com.sasch.cameragps.sharednew.remote.BulbExposure
import com.sasch.cameragps.sharednew.remote.BulbPhase
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal object SonyPtpControlCode {
    const val HALF_PRESS = 0xd2c1
    const val FULL_PRESS = 0xd2c2
    const val LIVE_VIEW_ENABLE = 0xd313
}

internal sealed interface SonyPtpCaptureResult {
    /** The command was accepted; a capture event is still needed to confirm a photo. */
    data object Submitted : SonyPtpCaptureResult
    data object CaptureEventObserved : SonyPtpCaptureResult
    data object Busy : SonyPtpCaptureResult
    data object StoppedBeforeExposure : SonyPtpCaptureResult
    data object Unsupported : SonyPtpCaptureResult
    data class Rejected(val responseCode: Int) : SonyPtpCaptureResult
    data object FocusUnconfirmed : SonyPtpCaptureResult
    /** A timeout or lost response may have happened after the camera acted. Never retry automatically. */
    data object Uncertain : SonyPtpCaptureResult
}

/** Full press is issued once, followed by releases even after cancellation or a lost response. */
internal class SonyPtpShutter(
    private val commands: PtpIpCommandQueue,
    private val capabilities: SonyPtpInitializationResult.Ready,
    private val events: PtpIpEventMonitor? = null,
    private val halfPressHoldMs: Long = 500,
    /** Two 30-second exposures (Long Exposure NR) plus five seconds for confirmation. */
    private val confirmationTimeoutMs: Long = 65_000,
) {
    init {
        require(halfPressHoldMs in 0..2_000)
        require(confirmationTimeoutMs > 0)
    }

    private val log = logging("SonyPtpShutter")
    private var captureInProgress = false // Called from the owning Main.immediate scope.

    private suspend fun control(
        code: Int,
        down: Boolean,
        mandatory: Boolean = false
    ): PtpIpTransactionResult {
        val params = if ((capabilities.vendorCodeVersion ?: 0) >= 310) listOf(code.toLong(), 1L)
        else listOf(code.toLong())
        val result = commands.executeDataOut(
            SonyPtpOperation.SDIO_CONTROL_DEVICE, params,
            byteArrayOf(if (down) 2 else 1, 0), operationTimeoutMs = if (down) 15_000 else 3_000,
            mandatory = mandatory
        )
        log.d {
            "Wi-Fi shutter control=0x${code.toString(16)} down=$down " +
                    "mandatory=$mandatory ${result.diagnosticSummary()}"
        }
        return result
    }

    suspend fun captureStill(
        bulb: BulbExposure? = null,
        cameraDelaySeconds: Int = 0,
        /** Runs after releases with the confirmation budget in ms; false finishes as Uncertain. */
        afterExposure: (suspend (Long) -> Boolean)? = null,
        onConfirmed: () -> Unit = {},
        onFocusing: (Boolean) -> Unit = {},
    ): SonyPtpCaptureResult {
        if (!capabilities.deviceInfo.supports(SonyPtpOperation.SDIO_CONTROL_DEVICE) ||
            !capabilities.extendedInfo.supportsControl(SonyPtpControlCode.HALF_PRESS) ||
            !capabilities.extendedInfo.supportsControl(SonyPtpControlCode.FULL_PRESS)) {
            log.d { "Wi-Fi shutter result=Unsupported" }
            return SonyPtpCaptureResult.Unsupported
        }
        if (captureInProgress) {
            log.d { "Wi-Fi shutter result=Busy" }
            return SonyPtpCaptureResult.Busy
        }
        captureInProgress = true
        val result = try {
            pressAndRelease(
                bulb, cameraDelaySeconds.coerceAtLeast(0), afterExposure, onConfirmed, onFocusing
            )
        } finally {
            captureInProgress = false
        }
        log.d { "Wi-Fi shutter result=$result" }
        return result
    }

    private suspend fun pressAndRelease(
        bulb: BulbExposure?,
        cameraDelaySeconds: Int,
        afterExposure: (suspend (Long) -> Boolean)?,
        onConfirmed: () -> Unit,
        onFocusing: (Boolean) -> Unit,
    ): SonyPtpCaptureResult = coroutineScope {
        var halfMayBePressed = false
        var fullMayBePressed = false
        var releaseFailed = false
        var submitted = false
        var reading = SonyCaptureReading()
        var captureEvent: Deferred<Boolean>? = null
        val attempt = try {
            run attempt@{
                halfMayBePressed = true
                val half = control(SonyPtpControlCode.HALF_PRESS, down = true)
                val halfOutcome = outcome(half)
                if (halfOutcome != SonyPtpCaptureResult.Submitted) return@attempt halfOutcome

                if (bulb != null) delay(halfPressHoldMs)
                else reading = SonyCaptureMeter(commands, capabilities, events).measure(
                    halfPressHoldMs,
                    onFocusing
                )
                if (bulb?.stopRequested == true) return@attempt SonyPtpCaptureResult.StoppedBeforeExposure
                captureEvent = events?.let { monitor ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        // The camera confirms only after its own self timer has run down.
                        if (bulb == null)
                            monitor.awaitCapture(reading.confirmationMs(confirmationTimeoutMs) + cameraDelaySeconds * 1_000L)
                        else monitor.awaitCapture(
                            (bulb.seconds * 2L + 30 + cameraDelaySeconds) * 1_000L
                        )
                    }
                }
                fullMayBePressed = true
                val full = control(SonyPtpControlCode.FULL_PRESS, down = true)
                val fullOutcome = outcome(full)
                if (fullOutcome != SonyPtpCaptureResult.Submitted) return@attempt fullOutcome
                submitted = true
                bulb?.hold(cameraDelaySeconds.seconds)
                SonyPtpCaptureResult.Submitted
            }
        } finally {
            withContext(NonCancellable) {
                if (fullMayBePressed) {
                    val release = try {
                        control(SonyPtpControlCode.FULL_PRESS, down = false, mandatory = true)
                    } catch (_: Exception) {
                        null
                    }
                    if (release !is PtpIpTransactionResult.Response || release.response.code != 0x2001) {
                        releaseFailed = true
                    }
                }
                if (halfMayBePressed) {
                    val release = try {
                        control(SonyPtpControlCode.HALF_PRESS, down = false, mandatory = true)
                    } catch (_: Exception) {
                        null
                    }
                    if (release !is PtpIpTransactionResult.Response || release.response.code != 0x2001) {
                        releaseFailed = true
                    }
                }
            }
            if (!submitted || releaseFailed) captureEvent?.cancel()
        }
        if (!releaseFailed && attempt == SonyPtpCaptureResult.Submitted) {
            bulb?.phase(BulbPhase.Processing)
        }
        val confirmationBudget = if (bulb == null) {
            (reading.confirmationMs(confirmationTimeoutMs) + cameraDelaySeconds * 1_000L).milliseconds
        } else {
            val remainingCameraDelay =
                (cameraDelaySeconds.seconds - bulb.initialDelayElapsed).coerceAtLeast(0.milliseconds)
            bulb.elapsed + 30.seconds + remainingCameraDelay
        }
        val drain = if (fullMayBePressed &&
            attempt !is SonyPtpCaptureResult.Rejected && afterExposure != null
        ) async { afterExposure(confirmationBudget.inWholeMilliseconds) } else null
        if (releaseFailed) {
            drain?.await()
            SonyPtpCaptureResult.Uncertain
        } else if (attempt != SonyPtpCaptureResult.Submitted) {
            drain?.await()
            attempt
        } else try {
            var confirmed: Boolean? = null
            var drainAccepted: Boolean? = null

            suspend fun awaitConfirmation(): Boolean? =
                if (bulb == null) captureEvent?.await() else
                    withTimeoutOrNull(confirmationBudget) { captureEvent?.await() }

            if (drain == null) {
                confirmed = awaitConfirmation()
                if (confirmed == true) onConfirmed()
            } else {
                select<Unit> {
                    captureEvent?.onAwait {
                        confirmed = it
                        if (it) onConfirmed()
                    }
                    drain.onAwait { drainAccepted = it }
                }
                if (drainAccepted == false) {
                    // A failed drain must not leave the event child delaying the uncertain result.
                    captureEvent?.cancel()
                } else {
                    if (confirmed == null) {
                        confirmed = awaitConfirmation()
                        if (confirmed == true) onConfirmed()
                    }
                    drainAccepted = drain.await()
                }
            }
            when {
                drainAccepted == false -> SonyPtpCaptureResult.Uncertain
                confirmed == true -> SonyPtpCaptureResult.CaptureEventObserved
                captureEvent == null -> SonyPtpCaptureResult.Submitted
                reading.focusUnconfirmed && events?.isClosed?.value == false -> SonyPtpCaptureResult.FocusUnconfirmed
                else -> SonyPtpCaptureResult.Uncertain
            }
        } finally {
            captureEvent?.cancel()
        }
    }

    private fun outcome(result: PtpIpTransactionResult): SonyPtpCaptureResult = when (result) {
        is PtpIpTransactionResult.Response -> if (result.response.code == 0x2001)
            SonyPtpCaptureResult.Submitted else SonyPtpCaptureResult.Rejected(result.response.code)
        PtpIpTransactionResult.Uncertain, is PtpIpTransactionResult.Failure,
        PtpIpTransactionResult.Closed -> SonyPtpCaptureResult.Uncertain
    }
}
