package com.lomo.ui.text

internal fun Char.isJapaneseScript(): Boolean {
    val block = Character.UnicodeBlock.of(this)
    return block == Character.UnicodeBlock.HIRAGANA ||
        block == Character.UnicodeBlock.KATAKANA
}

internal fun Char.isKoreanScript(): Boolean {
    val block = Character.UnicodeBlock.of(this)
    return block == Character.UnicodeBlock.HANGUL_SYLLABLES
}
