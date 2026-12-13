package com.sasch.cameragps.sharednew.remote.wifi

import com.diamondedge.logging.FixedLogLevel
import com.diamondedge.logging.KmLogging
import com.diamondedge.logging.PlatformLogger
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperation
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperationResult
import com.sasch.cameragps.sharednew.bluetooth.transport.BleOperationStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.sasch.cameragps.sharednew.bluetooth.SonyBluetoothConstants as Sony

@OptIn(ExperimentalCoroutinesApi::class)
class SonyWifiBootstrapTest {
    @BeforeTest
    fun silenceLogs() {
        KmLogging.setLoggers()
    }

    @AfterTest
    fun restoreLogs() {
        KmLogging.setLoggers(PlatformLogger(FixedLogLevel(true)))
    }

    private class FakeBle : WifiBootstrapBlePort {
        val operations = mutableListOf<BleOperation>()
        var connected = true
        var ssidReads = 0
        var hasBssid = true
        val statuses = ArrayDeque<ByteArray>()
        var defaultStatus = byteArrayOf()
        var emptySsid = false
        var passwordReads = 0
        var delayPassword = false
        var rejectSubscription = false
        var onStatusRead: () -> Unit = {}
        var onWifiStart: () -> Unit = {}

        override fun isConnected(identifier: String) = connected
        override fun hasCharacteristic(identifier: String, characteristicUuid: String) =
            hasBssid || characteristicUuid != Sony.WIFI_BSSID_UUID

        override suspend fun execute(identifier: String, operation: BleOperation): BleOperationResult {
            operations += operation
            return when (operation) {
                is BleOperation.Read -> when (operation.characteristicUuid) {
                    Sony.CAMERA_STATUS_UUID -> {
                        onStatusRead()
                        BleOperationResult.Success(statuses.removeFirstOrNull() ?: defaultStatus)
                    }
                    Sony.WIFI_SSID_UUID -> {
                        ssidReads++
                        if (emptySsid || ssidReads == 1) BleOperationResult.Failure(
                            BleOperationStatus.Failure
                        ) else BleOperationResult.Success(byteArrayOf(3, 0, 0) + "DIRECT-A6700".encodeToByteArray())
                    }
                    Sony.WIFI_PASSWORD_UUID -> {
                        passwordReads++
                        BleOperationResult.Success(if (delayPassword && passwordReads == 1) byteArrayOf()
                            else byteArrayOf(3, 0, 0) + "secret-pass".encodeToByteArray())
                    }
                    Sony.WIFI_BSSID_UUID -> BleOperationResult.Success("01:02:03:04:05:06".encodeToByteArray())
                    else -> error("Unexpected read")
                }

                is BleOperation.Subscribe -> if (rejectSubscription) {
                    BleOperationResult.Failure(BleOperationStatus.Failure)
                } else BleOperationResult.Success()

                is BleOperation.Write -> {
                    if (operation.characteristicUuid == Sony.WIFI_ON_UUID) onWifiStart()
                    BleOperationResult.Success()
                }
                else -> BleOperationResult.Success()
            }
        }

        fun statusReadCount() =
            operations.count { it == BleOperation.Read(Sony.CAMERA_STATUS_UUID) }
    }

    @Test
    fun bootsThroughGattQueueAndKeepsCredentialsOutOfDiagnostics() = runTest {
        val ble = FakeBle()
        val credentials = SonyWifiBootstrap(ble, credentialPollMs = 10).prepare("camera")!!
        assertEquals("DIRECT-A6700", credentials.ssid)
        assertEquals("secret-pass", credentials.password)
        assertEquals("01:02:03:04:05:06", credentials.bssid)
        assertFalse(credentials.toString().contains(credentials.password))
        assertEquals(listOf(
            Sony.CAMERA_STATUS_UUID, Sony.CAMERA_STATUS_UUID, Sony.WIFI_ON_UUID, Sony.CAMERA_STATUS_UUID,
            Sony.WIFI_SSID_UUID, Sony.WIFI_SSID_UUID, Sony.WIFI_PASSWORD_UUID, Sony.WIFI_BSSID_UUID,
        ), ble.operations.map { when (it) {
            is BleOperation.Read -> it.characteristicUuid
            is BleOperation.Write -> it.characteristicUuid
            is BleOperation.Subscribe -> it.characteristicUuid
            BleOperation.DiscoverServices -> "discover"
            is BleOperation.RequestMtu -> "mtu"
        } })
        assertContentEquals(Sony.WIFI_ON_COMMAND, (ble.operations[2] as BleOperation.Write).value)
    }

