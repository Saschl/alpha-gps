package com.sasch.cameragps.sharednew.bluetooth.session

import com.diamondedge.logging.FixedLogLevel
import com.diamondedge.logging.KmLogging
import com.diamondedge.logging.PlatformLogger
import com.sasch.cameragps.sharednew.bluetooth.BleSessionPhase
import com.sasch.cameragps.sharednew.bluetooth.SonyAdvertisement
import com.sasch.cameragps.sharednew.bluetooth.location.GeoLocation
import com.sasch.cameragps.sharednew.bluetooth.location.LocationSource
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperation
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperationStatus
import com.sasch.cameragps.sharednew.bluetooth.transport.BlePeripheralTransport
import com.sasch.cameragps.sharednew.bluetooth.transport.BleTransportEvent
import com.sasch.cameragps.sharednew.database.devices.CameraDevice
import com.sasch.cameragps.sharednew.database.devices.CameraDeviceDAO
import com.sasch.cameragps.sharednew.notification.TransmissionNotificationCoordinator
import com.sasch.cameragps.sharednew.remote.ShutterControls
import com.sasch.cameragps.sharednew.remote.wifi.WifiRemoteConnectException
import com.sasch.cameragps.sharednew.remote.wifi.WifiRemoteFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import com.sasch.cameragps.sharednew.bluetooth.SonyBluetoothConstants as Sony

@OptIn(ExperimentalCoroutinesApi::class)
class CameraLocationLinkingTest {
    @BeforeTest
    fun disablePlatformLogging() {
        KmLogging.setLoggers()
    }

    @AfterTest
    fun restorePlatformLogging() {
        KmLogging.setLoggers(PlatformLogger(FixedLogLevel(true)))
    }

