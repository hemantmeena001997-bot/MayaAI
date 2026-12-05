package com.maya.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MayaMusicCommandParserTest {
    @Test
    fun preservesWordsContainingHindiPostpositions() {
        assertEquals("dil ka rishta", MayaMusicCommandParser.extractSearchQuery("Dil Ka Rishta song play"))
        assertEquals("kabhi kabhi", MayaMusicCommandParser.extractSearchQuery("Kabhi Kabhi gaana chalao"))
    }

    @Test
    fun extractsArtistAndHindiMusicRequests() {
        assertEquals("arijit singh", MayaMusicCommandParser.extractSearchQuery("Play Arijit Singh song"))
        assertEquals("कृष्ण भजन", MayaMusicCommandParser.extractSearchQuery("कृष्ण भजन चलाओ"))
    }

    @Test
    fun usesUsefulGenreFallbacks() {
        assertEquals("romantic filmy songs", MayaMusicCommandParser.extractSearchQuery("play romantic filmy songs"))
        assertEquals("popular devotional bhajan", MayaMusicCommandParser.extractSearchQuery("भजन चलाओ"))
    }

    @Test
    fun genericPlaybackDoesNotBecomeAnUnrelatedSearch() {
        assertNull(MayaMusicCommandParser.extractSearchQuery("play music"))
        assertNull(MayaMusicCommandParser.extractSearchQuery("गाना चलाओ"))
        assertTrue(MayaMusicCommandParser.isGenericMediaPlayCommand("गाना चलाओ"))
        assertFalse(MayaMusicCommandParser.isGenericMediaPlayCommand("Arijit Singh song play"))
    }

    @Test
    fun autoplayRequiresDistinctiveWords() {
        assertTrue(MayaMusicCommandParser.targetTokens("popular Hindi bhajan").isEmpty())
        assertEquals(listOf("arijit", "singh"), MayaMusicCommandParser.targetTokens("arijit singh"))
    }

    @Test
    fun repairsCommonFragmentedHindiSpeechWithoutJoiningOrdinaryWords() {
        assertEquals("हनुमान भजन चलाओ", MayaHindiNormalizer.repair("ह नु मा न भ ज न च ला ओ"))
        assertEquals("हार्ट ब्रोकन लोफी", MayaHindiNormalizer.repair("ह र ट ब र क ल फ"))
        assertEquals("कृष्ण भजन चलाओ", MayaHindiNormalizer.repair("कृष्ण भजन चलाओ"))
    }
}
