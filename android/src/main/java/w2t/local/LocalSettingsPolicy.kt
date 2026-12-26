package w2t.local

import com.drdisagree.teledrive.domain.model.UserPreferences
import com.drdisagree.teledrive.domain.model.AppLanguage

/** Apply on both read and write, including when stale preferences are restored. */
internal fun UserPreferences.localOnly(allowLocalLock: Boolean = false) = copy(
    onboardingComplete = true, storageChatId = null, autoBackupEnabled = false,
    instantBackupEnabled = false, updateCheckEnabled = false, linkPreviews = false,
    proxyEnabled = false, deleteAfterUpload = false, appLockEnabled = allowLocalLock && appLockEnabled,
    streamBeforeDownload = false, backgroundPlayback = false
)

internal fun effectiveLanguage(choice: AppLanguage, systemTags: String): AppLanguage {
    if (choice == AppLanguage.HEBREW || choice == AppLanguage.ENGLISH) return choice
    return systemTags.split(',').firstNotNullOfOrNull {
        when (it.substringBefore('-').lowercase()) {
            "he", "iw" -> AppLanguage.HEBREW
            "en" -> AppLanguage.ENGLISH
            else -> null
        }
    } ?: AppLanguage.ENGLISH
}

internal fun openAppLanguageSettings(api: Int, packageName: String, launch: (String) -> Unit): Boolean {
    if (api < 33) return false
    return try {
        launch("package:$packageName")
        true
    } catch (_: android.content.ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
