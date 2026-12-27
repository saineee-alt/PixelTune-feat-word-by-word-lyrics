package com.saine.pixeltune.data.lyrics.parser

import com.saine.pixeltune.data.model.SyncLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater

class KrcParserTest {

    private val krcKey = byteArrayOf(
        64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105
    )

    @Test
    fun decodeAndParse_roundTripsEncryptedKrcBlob() {
        val plainKrc = """
            [offset:150]
            [1000,1500]<0,400,0>Hello <450,550,0>world
            [3000,1200]<0,600,0>Next <600,600,0>line
        """.trimIndent()

        val encoded = encodeFakeKrc(plainKrc)
        val decoded = KrcParser.decodeBase64Payload(encoded)
        assertEquals(plainKrc, decoded)

        assertTrue(KrcParser.looksLikeKrc(decoded!!))
        val parsed = KrcParser.parse(decoded)
        assertNotNull(parsed)
        requireNotNull(parsed)

        assertEquals(150, parsed.offsetMs)
        assertEquals(SyncLevel.WORD, parsed.syncLevel)
        val lines = requireNotNull(parsed.synced)
        assertEquals(2, lines.size)
        assertEquals(1000, lines[0].time)
        assertEquals(2500, lines[0].endTime)
        assertEquals(2, lines[0].words?.size)
        assertEquals(1450, lines[0].words?.get(1)?.time)
        assertEquals(2000, lines[0].words?.get(1)?.endTime)
    }

    private fun encodeFakeKrc(plain: String): String {
        val input = plain.toByteArray(Charsets.UTF_8)
        val deflater = Deflater()
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val count = deflater.deflate(buf)
            out.write(buf, 0, count)
        }
        deflater.end()
        val compressed = out.toByteArray()
        val blob = ByteArray(4 + compressed.size)
        "krc1".toByteArray(Charsets.US_ASCII).copyInto(blob, 0)
        for (i in compressed.indices) {
            blob[i + 4] = (compressed[i].toInt() xor krcKey[i % krcKey.size].toInt()).toByte()
        }
        return Base64.getEncoder().encodeToString(blob)
    }
}
