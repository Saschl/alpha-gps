package com.sasch.cameragps.sharednew.bluetooth.coordinator

import com.diamondedge.logging.logging
import com.sasch.cameragps.sharednew.bluetooth.SonyBluetoothConstants
import com.sasch.cameragps.sharednew.remote.BulbExposure
import com.sasch.cameragps.sharednew.remote.BulbPhase
import com.sasch.cameragps.sharednew.remote.bulbDurationSeconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * Shared remote control coordinator. Owns:
 * - Remote feature status detection (pure byte-array parsing)
 * - Periodic probe loop (probe while feature inactive, stop when active)
 * - Shutter command orchestration
 *
 * Platform-specific BLE I/O is delegated to [BleGattPort].
 * Timing uses coroutines so it works identically on Android and iOS.
 */
class RemoteControlCoordinator(
    private val port: BleGattPort,
    private val scope: CoroutineScope,
) {
    private val log = logging()

    private val activeProbeJobs = mutableMapOf<String, Job>()
    private val monitoredDevices = mutableSetOf<String>()

    private val feedbackTimers = mutableMapOf<String, Job>()
    private val activeSequenceJobs = mutableMapOf<String, Job>()
    private val bulbExposures = mutableMapOf<String, BulbExposure>()

    /** Devices with a running command sequence — suppresses the automatic shutter-up. */
    private val sequenceOwners = mutableSetOf<String>()

    /** Devices whose sequence is in the trailing ready-wait (buttons already released). */
    private val readyWaitDevices = mutableSetOf<String>()
    private val wifiOwners = mutableSetOf<String>()

    /** Every remote-status notification (identifier to raw value), for sequence waits. */
    private val statusUpdates = MutableSharedFlow<Pair<String, ByteArray>>(extraBufferCapacity = 16)

    // ---- Public API called by platform GATT callbacks / service ----

    /**
     * Begin remote status probing for [identifier]. Subscribes to remote status
     * notifications and starts the probe loop (which polls while the feature is inactive).
     *
     * Call this after the BLE handshake is complete (GPS enabled, time synced, transmitting).
     */
    fun startRemoteStatusMonitoring(identifier: String) {
        val normalized = identifier.uppercase()
        monitoredDevices.add(normalized)
        if (normalized in wifiOwners) return

        // Subscribe to remote status characteristic notifications
        port.subscribeToNotifications(normalized, SonyBluetoothConstants.REMOTE_STATUS_UUID)

        if (!port.hasRemoteControlCharacteristic(normalized)) return

        // CC09 describes Sony app remote availability, not the Bluetooth Rmt Ctrl
        // setting (a6700 reports true even when Bluetooth remote control is off).
        log.d { "Monitoring Bluetooth remote availability for $normalized via FF01 probes and FF02 feedback" }
        startProbeLoop(normalized)
    }

    /**
     * Called when the remote status characteristic value changes (notification from camera).
     * Returns `true` if the platform should send a shutter-up command (specific response value).
     */
    fun onRemoteStatusChanged(identifier: String, value: ByteArray): Boolean {
        val normalized = identifier.uppercase()
        statusUpdates.tryEmit(normalized to value)
        if (normalized in wifiOwners) return false

        val active = isRemoteFeatureActive(value)
        port.setRemoteFeatureActive(normalized, active)

        if (active) {
            stopProbeLoop(normalized)
        } else if (normalized in monitoredDevices) {
            startProbeLoop(normalized)
        } else {
            stopProbeLoop(normalized)
        }

        // A running sequence owns the button state and sends its own releases
        if (normalized in sequenceOwners) return false

        return shouldSendShutterUp(value)
    }

    /**
     * Called when a write to the remote control characteristic completes.
     * Updates the remote-feature state based on success.
     */
    fun onRemoteControlWriteResponse(identifier: String, success: Boolean) {
        val normalized = identifier.uppercase()
        if (normalized in wifiOwners) return
        if (success) {
            port.setRemoteFeatureActive(normalized, true)
            stopProbeLoop(normalized)
        } else {
            port.setRemoteFeatureActive(normalized, false)
            if (normalized in monitoredDevices) startProbeLoop(normalized)
        }
    }

    /**
     * Send a [RemoteCommand] to [identifier]. Returns `true` if the command was
     * enqueued. Fails when the device is not connected or the remote feature is
     * not active on the camera.
     */
    fun sendCommand(identifier: String, command: RemoteCommand): Boolean {
        val normalized = identifier.uppercase()
        if (normalized in bulbExposures) return false
        if (normalized in wifiOwners && command !in setOf(RemoteCommand.ShutterFullRelease,
                RemoteCommand.ShutterHalfRelease, RemoteCommand.AfOnRelease)) return false

        if (!port.isConnected(normalized)) return false
        if (!port.isRemoteFeatureActive(normalized)) return false

        return port.writeCharacteristic(
            normalized,
            SonyBluetoothConstants.REMOTE_CHARACTERISTIC_UUID,
            command.payload,
        )
    }

    /**
     * Trigger a remote shutter press for [identifier].
     * Returns `true` if the shutter-down command was sent.
     * Shutter-up is sent later when the camera reports success via characteristic change callback.
     */
    fun handleRemoteShutterRequest(identifier: String): Boolean {
        return sendCommand(identifier, RemoteCommand.ShutterFullPress)
    }

    /**
     * Run one full shutter cycle for [identifier], driven by the camera's status
     * notifications: half-press → wait for focus acquired → full-press → wait for
     * the exposure to start → full-release → half-release → wait for camera ready.
     * Timeouts are only fallbacks so a camera that skips a status (e.g. manual
     * focus) cannot stall the cycle. While a sequence owns a device the automatic
     * ack-triggered shutter-up is suppressed — the sequence sends its own releases.
     *
     * Returns `true` if the sequence was started; `false` when the device is not
     * connected, the remote feature is inactive, or a sequence is still pressing
     * buttons. A press during a sequence's trailing ready-wait (buttons already
     * released) cancels that wait and starts a fresh cycle instead of being
     * dropped — otherwise a camera that never reports ready would lock the
     * shutter out for [SHUTTER_READY_TIMEOUT_MS].
     */
    fun startShutterSequence(identifier: String): Boolean {
        val normalized = identifier.uppercase()
        if (normalized in bulbExposures) return false
        if (normalized in wifiOwners) return false
        if (!port.isConnected(normalized)) return false
        if (!port.isRemoteFeatureActive(normalized)) return false

        val existing = activeSequenceJobs[normalized]
        if (existing != null) {
            if (normalized !in readyWaitDevices) return false
            existing.cancel()
        }

        // Sequences rely on remote-status notifications. Subscribing is idempotent,
        // and being queued it naturally completes before the sequence's writes.
        port.subscribeToNotifications(normalized, SonyBluetoothConstants.REMOTE_STATUS_UUID)

        feedbackTimers.remove(normalized)?.cancel()
        sequenceOwners.add(normalized)
        var result = BluetoothCaptureStatus.Idle
        val job = scope.launch(start = CoroutineStart.LAZY) { result = runShutterCycle(normalized) }
        job.invokeOnCompletion {
            // Identity check: a replacement sequence may already own this device
            if (activeSequenceJobs[normalized] === job) {
                activeSequenceJobs.remove(normalized)
                sequenceOwners.remove(normalized)
                port.setCaptureStatus(normalized, result)
                if (result != BluetoothCaptureStatus.Idle) {
                    if (result != BluetoothCaptureStatus.Completed) log.w { "BLE shutter result: $result" }
                    feedbackTimers[normalized] = scope.launch {
                        delay(if (result == BluetoothCaptureStatus.Completed) 2_000L else 6_000L)
                        feedbackTimers.remove(normalized)
                        port.setCaptureStatus(normalized, BluetoothCaptureStatus.Idle)
                    }
                }
            }
        }
        activeSequenceJobs[normalized] = job
        port.setCaptureStatus(normalized, BluetoothCaptureStatus.Focusing)
        job.start()
        return true
    }

    fun startBulbTimer(identifier: String, seconds: Int): Boolean {
        require(seconds in bulbDurationSeconds)
        val id = identifier.uppercase()
        if (id in wifiOwners || id in activeSequenceJobs || id in bulbExposures || !port.isConnected(
                id
            ) ||
            !port.isRemoteFeatureActive(id)
        ) return false
        val exposure = BulbExposure(seconds, { port.setBulbTimerState(id, it) })
        feedbackTimers.remove(id)?.cancel()
        port.setCaptureStatus(id, BluetoothCaptureStatus.Idle)
        bulbExposures[id] = exposure
        stopProbeLoop(id)
        sequenceOwners.add(id)
        exposure.phase(BulbPhase.Starting)
        port.subscribeToNotifications(id, SonyBluetoothConstants.REMOTE_STATUS_UUID)
        val job = scope.launch(start = CoroutineStart.LAZY) { runBulb(id, exposure) }
        activeSequenceJobs[id] = job
        job.invokeOnCompletion {
            if (activeSequenceJobs[id] === job) activeSequenceJobs.remove(id)
            bulbExposures.remove(id)
            sequenceOwners.remove(id)
        }
        job.start()
        return true
    }

    fun stopBulbTimer(identifier: String) {
        bulbExposures[identifier.uppercase()]?.stop()
    }

    fun isBulbActive(identifier: String) = identifier.uppercase() in bulbExposures

    private suspend fun runBulb(id: String, exposure: BulbExposure) = coroutineScope {
        var attempted = false
        var started = false
        var released = false
        var stopped = false
        var cancelled = false
        suspend fun write(command: RemoteCommand): Boolean = try {
            port.isConnected(id) && port.writeCharacteristicAwait(
                id,
                SonyBluetoothConstants.REMOTE_CHARACTERISTIC_UUID,
                command.payload
            )
        } catch (_: Exception) {
            false
        }
        try {
            if (exposure.stopRequested) return@coroutineScope
            withContext(NonCancellable) {
                attempted = true
                try {
                    started = write(RemoteCommand.ShutterFullPress)
                } finally {
                    released = write(RemoteCommand.ShutterFullRelease)
                }
            }
            if (!started || !released) return@coroutineScope
            exposure.hold()
        } catch (failure: CancellationException) {
            cancelled = true
            throw failure
        } finally {
            exposure.phase(BulbPhase.Stopping)
            withContext(NonCancellable) {
                // A failed start is ambiguous. Never toggle again unless start delivery was confirmed.
                if (started && released && port.isConnected(id)) {
                    try {
                        stopped = write(RemoteCommand.ShutterFullPress)
                    } finally {
                        released = write(RemoteCommand.ShutterFullRelease)
                    }
                }
            }
            exposure.phase(
                if (stopped && released && !cancelled) BulbPhase.Finished
                else if (exposure.stopRequested && !attempted) BulbPhase.Finished else BulbPhase.Uncertain
            )
        }
    }

    private suspend fun runShutterCycle(identifier: String): BluetoothCaptureStatus =
        coroutineScope {
            val focus = CompletableDeferred<Unit>()
            val active = CompletableDeferred<Unit>()
            val ready = CompletableDeferred<Unit>()
            var fullPress = false
            // Keep one listener through both presses so back-to-back active/ready packets survive.
            val listener = launch(start = CoroutineStart.UNDISPATCHED) {
                statusUpdates.collect { (id, value) ->
                    if (id == identifier) when {
                        isFocusAcquired(value) -> focus.complete(Unit)
                        fullPress && isShutterActive(value) -> active.complete(Unit)
                        active.isCompleted && isCameraReady(value) -> ready.complete(Unit)
                    }
                }
            }

            suspend fun press(command: RemoteCommand) = port.isConnected(identifier) &&
                    port.isRemoteFeatureActive(identifier) && port.writeCharacteristicAwait(
                identifier, SonyBluetoothConstants.REMOTE_CHARACTERISTIC_UUID, command.payload
            )

            // A failed write may mark the remote inactive even if the camera acted.
            // Still enqueue both releases on the connected lane during cancellation.
            fun release(command: RemoteCommand) = port.isConnected(identifier) &&
                    port.writeCharacteristic(
                        identifier,
                        SonyBluetoothConstants.REMOTE_CHARACTERISTIC_UUID,
                        command.payload
                    )
        try {
            var released: Boolean
            try {
                if (!press(RemoteCommand.ShutterHalfPress)) return@coroutineScope BluetoothCaptureStatus.Failed
                // Manual focus and release priority can shoot without a focus notification.
                withTimeoutOrNull(FOCUS_CONFIRM_TIMEOUT_MS.milliseconds) { focus.await() }
                port.setCaptureStatus(identifier, BluetoothCaptureStatus.Shooting)
                fullPress = true
                if (!press(RemoteCommand.ShutterFullPress)) return@coroutineScope BluetoothCaptureStatus.Failed
                withTimeoutOrNull(SHUTTER_ACTIVE_TIMEOUT_MS.milliseconds) { active.await() }
            } finally {
                val fullReleased = !fullPress || release(RemoteCommand.ShutterFullRelease)
                released = release(RemoteCommand.ShutterHalfRelease) && fullReleased
            }
            if (!released) return@coroutineScope BluetoothCaptureStatus.Uncertain
            if (!active.isCompleted) {
                return@coroutineScope if (focus.isCompleted) BluetoothCaptureStatus.Unconfirmed
                else BluetoothCaptureStatus.FocusUnconfirmed
            }
            readyWaitDevices.add(identifier)
            try {
                if (withTimeoutOrNull(SHUTTER_READY_TIMEOUT_MS.milliseconds) { ready.await() } != null)
                    BluetoothCaptureStatus.Completed else BluetoothCaptureStatus.Uncertain
            } finally {
                readyWaitDevices.remove(identifier)
            }
        } finally {
            listener.cancel()
        }
    }

    /**
     * Send the shutter-up command for [identifier].
     */
    fun sendShutterUp(identifier: String): Boolean {
        val normalized = identifier.uppercase()
        return port.writeCharacteristic(
            normalized,
            SonyBluetoothConstants.REMOTE_CHARACTERISTIC_UUID,
            SonyBluetoothConstants.FULL_SHUTTER_UP_COMMAND,
        )
    }

    /**
     * Trigger a remote shutter action (down command only) for [identifier].
     *
     * The shared BLE callback flow sends shutter-up only after camera acknowledgement.
     */
    fun triggerRemoteShutter(identifier: String): Boolean {
        return handleRemoteShutterRequest(identifier)
    }

    /** Finish BLE button releases before Wi-Fi takes ownership of camera controls. */
    suspend fun claimWifiControls(identifier: String) {
        val id = identifier.uppercase()
        check(id !in bulbExposures) { "Stop the bulb exposure before switching connections" }
        wifiOwners.add(id)
        val probe = activeProbeJobs.remove(id)
        val sequence = activeSequenceJobs[id]
        probe?.cancel()
        sequence?.cancel()
        probe?.join()
        sequence?.join()
        port.setRemoteFeatureActive(id, false)
    }

    fun releaseWifiControls(identifier: String) {
        val id = identifier.uppercase()
        wifiOwners.remove(id)
        if (id in monitoredDevices && port.isConnected(id)) startRemoteStatusMonitoring(id)
    }

    /** Cancel BLE probes and sequences on disconnect, retaining any Wi-Fi ownership. */
    fun cancelProbe(identifier: String) {
        val normalized = identifier.uppercase()
        monitoredDevices.remove(normalized)
        activeProbeJobs.remove(normalized)?.cancel()
        activeSequenceJobs.remove(normalized)?.cancel()
        feedbackTimers.remove(normalized)?.cancel()
        port.setCaptureStatus(normalized, BluetoothCaptureStatus.Idle)
        sequenceOwners.remove(normalized)
        readyWaitDevices.remove(normalized)
    }

    /**
     * Cancel all active probe loops and command sequences (e.g. on service destroy).
     */
    fun cancelAllProbes() {
        monitoredDevices.clear()
        activeProbeJobs.values.forEach { it.cancel() }
        activeProbeJobs.clear()
        // Snapshot: completion handlers may remove their own entry synchronously
        activeSequenceJobs.values.toList().forEach { it.cancel() }
        activeSequenceJobs.keys.forEach { port.setCaptureStatus(it, BluetoothCaptureStatus.Idle) }
        activeSequenceJobs.clear()
        feedbackTimers.forEach { (id, timer) ->
            timer.cancel()
            port.setCaptureStatus(id, BluetoothCaptureStatus.Idle)
        }
        feedbackTimers.clear()
        sequenceOwners.clear()
        readyWaitDevices.clear()
    }

    // ---- Internal probe loop ----

    private fun startProbeLoop(identifier: String) {
        if (identifier in bulbExposures) return
        if (identifier in wifiOwners) return
        if (activeProbeJobs.containsKey(identifier)) return
        if (!port.hasRemoteControlCharacteristic(identifier)) return

        val job = scope.launch {
            delay(REMOTE_STATUS_PROBE_INITIAL_DELAY_MS.milliseconds)
            while (isActive) {
                if (!port.isConnected(identifier)) {
                    break
                }
                if (!port.hasRemoteControlCharacteristic(identifier)) {
                    break
                }

                port.writeCharacteristic(
                    identifier,
                    SonyBluetoothConstants.REMOTE_CHARACTERISTIC_UUID,
                    SonyBluetoothConstants.PROBE_COMMAND,
                )

                delay(REMOTE_STATUS_PROBE_INTERVAL_MS.milliseconds)
            }
            // Clean up our own entry when the loop exits naturally
            val currentJob = currentCoroutineContext()[Job]
            if (activeProbeJobs[identifier] === currentJob) {
                activeProbeJobs.remove(identifier)
            }
        }
        activeProbeJobs[identifier] = job
    }

    private fun stopProbeLoop(identifier: String) {
        activeProbeJobs.remove(identifier)?.cancel()
    }

    companion object {
        const val REMOTE_STATUS_PROBE_INTERVAL_MS = 3_000L
        const val REMOTE_STATUS_PROBE_INITIAL_DELAY_MS = 500L

        // Fallback timeouts for the status-driven shutter cycle — the cycle normally
        // advances on camera status notifications, never on these expiring.
        const val FOCUS_CONFIRM_TIMEOUT_MS = 2_000L
        const val SHUTTER_ACTIVE_TIMEOUT_MS = 2_000L

        // Allow 30 seconds for exposure, 30 for noise reduction and 5 for the ready notification.
        const val SHUTTER_READY_TIMEOUT_MS = 65_000L

        /**
         * Determine if the remote feature is active based on the characteristic value.
         * Shared between Android and iOS — the byte protocol is identical.
         */
        fun isRemoteFeatureActive(value: ByteArray): Boolean {
            if (value.isEmpty()) return false
            return !value.contentEquals(byteArrayOf(0x02, 0xC3.toByte(), 0x00))
        }

        /**
         * Check if this characteristic change value indicates the platform
         * should send a shutter-up command.
         */
        fun shouldSendShutterUp(value: ByteArray): Boolean {
            return value.contentEquals(SonyBluetoothConstants.STATUS_READY)
        }

        /**
         * `true` when the camera reports the ready status (exposure finished).
         */
        fun isCameraReady(value: ByteArray): Boolean =
            value.startsWith(SonyBluetoothConstants.STATUS_READY)

        /** `true` when the camera reports the shutter active (exposure running). */
        fun isShutterActive(value: ByteArray): Boolean =
            value.startsWith(SonyBluetoothConstants.STATUS_SHUTTER_ACTIVE)

        /** `true` when the camera reports focus acquired after a half press. */
        fun isFocusAcquired(value: ByteArray): Boolean =
            value.startsWith(SonyBluetoothConstants.STATUS_FOCUS_ACQUIRED)

        /** Prefix match, so longer status payloads still qualify. */
        private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
            if (size < prefix.size) return false
            return prefix.indices.all { this[it] == prefix[it] }
        }

        /**
         * Parse the config-read characteristic value for the timezone/DST flag.
         * Shared between Android and iOS.
         */
        fun hasTimeZoneDstFlag(value: ByteArray): Boolean {
            return value.size >= 5 && (value[4].toInt() and 0x02) != 0
        }
    }
}
