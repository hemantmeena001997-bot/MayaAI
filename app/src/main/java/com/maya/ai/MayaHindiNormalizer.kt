package com.maya.ai

import java.text.Normalizer
import java.util.Locale

/**
 * Repairs speech-service output that separates Devanagari letters with spaces.
 * It only joins a run when the compact form can be segmented into known Hindi
 * words, so ordinary word boundaries are not guessed or discarded.
 */
internal object MayaHindiNormalizer {
    private val knownWords = listOf(
        "बजरंगबली", "भोलेनाथ", "महादेव", "सरस्वती", "नारायण", "हनुमान",
        // Common Android Hindi-ASR vowel/consonant drops observed in voice searches.
        "हनमनज", "हनमन", "हनमान", "हनुमानज", "हनुमानजी",
        "कषण", "भगवन",
        "गणपति", "लक्ष्मी", "कृष्ण", "कान्हा", "श्याम", "राधा", "राधे",
        "विष्णु", "गणेश", "दुर्गा", "शंकर", "सीता", "राम", "शिव", "माता",
        "साईं", "साई", "नानक", "गुरु", "श्री", "हरे", "भजन", "कीर्तन",
        "आरती", "चालीसा", "मंत्र", "स्तोत्र", "भक्ति", "संगीत", "गीत",
        "गाना", "गाने", "चलाओ", "बजाओ", "सुनाओ", "सुनाइए", "चलाएं",
        "चला", "दो", "करो", "शुरू", "फिल्मी", "हार्ट", "ब्रोकन", "लोफी",
        "लोफाई"
    ).distinct().sortedByDescending { it.length }

    fun repair(value: String): String {
        val cleaned = Normalizer.normalize(
            value.replace(Regex("[\\u200B-\\u200D\\uFEFF]"), ""),
            Normalizer.Form.NFC
        ).trim()
        if (cleaned.isEmpty()) return ""

        val tokens = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
        val output = mutableListOf<String>()
        var index = 0

        while (index < tokens.size) {
            if (!isHindiToken(tokens[index])) {
                output += tokens[index]
                index++
                continue
            }

            // Android speech recognition can emit mixed chunks such as
            // "क ष ण भगव न भजन". Group the adjacent Hindi phrase and
            // segment only when every character maps to a known word/alias.
            val start = index
            while (index < tokens.size && isHindiToken(tokens[index])) index++
            val run = tokens.subList(start, index)
            val hasSplitFragments = run.size >= 2 && run.any {
                it.codePointCount(0, it.length) <= 2
            }

            if (hasSplitFragments && run.size <= 24) {
                val compact = run.joinToString("")
                val segmented = segmentKnownWords(compact)
                if (segmented != null) {
                    output += segmented.map(::canonicalWord)
                } else {
                    output += run
                }
            } else {
                output += run
            }
        }

        return output.joinToString(" ").lowercase(Locale.ROOT)
    }

    private fun isHindiToken(token: String): Boolean =
        token.isNotEmpty() && token.all { it.code in 0x0900..0x097F }

    private fun canonicalWord(word: String): String = when (word) {
        "हनमनज", "हनुमानज", "हनुमानजी" -> "हनुमान जी"
        "हनमन", "हनमान" -> "हनुमान"
        "कषण" -> "कृष्ण"
        "भगवन" -> "भगवान"
        else -> word
    }

    private fun segmentKnownWords(value: String): List<String>? {
        val memo = HashMap<Int, List<String>?>()

        fun solve(offset: Int): List<String>? {
            if (offset == value.length) return emptyList()
            if (memo.containsKey(offset)) return memo[offset]

            for (word in knownWords) {
                if (!value.startsWith(word, offset)) continue
                val remainder = solve(offset + word.length) ?: continue
                val result = listOf(word) + remainder
                memo[offset] = result
                return result
            }

            memo[offset] = null
            return null
        }

        return solve(0)
    }
}
