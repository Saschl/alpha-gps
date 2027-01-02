package com.saschl.cameragps.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NotificationSoundAssetTest {
    @Test
    fun bundledSoundIsAnAudibleShortMonoPcmWave() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { it.resolve("settings.gradle.kts").isFile }
        val bytes = root.resolve("resources/raw/notification_beep.wav").readBytes()
        val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        assertEquals("RIFF", wav.ascii(0))
        assertEquals("WAVE", wav.ascii(8))
        assertEquals("fmt ", wav.ascii(12))
        assertEquals(1, wav.short(20).toInt())
        assertEquals(1, wav.short(22).toInt())
        assertEquals(16_000, wav.int(24))
        assertEquals(2, wav.short(32).toInt())
        assertEquals(16, wav.short(34).toInt())
        assertEquals("data", wav.ascii(36))
        val dataSize = wav.int(40)
        assertEquals(bytes.size - 44, dataSize)
        assertEquals(80, dataSize * 1_000 / (16_000 * 2))
        assertTrue((44 until bytes.size step 2).any { wav.short(it).toInt() != 0 })
    }

    private fun ByteBuffer.ascii(offset: Int): String =
        ByteArray(4) { get(offset + it) }.decodeToString()

    private fun ByteBuffer.short(offset: Int): Short = getShort(offset)

    private fun ByteBuffer.int(offset: Int): Int = getInt(offset)
}
