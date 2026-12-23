package com.lomo.ui.component.card

import com.lomo.ui.icon.LomoIcons

data class MemoCardMetadataPill(
    val label: String,
    val icon: LomoIcons,
    val isError: Boolean = false,
    val onClick: () -> Unit,
)
