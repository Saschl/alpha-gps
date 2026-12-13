package com.sasch.cameragps.sharednew.remote.wifi

import com.diamondedge.logging.logging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Sony cameras select their built-in self timer as a value of the standard drive-mode property.
 * PlayMemories Mobile and Creators' App write it with `SDIO_SetExtDevicePropValue`: the property
 * code is the only operand and the data-out payload is just the value, little-endian, in the width
 * the camera's own property dataset reports for it.
 */
internal object SonyDriveMode {
    const val PROPERTY = 0x5013
    const val GET_ALL = 0x9209
    const val SET = 0x9205
    const val SINGLE = 1L

    /** The camera numbers its timer values by category, so 5s and 10s come before 2s. */
    val secondsByValue = mapOf(0x38003L to 5, 0x38004L to 10, 0x38005L to 2)
    val valueBySecond = secondsByValue.entries.associate { (value, seconds) -> seconds to value }
}

/**
 * Reads and selects the camera's own shooting delay. Everything else, including delays the camera
 * does not offer, is counted down by the app.
 */
internal class SonySelfTimer(
    private val commands: PtpIpCommandQueue,
    private val capabilities: SonyPtpInitializationResult.Ready,
) {
    private val log = logging("SonySelfTimer")

    // Filled by [read]; a write needs the value width and the camera's own list of delays.
    private var valueBytes = 0
    private var offered = emptySet<Long>()
    private var delaySeconds = 0

    /** Seconds the camera currently runs by itself, 0 when it shoots immediately. */
    val selectedSeconds: Int get() = delaySeconds

    private val available: Boolean
        get() = capabilities.purpose == SonySessionPurpose.RemoteShooting &&
                capabilities.extendedInfo.supportsProperty(SonyDriveMode.PROPERTY)

    /** The camera's drive mode: which self-timer delays it offers and which one it runs now. */
    suspend fun read(): WifiSelfTimerCapability? {
        if (!available) return null
        return try {
            withTimeoutOrNull(7_000) {
                val flags =
                    if ((capabilities.vendorCodeVersion ?: 0) >= 310) listOf(1L) else emptyList()
                val response = commands.executeDataIn(
                    SonyDriveMode.GET_ALL, listOf(0L) + flags, operationTimeoutMs = 3_000
                )
                if (response !is PtpIpTransactionResult.Response || response.response.code != 0x2001 ||
                    response.data == null
                ) {
                    log.w { "Wi-Fi drive mode read rejected: ${response.diagnosticSummary()}" }
                    return@withTimeoutOrNull null
                }
                val driveMode = SonyCameraProperties.parse(
                    response.data, capabilities.extendedInfo.controlCodes, setOf(SonyDriveMode.PROPERTY)
                )[SonyDriveMode.PROPERTY] ?: return@withTimeoutOrNull null
                valueBytes = driveMode.valueBytes
                offered = driveMode.options.toSet()
                delaySeconds = SonyDriveMode.secondsByValue[driveMode.value] ?: 0
                WifiSelfTimerCapability(
                    cameraSeconds = offered.mapNotNull { SonyDriveMode.secondsByValue[it] }.sorted(),
                    selectedSeconds = delaySeconds,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Malformed datasets and socket failures only mean no camera-side timer.
            log.w { "Wi-Fi drive mode read failed" }
            null
        }
    }

    /** Applies a camera-side delay; 0 selects single shot and turns the built-in timer off. */
    suspend fun select(seconds: Int): Boolean {
        if (!available) return false
        val value = if (seconds == 0) SonyDriveMode.SINGLE
        else SonyDriveMode.valueBySecond[seconds] ?: return false
        if (seconds != 0 && value !in offered) return false
        if (valueBytes !in 1..8) return false
        return try {
            val payload = ByteArray(valueBytes) { (value ushr (8 * it)).toByte() }
            val response = commands.executeDataOut(
                SonyDriveMode.SET, listOf(SonyDriveMode.PROPERTY.toLong()), payload,
                operationTimeoutMs = 3_000
            )
            val accepted = response is PtpIpTransactionResult.Response && response.response.code == 0x2001
            if (accepted) delaySeconds = seconds
            else log.w { "Wi-Fi drive mode write rejected: ${response.diagnosticSummary()}" }
            accepted
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            log.w { "Wi-Fi drive mode write failed" }
            false
        }
    }
}
