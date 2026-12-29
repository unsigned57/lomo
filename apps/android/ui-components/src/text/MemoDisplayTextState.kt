package com.lomo.ui.text

internal data class MemoDisplayTextState(
    var previousVisibleChar: Char? = null,
    var nextDoubleQuoteIsOpen: Boolean = true,
    var nextSingleQuoteIsOpen: Boolean = true,
    var chineseParenthesisDepth: Int = 0,
)
