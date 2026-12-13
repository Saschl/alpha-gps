package com.sasch.cameragps.sharednew.bluetooth.session

import com.diamondedge.logging.logging
import com.sasch.cameragps.sharednew.bluetooth.BleSessionPhase
import com.sasch.cameragps.sharednew.bluetooth.SonyBluetoothConstants
import com.sasch.cameragps.sharednew.bluetooth.coordinator.BleSessionCoordinator
import com.sasch.cameragps.sharednew.bluetooth.coordinator.BleSessionEvent
import com.sasch.cameragps.sharednew.bluetooth.coordinator.RemoteCommand
import com.sasch.cameragps.sharednew.bluetooth.coordinator.RemoteControlCoordinator
import com.sasch.cameragps.sharednew.bluetooth.location.LocationEvent
import com.sasch.cameragps.sharednew.bluetooth.location.LocationSource
import com.sasch.cameragps.sharednew.bluetooth.location.LocationTransmissionManager
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperation
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperationQueue
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperationResult
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperationStatus
import com.sasch.cameragps.sharednew.bluetooth.transport.BlePeripheralTransport
import com.sasch.cameragps.sharednew.bluetooth.transport.BleTransportEvent
import com.sasch.cameragps.sharednew.database.devices.CameraDeviceDAO
import com.sasch.cameragps.sharednew.remote.ShutterControls
import com.sasch.cameragps.sharednew.remote.wifi.BleSessionEnded
import com.sasch.cameragps.sharednew.remote.wifi.CameraWifiCredentials
import com.sasch.cameragps.sharednew.remote.wifi.SonyWifiBootstrap
import com.sasch.cameragps.sharednew.remote.wifi.WifiRemoteConnectException
import com.sasch.cameragps.sharednew.remote.wifi.WifiRemoteFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * The common session orchestrator. Owns the per-device session registry, the
 * sequential operation queue and the location transmission manager; routes
 * transport events into the existing shared [BleSessionCoordinator] and
 * [RemoteControlCoordinator].
 *
 * This unifies what `LocationSenderService` (+ its adapter coordinators) did
 * on Android and what `IosBluetoothController`'s delegates/init-block did on
 * iOS. Platform shells only own sockets and lifecycle:
 * they feed connects/disconnects in via the transport and react to [events].
 *
 * Must be driven from a single-threaded [scope]
 * (`Dispatchers.Main.immediate` on both platforms).
 */