    @Test
    fun missingOptionalBssidDoesNotFail() = runTest {
        val ble = FakeBle().apply { hasBssid = false; ssidReads = 1 }
        val credentials = SonyWifiBootstrap(ble).prepare("camera")!!
        assertNull(credentials.bssid)
    }

    @Test
    fun disconnectedCameraCannotStartBootstrap() = runTest {
        val ble = FakeBle().apply { connected = false }
        assertNull(SonyWifiBootstrap(ble).prepare("camera"))
        assertEquals(emptyList(), ble.operations)
    }

    @Test
    fun waitsForWifiStartupAndPasswordReadinessWithoutRepeatingStart() = runTest {
        val ble = FakeBle().apply {
            statuses.addAll(listOf(byteArrayOf(4, 0, 1, 0, 0), byteArrayOf(4, 0, 1, 1, 0), byteArrayOf(4, 0, 1, 2, 0)))
            delayPassword = true
        }
        assertTrue(SonyWifiBootstrap(ble).prepare("camera", Channel<ByteArray>()) != null)
        assertEquals(2, ble.passwordReads)
        assertEquals(1, ble.operations.filterIsInstance<BleOperation.Write>().size)
        val firstCredential = ble.operations.indexOfFirst { it is BleOperation.Read && it.characteristicUuid == Sony.WIFI_SSID_UUID }
        assertEquals(3, ble.operations.take(firstCredential).filterIsInstance<BleOperation.Read>().size)
    }

    @Test
    fun disconnectAndReconnectWhileWaitingForStatusEndsOldAttempt() = runTest {
        val updates = Channel<ByteArray>()
        val ble = FakeBle().apply {
            ssidReads = 1
            statuses.addAll(listOf(wifiStatus(0), wifiStatus(2)))
        }
        val setup = async {
            runCatching { SonyWifiBootstrap(ble).prepare("camera", updates) }
        }
        runCurrent()
        assertEquals(1, ble.operations.filterIsInstance<BleOperation.Write>().size)
        assertFalse(setup.isCompleted)
        val operationsBeforeDisconnect = ble.operations.toList()

        ble.connected = false
        updates.close()
        ble.connected = true
        runCurrent()

        assertTrue(setup.isCompleted)
        val error = setup.await().exceptionOrNull() as? WifiRemoteConnectException
        assertEquals(WifiRemoteFailure.CameraCredentialsUnavailable, error?.failure)
        assertEquals(operationsBeforeDisconnect, ble.operations)
    }

    @Test
    fun disconnectDuringInitialStatusReadEndsAttemptBeforeStart() = runTest {
        val updates = Channel<ByteArray>()
        val ble = FakeBle().apply {
            defaultStatus = wifiStatus(2)
            onStatusRead = { updates.close() }
        }

        assertNull(SonyWifiBootstrap(ble).prepare("camera", updates))
        assertEquals(1, ble.statusReadCount())
        assertTrue(ble.operations.none { it is BleOperation.Write })
    }

    @Test
    fun notificationDuringFallbackReadTakesPriorityOverStaleStatus() = runTest {
        val updates = Channel<ByteArray>(Channel.UNLIMITED)
        val ble = FakeBle().apply {
            ssidReads = 1
            defaultStatus = wifiStatus(1)
            onStatusRead = {
                if (statusReadCount() == 2) updates.trySend(wifiStatus(2))
            }
        }

        assertTrue(SonyWifiBootstrap(ble, credentialPollMs = 10).prepare("camera", updates) != null)
        assertEquals(2, ble.statusReadCount())
    }

    @Test
    fun transientErrorNotificationStopsBeforeCredentialsEvenIfCameraIsOffByNextRead() = runTest {
        val updates = Channel<ByteArray>(Channel.UNLIMITED)
        val ble = FakeBle().apply {
            defaultStatus = wifiStatus(0)
            onWifiStart = {
                updates.trySend(byteArrayOf(4, 0, 1, 0, 5))
                updates.trySend(wifiStatus(0))
            }
        }

        assertNull(SonyWifiBootstrap(ble, credentialPollMs = 10).prepare("camera", updates))
        assertEquals(1, ble.statusReadCount())
        assertEquals(0, ble.ssidReads)
    }

