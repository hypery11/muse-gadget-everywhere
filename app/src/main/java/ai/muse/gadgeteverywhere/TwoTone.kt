package ai.muse.gadgeteverywhere

/** The text of a two-tone title: [a], a space, then [b]. Chinese and Japanese put no space between
 *  their own words, so where both sides of the join are Han, kana, CJK punctuation or full-width
 *  forms, the space is left out; next to a Latin word it stays, as elsewhere in the zh-TW text. */
object TwoTone {
    fun join(a: String, b: String): String = if (tight(a, b)) a + b else "$a $b"

    /** Where [b] starts in [join]. */
    fun accentStart(a: String, b: String): Int = if (tight(a, b)) a.length else a.length + 1

    private fun tight(a: String, b: String): Boolean =
        a.isNotEmpty() && b.isNotEmpty() && cjk(a.codePointBefore(a.length)) && cjk(b.codePointAt(0))

    private fun cjk(codePoint: Int): Boolean {
        when (Character.UnicodeScript.of(codePoint)) {
            Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA, Character.UnicodeScript.BOPOMOFO -> return true
            else -> {}
        }
        // The long-vowel mark, the middle dot, 、。「」 and full-width forms belong to no script of their own.
        return when (Character.UnicodeBlock.of(codePoint)) {
            Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION, Character.UnicodeBlock.HIRAGANA,
            Character.UnicodeBlock.KATAKANA, Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS,
            Character.UnicodeBlock.CJK_COMPATIBILITY_FORMS -> true
            else -> false
        }
    }
}
