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
        assertTrue(MayaMusicCommandParser.isGenericMediaPlayCommand("गाना चलाओ"))
        assertFalse(MayaMusicCommandParser.isGenericMediaPlayCommand("Arijit Singh song play"))
    }

    @Test
    fun autoplayRequiresDistinctiveWords() {
        assertTrue(MayaMusicCommandParser.targetTokens("popular Hindi bhajan").isEmpty())
        assertEquals(listOf("arijit", "singh"), MayaMusicCommandParser.targetTokens("arijit singh"))
    }
}
