package com.saine.pixeltune.data.lyrics.parser

import com.saine.pixeltune.data.model.LyricsAttribution
import com.saine.pixeltune.data.model.SyncLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TtmlParserTest {

    @Test
    fun parse_wordAndSyllableTtml_extractsDuetsBgTranslationsAndSongwriters() {
        val ttml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal"
                itunes:timing="Word">
              <head>
                <metadata>
                  <ttm:agent type="person" xml:id="v1"/>
                  <ttm:agent type="person" xml:id="v2"/>
                  <iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                    <songwriters>
                      <songwriter>Jane Doe</songwriter>
                    </songwriters>
                    <translations>
                      <translation type="subtitle" xml:lang="en">
                        <text for="L1">Hello world</text>
                      </translation>
                    </translations>
                  </iTunesMetadata>
                </metadata>
              </head>
              <body>
                <div itunes:songPart="Chorus">
                  <p begin="00:01.000" end="00:03.000" ttm:agent="v1" itunes:key="L1">
                    <span begin="00:01.000" end="00:01.400">He</span><span begin="00:01.400" end="00:01.900">llo </span>
                    <span begin="00:02.000" end="00:02.800">world</span>
                    <span ttm:role="x-bg" begin="00:02.100" end="00:02.900">(yeah)</span>
                  </p>
                  <p begin="00:03.500" end="00:05.000" ttm:agent="v2" itunes:key="L2">
                    <span begin="00:03.500" end="00:04.100">Right </span>
                    <span begin="00:04.100" end="00:04.900">back</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val attribution = LyricsAttribution(providerId = "unison", providerName = "Unison")
        val lyrics = TtmlParser.parse(ttml, attribution)
        assertNotNull(lyrics)
        requireNotNull(lyrics)

        assertTrue(lyrics.syncLevel.rank >= SyncLevel.WORD.rank)
        assertEquals(listOf("Jane Doe"), lyrics.attribution?.songwriters)
        val lines = requireNotNull(lyrics.synced)
        assertTrue(lines.size >= 2)

        val lead = lines.first { it.line.contains("Hello") }
        assertEquals("v1", lead.agentId)
        assertFalse(lead.isDuet)
        assertEquals("Chorus", lead.songPart)
        assertEquals("Hello world", lead.translation)
        val words = requireNotNull(lead.words)
        assertTrue(words.size >= 3)
        // Multi-syllable "He" + "llo" share the same wordGroup.
        assertEquals(words[0].wordGroup, words[1].wordGroup)

        val duet = lines.first { it.line.contains("Right") }
        assertEquals("v2", duet.agentId)
        assertTrue(duet.isDuet)

        val bg = lines.firstOrNull { it.isBackground }
        assertNotNull(bg)
        assertTrue(bg!!.line.contains("yeah"))
    }

    @Test
    fun parse_rejectsDtdEntitiesSafely() {
        val xxe = """
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <tt xmlns="http://www.w3.org/ns/ttml"><body><div><p begin="00:01.000" end="00:02.000">&xxe;</p></div></body></tt>
        """.trimIndent()
        val parsed = TtmlParser.parse(xxe)
        assertNull(parsed)
    }

    @Test
    fun looksLikeTtml_detectsTtmlNamespace() {
        assertTrue(TtmlParser.looksLikeTtml("<tt xmlns=\"http://www.w3.org/ns/ttml\">"))
        assertFalse(TtmlParser.looksLikeTtml("[00:01.00] Hello"))
    }
}
