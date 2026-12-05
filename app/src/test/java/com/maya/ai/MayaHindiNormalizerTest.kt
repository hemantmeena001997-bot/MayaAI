package com.maya.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class MayaHindiNormalizerTest {
    @Test
    fun repairsSplitDevnagariLettersIntoKnownWords() {
        assertEquals(
            "कृष्ण भजन चलाओ",
            MayaHindiNormalizer.repair("क ृ ष ् ण भ ज न च ल ा ओ")
        )
    }


    @Test
    fun repairsMixedSplitHindiChunksForKrishnaBhagwanBhajan() {
        assertEquals(
            "कृष्ण भगवान भजन",
            MayaHindiNormalizer.repair("क ष ण भगव न भजन")
        )
    }

    @Test
    fun preservesNormallySpacedHindiWords() {
        assertEquals(
            "कृष्ण भजन चलाओ",
            MayaHindiNormalizer.repair("कृष्ण भजन चलाओ")
        )
    }

    @Test
    fun doesNotGuessUnknownSplitWords() {
        assertEquals(
            "ह र ट ब र क ल फ",
            MayaHindiNormalizer.repair("ह र ट ब र क ल फ")
        )
    }

    @Test
    fun leavesEnglishMusicQueriesUnchanged() {
        assertEquals(
            "play krishna bhajan",
            MayaHindiNormalizer.repair("Play Krishna Bhajan")
        )
    }
}
