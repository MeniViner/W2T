package com.drdisagree.teledrive.core.update

/** W2T has no release feed. Keep callers offline on every platform. */
class UpdateChecker {
    suspend fun newerRelease(): AppRelease? = null
}