    @Test
    fun timeResultWaitAndRejectionDoNotGateGpsOrRestartHandshake() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasTimeResult = true
        f.connect("A")
        runCurrent()
        assertTrue(f.session("A").isLocationReady)
        f.fix()
        runCurrent()
        assertTrue(f.transport.locationWrites().isNotEmpty())
        f.notify("A", Sony.INITIAL_SETTING_RESULT_UUID, byteArrayOf(7, 0, 4, 0, 0, 0, 0, 1))
        runCurrent()
        assertTrue(f.session("A").isLocationReady)
        assertEquals(1, f.transport.operations.count { it.second == BleOperation.DiscoverServices })
    }

    @Test
    fun optionalTimeWriteFailuresIncludingAuthAndInitiationFailureStillStartGps() = runTest {
        for (status in BleOperationStatus.entries) {
            val f = Fixture(backgroundScope)
            f.transport.timeWriteStatus = status
            f.connect("A")
            runCurrent()
            assertTrue(f.session("A").isLocationReady)
            assertTrue(f.source.active)
            assertEquals(0, f.session("A").pairingRetryCount)
            f.orchestrator.shutdownAll()
        }
        val f = Fixture(backgroundScope)
        f.transport.rejectTimeWrite = true
        f.connect("A")
        runCurrent()
        assertTrue(f.session("A").isLocationReady)
        assertTrue(f.source.active)
    }

    @Test
    fun timedOutTimeWriteReleasesHandshakeAndLateCallbackCannotCompleteItAgain() = runTest {
        val f = Fixture(backgroundScope)
        val completed = mutableListOf<OrchestratorEvent.HandshakeCompleted>()
        backgroundScope.launch {
            f.orchestrator.events.collect { if (it is OrchestratorEvent.HandshakeCompleted) completed += it }
        }
        runCurrent()
        f.transport.holdTimeWrite = true
        f.connect("A")
        runCurrent()
        assertEquals(BleSessionPhase.SyncingTime, f.session("A").phase)
        advanceTimeBy(15_001)
        runCurrent()
        assertTrue(f.session("A").isLocationReady)
        assertTrue(f.source.active)
        assertEquals(1, completed.size)
        f.transport.completeWrite("A", Sony.TIME_SYNC_CHARACTERISTIC_UUID)
        runCurrent()
        assertTrue(f.session("A").isLocationReady)
        assertEquals(1, completed.size)
        assertEquals(1, f.transport.operations.count { it.second == BleOperation.DiscoverServices })
    }

    @Test
    fun wifiCredentialsWaitForQueuedMtuCompletion() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        runCurrent()
        f.transport.operations.clear()
        f.transport.wifiMtu = 517
        val setup = async { f.orchestrator.prepareCameraWifi("A") }
        runCurrent()
        assertEquals<List<Pair<String, BleOperation>>>(
            listOf("A" to BleOperation.RequestMtu(517)),
            f.transport.operations
        )
        // An unrelated device's callback must not unblock credential reads.
        f.transport.emit(BleTransportEvent.MtuChanged("B", 517, BleOperationStatus.Success))
        runCurrent()
        assertEquals(1, f.transport.operations.size)
        f.transport.emit(BleTransportEvent.MtuChanged("A", 185, BleOperationStatus.Success))
        runCurrent()
        assertEquals("DIRECT-camera", setup.await()?.ssid)
        assertTrue(f.transport.operations.drop(1).any { it.second is BleOperation.Read })
    }

    @Test
    fun refusedMtuStillAllowsCamerasSupportingLongReads() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        runCurrent()
        f.transport.wifiMtu = 517
        val setup = async { f.orchestrator.prepareCameraWifi("A") }
        runCurrent()
        f.transport.emit(BleTransportEvent.MtuChanged("A", 23, BleOperationStatus.Failure))
        runCurrent()
        assertEquals("DIRECT-camera", setup.await()?.ssid)
    }

    @Test
    fun wifiWithoutManualMtuNegotiationKeepsExistingSequence() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        runCurrent()
        f.transport.operations.clear()
        val setup = async { f.orchestrator.prepareCameraWifi("A") }
        runCurrent()
        assertEquals("DIRECT-camera", setup.await()?.ssid)
        assertTrue(f.transport.operations.first().second is BleOperation.Write)
        assertTrue(f.transport.operations.none { it.second is BleOperation.RequestMtu })
    }

    @Test
    fun wifiReceivesOwnCameraStatusWhileStartWriteIsInFlight() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasCameraStatus = true
        f.connect("A")
        runCurrent()
        f.transport.operations.clear()
        f.transport.holdWifiStart = true

        val setup = async { f.orchestrator.prepareCameraWifi("a") }
        runCurrent()
        val ready = byteArrayOf(4, 0, 1, 2, 0)
        f.notify("B", Sony.CAMERA_STATUS_UUID, byteArrayOf(4, 0, 1, 0, 5))
        runCurrent()
        assertFalse(setup.isCompleted)
        f.notify("a", Sony.CAMERA_STATUS_UUID.uppercase(), ready)
        runCurrent()
        f.transport.completeWrite("A", Sony.WIFI_ON_UUID)
        runCurrent()

        assertTrue(setup.isCompleted)
        assertEquals("DIRECT-camera", setup.await()?.ssid)
        assertEquals(
            1,
            f.transport.operations.count { it.second == BleOperation.Read(Sony.CAMERA_STATUS_UUID) })
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun disconnectWhileWaitingForCameraStatusStillReportsTheStage() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasCameraStatus = true
        f.connect("A")
        runCurrent()
        f.transport.holdWifiStart = true

        val setup = async { runCatching { f.orchestrator.prepareCameraWifi("A") } }
        runCurrent()
        f.transport.completeWrite("A", Sony.WIFI_ON_UUID)
        runCurrent()

        f.transport.connected.remove("A")
        f.transport.emit(BleTransportEvent.Disconnected("A", null))
        runCurrent()

        assertEquals(
            WifiRemoteFailure.CameraCredentialsUnavailable,
            (setup.await().exceptionOrNull() as? WifiRemoteConnectException)?.failure,
        )
    }

    @Test
    fun reconnectDiscardsReadyNotificationBufferedDuringWifiStatusRead() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasCameraStatus = true
        f.connect("A")
        runCurrent()
        f.transport.operations.clear()

        val setup = async { runCatching { f.orchestrator.prepareCameraWifi("A") } }
        runCurrent()
        f.transport.holdCameraStatusRead = true
        advanceTimeBy(500)
        runCurrent()
        assertEquals(2, f.transport.operations.count { it.second == BleOperation.Read(Sony.CAMERA_STATUS_UUID) })

        f.notify("A", Sony.CAMERA_STATUS_UUID, byteArrayOf(4, 0, 1, 2, 0))
        runCurrent()
        assertFalse(setup.isCompleted)
        f.transport.connected.remove("A")
        f.transport.emit(BleTransportEvent.Disconnected("A", null))
        f.connect("A")
        runCurrent()

        assertTrue(setup.isCompleted)
        assertTrue(f.transport.operations.none { it.second == BleOperation.Read(Sony.WIFI_SSID_UUID) })
        assertEquals(
            WifiRemoteFailure.CameraCredentialsUnavailable,
            (setup.await().exceptionOrNull() as? WifiRemoteConnectException)?.failure,
        )
    }

    @Test
    fun cancelledMtuWaitNeverStartsCameraWifi() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        runCurrent()
        f.transport.operations.clear()
        f.transport.wifiMtu = 517
        val setup = async { f.orchestrator.prepareCameraWifi("A") }
        runCurrent()
        setup.cancel()
        f.transport.emit(BleTransportEvent.MtuChanged("A", 185, BleOperationStatus.Success))
        runCurrent()
        assertEquals<List<Pair<String, BleOperation>>>(
            listOf("A" to BleOperation.RequestMtu(517)),
            f.transport.operations
        )
    }

    @Test
    fun connectionAndReconnectionStartDiscoveryWithoutAdvancingTime() = runTest {
        val f = Fixture(backgroundScope)
        repeat(2) {
            f.connect("A")
            runCurrent()

            assertEquals("A" to BleOperation.DiscoverServices, f.transport.operations.first())
            assertTrue(f.session("A").isLocationReady)
            assertEquals(0L, testScheduler.currentTime)

            f.transport.connected.remove("A")
            f.transport.emit(BleTransportEvent.Disconnected("A", null))
            runCurrent()
            f.transport.operations.clear()
        }
    }

    @Test
    fun subscribesBeforeLockingAndSupportsCamerasWithoutDd01() = runTest {
        for (hasStatus in listOf(true, false)) {
            val f = Fixture(backgroundScope)
            f.transport.hasLocationStatus = hasStatus
            f.connect("A")
            runCurrent()
            val setup = listOf(
                BleOperation.Write(
                    Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND,
                    Sony.GPS_ENABLE_COMMAND
                ),
                BleOperation.Write(
                    Sony.CHARACTERISTIC_ENABLE_LOCK_GPS_COMMAND,
                    Sony.GPS_ENABLE_COMMAND
                ),
                BleOperation.Read(Sony.CHARACTERISTIC_READ_UUID),
            )
            val expected = if (hasStatus) {
                listOf(
                    BleOperation.Subscribe(
                        Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA,
                        true
                    )
                ) + setup
            } else setup
            assertEquals(expected, f.transport.operations.map { it.second }.drop(1).dropLast(1))
            assertTrue(f.session("A").isLocationReady)
            f.orchestrator.shutdownAll()
        }
    }

    @Test
    fun advertisedLegacyVersionSkipsLockWritesEvenWhenBothCharacteristicsExist() = runTest {
        val f = Fixture(backgroundScope, SonyAdvertisement.LOCATION_WITHOUT_LOCK)
        repeat(2) {
            f.connect("A")
            runCurrent()
            assertTrue(f.session("A").isLocationReady)
            assertTrue(f.transport.locationSetupWrites().isEmpty())
            f.fix()
            runCurrent()
            assertTrue(f.transport.locationWrites().isNotEmpty())
            f.transport.connected.remove("A")
            f.transport.emit(BleTransportEvent.Disconnected("A", null))
            runCurrent()
            f.transport.operations.clear()
        }
    }

    @Test
    fun missingLockCharacteristicsUseFallbackOnlyWithoutAKnownLockingVersion() = runTest {
        for (version in listOf(null, 0x6600, SonyAdvertisement.LOCATION_WITH_LOCK)) {
            val f = Fixture(backgroundScope, version)
            f.transport.hasLocationEnable = false
            f.connect("A")
            runCurrent()
            assertEquals(version != SonyAdvertisement.LOCATION_WITH_LOCK, f.session("A").isLocationReady)
            assertTrue(f.transport.locationSetupWrites().isEmpty())
            f.orchestrator.shutdownAll()
        }
    }

    @Test
    fun failedLocationSetupReleasesOnlyAnAcquiredLock() = runTest {
        for (rejectedStep in listOf(
            Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND,
            Sony.CHARACTERISTIC_ENABLE_LOCK_GPS_COMMAND,
        )) {
            val f = Fixture(backgroundScope, SonyAdvertisement.LOCATION_WITH_LOCK)
            f.transport.rejectedLocationSetup = rejectedStep
            f.connect("A")
            runCurrent()
            assertEquals(BleSessionPhase.Error, f.session("A").phase)
            assertFalse(f.source.active)
            val acquire = BleOperation.Write(Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND, Sony.GPS_ENABLE_COMMAND)
            val expected = if (rejectedStep == Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND) {
                listOf(acquire)
            } else {
                listOf(
                    acquire,
                    BleOperation.Write(rejectedStep, Sony.GPS_ENABLE_COMMAND),
                    BleOperation.Write(Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND, Sony.LOCATION_LOCK_RELEASE_COMMAND),
                )
            }
            assertEquals(expected, f.transport.locationSetupWrites())
            f.orchestrator.shutdownAll()
        }
    }

    @Test
    fun transmissionNotificationWaitsForFirstLocationAndDoesNotRepeatForGpsUpdates() = runTest {
        val f = Fixture(backgroundScope)
        val updates = mutableListOf<Int>()
        TransmissionNotificationCoordinator(
            backgroundScope,
            f.orchestrator.sessions,
            f.orchestrator.locationManager.isTransmitting,
            publisher = object : TransmissionNotificationCoordinator.Publisher {
                override suspend fun show(cameraCount: Int) {
                    updates += cameraCount
                }

                override fun showIdle() {
                    updates += 0
                }
            },
        ).start()
        f.connect("A")
        runCurrent()
        assertTrue(f.session("A").isLocationReady)
        assertTrue(f.source.active)
        advanceTimeBy(Sony.LOCATION_UPDATE_INTERVAL_MS * 2)
        runCurrent()
        assertTrue(f.transport.locationWrites().isEmpty())
        assertEquals(listOf(0), updates)

        f.fix()
        runCurrent()
        assertEquals(1, f.transport.locationWrites().size)
        assertEquals(listOf(0, 1), updates)

        f.fix()
        advanceTimeBy(Sony.LOCATION_UPDATE_INTERVAL_MS * 2)
        runCurrent()
        assertTrue(f.transport.locationWrites().size > 1)
        assertEquals(listOf(0, 1), updates)

        f.transport.emit(BleTransportEvent.Disconnected("A", null))
        runCurrent()
        assertEquals(listOf(0, 1, 0), updates)
    }

    @Test
    fun captureUsesTheBluetoothShutterSequenceAndRejectsAnOverlappingPress() = runTest {
        val f = Fixture(backgroundScope)
        val shutter: ShutterControls = f.orchestrator
        assertFalse(shutter.capture("A"))
        f.connect("A")
        runCurrent()
        f.notify("A", Sony.REMOTE_STATUS_UUID, byteArrayOf(2, 0xA0.toByte(), 0))
        runCurrent()
        f.transport.operations.clear()
        assertTrue(shutter.capture("A"))
        assertFalse(shutter.capture("A"))
        runCurrent()
        val firstPress = f.transport.remoteWrites().single().second as BleOperation.Write
        assertTrue(firstPress.value.contentEquals(Sony.HALF_SHUTTER_DOWN_COMMAND))
        f.orchestrator.shutdownAll()
    }

    @Test
    fun disabledStatusKeepsWarningWhileGpsAndShutterContinue() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        runCurrent()
        f.fix()
        f.notify("A", Sony.REMOTE_STATUS_UUID, byteArrayOf(2, 0xA0.toByte(), 0))
        runCurrent()
        assertTrue(f.orchestrator.locationManager.isTransmitting.value)
        f.notify(
            "a",
            Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA.uppercase(),
            byteArrayOf(3, 1, 2, 0)
        )
        runCurrent()
        assertTrue(f.session("A").locationDisabledByCamera)
        assertTrue(f.session("A").remoteFeatureActive)
        assertTrue(f.transport.isConnected("A"))
        assertTrue(f.orchestrator.locationManager.isActive.value)
        assertTrue(f.orchestrator.locationManager.isTransmitting.value)
        assertFalse(f.transport.operations.any { (_, op) ->
            op is BleOperation.Write && op.characteristicUuid == Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND &&
                    op.value.contentEquals(byteArrayOf(0))
        })
        val sent = f.transport.locationWrites().size
        advanceTimeBy(Sony.LOCATION_UPDATE_INTERVAL_MS * 2)
        runCurrent()
        assertTrue(f.transport.locationWrites().size > sent)
        assertTrue(f.source.active)
        assertTrue(f.orchestrator.triggerRemoteShutter("A"))
        runCurrent()
        assertTrue(f.transport.operations.any { (_, op) ->
            op is BleOperation.Write && op.characteristicUuid == Sony.REMOTE_CHARACTERISTIC_UUID &&
                    op.value.contentEquals(Sony.FULL_SHUTTER_DOWN_COMMAND)
        })
    }

    @Test
    fun disabledStatusDoesNotExcludeEitherCameraFromTransmission() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        f.connect("B")
        runCurrent()
        f.fix()
        runCurrent()
        f.notify("A", Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA, byteArrayOf(3, 1, 2, 0))
        runCurrent()
        assertTrue(f.source.active)
        assertEquals(setOf("A", "B"), f.orchestrator.registry.readyIdentifiers())
        f.transport.operations.clear()
        advanceTimeBy(Sony.LOCATION_UPDATE_INTERVAL_MS)
        runCurrent()
        assertEquals(setOf("A", "B"), f.transport.locationWrites().map { it.first }.toSet())
    }

    @Test
    fun disabledStatusDuringConfigReadOrUnlockDoesNotSkipGpsSetup() = runTest {
        for (duringRead in listOf(true, false)) {
            val f = Fixture(backgroundScope)
            f.transport.holdReads = duringRead
            f.transport.holdGpsUnlockWrites = !duringRead
            f.connect("A")
            runCurrent()
            f.notify(
                "A",
                Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA,
                Sony.LOCATION_TRANSFER_DISABLED
            )
            runCurrent()
            assertTrue(f.session("A").locationDisabledByCamera)
            assertFalse(f.source.active) // The handshake must still finish first.
            if (duringRead) {
                f.transport.completeRead("A")
            } else {
                f.transport.holdGpsUnlockWrites = false
                f.transport.completeWrite("A", Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND)
            }
            runCurrent()
            assertTrue(f.session("A").isLocationReady)
            assertTrue(f.session("A").locationDisabledByCamera)
            assertTrue(f.source.active)
            val gpsWrites =
                f.transport.operations.map { it.second }.filterIsInstance<BleOperation.Write>()
                    .filter {
                        it.characteristicUuid in setOf(
                            Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND,
                            Sony.CHARACTERISTIC_ENABLE_LOCK_GPS_COMMAND,
                        )
                    }
            assertEquals(
                listOf(
                    BleOperation.Write(
                        Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND,
                        Sony.GPS_ENABLE_COMMAND
                    ),
                    BleOperation.Write(
                        Sony.CHARACTERISTIC_ENABLE_LOCK_GPS_COMMAND,
                        Sony.GPS_ENABLE_COMMAND
                    ),
                ), gpsWrites
            )
            f.fix()
            runCurrent()
            assertEquals(1, f.transport.locationWrites().size)
            f.transport.connected.remove("A")
            f.transport.emit(BleTransportEvent.Disconnected("A", null))
            runCurrent()
            assertFalse(f.source.active)
            f.transport.holdReads = false
            f.connect("A")
            runCurrent()
            assertFalse(f.session("A").locationDisabledByCamera)
            assertTrue(f.session("A").isLocationReady)
            f.orchestrator.shutdownAll()
        }
    }

    @Test
    fun lateAndDuplicateStatusNotificationsOnlyUpdateTheWarning() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        runCurrent()
        f.fix()
        runCurrent()
        f.transport.operations.clear()
        for (disabled in listOf(true, true, false, false, true)) {
            f.notify(
                "A", Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA,
                if (disabled) Sony.LOCATION_TRANSFER_DISABLED else Sony.LOCATION_TRANSFER_AVAILABLE
            )
            runCurrent()
            assertEquals(disabled, f.session("A").locationDisabledByCamera)
            assertTrue(f.session("A").isLocationReady)
            assertTrue(f.source.active)
            assertTrue(f.orchestrator.locationManager.isTransmitting.value)
            // No lock release, repeated handshake, or immediate extra GPS packet.
            assertTrue(f.transport.operations.isEmpty())
        }
        advanceTimeBy(Sony.LOCATION_UPDATE_INTERVAL_MS)
        runCurrent()
        assertEquals(1, f.transport.locationWrites().size)
    }

    @Test
    fun availableStatusDuringSetupDoesNotRestartOrPrematurelyCompleteTheHandshake() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.holdReads = true
        f.connect("A")
        runCurrent()
        for (value in listOf(Sony.LOCATION_TRANSFER_DISABLED, Sony.LOCATION_TRANSFER_AVAILABLE)) {
            f.notify("A", Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA, value)
            runCurrent()
        }
        assertFalse(f.session("A").locationDisabledByCamera)
        assertFalse(f.source.active)
        assertFalse(f.session("A").isLocationReady)
        f.transport.completeRead("A")
        runCurrent()
        assertTrue(f.source.active)
        assertEquals(1, f.transport.operations.count { (_, op) -> op is BleOperation.Read })
    }

    @Test
    fun ignoresUnknownPayloadsOtherCharacteristicsAndNotificationsAfterDisconnect() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        runCurrent()
        for (payload in listOf(
            byteArrayOf(),
            byteArrayOf(3, 1, 2),
            byteArrayOf(3, 1, 2, 1),
            byteArrayOf(3, 1, 2, 0, 0)
        )) {
            f.notify("A", Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA, payload)
        }
        f.notify("A", Sony.CHARACTERISTIC_READ_UUID, byteArrayOf(3, 1, 2, 0))
        runCurrent()
        assertFalse(f.session("A").locationDisabledByCamera)
        f.transport.connected.remove("A")
        f.transport.emit(BleTransportEvent.Disconnected("A", null))
        f.notify("A", Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA, byteArrayOf(3, 1, 2, 0))
        runCurrent()
        assertTrue(f.orchestrator.sessions.value.isEmpty())
    }

    @Test
    fun disabledStatusDoesNotDropParkedLocationPacketsOrRemoteCommands() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        runCurrent()
        f.transport.holdLocationWrites = true
        f.fix()
        runCurrent()
        assertEquals(1, f.transport.locationWrites().size) // in flight, cannot recall
        advanceTimeBy(Sony.LOCATION_UPDATE_INTERVAL_MS)
        runCurrent() // second location packet is now parked behind the first
        f.notify("A", Sony.REMOTE_STATUS_UUID, byteArrayOf(2, 1, 1))
        runCurrent()
        assertTrue(f.orchestrator.triggerRemoteShutter("A"))
        f.notify("A", Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA, byteArrayOf(3, 1, 2, 0))
        runCurrent()
        f.transport.completeWrite("A", Sony.CHARACTERISTIC_UUID)
        runCurrent()
        assertEquals(2, f.transport.locationWrites().size)
        f.transport.completeWrite("A", Sony.CHARACTERISTIC_UUID)
        runCurrent()
        assertTrue(f.transport.operations.any { (_, op) ->
            op is BleOperation.Write && op.characteristicUuid == Sony.REMOTE_CHARACTERISTIC_UUID
        })
    }

    @Test
    fun readsCameraSettingsAfterHandshakeWithoutWritingDefaultsOrRestartingSetup() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasAutoCorrection = true
        f.transport.settingValues[Sony.AUTO_TIME_CORRECTION_UUID] = byteArrayOf(1)
        f.connect("A")
        runCurrent()
        assertEquals(true, f.session("A").autoTimeCorrection.enabled)
        assertEquals(false, f.session("A").autoAreaAdjustment.enabled)
        assertEquals(true, f.session("A").autoTimeCorrection.supported)
        assertEquals(true, f.session("A").autoAreaAdjustment.supported)
        assertEquals(BleSessionPhase.Transmitting, f.session("A").phase)
        assertEquals(1, f.transport.operations.count { (_, op) ->
            op is BleOperation.Read && op.characteristicUuid == Sony.CHARACTERISTIC_READ_UUID
        })
        assertTrue(f.transport.operations.takeLast(2).all { (_, op) ->
            op is BleOperation.Read && CameraAutoCorrectionSetting.fromUuid(op.characteristicUuid) != null
        })
        assertTrue(f.transport.operations.none { (_, op) ->
            op is BleOperation.Write && CameraAutoCorrectionSetting.fromUuid(op.characteristicUuid) != null
        })
    }

    @Test
    fun readOnlySettingStaysUnsupportedWhileWritableSettingIsAvailable() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasAutoCorrection = true
        f.transport.readOnlySettings += Sony.AUTO_TIME_CORRECTION_UUID
        f.connect("A")
        runCurrent()

        assertEquals(false, f.session("A").autoTimeCorrection.supported)
        assertEquals(null, f.session("A").autoTimeCorrection.enabled)
        assertEquals(true, f.session("A").autoAreaAdjustment.supported)
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Time, true)
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Area, true)
        runCurrent()

        assertTrue(f.transport.operations.none { (_, op) ->
            (op is BleOperation.Read && op.characteristicUuid == Sony.AUTO_TIME_CORRECTION_UUID) ||
                    (op is BleOperation.Write && op.characteristicUuid == Sony.AUTO_TIME_CORRECTION_UUID)
        })
        assertEquals(true, f.session("A").autoAreaAdjustment.enabled)
    }

    @Test
    fun writableSettingIsNotExposedUntilCameraReturnsAValidValue() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasAutoCorrection = true
        f.transport.holdSettingReads = true
        f.connect("A")
        runCurrent()

        assertTrue(f.session("A").autoTimeCorrection.pending)
        assertEquals(null, f.session("A").autoTimeCorrection.supported)
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Time, true)
        runCurrent()
        assertTrue(f.transport.operations.none { (_, op) ->
            op is BleOperation.Write && CameraAutoCorrectionSetting.fromUuid(op.characteristicUuid) != null
        })

        f.transport.holdSettingReads = false
        f.transport.emit(
            BleTransportEvent.CharacteristicRead(
                "A", Sony.AUTO_TIME_CORRECTION_UUID, byteArrayOf(1), BleOperationStatus.Success,
            )
        )
        runCurrent()
        assertEquals(true, f.session("A").autoTimeCorrection.supported)
        assertEquals(true, f.session("A").autoTimeCorrection.enabled)
        assertEquals(true, f.session("A").autoAreaAdjustment.supported)
    }

    @Test
    fun failedRefreshPreservesSupportedSettingAndLastConfirmedValue() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasAutoCorrection = true
        f.transport.settingValues[Sony.AUTO_TIME_CORRECTION_UUID] = byteArrayOf(1)
        f.connect("A")
        runCurrent()

        f.transport.failSettingReads = true
        f.orchestrator.refreshAutoCorrectionSettings("A")
        runCurrent()
        assertEquals(true, f.session("A").autoTimeCorrection.supported)
        assertEquals(true, f.session("A").autoTimeCorrection.enabled)
        assertTrue(f.session("A").autoTimeCorrection.failed)
        assertFalse(f.session("A").autoTimeCorrection.pending)

        f.transport.failSettingReads = false
        f.transport.settingValues[Sony.AUTO_TIME_CORRECTION_UUID] = byteArrayOf(0)
        f.orchestrator.refreshAutoCorrectionSettings("A")
        runCurrent()
        assertEquals(false, f.session("A").autoTimeCorrection.enabled)
        assertFalse(f.session("A").autoTimeCorrection.failed)
    }

    @Test
    fun settingsWaitForAcknowledgementAndRetainConfirmedValueOnFailure() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasAutoCorrection = true
        f.connect("A")
        f.connect("B")
        runCurrent()
        f.transport.holdSettingWrites = true
        f.orchestrator.setAutoCorrectionSetting("a", CameraAutoCorrectionSetting.Time, true)
        f.orchestrator.setAutoCorrectionSetting("a", CameraAutoCorrectionSetting.Time, true)
        runCurrent()
        assertEquals(false, f.session("A").autoTimeCorrection.enabled)
        assertTrue(f.session("A").autoTimeCorrection.pending)
        val writes = f.transport.operations.map { it.second }.filterIsInstance<BleOperation.Write>()
            .filter { it.characteristicUuid == Sony.AUTO_TIME_CORRECTION_UUID }
        assertEquals(1, writes.size)
        assertTrue(writes.single().value.contentEquals(byteArrayOf(1)))
        f.transport.completeWrite("A", Sony.AUTO_TIME_CORRECTION_UUID)
        runCurrent()
        assertEquals(true, f.session("A").autoTimeCorrection.enabled)
        assertEquals(false, f.session("B").autoTimeCorrection.enabled)
        assertFalse(f.session("A").autoTimeCorrection.pending)
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Time, false)
        runCurrent()
        assertTrue(
            (f.transport.operations.last().second as BleOperation.Write).value.contentEquals(
                byteArrayOf(0)
            )
        )
        f.transport.emit(
            BleTransportEvent.CharacteristicWritten(
                "A", Sony.AUTO_TIME_CORRECTION_UUID, BleOperationStatus.AuthError,
            )
        )
        runCurrent()
        assertEquals(true, f.session("A").autoTimeCorrection.enabled)
        assertTrue(f.session("A").autoTimeCorrection.failed)
        assertEquals(BleSessionPhase.Transmitting, f.session("A").phase)
    }

    @Test
    fun unsupportedAndMalformedSettingsStayUnknownAndCanBeRefreshed() = runTest {
        val f = Fixture(backgroundScope)
        f.connect("A")
        runCurrent()
        assertEquals(false, f.session("A").autoTimeCorrection.supported)
        val count = f.transport.operations.size
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Time, true)
        runCurrent()
        assertEquals(count, f.transport.operations.size)
        f.transport.hasAutoCorrection = true
        for (bytes in listOf(byteArrayOf(), byteArrayOf(2), byteArrayOf(1, 0))) {
            f.transport.settingValues[Sony.AUTO_TIME_CORRECTION_UUID] = bytes
            f.orchestrator.refreshAutoCorrectionSettings("A")
            runCurrent()
            assertEquals(null, f.session("A").autoTimeCorrection.enabled)
            assertTrue(f.session("A").autoTimeCorrection.supported != true)
            assertTrue(f.session("A").autoTimeCorrection.failed)
        }
        f.transport.settingValues[Sony.AUTO_TIME_CORRECTION_UUID] = byteArrayOf(1)
        f.orchestrator.refreshAutoCorrectionSettings("A")
        runCurrent()
        assertEquals(true, f.session("A").autoTimeCorrection.enabled)
        assertFalse(f.session("A").autoTimeCorrection.failed)
    }

    @Test
    fun timeoutClearsBusyAndDisconnectPreventsOldWritesUpdatingReconnectedCamera() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasAutoCorrection = true
        f.connect("A")
        runCurrent()
        f.transport.holdSettingWrites = true
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Area, true)
        runCurrent()
        advanceTimeBy(15_001)
        runCurrent()
        assertTrue(f.session("A").autoAreaAdjustment.failed)
        assertFalse(f.session("A").autoAreaAdjustment.pending)
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Area, true)
        runCurrent()
        f.transport.connected.remove("A")
        f.transport.emit(BleTransportEvent.Disconnected("A", null))
        runCurrent()
        assertTrue(f.orchestrator.sessions.value.isEmpty())
        f.connect("A")
        runCurrent()
        f.transport.completeWrite("A", Sony.AUTO_AREA_ADJUSTMENT_UUID)
        runCurrent()
        assertEquals(false, f.session("A").autoAreaAdjustment.enabled)
        assertFalse(f.session("A").autoAreaAdjustment.pending)
    }

    @Test
    fun cameraSettingsRemainEditableWithLocationLinkingDisabled() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasAutoCorrection = true
        f.connect("A")
        runCurrent()
        f.notify("A", Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA, byteArrayOf(3, 1, 2, 0))
        runCurrent()
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Area, true)
        runCurrent()
        assertEquals(true, f.session("A").autoAreaAdjustment.enabled)
        assertTrue(f.session("A").locationDisabledByCamera)
        assertTrue(f.source.active)
    }

    @Test
    fun failedReadsAndWritesThatCannotStartLeaveTheHandshakeReadyAndAllowRetry() = runTest {
        val f = Fixture(backgroundScope)
        f.transport.hasAutoCorrection = true
        f.transport.failSettingReads = true
        f.connect("A")
        runCurrent()
        assertEquals(BleSessionPhase.Transmitting, f.session("A").phase)
        assertTrue(f.session("A").autoTimeCorrection.failed)
        assertEquals(null, f.session("A").autoTimeCorrection.enabled)
        assertEquals(null, f.session("A").autoTimeCorrection.supported)
        f.transport.failSettingReads = false
        f.orchestrator.refreshAutoCorrectionSettings("A")
        runCurrent()
        assertEquals(false, f.session("A").autoTimeCorrection.enabled)
        f.transport.rejectSettingWrites = true
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Time, true)
        runCurrent()
        assertFalse(f.session("A").autoTimeCorrection.pending)
        assertTrue(f.session("A").autoTimeCorrection.failed)
        assertEquals(false, f.session("A").autoTimeCorrection.enabled)
        f.transport.rejectSettingWrites = false
        f.orchestrator.setAutoCorrectionSetting("A", CameraAutoCorrectionSetting.Time, true)
        runCurrent()
        assertEquals(true, f.session("A").autoTimeCorrection.enabled)
        assertFalse(f.session("A").autoTimeCorrection.failed)
    }

    @Test
    fun cc09AvailabilityDoesNotControlBluetoothRemoteOrSuppressProbes() = runTest {
        val f = Fixture(backgroundScope)
        f.dao.remoteEnabled = true
        f.transport.hasCameraStatus = true
        f.connect("A")
        runCurrent()
        assertFalse(f.session("A").remoteFeatureActive)
        assertTrue(f.transport.operations.none { (_, op) ->
            op == BleOperation.Subscribe(Sony.CAMERA_STATUS_UUID, true) ||
                    op == BleOperation.Read(Sony.CAMERA_STATUS_UUID)
        })
        f.notify("A", Sony.CAMERA_STATUS_UUID, byteArrayOf(3, 0, 3, 1))
        runCurrent()
        assertFalse(f.session("A").remoteFeatureActive)
        advanceTimeBy(501)
        runCurrent()
        assertTrue(f.transport.remoteWrites().isNotEmpty())
        assertTrue(f.session("A").remoteFeatureActive)
        f.notify("A", Sony.CAMERA_STATUS_UUID, byteArrayOf(3, 0, 3, 0))
        runCurrent()
        assertTrue(f.session("A").remoteFeatureActive)
        assertTrue(f.session("A").isLocationReady)
    }

    @Test
    fun remoteWriteFailureResumesProbesAndRecoversWithoutCc09Notifications() = runTest {
        val f = Fixture(backgroundScope)
        f.dao.remoteEnabled = true
        f.transport.hasCameraStatus = true
        f.connect("A")
        runCurrent()
        advanceTimeBy(501)
        runCurrent()
        assertTrue(f.session("A").remoteFeatureActive)
        f.transport.failRemoteWrites = true
        assertTrue(f.orchestrator.triggerRemoteShutter("A"))
        runCurrent()
        assertFalse(f.session("A").remoteFeatureActive)
        f.transport.operations.clear()
        advanceTimeBy(3_501)
        runCurrent()
        assertTrue(f.transport.remoteWrites().size >= 2)
        assertFalse(f.session("A").remoteFeatureActive)
        f.transport.failRemoteWrites = false
        advanceTimeBy(3_000)
        runCurrent()
        assertTrue(f.session("A").remoteFeatureActive)
        f.transport.operations.clear()
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(f.transport.remoteWrites().isEmpty())
    }

    @Test
    fun ff02RefusalResumesProbesEvenWhenCc09ReportsAvailable() = runTest {
        val f = Fixture(backgroundScope)
        f.dao.remoteEnabled = true
        f.transport.hasCameraStatus = true
        f.connect("A")
        runCurrent()
        advanceTimeBy(501)
        runCurrent()
        assertTrue(f.session("A").remoteFeatureActive)
        f.transport.failRemoteWrites = true
        f.notify("A", Sony.REMOTE_STATUS_UUID, byteArrayOf(2, 0xC3.toByte(), 0))
        f.notify("A", Sony.CAMERA_STATUS_UUID, byteArrayOf(3, 0, 3, 1))
        runCurrent()
        assertFalse(f.session("A").remoteFeatureActive)
        f.transport.operations.clear()
        advanceTimeBy(501)
        runCurrent()
        assertTrue(f.transport.remoteWrites().isNotEmpty())
        f.orchestrator.setRemoteMonitoring("A", false)
        f.transport.operations.clear()
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(f.transport.remoteWrites().isEmpty())
    }

    private class Fixture(scope: CoroutineScope, protocolVersion: Int? = null) {
        val source = FakeSource()
        val transport = FakeTransport()
        val dao = FakeDao()
        val orchestrator =
            CameraSessionOrchestrator(transport, source, dao, scope, protocolVersionFor = { protocolVersion })
                .also { it.start() }

        fun connect(id: String) {
            transport.connected.add(id)
            transport.emit(BleTransportEvent.Connected(id))
        }

        fun session(id: String) = orchestrator.registry.get(id)!!
        fun notify(id: String, uuid: String, bytes: ByteArray) =
            transport.emit(BleTransportEvent.CharacteristicChanged(id, uuid, bytes))

        fun fix() {
            source.channel.trySend(
                GeoLocation(
                    52.52,
                    13.405,
                    5.0,
                    Clock.System.now().toEpochMilliseconds()
                )
            )
        }
    }

    private class FakeSource : LocationSource {
        val channel = Channel<GeoLocation>(Channel.UNLIMITED)
        override val locations = channel.receiveAsFlow()
        var active = false
        override fun start(): Boolean {
            active = true; return true
        }

        override fun stop() {
            active = false
        }

        override fun hasPreciseAuthorization() = true
    }

    private class FakeTransport : BlePeripheralTransport {
        val channel = Channel<BleTransportEvent>(Channel.UNLIMITED)
        override val events = channel.receiveAsFlow()
        val connected = mutableSetOf<String>()
        val operations = mutableListOf<Pair<String, BleOperation>>()
        var hasLocationStatus = true
        var hasCameraStatus = false
        var hasTimeResult = false
        var timeWriteStatus = BleOperationStatus.Success
        var rejectTimeWrite = false
        var holdTimeWrite = false
        var failRemoteWrites = false
        var hasAutoCorrection = false
        val readOnlySettings = mutableSetOf<String>()
        var holdSettingWrites = false
        var rejectSettingWrites = false
        var failSettingReads = false
        var holdSettingReads = false
        val settingValues = mutableMapOf<String, ByteArray>()
        var holdReads = false
        var holdLocationWrites = false
        var holdGpsUnlockWrites = false
        var holdWifiStart = false
        var holdCameraStatusRead = false
        var hasLocationEnable = true
        var rejectedLocationSetup: String? = null
        var wifiMtu: Int? = null
        override fun wifiMtuRequest(identifier: String) = wifiMtu
        override fun initiateMtuRequest(identifier: String, mtu: Int): Boolean {
            operations += identifier to BleOperation.RequestMtu(mtu)
            return true
        }
        fun emit(event: BleTransportEvent) {
            channel.trySend(event)
        }

        fun locationWrites() = operations.filter { (_, op) ->
            op is BleOperation.Write && op.characteristicUuid == Sony.CHARACTERISTIC_UUID
        }

        fun locationSetupWrites() = operations.mapNotNull { (_, op) ->
            (op as? BleOperation.Write)?.takeIf {
                it.characteristicUuid == Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND ||
                    it.characteristicUuid == Sony.CHARACTERISTIC_ENABLE_LOCK_GPS_COMMAND
            }
        }

        fun remoteWrites() = operations.filter { (_, op) ->
            op is BleOperation.Write && op.characteristicUuid == Sony.REMOTE_CHARACTERISTIC_UUID
        }

        override fun isConnected(identifier: String) = identifier in connected
        override fun hasCharacteristic(identifier: String, characteristicUuid: String) =
            if (characteristicUuid == Sony.CAMERA_STATUS_UUID) hasCameraStatus
            else if (characteristicUuid == Sony.CHARACTERISTIC_ENABLE_LOCK_GPS_COMMAND) hasLocationEnable
            else if (characteristicUuid == Sony.CAMERA_SUPPORT_UUID) false
            else if (characteristicUuid == Sony.INITIAL_SETTING_RESULT_UUID) hasTimeResult
            else if (CameraAutoCorrectionSetting.fromUuid(characteristicUuid) != null) hasAutoCorrection
            else characteristicUuid != Sony.CHARACTERISTIC_LOCATION_ENABLED_IN_CAMERA || hasLocationStatus

        override fun supportsWriteWithResponse(identifier: String, characteristicUuid: String) =
            hasCharacteristic(
                identifier,
                characteristicUuid
            ) && characteristicUuid !in readOnlySettings

        override fun initiateDiscoverServices(identifier: String): Boolean {
            operations += identifier to BleOperation.DiscoverServices
            emit(BleTransportEvent.ServicesDiscovered(identifier, true))
            return true
        }

        override fun initiateRead(identifier: String, characteristicUuid: String): Boolean {
            operations += identifier to BleOperation.Read(characteristicUuid)
            if (characteristicUuid == Sony.CAMERA_STATUS_UUID) {
                if (holdCameraStatusRead) return true
                emit(
                    BleTransportEvent.CharacteristicRead(
                        identifier, characteristicUuid, byteArrayOf(4, 0, 1, 0, 0),
                        BleOperationStatus.Success,
                    )
                )
                return true
            }
            val credential = when (characteristicUuid) {
                Sony.WIFI_SSID_UUID -> "DIRECT-camera"
                Sony.WIFI_PASSWORD_UUID -> "password"
                Sony.WIFI_BSSID_UUID -> ""
                else -> null
            }
            if (credential != null) {
                emit(
                    BleTransportEvent.CharacteristicRead(
                        identifier,
                        characteristicUuid,
                        byteArrayOf(3, 0, 0) + credential.encodeToByteArray(),
                        BleOperationStatus.Success
                    )
                )
                return true
            }
            if (CameraAutoCorrectionSetting.fromUuid(characteristicUuid) != null) {
                if (holdSettingReads) return true
                emit(
                    BleTransportEvent.CharacteristicRead(
                        identifier, characteristicUuid,
                        settingValues[characteristicUuid] ?: byteArrayOf(0),
                        if (failSettingReads) BleOperationStatus.Failure else BleOperationStatus.Success
                    )
                )
            } else if (!holdReads) completeRead(identifier)
            return true
        }

        fun completeRead(id: String) = emit(
            BleTransportEvent.CharacteristicRead(
                id,
                Sony.CHARACTERISTIC_READ_UUID,
                byteArrayOf(0, 0, 0, 0, 2),
                BleOperationStatus.Success,
            )
        )

        override fun initiateWrite(
            identifier: String,
            characteristicUuid: String,
            value: ByteArray
        ): Boolean {
            operations += identifier to BleOperation.Write(characteristicUuid, value)
            if (holdWifiStart && characteristicUuid == Sony.WIFI_ON_UUID) return true
            if (characteristicUuid == rejectedLocationSetup) return false
            if (characteristicUuid == Sony.TIME_SYNC_CHARACTERISTIC_UUID) {
                if (rejectTimeWrite) return false
                if (!holdTimeWrite) emit(
                    BleTransportEvent.CharacteristicWritten(
                        identifier,
                        characteristicUuid,
                        timeWriteStatus
                    )
                )
                return true
            }
            if (rejectSettingWrites && CameraAutoCorrectionSetting.fromUuid(characteristicUuid) != null) return false
            if (holdSettingWrites && CameraAutoCorrectionSetting.fromUuid(characteristicUuid) != null) return true
            if (holdGpsUnlockWrites && characteristicUuid == Sony.CHARACTERISTIC_ENABLE_UNLOCK_GPS_COMMAND) return true
            if (!holdLocationWrites || characteristicUuid != Sony.CHARACTERISTIC_UUID) completeWrite(
                identifier,
                characteristicUuid
            )
            return true
        }

        fun completeWrite(id: String, uuid: String) =
            emit(
                BleTransportEvent.CharacteristicWritten(
                    id, uuid,
                    if (failRemoteWrites && uuid == Sony.REMOTE_CHARACTERISTIC_UUID)
                        BleOperationStatus.Failure else BleOperationStatus.Success
                )
            )

        override fun initiateSubscribe(
            identifier: String,
            characteristicUuid: String,
            enable: Boolean
        ): Boolean {
            operations += identifier to BleOperation.Subscribe(characteristicUuid, enable)
            emit(
                BleTransportEvent.SubscriptionChanged(
                    identifier,
                    characteristicUuid,
                    enable,
                    BleOperationStatus.Success
                )
            )
            return true
        }
    }

    private class FakeDao : CameraDeviceDAO {
        var remoteEnabled = false
        override suspend fun getAllCameraDevices() = emptyList<CameraDevice>()
        override fun observeAllDevices() = flowOf(emptyList<CameraDevice>())
        override suspend fun insertDevice(device: CameraDevice) = Unit
        override suspend fun setDeviceName(deviceId: String, name: String, isCustom: Boolean) = Unit
        override suspend fun getDeviceName(address: String): String? = null
        override suspend fun deleteDevice(device: CameraDevice) = Unit
        override suspend fun setDeviceEnabled(deviceId: String, enabled: Boolean) = Unit
        override suspend fun isDeviceAlwaysOnEnabled(address: String) = false
        override suspend fun setAlwaysOnEnabled(deviceId: String, enabled: Boolean) = Unit
        override suspend fun isDeviceEnabled(address: String) = true
        override suspend fun findDeviceEnabled(address: String): Boolean? = true
        override suspend fun getAlwaysOnEnabledDeviceCount() = 0
        override suspend fun setRemoteControlEnabled(deviceId: String, enabled: Boolean) = 0
        override suspend fun isRemoteControlEnabled(address: String) = remoteEnabled
    }
}
