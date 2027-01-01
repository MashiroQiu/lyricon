package io.github.proify.lyricon.xposed.systemui

import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.model.Word
import org.junit.Assert.*
import org.junit.Test

class SuperLyricMappingTest {
    @Test fun oldPlayerOrTrackCannotStopCurrentSong() {
        assertFalse(SuperLyricMapping.acceptStop("qq", "2", "netease", "2"))
        assertFalse(SuperLyricMapping.acceptStop("qq", "2", "qq", "1"))
        assertTrue(SuperLyricMapping.acceptStop("qq", "2", "qq", "2"))
        assertTrue(SuperLyricMapping.acceptStop("qq", "2", null, ""))
    }

    @Test fun onlyRecentFramesCanSkipBinderCheck() {
        assertFalse(SuperLyricMapping.recent(0, 1))
        assertFalse(SuperLyricMapping.recent(100, 99))
        assertTrue(SuperLyricMapping.recent(100, 15099))
        assertFalse(SuperLyricMapping.recent(100, 15100))
    }

    @Test fun preservesWordTimesAndSeparatesPhoneticsFromTranslation() {
        val doc = Lyric("42", "song", "artist", "album", 9000L, listOf(
            Line("風", 500L, 1200L, listOf(Word("風", 500L, 1111L)), "风", "kaze"),
            Line("海", 2000L, 3000L, phonetic = "umi")
        ))
        val song = SuperLyricMapping.song(doc)
        val lines = song.lyrics!!
        assertEquals("风", lines[0].translation)
        assertEquals("kaze", lines[0].secondary)
        assertEquals(1111L, lines[0].words!!.single().end)
        assertNull(lines[1].translation)
        assertEquals("umi", lines[1].secondary)
    }
}
