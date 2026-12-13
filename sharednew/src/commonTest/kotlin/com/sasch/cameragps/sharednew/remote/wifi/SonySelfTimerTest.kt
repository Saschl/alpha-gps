package com.sasch.cameragps.sharednew.remote.wifi

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SonySelfTimerTest : WifiLoggingTest() {
    private fun number(value: Long, size: Int) = ByteArray(size) { (value ushr (8 * it)).toByte() }

    /** Drive mode as a camera reports it: u32 values plus its two enumerated forms. */
    private fun driveMode(current: Long, options: List<Long>): ByteArray =
        number(SonyDriveMode.PROPERTY.toLong(), 2) + number(6, 2) + byteArrayOf(0, 1) +
                number(SonyDriveMode.SINGLE, 4) + number(current, 4) + byteArrayOf(2) +
                number(options.size.toLong(), 2) +
                options.fold(byteArrayOf()) { all, option -> all + number(option, 4) } +
                number(0, 2)

    private fun property(code: Int) =
        number(code.toLong(), 2) + number(4, 2) + byteArrayOf(0, 1) +
                number(0, 2) + number(1, 2) + byteArrayOf(0)

    private fun dataset(vararg records: ByteArray) =
        number(records.size.toLong(), 8) + records.fold(byteArrayOf()) { a, b -> a + b }

    private fun opcode(packet: PtpIpPacket) =
        (packet.body[4].toInt() and 255) or ((packet.body[5].toInt() and 255) shl 8)

    private fun requests(transport: Transport, code: Int) = transport.requests.filter {
        it.type == PtpIpPacketType.OPERATION_REQUEST && opcode(it) == code
    }

    /** The value a write sent, in the width the camera's own dataset uses. */
    private fun writtenValues(transport: Transport) = transport.requests
        .filter { it.type == PtpIpPacketType.END_DATA }
        .map { it.body.copyOfRange(4, it.body.size) }

    private inner class Transport(
        var properties: ByteArray,
        var writeCode: Int = 0x2001,
    ) : PtpIpCommandTransport {
        val requests = mutableListOf<PtpIpPacket>()
        val replies = Channel<PtpIpPacket>(Channel.UNLIMITED)

        override suspend fun receive() = replies.receive()

        override suspend fun send(packet: PtpIpPacket) {
            requests += packet
            if (packet.type != PtpIpPacketType.OPERATION_REQUEST) return
            val id = packet.body[6].toInt() and 255
            if (opcode(packet) == SonyDriveMode.GET_ALL) {
                replies.trySend(PtpIpOperations.startData(id, properties.size))
                replies.trySend(PtpIpOperations.endData(id, properties))
            }
            val response = if (opcode(packet) == SonyDriveMode.SET) writeCode else 0x2001
            replies.trySend(PtpIpPacket(7, number(response.toLong(), 2) + number(id.toLong(), 4)))
        }
    }

    private fun ready() = SonyPtpInitializationResult.Ready(
        "4.00", 310,
        SonyExtendedDeviceInfo(300, setOf(SonyDriveMode.PROPERTY), emptySet()),
        PtpDeviceInfo(setOf(0x9209, SonyDriveMode.SET)), null
    )

    @Test
    fun readReportsTheDelaysThisCameraOffersAndUses() = runTest {
        val delays = listOf(SonyDriveMode.SINGLE, 0x38005L, 0x38003L, 0x38004L)
        val transport = Transport(dataset(driveMode(0x38003L, delays)))
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val timer = SonySelfTimer(queue, ready())
        assertEquals(WifiSelfTimerCapability(listOf(2, 5, 10), 5), timer.read())
        assertEquals(5, timer.selectedSeconds)
        assertEquals(1, requests(transport, SonyDriveMode.GET_ALL).size)
        queue.close()
    }

    @Test
    fun camerasWithoutADriveModeNeverWriteOne() = runTest {
        val transport = Transport(dataset(property(0xd296)))
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val withoutProperty =
            SonySelfTimer(queue, ready().copy(extendedInfo = SonyExtendedDeviceInfo(300, emptySet(), emptySet())))
        assertNull(withoutProperty.read())
        assertFalse(withoutProperty.select(5))
        assertTrue(transport.requests.isEmpty())
        // A camera that lists no drive mode gives no delay to select.
        val timer = SonySelfTimer(queue, ready())
        assertNull(timer.read())
        assertFalse(timer.select(5))
        assertEquals(1, requests(transport, SonyDriveMode.GET_ALL).size)
        assertTrue(writtenValues(transport).isEmpty())
        queue.close()
    }

    @Test
    fun selectingAnOfferedDelayWritesItInTheCamerasOwnWidth() = runTest {
        val transport = Transport(
            dataset(driveMode(SonyDriveMode.SINGLE, listOf(SonyDriveMode.SINGLE, 0x38003L)))
        )
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val timer = SonySelfTimer(queue, ready())
        assertEquals(WifiSelfTimerCapability(listOf(5), 0), timer.read())
        assertTrue(timer.select(5))
        assertEquals(5, timer.selectedSeconds)
        val write = requests(transport, SonyDriveMode.SET).single()
        assertContentEquals(
            number(SonyDriveMode.PROPERTY.toLong(), 4), write.body.copyOfRange(10, 14)
        )
        assertContentEquals(number(0x38003L, 4), writtenValues(transport).single())
        queue.close()
    }

    @Test
    fun turningTheBuiltInTimerOffSelectsSingleShot() = runTest {
        val transport = Transport(
            dataset(driveMode(0x38004L, listOf(SonyDriveMode.SINGLE, 0x38004L)))
        )
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val timer = SonySelfTimer(queue, ready())
        assertEquals(10, timer.read()?.selectedSeconds)
        assertTrue(timer.select(0))
        assertEquals(0, timer.selectedSeconds)
        assertContentEquals(number(SonyDriveMode.SINGLE, 4), writtenValues(transport).single())
        assertEquals(1, requests(transport, SonyDriveMode.SET).size)
        queue.close()
    }

    @Test
    fun delaysAndWritesTheCameraRefusesLeaveItUnchanged() = runTest {
        val transport = Transport(
            dataset(driveMode(SonyDriveMode.SINGLE, listOf(SonyDriveMode.SINGLE, 0x38003L)))
        )
        val queue = PtpIpCommandQueue(transport, backgroundScope)
        val timer = SonySelfTimer(queue, ready())
        timer.read()
        assertFalse(timer.select(7))
        assertTrue(requests(transport, SonyDriveMode.SET).isEmpty())

        transport.writeCode = 0x2005
        assertFalse(timer.select(5))
        assertEquals(0, timer.selectedSeconds)
        assertEquals(1, requests(transport, SonyDriveMode.SET).size)

        // A drive mode without enumerated forms tells nothing about what is selectable.
        transport.properties = dataset(driveMode(0x38003L, emptyList()))
        val unlisted = SonySelfTimer(queue, ready())
        assertEquals(WifiSelfTimerCapability(emptyList(), 5), unlisted.read())
        assertFalse(unlisted.select(5))
        assertEquals(1, requests(transport, SonyDriveMode.SET).size)
        queue.close()
    }
}
