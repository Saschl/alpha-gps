package com.sasch.cameragps.sharednew.remote.wifi

import com.diamondedge.logging.logging
import com.sasch.cameragps.sharednew.bluetooth.SonyBluetoothConstants
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperation
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

internal class BleSessionEnded : CancellationException("BLE session ended")

/** Every BLE operation is delegated to the existing per-device GATT queue. */
internal interface WifiBootstrapBlePort {
    fun isConnected(identifier: String): Boolean
    fun hasCharacteristic(identifier: String, characteristicUuid: String): Boolean
    suspend fun execute(identifier: String, operation: BleOperation): BleOperationResult
}

/** Held only while joining; diagnostic strings must never expose credentials. */
class CameraWifiCredentials(val ssid: String, val password: String, val bssid: String?) {
    override fun toString(): String = "CameraWifiCredentials(redacted)"
}

/**
 * APK-observed CC08 → CC06 → CC07 → optional CC0C bootstrap. Wait for CC09
 * notifications first and read the status if the camera stays silent.
 */
internal class SonyWifiBootstrap(
    private val ble: WifiBootstrapBlePort,
    private val overallTimeoutMs: Long = 45_000,
    private val credentialPollMs: Long = 500,
) {
    private val log = logging()

    suspend fun prepare(
        identifier: String,
        statusUpdates: ReceiveChannel<ByteArray>? = null,
    ): CameraWifiCredentials? {
        var startAccepted = false
        var stage = "activation"
        val credentials = try {
            withTimeoutOrNull(overallTimeoutMs.milliseconds) {
                if (!ble.isConnected(identifier)) return@withTimeoutOrNull null
                if (!ble.hasCharacteristic(identifier, SonyBluetoothConstants.WIFI_ON_UUID) ||
                    !ble.hasCharacteristic(identifier, SonyBluetoothConstants.WIFI_SSID_UUID) ||
                    !ble.hasCharacteristic(identifier, SonyBluetoothConstants.WIFI_PASSWORD_UUID)
                ) return@withTimeoutOrNull null

                val hasStatus =
                    ble.hasCharacteristic(identifier, SonyBluetoothConstants.CAMERA_STATUS_UUID)
                val notifications = if (hasStatus && ble.execute(
                        identifier,
                        BleOperation.Subscribe(SonyBluetoothConstants.CAMERA_STATUS_UUID, true),
                    ) is BleOperationResult.Success
                ) statusUpdates else null

                if (hasStatus) {
                    var status = readWifiStatus(identifier)
                    // Prefer any fresher status that arrived during the initial read.
                    while (true) {
                        status = takePendingStatus(notifications) ?: break
                    }
                    log.d { "Camera Wi-Fi status before startup=$status" }
                    if (status?.first == 3) {
                        stage = "previous shutdown"
                        log.i { "Waiting for previous camera Wi-Fi shutdown before starting" }
                        while (status?.first == 3 && ble.isConnected(identifier)) {
                            status = nextWifiStatus(identifier, notifications)
                        }
                    }
                }
                if (!ble.isConnected(identifier)) return@withTimeoutOrNull null
                stage = "activation"
                if (!startWifi(identifier)) return@withTimeoutOrNull null
                startAccepted = true
                stage = "camera status"
                log.d { "Camera accepted Wi-Fi start command; waiting for connection details" }

                if (hasStatus) {
                    var shutdownObserved = false
                    var startRetried = false
                    while (ble.isConnected(identifier)) {
                        val status = nextWifiStatus(identifier, notifications) ?: break
                        if (status.first == 2) break
                        if (status.first == 0 && status.second in 2..5) {
                            startAccepted = false
                            log.w { "Camera reported Wi-Fi startup error=${status.second}" }
                            return@withTimeoutOrNull null
                        }
                        if (status.first == 3) shutdownObserved = true
                        // Shutdown can begin after the preflight read and consume the first start.
                        if (status.first == 0 && shutdownObserved && !startRetried) {
                            log.i { "Camera Wi-Fi shutdown finished after start; retrying startup once" }
                            startRetried = true
                            startAccepted = startWifi(identifier)
                            if (!startAccepted) return@withTimeoutOrNull null
                        }
                    }
                }

                stage = "SSID"
                var ssid: String? = null
                while (ssid == null && ble.isConnected(identifier)) {
                    ssid = (ble.execute(
                        identifier,
                        BleOperation.Read(SonyBluetoothConstants.WIFI_SSID_UUID)
                    )
                            as? BleOperationResult.Success)?.value?.let(::parsePrefixedAscii)
                    if (ssid == null) delay(credentialPollMs)
                }
                if (ssid == null) return@withTimeoutOrNull null

                stage = "password"
                var password: String? = null
                while (password == null && ble.isConnected(identifier)) {
                    password = (ble.execute(
                        identifier,
                        BleOperation.Read(SonyBluetoothConstants.WIFI_PASSWORD_UUID)
                    )
                            as? BleOperationResult.Success)?.value?.let(::parsePrefixedAscii)
                    if (password == null) delay(credentialPollMs)
                }
                if (password == null || ssid.length !in 1..32 || password.length !in 8..63) return@withTimeoutOrNull null
                stage = "BSSID"
                val bssid =
                    if (ble.hasCharacteristic(identifier, SonyBluetoothConstants.WIFI_BSSID_UUID)) {
                        (ble.execute(
                            identifier,
                            BleOperation.Read(SonyBluetoothConstants.WIFI_BSSID_UUID)
                        )
                                as? BleOperationResult.Success)?.value?.let(::parseAscii)
                    } else null
                CameraWifiCredentials(ssid, password, bssid)
            }
        } catch (_: BleSessionEnded) {
            // Report the stage of this attempt while letting caller cancellation propagate.
            null
        } catch (_: ClosedReceiveChannelException) {
            null
        }
        if (credentials == null) {
            log.w { "Camera Wi-Fi setup failed during $stage; startAccepted=$startAccepted" }
            if (startAccepted) throw WifiRemoteConnectException(WifiRemoteFailure.CameraCredentialsUnavailable)
        } else {
            log.d { "Camera Wi-Fi connection details read successfully" }
        }
        return credentials
    }

    private suspend fun nextWifiStatus(
        identifier: String,
        notifications: ReceiveChannel<ByteArray>?,
    ): Pair<Int, Int>? {
        if (notifications == null) {
            delay(credentialPollMs.milliseconds)
        } else {
            val notified = withTimeoutOrNull(credentialPollMs.milliseconds) {
                var status = parseWifiStatus(notifications.receive())
                while (status == null) status = parseWifiStatus(notifications.receive())
                status
            }
            if (notified != null) return notified
        }
        if (!ble.isConnected(identifier)) return null
        val polled = readWifiStatus(identifier)
        // A notification can arrive while the fallback read is in flight.
        return takePendingStatus(notifications) ?: polled
    }

    private fun takePendingStatus(notifications: ReceiveChannel<ByteArray>?): Pair<Int, Int>? {
        if (notifications == null) return null
        while (true) {
            val pending = notifications.tryReceive()
            if (pending.isClosed) {
                throw pending.exceptionOrNull()
                    ?: ClosedReceiveChannelException("Wi-Fi bootstrap BLE session closed")
            }
            val bytes = pending.getOrNull() ?: return null
            parseWifiStatus(bytes)?.let { return it }
        }
    }

    private suspend fun readWifiStatus(identifier: String): Pair<Int, Int>? =
        (ble.execute(identifier, BleOperation.Read(SonyBluetoothConstants.CAMERA_STATUS_UUID))
                as? BleOperationResult.Success)?.value?.let(::parseWifiStatus)

    private suspend fun startWifi(identifier: String): Boolean =
        ble.execute(
            identifier,
            BleOperation.Write(SonyBluetoothConstants.WIFI_ON_UUID, SonyBluetoothConstants.WIFI_ON_COMMAND)
        ) is BleOperationResult.Success

    private fun parsePrefixedAscii(value: ByteArray): String? =
        if (value.size > 3) parseAscii(value.copyOfRange(3, value.size)) else null

    private fun parseAscii(value: ByteArray): String? {
        if (value.isEmpty() || value.any { it.toInt() !in 32..126 }) return null
        return value.map { it.toInt().toChar() }.joinToString("")
    }

    /** CC09 type 1: Wi-Fi state (0 off, 1 starting, 2 on, 3 stopping), error. */
    private fun parseWifiStatus(value: ByteArray): Pair<Int, Int>? {
        var offset = 0
        while (offset < value.size) {
            val length = value[offset].toInt() and 0xff
            if (length < 2 || offset + length + 1 > value.size) return null
            val type = ((value[offset + 1].toInt() and 0xff) shl 8) or (value[offset + 2].toInt() and 0xff)
            if (type == 1 && length >= 4) {
                val state = value[offset + 3].toInt() and 0xff
                return if (state in 0..3) state to (value[offset + 4].toInt() and 0xff) else null
            }
            offset += length + 1
        }
        return null
    }
}