    @Test
    fun unsuccessfulSubscriptionFallsBackToStatusReads() = runTest {
        val updates = Channel<ByteArray>(Channel.UNLIMITED)
        val ble = FakeBle().apply {
            ssidReads = 1
            rejectSubscription = true
            statuses.addAll(listOf(wifiStatus(0), wifiStatus(2)))
            onWifiStart = { updates.trySend(byteArrayOf(4, 0, 1, 0, 5)) }
        }

        assertTrue(SonyWifiBootstrap(ble, credentialPollMs = 10).prepare("camera", updates) != null)
        assertEquals(2, ble.statusReadCount())
    }

    @Test
    fun reconnectWaitsForPreviousShutdownBeforeStartingWifi() = runTest {
        val ble = FakeBle().apply {
            statuses.addAll(listOf(wifiStatus(3), wifiStatus(3), wifiStatus(0), wifiStatus(1), wifiStatus(2)))
        }

        assertTrue(SonyWifiBootstrap(ble, credentialPollMs = 10).prepare("camera") != null)

        val start = ble.operations.indexOfFirst { it is BleOperation.Write }
        assertEquals(3, ble.operations.take(start).filterIsInstance<BleOperation.Read>().size)
        assertEquals(1, ble.operations.filterIsInstance<BleOperation.Write>().size)
    }

    @Test
    fun reconnectRetriesStartAfterShutdownOvertakesFirstCommand() = runTest {
        val ble = FakeBle().apply {
            statuses.addAll(listOf(wifiStatus(2), wifiStatus(3), wifiStatus(3), wifiStatus(0), wifiStatus(1), wifiStatus(2)))
        }

        assertTrue(SonyWifiBootstrap(ble, credentialPollMs = 10).prepare("camera") != null)

        val starts = ble.operations.indices.filter { ble.operations[it] is BleOperation.Write }
        assertEquals(2, starts.size)
        assertEquals(3, ble.operations.subList(starts[0], starts[1]).filterIsInstance<BleOperation.Read>().size)
        assertTrue(ble.operations.take(starts[1]).none {
            it is BleOperation.Read && it.characteristicUuid == Sony.WIFI_SSID_UUID
        })
    }

    @Test
    fun stuckShutdownTimesOutWithoutStartingWifiOrReadingCredentials() = runTest {
        val ble = FakeBle().apply { defaultStatus = wifiStatus(3) }

        assertNull(SonyWifiBootstrap(ble, overallTimeoutMs = 100, credentialPollMs = 10).prepare("camera"))

        assertTrue(ble.operations.none { it is BleOperation.Write })
        assertEquals(0, ble.ssidReads)
    }

    @Test
    fun cancellingShutdownWaitNeverStartsWifi() = runTest {
        val ble = FakeBle().apply { defaultStatus = wifiStatus(3) }
        val job = launch { SonyWifiBootstrap(ble).prepare("camera") }
        runCurrent()

        job.cancel()
        runCurrent()

        assertTrue(job.isCancelled)
        assertTrue(ble.operations.none { it is BleOperation.Write })
        assertEquals(0, ble.ssidReads)
    }

    private fun wifiStatus(state: Int) = byteArrayOf(4, 0, 1, state.toByte(), 0)

    @Test
    fun boundedCredentialFailureAndCancellationNeverRepeatWifiStart() = runTest {
        val ble = FakeBle().apply { emptySsid = true }
        val error = assertFailsWith<WifiRemoteConnectException> {
            SonyWifiBootstrap(ble, overallTimeoutMs = 100, credentialPollMs = 10).prepare("camera")
        }
        assertEquals(WifiRemoteFailure.CameraCredentialsUnavailable, error.failure)
        assertEquals(1, ble.operations.filterIsInstance<BleOperation.Write>().size)
        ble.operations.clear()
        val job = launch { SonyWifiBootstrap(ble).prepare("camera", Channel<ByteArray>()) }
        runCurrent()
        job.cancel()
        runCurrent()
        assertTrue(job.isCancelled)
        assertEquals(1, ble.operations.filterIsInstance<BleOperation.Write>().size)
    }

    @Test
    fun cameraErrorStopsBeforeReadingCredentials() = runTest {
        val ble = FakeBle().apply {
            statuses.addAll(listOf(byteArrayOf(4, 0, 1, 0, 0), byteArrayOf(4, 0, 1, 0, 5)))
        }
        assertNull(SonyWifiBootstrap(ble).prepare("camera"))
        assertEquals(0, ble.ssidReads)
    }
}
