package com.saine.pixeltune.data.lyrics.parser

import com.saine.pixeltune.data.model.SyncLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsFileYamlParserTest {

    @Test
    fun parse_wordSyncedLyricsFile_extractsWordsAndTimings() {
        val yaml = """
            version: "1.0"
            metadata:
              title: "Sample"
              artist: "Artist"
              instrumental: false
            lines:
              - text: "Hello world"
                start_ms: 1000
                end_ms: 2500
                words:
                  - text: "Hello "
                    start_ms: 1000
                    end_ms: 1700
                  - text: "world"
                    start_ms: 1750
                    end_ms: 2500
              - text: "Second line"
                start_ms: 3000
                end_ms: 4200
        """.trimIndent()

        assertTrue(LyricsFileYamlParser.looksLikeLyricsFile(yaml))
        val parsed = LyricsFileYamlParser.parse(yaml)
        assertNotNull(parsed)
        requireNotNull(parsed)

        assertFalse(parsed.isInstrumental)
        assertEquals(SyncLevel.WORD, parsed.syncLevel)
        val lines = requireNotNull(parsed.synced)
        assertEquals(2, lines.size)
        assertEquals(1000, lines[0].time)
        assertEquals(2500, lines[0].endTime)
        assertEquals(2, lines[0].words?.size)
        assertEquals("world", lines[0].words?.get(1)?.word)
        assertEquals(1750, lines[0].words?.get(1)?.time)
    }

    @Test
    fun parse_instrumentalLyricsFile_setsFlag() {
        val yaml = """
            version: "1.0"
            metadata:
              instrumental: true
            lines: []
        """.trimIndent()

        val parsed = LyricsFileYamlParser.parse(yaml)
        assertNotNull(parsed)
        assertTrue(parsed!!.isInstrumental)
    }
}
