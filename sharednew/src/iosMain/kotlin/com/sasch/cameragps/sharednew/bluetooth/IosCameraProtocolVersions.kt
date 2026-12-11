package com.sasch.cameragps.sharednew.bluetooth

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSData
import platform.Foundation.NSUserDefaults

internal object IosCameraProtocolVersions {
    private fun key(identifier: String) = "sony_protocol_version_${identifier.uppercase()}"

    fun get(identifier: String): Int? =
        NSUserDefaults.standardUserDefaults.integerForKey(key(identifier)).toInt().takeIf { it != 0 }

    @OptIn(ExperimentalForeignApi::class)
    fun recordAdvertisement(identifier: String, data: NSData): Boolean {
        val bytes = data.toByteArray()
        if (bytes.size < 2) return false
        val companyId = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
        if (companyId != SonyAdvertisement.COMPANY_ID) return false
        SonyAdvertisement.protocolVersion(bytes, offset = 2)?.let { version ->
            NSUserDefaults.standardUserDefaults.setInteger(version.toLong(), forKey = key(identifier))
        }
        return true
    }

    fun remove(identifier: String) =
        NSUserDefaults.standardUserDefaults.removeObjectForKey(key(identifier))
}
