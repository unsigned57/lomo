package com.lomo.domain.model

const val MAX_ARCHIVE_YEAR = 9999

data class SealedBackup(val treeUri: String, val years: List<UShort>) {
    init {
        require(years.isNotEmpty() && years.all { it.toInt() in 1..MAX_ARCHIVE_YEAR })
    }
}
