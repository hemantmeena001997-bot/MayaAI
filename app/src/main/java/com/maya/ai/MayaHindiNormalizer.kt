package com.maya.ai

import java.text.Normalizer
import java.util.Locale

/**
 * Repairs speech-service output that separates Devanagari letters with spaces.
 * It only joins a run when the compact form can be segmented into known Hindi
 * words or a narrowly defined speech alias, avoiding guessed word boundaries.
 */
internal object MayaHindiNormalizer {
    private val knownWords = listOf(
        "बजरंगबली", "भोलेनाथ", "महादेव", "सरस्वती", "नारायण", "हनुमानजी",
        "हनुमान", "जगन्नाथ", "राधेश्याम", "गोविंदा", "श्रीकृष्ण", "श्रीराम",
        "कषण", "भगवन", "गणपति", "लक्ष्मी", "कृष्ण", "कान्हा", "श्याम",
        "राधा", "राधे", "विष्णु", "गणेश", "दुर्गा", "शंकर", "सीता",
        "राम", "शिव", "माता", "काली", "साईं", "साई", "नानक", "गुरु",
        "श्री", "हरे", "भजन", "कीर्तन", "आरती", "चालीसा", "मंत्र",
        "स्तोत्र", "भक्ति", "संगीत", "गीत", "गाना", "गाने", "चलाओ",
        "बजाओ", "सुनाओ", "सुनाइए", "चलाएं", "चला", "दो", "करो",
        "शुरू", "फिल्मी", "हार्ट", "ब्रोकन", "लोफी", "लोफाई",
        "रोमांटिक", "दर्द", "भरा", "प्यार", "प्रेम", "कृष्णा"
    ).distinct().sortedByDescending { it.length }

    // Common Hindi-ASR phonetic spelling for the user's tested English music
    // phrase. These exact aliases do not alter arbitrary intact Hindi phrases.
    private val compactSpeechAliases = mapOf(
        "हरटबरकलफ" to listOf("हार्ट", "ब्रोकन", "लोफी"),
        "हरटबरोकनलोफी" to listOf("हार्ट", "ब्रोकन", "लोफी")
    )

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

            val start = index
            while (index < tokens.size && isHindiToken(tokens[index])) index++
            val run = tokens.subList(start, index)
            val hasSplitFragments = run.size >= 2 && run.any {
                it.codePointCount(0, it.length) <= 2
            }

            if (hasSplitFragments && run.size <= 24) {
                val compact = run.joinToString("")
                val alias = compactSpeechAliases[compact]
                val segmented = alias ?: segmentKnownWords(compact)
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
