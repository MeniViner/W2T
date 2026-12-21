package w2t.local

import com.drdisagree.teledrive.domain.model.UserPreferences

/** Apply on both read and write, including when stale preferences are restored. */
internal fun UserPreferences.localOnly(allowLocalLock: Boolean = false) = copy(
    onboardingComplete = true, storageChatId = null, autoBackupEnabled = false,
    instantBackupEnabled = false, updateCheckEnabled = false, linkPreviews = false,
    proxyEnabled = false, deleteAfterUpload = false, appLockEnabled = allowLocalLock && appLockEnabled,
    streamBeforeDownload = false, backgroundPlayback = false
)
