package ir.night.guard

import java.util.Locale

/**
 * Persian/Arabic text normalization and ranked matching for AppPicker search.
 * Normalizes Arabic variants (ي/ك/ة/أ/إ/آ/ؤ/ئ), strips ZWNJ/ZWJ/diacritics/tatweel,
 * converts Persian/Arabic-Indic digits to ASCII, and supports prefix, substring, and
 * ordered-subsequence fuzzy matching.
 */
object PersianSearch {
    fun normalize(input: String): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length)
        var prevSpace = true
        for (i in input.indices) {
            val ch = input[i]
            when (ch) {
                '\u200C', '\u200D', '\u200E', '\u200F', '\u0640' -> continue // ZWNJ, ZWJ, direction marks, tatweel
                in '\u064B'..'\u065F', '\u0670' -> continue // Arabic diacritics (harakat)
                '\u064A', '\u0626', '\u0649' -> { sb.append('\u06CC'); prevSpace = false } // ي / ئ / ى -> ی
                '\u0643' -> { sb.append('\u06A9'); prevSpace = false } // ك -> ک
                '\u0629' -> { sb.append('\u0647'); prevSpace = false } // ة -> ه
                '\u0622', '\u0623', '\u0625', '\u0671' -> { sb.append('\u0627'); prevSpace = false } // آ/أ/إ/ٱ -> ا
                '\u0624' -> { sb.append('\u0648'); prevSpace = false } // ؤ -> و
                in '۰'..'۹' -> { sb.append(('0'.code + (ch.code - '۰'.code)).toChar()); prevSpace = false }
                in '٠'..'٩' -> { sb.append(('0'.code + (ch.code - '٠'.code)).toChar()); prevSpace = false }
                else -> {
                    if (ch.isWhitespace()) {
                        if (!prevSpace) {
                            sb.append(' ')
                            prevSpace = true
                        }
                    } else {
                        sb.append(ch.lowercaseChar())
                        prevSpace = false
                    }
                }
            }
        }
        val len = sb.length
        if (len > 0 && sb[len - 1] == ' ') sb.setLength(len - 1)
        return sb.toString().lowercase(Locale.ROOT)
    }

    /**
     * Returns a non-negative relevance rank (lower = better match), or null if no match.
     * - 0: exact prefix match
     * - 10 + index: contiguous substring match
     * - 1000 + span: compact ordered subsequence match (e.g. "tg" -> "telegram")
     */
    fun rankMatch(normalizedText: String, normalizedQuery: String): Int? {
        if (normalizedQuery.isEmpty()) return 0
        if (normalizedText.isEmpty()) return null
        if (normalizedText.startsWith(normalizedQuery)) return 0
        val idx = normalizedText.indexOf(normalizedQuery)
        if (idx >= 0) return 10 + idx

        // Ordered subsequence match (requires query length >= 2 to avoid noisy single-letter matches)
        if (normalizedQuery.length < 2) return null
        var qi = 0
        var firstPos = -1
        var lastPos = -1
        for (ti in normalizedText.indices) {
            if (normalizedText[ti] == normalizedQuery[qi]) {
                if (firstPos < 0) firstPos = ti
                lastPos = ti
                qi++
                if (qi == normalizedQuery.length) {
                    val span = lastPos - firstPos + 1
                    // Keep fuzzy matches reasonably tight so random characters across long strings don't match.
                    return if (span <= normalizedQuery.length * 3 + 4) 1_000 + span else null
                }
            }
        }
        return null
    }
}
