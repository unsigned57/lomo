package com.lomo.domain.repository

/**
 * Releases non-authoritative in-memory caches in the data layer when Android signals memory
 * pressure or backgrounding.
 */
interface MemoryCacheTrimRepository {
    fun trimCaches(aggressive: Boolean)
}
