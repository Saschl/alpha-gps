package com.sasch.cameragps.sharednew.bluetooth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SonyAdvertisementTest {
    @Test
    fun parsesAndroidPayloadAndIosManufacturerData() {
        val android = byteArrayOf(3, 0, 0x64, 0, 0x45, 0x31)
        val ios = byteArrayOf(0x2D, 1, 3, 0, 0x65, 0, 0x45, 0x31)
        assertEquals(SonyAdvertisement.LOCATION_WITHOUT_LOCK, SonyAdvertisement.protocolVersion(android))
        assertEquals(SonyAdvertisement.LOCATION_WITH_LOCK, SonyAdvertisement.protocolVersion(ios, offset = 2))
    }

    @Test
    fun distinguishesUnknownVersionsFromIncompleteOrUnrelatedAdvertisements() {
        val unknown = byteArrayOf(3, 0, 0x66, 0x81.toByte(), 0x45, 0x31)
        assertEquals(0x6681, SonyAdvertisement.protocolVersion(unknown))
        assertNull(SonyAdvertisement.protocolVersion(unknown.copyOf(5)))
        assertNull(SonyAdvertisement.protocolVersion(unknown.copyOf().apply { this[0] = 4 }))
        assertNull(SonyAdvertisement.protocolVersion(unknown, offset = -1))
    }
}
