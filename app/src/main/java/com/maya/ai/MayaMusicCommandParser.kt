package com.maya.ai

import java.util.Locale

/**
 * Parses explicit music-play requests without deleting substrings from titles.
 * Hindi postpositions such as "का/की/के" are preserved because they can be
 * part of a song title (for example, "Dil Ka Rishta").
 */
internal object MayaMusicCommandParser {
    private val playPhrases = listOf(
        "play", "start", "resume", "continue", "listen", "chalao",
        "chala do", "chala de", "bajao", "baja do", "suna do",
        "sunao", "sunaao", "चलाओ", "चला दो", "चला दें", "बजाओ",
        "बजा दो", "सुना दो", "सुनाओ", "सुनाइए", "चलाकर सुनाओ",
        "चला कर सुनाओ", "शुरू करो", "चलओ", "बजओ", "सनओ"
    )

    private val musicCues = listOf(
        "youtube", "यूट्यूब", "song", "songs", "music", "gaana", "gaane",
        "gana", "gane", "गाना", "गाने", "म्यूजिक", "म्यूज़िक", "संगीत",
        "भजन", "bhajan", "चालीसा", "chalisa", "आरती", "aarti",
        "कीर्तन", "kirtan", "मंत्र", "mantra", "भक्ति", "devotional",
        "गीत", "geet", "गजल", "ghazal", "कव्वाली", "qawwali",
        "बॉलीवुड", "bollywood", "film", "films", "filmy", "movie", "movies",
        "फिल्म", "फिल्मी", "सिनेमा", "romantic", "रोमांटिक", "sad song",
        "party song", "lofi", "instrumental", "hymn"
    )

    private val removableTokens = setOf(
        "youtube", "search", "find", "play", "start", "resume", "continue",
        "listen", "please", "the", "my", "on", "in", "now", "song", "songs",
        "music", "video", "show", "me", "gaana", "gaane", "gana", "gane",
        "suna", "sunao", "sunaao", "chalao", "chala", "do", "bajao", "baja",
        "karo", "kar", "mujhe", "koi", "bhi", "any", "some", "first",
        "similar", "matching", "यूट्यूब", "प्ले", "चलाओ", "चलओ", "चला",
        "बजाओ", "बजओ", "बजा", "सुना", "सनओ", "सुनाओ", "सुनाइए",
        "शुरू", "करो", "कर", "कृपया", "प्लीज", "मुझे", "कोई", "भी",
        "पहला", "पहली", "मिलता", "मिलती", "जुलता", "जुलती", "गाना",
        "गाने", "म्यूजिक", "म्यूज़िक", "सॉन्ग", "वीडियो"
    )

    private val genericMediaTokens = removableTokens + setOf("संगीत")

    private val autoplayStopWords = setOf(
        "bhajan", "song", "songs", "music", "video", "youtube", "hindi",
        "popular", "devotional", "instrumental", "lofi", "film", "films",
        "filmy", "movie", "movies", "भजन", "गाना", "गाने", "गीत",
        "संगीत", "चालीसा", "आरती", "कीर्तन", "मंत्र", "भक्ति",
        "फिल्म", "फिल्मी", "सिनेमा", "जी", "का", "की", "के", "को",
        "में", "पर", "और", "मेरा", "मेरी", "मेरे"
    )

    fun extractSearchQuery(command: String): String? {
        val normalized = MayaHindiNormalizer.repair(command)
            .lowercase(Locale.ROOT)
            .trim()
        if (normalized.isBlank() ||
            normalized.contains("play store") ||
            normalized.contains("प्ले स्टोर")
        ) return null

        val compactHindi = normalized.filter { it.code in 0x0900..0x097F }
        val hasPlayIntent = playPhrases.any {
            normalized.contains(it) || compactHindi.contains(it)
        }
        if (!hasPlayIntent || isGenericMediaPlayCommand(normalized)) return null

        val hasMusicCue = musicCues.any {
            normalized.contains(it) || compactHindi.contains(it)
        }
        val tokens = tokenize(normalized)
        val targetTokens = tokens.filterNot { it in removableTokens }
        if (!hasMusicCue && targetTokens.isEmpty()) return null

        val distinctiveTokens = targetTokens.filterNot { it in autoplayStopWords }
        var query = targetTokens.joinToString(" ").trim()
        val isFilmMusicRequest = listOf(
            "film", "films", "filmy", "movie", "movies",
            "फिल्म", "फिल्मी", "सिनेमा"
        ).any { normalized.contains(it) }

        if (distinctiveTokens.isEmpty()) {
            query = when {
                isFilmMusicRequest -> "popular Hindi film songs"
                normalized.contains("भजन") || normalized.contains("bhajan") -> "popular devotional bhajan"
                normalized.contains("चालीसा") || normalized.contains("chalisa") -> "popular chalisa"
                normalized.contains("आरती") || normalized.contains("aarti") -> "popular aarti"
                normalized.contains("कीर्तन") || normalized.contains("kirtan") -> "popular kirtan"
                normalized.contains("मंत्र") || normalized.contains("mantra") -> "popular mantra"
                normalized.contains("devotional") || normalized.contains("भक्ति") -> "popular devotional songs"
                else -> "popular Hindi songs"
            }
        } else if (isFilmMusicRequest && !query.contains("songs", ignoreCase = true)) {
            query += " songs"
        }
        return query
    }

    fun isGenericMediaPlayCommand(command: String): Boolean {
        val normalized = MayaHindiNormalizer.repair(command)
            .lowercase(Locale.ROOT)
            .trim()
        val compactHindi = normalized.filter { it.code in 0x0900..0x097F }
        val hasPlayIntent = playPhrases.any {
            normalized.contains(it) || compactHindi.contains(it)
        }
        if (!hasPlayIntent) return false

        val tokens = tokenize(normalized)
        val hasMediaWord = tokens.any {
            it in setOf(
                "music", "song", "songs", "gaana", "gaane", "gana", "gane",
                "म्यूजिक", "म्यूज़िक", "गाना", "गाने", "संगीत"
            )
        } || compactHindi.contains("गाना") || compactHindi.contains("संगीत")
        if (!hasMediaWord) return false

        return tokens.filterNot { it in genericMediaTokens }.isEmpty()
    }

    /** Distinctive query anchors; genre words alone must never trigger autoplay. */
    fun targetTokens(query: String): List<String> =
        tokenize(MayaHindiNormalizer.repair(query).lowercase(Locale.ROOT))
            .filter { it.length >= 2 && it !in autoplayStopWords }
            .distinct()

    // Devanagari vowel signs are Unicode combining marks, not letters.
    // Include marks so words such as "गाना" and "चलाओ" stay intact.
    private fun tokenize(value: String): List<String> =
        Regex("[\\p{L}\\p{M}\\p{N}]+").findAll(value).map { it.value }.toList()
}
