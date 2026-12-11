package com.sasch.cameragps.sharednew.bluetooth

object SonyAdvertisement {
    const val COMPANY_ID = 0x012D
    const val LOCATION_WITHOUT_LOCK = 0x6400
    const val LOCATION_WITH_LOCK = 0x6500

    /**
     * Parse the manufacturer data after the company ID. Android returns this
     * payload directly. CoreBluetooth includes the two company ID bytes.
     */
    fun protocolVersion(payload: ByteArray, offset: Int = 0): Int? {
        if (offset !in 0..payload.size || payload.size - offset < 6 ||
            payload[offset] != 0x03.toByte() || payload[offset + 1] != 0x00.toByte()
        ) return null
        val version = ((payload[offset + 2].toInt() and 0xFF) shl 8) or
            (payload[offset + 3].toInt() and 0xFF)
        return version.takeUnless { it == 0 }
    }
}