class CameraSessionOrchestrator(
    private val transport: BlePeripheralTransport,
    locationSource: LocationSource,
    private val deviceDao: CameraDeviceDAO,
    private val scope: CoroutineScope,
    private val pairingPolicy: PairingRetryPolicy = PairingRetryPolicy(),
    /**
     * Consulted when a handshake completes. Return `false` to abort the session
     * (iOS passes its device-enabled check here and disconnects inside the
     * lambda when disabled).
     */
    private val shouldRemainConnected: suspend (String) -> Boolean = { true },
    /** iOS: app-level transmission toggle for the location manager. */
    isTransmissionAllowed: () -> Boolean = { true },
    private val protocolVersionFor: (String) -> Int? = { null },
) : CameraAutoCorrectionControls, ShutterControls {
    private val log = logging()

    val registry = CameraSessionRegistry()

    // Buffer transitions that arrive while the CC08 write is still in flight.
    // Cancel on disconnect to discard buffered statuses from the old session.
    private val wifiStatusUpdates = mutableMapOf<String, Channel<ByteArray>>()

    private val queue: BleOperationQueue =
        BleOperationQueue(transport, scope, shouldExecute = { id, operation ->
            // Parked location packets require a completed handshake. Camera-reported
            // location status is advisory and does not gate transmission.
            when {
                operation !is BleOperation.Write -> true
                operation.characteristicUuid.equals(SonyBluetoothConstants.REMOTE_CHARACTERISTIC_UUID, true) &&
                    registry.get(id)?.wifiRemote?.phase?.let {
                        it != com.sasch.cameragps.sharednew.remote.wifi.WifiRemotePhase.Idle &&
                            it != com.sasch.cameragps.sharednew.remote.wifi.WifiRemotePhase.Failed
                    } == true -> listOf(SonyBluetoothConstants.FULL_SHUTTER_UP_COMMAND,
                        SonyBluetoothConstants.HALF_SHUTTER_UP_COMMAND, SonyBluetoothConstants.AF_ON_UP_COMMAND)
                        .any { it.contentEquals(operation.value) }
                operation.characteristicUuid.equals(
                    SonyBluetoothConstants.CHARACTERISTIC_UUID,
                    true
                ) ->
                registry.get(id)?.isLocationReady == true

                else -> true
            }
    })
    private val port = QueuedBleGattPort(queue, transport, registry)
    private val autoCorrection = CameraAutoCorrectionController(port, registry, scope)
    private val timeSync = CameraTimeSyncController(port, registry, scope)
    private val remoteControl: RemoteControlCoordinator = RemoteControlCoordinator(port, scope)
    private val sessionCoordinator =
        BleSessionCoordinator(
            port, remoteControl, timeSync::synchronize, ::writeLocationSetup, ::readLocationConfig,
        )

    val locationManager = LocationTransmissionManager(
        source = locationSource,
        readySessions = registry::readyIdentifiers,
        configFor = sessionCoordinator::getLocationDataConfig,
        port = port,
        scope = scope,
        isTransmissionAllowed = isTransmissionAllowed,
    )

    /**
     * SharedFlow, not a Channel: it supports several collectors (Android's app
     * graph and service both subscribe) and drops events while nobody collects
     * (a stopped Android service must not replay stale sounds on restart).
     * Subscribers must attach before the first connect — true for both shells,
     * which subscribe during construction on the main thread.
     */
    private val _events = MutableSharedFlow<OrchestratorEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<OrchestratorEvent> = _events

    override val sessions: StateFlow<Map<String, CameraSession>> get() = registry.sessions

    override fun refreshAutoCorrectionSettings(identifier: String) =
        autoCorrection.refresh(identifier)

    override fun setAutoCorrectionSetting(
        identifier: String,
        setting: CameraAutoCorrectionSetting,
        enabled: Boolean
    ) =
        autoCorrection.set(identifier, setting, enabled)

    private var started = false

    fun start() {
        if (started) return
        started = true

        scope.launch {
            transport.events.collect { event ->
                // Completion matching must run before any other routing so the
                // queue can release its lane for the next operation.
                queue.onTransportEvent(event)
                handleTransportEvent(event)
            }
        }
        scope.launch {
            sessionCoordinator.events.collect { handleSessionEvent(it) }
        }
        scope.launch {
            locationManager.events.collect { event ->
                when (event) {
                    LocationEvent.FirstFixAcquired ->
                        _events.tryEmit(OrchestratorEvent.FirstLocationAcquired)

                    LocationEvent.NoLocationAvailable ->
                        _events.tryEmit(OrchestratorEvent.LocationUnavailable)
                }
            }
        }
    }

    // ---- Public API for platform shells ----

    /** A connection attempt was started by the shell. */
    fun onConnectRequested(identifier: String) {
        registry.upsert(identifier) { it.copy(phase = BleSessionPhase.Connecting) }
    }

    /** A connection attempt failed before any transport event (e.g. Bluetooth off). */
    fun onConnectFailed(identifier: String) {
        registry.updateIfPresent(identifier) { it.copy(phase = BleSessionPhase.Error) }
    }

    override fun startBulbTimer(identifier: String, seconds: Int) =
        remoteControl.startBulbTimer(identifier, seconds)

    override fun stopBulbTimer(identifier: String) = remoteControl.stopBulbTimer(identifier)

    fun triggerRemoteShutter(identifier: String): Boolean =
        sendRemoteCommand(identifier, RemoteCommand.ShutterFullPress)

    suspend fun claimWifiControls(identifier: String) = remoteControl.claimWifiControls(identifier)

    internal suspend fun prepareCameraWifi(identifier: String): CameraWifiCredentials? {
        val id = identifier.uppercase()
        if (registry.get(id)?.phase != BleSessionPhase.Transmitting) {
            throw WifiRemoteConnectException(WifiRemoteFailure.BluetoothRequired)
        }
        if (id in wifiStatusUpdates) return null
        val updates =
            Channel<ByteArray>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        wifiStatusUpdates[id] = updates
        try {
            transport.wifiMtuRequest(id)?.let { mtu ->
                val result = queue.execute(id, BleOperation.RequestMtu(mtu))
                log.i { "Wi-Fi BLE MTU request=$mtu result=$result" }
            }
            return SonyWifiBootstrap(port).prepare(id, updates)
        } finally {
            if (wifiStatusUpdates[id] === updates) wifiStatusUpdates.remove(id)
            updates.cancel()
        }
    }
    fun releaseWifiControls(identifier: String) = remoteControl.releaseWifiControls(identifier)

    /**
     * Send a remote-control command. The coordinator gates on an active
     * connection and remote feature; the write is serialized via the queue.
     */
    fun sendRemoteCommand(identifier: String, command: RemoteCommand): Boolean =
        remoteControl.sendCommand(identifier, command)

    /**
     * Run one full shutter sequence (half press → focus delay → full press →
     * releases → wait for camera ready), as opposed to [triggerRemoteShutter]'s
     * single press with ack-driven release.
     */
    override fun capture(identifier: String): Boolean =
        remoteControl.startShutterSequence(identifier)

    fun setRemoteMonitoring(identifier: String, enabled: Boolean) {
        val id = identifier.uppercase()
        if (enabled) {
            remoteControl.startRemoteStatusMonitoring(id)
        } else {
            remoteControl.cancelProbe(id)
            port.setRemoteFeatureActive(id, false)
        }
    }

    fun clearDevice(identifier: String) {
        val id = identifier.uppercase()
        wifiStatusUpdates.remove(id)?.cancel(BleSessionEnded())
        autoCorrection.clear(id)
        timeSync.clear(id)
        queue.cancelOperations(id, "session cleared")
        sessionCoordinator.clearSession(id)
        registry.markBleDisconnected(id)
        locationManager.updateTracking()
    }

    fun shutdownAll() {
        val updates = wifiStatusUpdates.values.toList()
        wifiStatusUpdates.clear()
        updates.forEach { it.cancel(BleSessionEnded()) }
        autoCorrection.clearAll()
        timeSync.clearAll()
        sessionCoordinator.clearAllSessions()
        queue.shutdown("shutdown")
        locationManager.shutdown()
        registry.clear()
    }

    // ---- Transport event routing ----

    private fun handleTransportEvent(event: BleTransportEvent) {
        when (event) {
            is BleTransportEvent.Connected -> handleConnected(event.identifier)

            is BleTransportEvent.Disconnected -> {
                log.i { "Device ${event.identifier} disconnected (status=${event.statusCode})" }
                clearDevice(event.identifier)
                _events.tryEmit(OrchestratorEvent.DeviceDisconnected(event.identifier.uppercase()))
            }

            is BleTransportEvent.CharacteristicWritten -> {
                // These operations consume their own queue result, including failures.
                if (CameraAutoCorrectionSetting.fromUuid(event.characteristicUuid) != null) return
                if (event.characteristicUuid.equals(
                        SonyBluetoothConstants.TIME_SYNC_CHARACTERISTIC_UUID,
                        true
                    )
                ) return
                if (event.characteristicUuid.equals(
                        SonyBluetoothConstants.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND, true,
                    ) || event.characteristicUuid.equals(
                        SonyBluetoothConstants.CHARACTERISTIC_ENABLE_LOCK_GPS_COMMAND, true,
                    )
                ) return
                handleWritten(event)
            }

            is BleTransportEvent.CharacteristicRead -> Unit // consumed by the queue

            is BleTransportEvent.SubscriptionChanged -> handleSubscriptionChanged(event)

            is BleTransportEvent.CharacteristicChanged -> handleCharacteristicChanged(event)

            is BleTransportEvent.ServicesDiscovered -> Unit // consumed by the queue
            is BleTransportEvent.MtuChanged -> Unit // consumed by the queue
        }
    }

    private fun handleCharacteristicChanged(event: BleTransportEvent.CharacteristicChanged) {
        if (event.characteristicUuid.equals(SonyBluetoothConstants.CAMERA_STATUS_UUID, true)) {
            wifiStatusUpdates[event.identifier.uppercase()]?.trySend(event.value)
            return
        }
        if (event.characteristicUuid.equals(
                SonyBluetoothConstants.INITIAL_SETTING_RESULT_UUID,
                true
            )
        ) {
            timeSync.onResult(event.identifier, event.value)
            return
        }
        // The coordinator updates the camera-reported warning in the registry.
        // Neither status value releases the GPS lock or restarts the handshake.
        sessionCoordinator.onCharacteristicChanged(
            event.identifier, event.characteristicUuid, event.value,
        )
    }

    private fun handleConnected(identifier: String) {
        val id = identifier.uppercase()
        autoCorrection.clear(id)
        timeSync.clear(id)
        log.i { "Device $id connected" }
        registry.upsert(id) {
            it.copy(
                phase = BleSessionPhase.Connected,
                pairingRetryCount = 0,
                hasRetriedConfigRead = false,
                locationDisabledByCamera = false,
                autoTimeCorrection = CameraSettingState(),
                autoAreaAdjustment = CameraSettingState(),
            )
        }
        _events.tryEmit(OrchestratorEvent.DeviceConnected(id))

        scope.launch {
            runDiscoveryAndHandshake(id)
        }
    }

    private suspend fun runDiscoveryAndHandshake(id: String) {
        registry.updateIfPresent(id) { it.copy(phase = BleSessionPhase.DiscoveringServices) }
        when (queue.execute(id, BleOperation.DiscoverServices)) {
            is BleOperationResult.Success -> sessionCoordinator.beginHandshake(id, protocolVersionFor(id))
            is BleOperationResult.Cancelled -> Unit // disconnected meanwhile
            else -> {
                log.e { "Service discovery failed for $id" }
                registry.updateIfPresent(id) { it.copy(phase = BleSessionPhase.Error) }
            }
        }
    }

    private fun writeLocationSetup(id: String, uuid: String, value: ByteArray) {
        scope.launch {
            val step = if (uuid == SonyBluetoothConstants.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND) {
                "DD30 location lock"
            } else {
                "DD31 location enable"
            }
            val result = queue.execute(id, BleOperation.Write(uuid, value))
            when {
                result is BleOperationResult.Success -> {
                    resetPairingRetries(id)
                    sessionCoordinator.onLocationSetupWriteSucceeded(id, uuid)
                }
                result is BleOperationResult.Cancelled -> Unit
                result is BleOperationResult.Failure && result.status == BleOperationStatus.AuthError ->
                    retryAfterAuthError(
                        id,
                        onExhausted = { sessionCoordinator.failLocationSetup(id, "$step authentication failed") },
                    ) { writeLocationSetup(id, uuid, value) }
                else -> sessionCoordinator.failLocationSetup(id, "$step failed ($result)")
            }
        }
    }

    private fun handleWritten(event: BleTransportEvent.CharacteristicWritten) {
        val id = event.identifier.uppercase()
        when (event.status) {
            BleOperationStatus.AuthError -> retryAfterAuthError(id) {
                // Restart the handshake after pairing settles (previous iOS behavior)
                sessionCoordinator.beginHandshake(id, protocolVersionFor(id))
            }

            else -> {
                resetPairingRetries(id)
                sessionCoordinator.onCharacteristicWrite(
                    id,
                    event.characteristicUuid,
                    event.status == BleOperationStatus.Success,
                )
            }
        }
    }

    private fun readLocationConfig(id: String) {
        scope.launch {
            val result = queue.execute(id, BleOperation.Read(SonyBluetoothConstants.CHARACTERISTIC_READ_UUID))
            when (result) {
                is BleOperationResult.Success -> {
                    resetPairingRetries(id)
                    sessionCoordinator.onCharacteristicRead(id, result.value ?: byteArrayOf(), true)
                }
                is BleOperationResult.Cancelled -> Unit
                is BleOperationResult.Failure -> {
                    val session = registry.get(id) ?: return@launch
                    if (result.status == BleOperationStatus.AuthError) {
                        retryAfterAuthError(
                            id,
                            onExhausted = { sessionCoordinator.failLocationSetup(id, "DD21 authentication failed") },
                        ) { readLocationConfig(id) }
                    } else if (!session.hasRetriedConfigRead) {
                        // One retry for the intermittent GATT 133 read failure.
                        log.w { "Config read failed for $id, retrying once" }
                        registry.updateIfPresent(id) { it.copy(hasRetriedConfigRead = true) }
                        readLocationConfig(id)
                    } else {
                        sessionCoordinator.failLocationSetup(id, "DD21 config read failed ($result)")
                    }
                }
                else -> sessionCoordinator.failLocationSetup(id, "DD21 config read failed ($result)")
            }
        }
    }

    private fun handleSubscriptionChanged(event: BleTransportEvent.SubscriptionChanged) {
        // Optional time-setting subscriptions consume their own result, without restarting GPS setup.
        if (event.characteristicUuid.equals(
                SonyBluetoothConstants.INITIAL_SETTING_RESULT_UUID,
                true
            )
        ) return
        val id = event.identifier.uppercase()
        when (event.status) {
            BleOperationStatus.AuthError -> retryAfterAuthError(id) {
                port.subscribeToNotifications(id, event.characteristicUuid)
            }

            BleOperationStatus.Failure ->
                log.w { "Subscription change failed for $id (${event.characteristicUuid})" }

            BleOperationStatus.Success -> resetPairingRetries(id)
        }
    }

    private fun retryAfterAuthError(
        identifier: String,
        onExhausted: () -> Unit = {},
        retry: () -> Unit,
    ) {
        val session = registry.get(identifier) ?: return
        val attempts = session.pairingRetryCount + 1
        if (attempts > pairingPolicy.maxRetries) {
            log.e { "Pairing retries exhausted for $identifier" }
            _events.tryEmit(OrchestratorEvent.PairingFailed(identifier))
            onExhausted()
            return
        }
        log.w { "Auth error for $identifier, retry $attempts/${pairingPolicy.maxRetries}" }
        registry.updateIfPresent(identifier) { it.copy(pairingRetryCount = attempts) }
        scope.launch {
            val delayMs = if (attempts == 1) {
                pairingPolicy.firstRetryDelayMs
            } else {
                pairingPolicy.retryDelayMs
            }
            if (delayMs > 0) {
                delay(delayMs.milliseconds)
            }
            if (transport.isConnected(identifier)) {
                retry()
            }
        }
    }

    private fun resetPairingRetries(identifier: String) {
        val session = registry.get(identifier) ?: return
        if (session.pairingRetryCount != 0) {
            registry.updateIfPresent(identifier) { it.copy(pairingRetryCount = 0) }
        }
    }

    // ---- Coordinator event routing ----

    private suspend fun handleSessionEvent(event: BleSessionEvent) {
        when (event) {
            is BleSessionEvent.PhaseChanged ->
                registry.updateIfPresent(event.identifier) { it.copy(phase = event.phase) }

            is BleSessionEvent.HandshakeComplete -> handleHandshakeComplete(event.identifier)
        }
    }

    private suspend fun handleHandshakeComplete(identifier: String) {
        val id = identifier.uppercase()
        if (!shouldRemainConnected(id)) {
            log.i { "Device $id should not remain connected, skipping session start" }
            return
        }
        log.i { "Handshake complete for $id" }
        registry.updateIfPresent(id) { it.copy(phase = BleSessionPhase.Transmitting) }
        locationManager.onDeviceReady(id)
        timeSync.onDeviceReady(id)
        autoCorrection.refresh(id)

        val remoteEnabled = runCatching { deviceDao.isRemoteControlEnabled(id) }
            .getOrDefault(false)
        if (remoteEnabled) {
            remoteControl.startRemoteStatusMonitoring(id)
        }
        _events.tryEmit(OrchestratorEvent.HandshakeCompleted(id))
    }
}
