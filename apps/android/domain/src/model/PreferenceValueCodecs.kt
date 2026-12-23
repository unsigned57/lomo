package com.lomo.domain.model

object PreferenceValueCodecs {
    private const val ORDER_DELIMITER = "|"

    fun decodeOrder(serialized: String): List<String> = serialized
        .split(ORDER_DELIMITER)
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()

    fun encodeOrder(order: List<String>): String = order
        .asSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .joinToString(ORDER_DELIMITER)
}
