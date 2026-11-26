package net.bitplane.android.resample.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTest {
    private val english = listOf(
        Searchable("reverb", Terms("Reverb", listOf("echo", "room", "hall"), "Puts the sound in a room")),
        Searchable("echo", Terms("Echo", listOf("delay", "repeat"), "Repeats that fade away")),
        Searchable("amplify", Terms("Amplify", listOf("louder", "volume", "gain"), "Makes it louder or quieter")),
        Searchable("fade_in", Terms("Fade in", listOf("fade", "intro"), "Rises from silence")),
        Searchable("fade_out", Terms("Fade out", listOf("fade", "ending"), "Falls away to silence")),
    )

    private fun find(q: String, items: List<Searchable<String>> = english) = Search.find(items, q)

    @Test fun nameBeatsKeyword() {
        // "echo" is Echo's name and one of Reverb's keywords.
        assertEquals(listOf("echo", "reverb"), find("echo"))
    }

    @Test fun prefixesAndCase() {
        assertEquals("reverb", find("REV").first())
        assertEquals("amplify", find("loud").first())
    }

    @Test fun everyWordMustMatch() {
        assertEquals(listOf("fade_out"), find("fade out"))
        // Both fades by name first, then Echo, whose description mentions fading.
        assertEquals(setOf("fade_in", "fade_out"), find("fade").take(2).toSet())
        assertEquals("echo", find("fade")[2])
    }

    @Test fun oneSlipIsForgivenInLongerWords() {
        assertEquals("reverb", find("revreb").first())
        assertEquals("amplify", find("amplfy").first())
        assertTrue(find("ech").contains("echo"))
        // Short words have to be right.
        assertFalse(find("ecx").contains("echo"))
    }

    @Test fun accentsDontMatter() {
        val french = listOf(Searchable("echo", Terms("Écho", listOf("délai", "répétition"))))
        assertEquals(listOf("echo"), find("echo", french))
        assertEquals(listOf("echo"), find("delai", french))
        assertEquals(listOf("echo"), find("RÉPÉT", french))
    }

    @Test fun japaneseMatchesInsideWordsAndAcrossKana() {
        val ja = listOf(
            Searchable("reverb", Terms("リバーブ", listOf("残響", "エコー", "ホール"))),
            Searchable("normalize", Terms("ノーマライズ", listOf("正規化", "音量を揃える"))),
            Searchable("amplify", Terms("増幅", listOf("音量", "ボリューム"))),
        )
        assertEquals(listOf("reverb"), find("リバ", ja))
        // Hiragana finds katakana.
        assertEquals(listOf("reverb"), find("りばーぶ", ja))
        assertEquals("amplify", find("音量", ja).first())
        assertTrue(find("揃える", ja).contains("normalize"))
        // Voicing marks count: ハ isn't バ.
        assertTrue(find("ハー", ja).isEmpty())
    }

    @Test fun englishIsAFallbackBehindTheLocalLanguage() {
        val both = listOf(
            Searchable("reverb", Terms("リバーブ", listOf("残響")), Terms("Reverb", listOf("echo", "room"))),
            Searchable("echo", Terms("エコー", listOf("ディレイ")), Terms("Echo", listOf("delay"))),
        )
        assertEquals("reverb", find("reverb", both).first())
        assertEquals(listOf("echo"), find("delay", both))
    }

    @Test fun boostsBreakTies() {
        val r = Search.find(english, "fade") { if (it == "fade_out") 10 else 0 }
        assertEquals("fade_out", r.first())
    }

    @Test fun withinOne() {
        assertTrue(Search.withinOne("reverb", "revreb"))
        assertTrue(Search.withinOne("reverb", "reverbs"))
        assertTrue(Search.withinOne("reverb", "rverb"))
        assertTrue(Search.withinOne("reverb", "reverx"))
        assertFalse(Search.withinOne("reverb", "rvrb"))
    }
}
