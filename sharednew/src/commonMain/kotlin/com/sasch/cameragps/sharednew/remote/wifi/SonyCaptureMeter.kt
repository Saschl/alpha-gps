package com.sasch.cameragps.sharednew.remote.wifi

import com.diamondedge.logging.logging
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal data class SonyCaptureReading(
    val focusMode: Long? = null,
    val indication: Long? = null,
    val speed: Long? = null,
) {
    // Creators' App uses the low byte of FocusIndication. A low-contrast indication
    // is only a hint, since release priority can still produce an exposure.
    val focusUnconfirmed
        get() = (focusMode == 2L && (indication == 1L || indication == 3L)) ||
                (focusMode == 0x8004L && indication == 7L)

    fun confirmationMs(fallback: Long): Long {
        val raw = speed ?: return fallback
        val numerator = raw ushr 16
        val denominator = raw and 0xffff
        // Sony represents a fraction as 1/N and longer speeds as tenths of a second.
        if (denominator == 0L || numerator !in 1L..300L ||
            (numerator != 1L && denominator != 10L)
        ) return fallback
        val exposureMs = (numerator * 1_000 + denominator - 1) / denominator
        // Long Exposure NR (1s and longer) can add an equal dark-frame exposure.
        val noiseReductionMs = if (exposureMs >= 1_000L) exposureMs else 0L
        return 5_000L + exposureMs + noiseReductionMs
    }
}

/** Observe the current half press only. Never change autofocus or drive settings. */
internal class SonyCaptureMeter(
    private val commands: PtpIpCommandQueue,
    private val capabilities: SonyPtpInitializationResult.Ready,
    private val events: PtpIpEventMonitor?,
) {
    private val log = logging("SonyCaptureMeter")

    private companion object {
        const val GET_PROPERTIES = 0x9209
        const val FOCUS_MODE = 0x500a
        const val FOCUS_INDICATION = 0xd213
        const val SHUTTER_SPEED = 0xd20d
        val selected = setOf(FOCUS_MODE, FOCUS_INDICATION, SHUTTER_SPEED)
    }

    suspend fun measure(holdMs: Long, onFocusing: (Boolean) -> Unit): SonyCaptureReading =
        coroutineScope {
            if (!capabilities.deviceInfo.supports(GET_PROPERTIES) ||
                !selected.any { capabilities.extendedInfo.supportsProperty(it) }
            ) {
                delay(holdMs)
                return@coroutineScope SonyCaptureReading()
            }
            val start = TimeSource.Monotonic.markNow()
            val changes = Channel<Unit>(Channel.CONFLATED)
            val watcher = events?.let { monitor ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    monitor.events.collect {
                        if (it is PtpIpEventSignal.Received && it.event.code == 0xc203) changes.trySend(
                            Unit
                        )
                    }
                }
            }
            var reading = SonyCaptureReading()
            try {
                withTimeoutOrNull(2_000L.milliseconds) {
                    reading = read() ?: return@withTimeoutOrNull
                    // Only AF-S has a stable lock. AF-C may track continuously.
                    if (reading.focusMode == 2L && reading.indication == 1L) {
                        onFocusing(true)
                        while (reading.indication == 1L && reading.focusMode == 2L) {
                            // Coalesce change bursts and poll if the camera skips notifications.
                            delay(100)
                            withTimeoutOrNull(150L) { changes.receive() }
                            reading = read() ?: break
                        }
                    }
                }
            } finally {
                watcher?.cancel()
                onFocusing(false)
            }
            if (reading.focusMode != 2L || reading.indication != 2L) {
                delay((holdMs - start.elapsedNow().inWholeMilliseconds).coerceAtLeast(0))
            }
            reading
        }

    private suspend fun read(): SonyCaptureReading? {
        val params =
            if ((capabilities.vendorCodeVersion ?: 0) >= 310) listOf(0L, 1L) else listOf(0L)
        val result = commands.executeDataIn(GET_PROPERTIES, params, operationTimeoutMs = 1_000)
        if (result !is PtpIpTransactionResult.Response || result.response.code != 0x2001) {
            log.d { "Wi-Fi capture meter read failed: ${result.diagnosticSummary()}" }
            return null
        }
        val data = result.data ?: return null
        val properties = try {
            SonyCameraProperties.parse(data, capabilities.extendedInfo.controlCodes, selected)
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: IllegalStateException) {
            return null
        }

        fun value(key: Int) = properties[key]?.takeIf { it.enabled }?.value
        val reading = SonyCaptureReading(
            value(FOCUS_MODE),
            value(FOCUS_INDICATION)?.and(255),
            value(SHUTTER_SPEED)
        )
        log.d {
            "Wi-Fi capture meter focusMode=${reading.focusMode} " +
                    "indication=${reading.indication} shutterSpeed=${reading.speed}"
        }
        return reading
    }
}
