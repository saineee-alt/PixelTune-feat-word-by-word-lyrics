package com.saine.pixeltune.data.lyrics.parser

import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.SyncLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsPlusJsonParserTest {

    @Test
    fun parse_v2Payload_extractsSyllablesAgentsAndMetadata() {
        val json = """
            {
              "metadata": {
                "source": "Apple Music",
                "songwriters": ["Alice", "Bob"]
              },
              "lyrics": [
                {
                  "time": 1000,
                  "duration": 2000,
                  "text": "Hello world",
                  "element": { "singer": "v1", "songPart": "Verse" },
                  "syllabus": [
                    { "time": 1000, "duration": 400, "text": "Hel" },
                    { "time": 1400, "duration": 400, "text": "lo " },
                    { "time": 1800, "duration": 900, "text": "world" }
                  ]
                },
                {
                  "time": 3500,
                  "duration": 1500,
                  "text": "Answer",
                  "element": { "singer": "v2" },
                  "syllabus": [
                    { "time": 3500, "duration": 1500, "text": "Answer" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = LyricsPlusJsonParser.parse(
            jsonText = json,
            attribution = LyricsAttribution(providerId = "lyricsplus", providerName = "LyricsPlus")
        )
        assertNotNull(parsed)
        requireNotNull(parsed)

        assertTrue(parsed.syncLevel.rank >= SyncLevel.WORD.rank)
        assertEquals("Apple Music", parsed.attribution?.upstreamSource)
        assertEquals(listOf("Alice", "Bob"), parsed.attribution?.songwriters)
        val lines = requireNotNull(parsed.synced)
        assertEquals(2, lines.size)
        assertEquals("Verse", lines[0].songPart)
        assertEquals(3, lines[0].words?.size)
        assertTrue(lines[1].isDuet)
    }
}
