package com.drdisagree.teledrive.domain.repository

import com.drdisagree.teledrive.core.common.AppResult

/** Optional signed-out capabilities, independent of account-local copy removal. */
interface OfflineStorage {
    enum class Result { PINNED, UNPINNED, INHERITED, MISSING }

    interface Review {
        val id: String
        val name: String
        val bytes: Long
        val isProtected: Boolean
    }

    suspend fun pin(ids: Set<String>, available: Boolean): AppResult<Result>
    suspend fun inspectCache(id: String): AppResult<Review>
    suspend fun clearCache(review: Review): AppResult<Long>
}
