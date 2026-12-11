package com.sasch.cameragps.sharednew.bluetooth.coordinator

import com.diamondedge.logging.logging
import com.sasch.cameragps.sharednew.bluetooth.BleSessionPhase
import com.sasch.cameragps.sharednew.bluetooth.SonyAdvertisement
import com.sasch.cameragps.sharednew.bluetooth.SonyBluetoothConstants
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Shared BLE session coordinator. Drives the handshake state machine:
 *
 *   services discovered → select path → optional lock/enable → config read → time sync → ready
 *
 * Platform-specific BLE I/O is delegated to [BleGattPort].
 * The platform shell (Android service / iOS controller) routes GATT callbacks
 * here and collects emitted [BleSessionEvent]s for side effects.
 *
 * This coordinator also routes remote-status and remote-control callbacks
 * to the [RemoteControlCoordinator].
 */
class BleSessionCoordinator(
    private val port: BleGattPort,
    private val remoteControlCoordinator: RemoteControlCoordinator,
    private val synchronizeTime: (String, onWriteComplete: () -> Unit) -> Unit,
    private val writeLocationSetup: (String, String, ByteArray) -> Unit,
    private val requestLocationConfig: (String) -> Unit,
) {
    private val log = logging()

    private val _events = Channel<BleSessionEvent>(Channel.UNLIMITED)

    /** Collect this to receive session phase changes and handshake completion events. */
    val events: Flow<BleSessionEvent> = _events.receiveAsFlow()

    /** Per-device location data config (populated during config-read step). */
    private val locationConfigs = mutableMapOf<String, LocationDataConfig>()
    private val heldLocationLocks = mutableSetOf<String>()
    private val locationPaths = mutableMapOf<String, Boolean>()

    // ---- Public API: called by platform GATT callbacks ----

    /**
     * Begin the BLE handshake for [identifier].
     *
     * Call this after:
     * - Android: `onServicesDiscovered` with GATT_SUCCESS
     * - iOS: service discovery + pairing complete (`proceedAfterPairing`)
     *
     * The coordinator reads config, enables GPS, syncs time, and marks the device
     * ready for transmission — all through [BleGattPort].
     */
    fun beginHandshake(identifier: String, protocolVersion: Int?) {
        val id = identifier.uppercase()
        locationConfigs.remove(id)
        port.setRemoteFeatureActive(id, false)
        emitPhase(id, BleSessionPhase.DiscoveringServices)

        val hasLocation = port.hasCharacteristic(id, SonyBluetoothConstants.CHARACTERISTIC_UUID)
        val hasLock = port.hasCharacteristic(
            id, SonyBluetoothConstants.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND,
        ) && port.hasCharacteristic(
            id, SonyBluetoothConstants.CHARACTERISTIC_ENABLE_LOCK_GPS_COMMAND,
        )
        val useLock = locationPaths.getOrPut(id) {
            val lock = when (protocolVersion) {
                SonyAdvertisement.LOCATION_WITHOUT_LOCK -> false
                SonyAdvertisement.LOCATION_WITH_LOCK -> true
                else -> hasLock
            }
            val version = protocolVersion?.let { "0x${it.toString(16)}" } ?: "unavailable"
            val source = if (protocolVersion == SonyAdvertisement.LOCATION_WITHOUT_LOCK ||
                protocolVersion == SonyAdvertisement.LOCATION_WITH_LOCK
            ) "advertised version" else "discovered characteristics"
            val path = if (lock) "with lock" else "without lock"
            log.i { "Handshake[$id]: protocol $version, selected location transfer $path from $source" }
            lock
        }
        if (!hasLocation || (useLock && !hasLock)) {
            failLocationSetup(id, "required characteristics missing (DD11=$hasLocation, DD30/DD31=$hasLock)")
            return
        }

        if (port.hasCharacteristic(
                id,
                SonyBluetoothConstants.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA
            )
        ) {
            // Observe status for the UI, including during setup. DD01 is advisory:
            // a startup "disabled" notification must not prevent GPS setup.
            // Older cameras may omit DD01.
            port.subscribeToNotifications(
                id,
                SonyBluetoothConstants.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA
            )
        }

        if (useLock && id !in heldLocationLocks) {
            emitPhase(id, BleSessionPhase.EnablingGps)
            writeLocationSetup(
                id,
                SonyBluetoothConstants.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND,
                SonyBluetoothConstants.GPS_ENABLE_COMMAND,
            )
        } else {
            readLocationConfig(id)
        }
    }

    private fun readLocationConfig(id: String) {
        if (port.hasCharacteristic(id, SonyBluetoothConstants.CHARACTERISTIC_READ_UUID)) {
            log.d { "Handshake[$id]: requesting config read" }
            emitPhase(id, BleSessionPhase.ReadingConfig)
            requestLocationConfig(id)
        } else {
            log.d { "Handshake[$id]: no config characteristic, skipping read" }
            locationConfigs[id] = LocationDataConfig(shouldSendTimeZoneAndDst = false)
            sendTimeSyncOrComplete(id)
        }
    }

    /**
     * Called when a characteristic read completes (config-read result).
     */
    fun onCharacteristicRead(identifier: String, value: ByteArray, success: Boolean) {
        val id = identifier.uppercase()
        if (!success) {
            failLocationSetup(id, "DD21 config read failed")
            return
        }
        val hasTimeZone = RemoteControlCoordinator.hasTimeZoneDstFlag(value)
        log.d { "Handshake[$id]: config read done (timeZoneAndDst=$hasTimeZone)" }
        locationConfigs[id] = LocationDataConfig(shouldSendTimeZoneAndDst = hasTimeZone)
        sendTimeSyncOrComplete(id)
    }

    /**
     * Called when a characteristic write completes. Routes based on characteristic UUID.
     *
     * The platform shell should handle authentication/pairing errors itself and
     * only forward successful (or non-auth-error) writes here.
     */
    fun onCharacteristicWrite(identifier: String, characteristicUuid: String, success: Boolean) {
        val id = identifier.uppercase()
        val uuid = characteristicUuid.lowercase()

        when (uuid) {
            SonyBluetoothConstants.CHARACTERISTIC_UUID.lowercase() -> {
                // Location data write response — nothing to do
            }

            SonyBluetoothConstants.REMOTE_CHARACTERISTIC_UUID.lowercase() -> {
                remoteControlCoordinator.onRemoteControlWriteResponse(id, success)
            }
        }
    }

    /**
     * Called when a characteristic value changes (notification from camera).
     * Returns `true` if the event was handled.
     */
    fun onCharacteristicChanged(
        identifier: String,
        characteristicUuid: String,
        value: ByteArray,
    ): Boolean {
        val id = identifier.uppercase()
        if (characteristicUuid.equals(
                SonyBluetoothConstants.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA,
                ignoreCase = true,
            ) && port.isConnected(id)
        ) {
            when {
                value.contentEquals(SonyBluetoothConstants.LOCATION_TRANSFER_DISABLED) -> {
                    log.d { "Camera $id reports location linking disabled (advisory)" }
                    port.setLocationDisabledByCamera(id, true)
                }

                value.contentEquals(SonyBluetoothConstants.LOCATION_TRANSFER_AVAILABLE) -> {
                    log.d { "Camera $id reports location transfer available" }
                    port.setLocationDisabledByCamera(id, false)
                }

                else -> return false
            }
            return true
        }
        if (characteristicUuid.equals(
                SonyBluetoothConstants.REMOTE_STATUS_UUID,
                ignoreCase = true
            )
        ) {
            val shouldSendShutterUp = remoteControlCoordinator.onRemoteStatusChanged(id, value)
            if (shouldSendShutterUp) {
                remoteControlCoordinator.sendShutterUp(id)
            }
            return true
        }
        return false
    }

    /**
     * Trigger a remote shutter action (down command only).
     */
    fun triggerRemoteShutter(identifier: String): Boolean {
        return remoteControlCoordinator.triggerRemoteShutter(identifier)
    }

    /**
     * Get the location data config for a device (populated during the handshake).
     */
    fun getLocationDataConfig(identifier: String): LocationDataConfig? {
        return locationConfigs[identifier.uppercase()]
    }

    /**
     * Clear session data for a single device (e.g. on disconnect).
     */
    fun clearSession(identifier: String) {
        val id = identifier.uppercase()
        locationConfigs.remove(id)
        heldLocationLocks.remove(id)
        locationPaths.remove(id)
        remoteControlCoordinator.cancelProbe(id)
    }

    /**
     * Clear all session data (e.g. on service destroy / force shutdown).
     */
    fun clearAllSessions() {
        locationConfigs.clear()
        heldLocationLocks.clear()
        locationPaths.clear()
        remoteControlCoordinator.cancelAllProbes()
    }

    // ---- Private handshake flow ----

    fun onLocationSetupWriteSucceeded(identifier: String, characteristicUuid: String) {
        if (characteristicUuid == SonyBluetoothConstants.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND) {
            heldLocationLocks.add(identifier)
            emitPhase(identifier, BleSessionPhase.LockingGps)
            writeLocationSetup(
                identifier,
                SonyBluetoothConstants.CHARACTERISTIC_ENABLE_LOCK_GPS_COMMAND,
                SonyBluetoothConstants.GPS_ENABLE_COMMAND,
            )
        } else {
            readLocationConfig(identifier)
        }
    }

    fun failLocationSetup(identifier: String, reason: String) {
        log.w { "Handshake[$identifier]: $reason, stopping location setup" }
        if (heldLocationLocks.remove(identifier) && port.isConnected(identifier)) {
            port.writeCharacteristic(
                identifier,
                SonyBluetoothConstants.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND,
                SonyBluetoothConstants.LOCATION_LOCK_RELEASE_COMMAND,
            )
        }
        emitPhase(identifier, BleSessionPhase.Error)
    }

    private fun sendTimeSyncOrComplete(identifier: String) {
        if (port.hasCharacteristic(
                identifier,
                SonyBluetoothConstants.TIME_SYNC_CHARACTERISTIC_UUID
            )
        ) {
            emitPhase(identifier, BleSessionPhase.SyncingTime)
            synchronizeTime(identifier) { markReadyForTransmission(identifier) }
        } else {
            log.d { "Handshake[$identifier]: no time-sync characteristic, skipping" }
            markReadyForTransmission(identifier)
        }
    }

    private fun markReadyForTransmission(identifier: String) {
        log.d { "Handshake[$identifier]: complete, ready for transmission" }
        _events.trySend(BleSessionEvent.HandshakeComplete(identifier))
        emitPhase(identifier, BleSessionPhase.Transmitting)

    }

    private fun emitPhase(identifier: String, phase: BleSessionPhase) {
        _events.trySend(BleSessionEvent.PhaseChanged(identifier, phase))
    }
}
