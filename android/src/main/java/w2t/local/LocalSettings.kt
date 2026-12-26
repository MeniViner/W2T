package w2t.local

import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import com.drdisagree.teledrive.data.local.preferences.PreferenceKeys
import com.drdisagree.teledrive.domain.model.AppLanguage
import com.drdisagree.teledrive.core.crypto.CredentialCipher
import com.drdisagree.teledrive.core.permissions.AndroidPermissionChecker
import com.drdisagree.teledrive.core.permissions.AppPermission
import com.drdisagree.teledrive.core.permissions.PermissionChecker
import com.drdisagree.teledrive.core.telegram.TelegramCredentials
import com.drdisagree.teledrive.data.repository.SettingsRepositoryImpl
import com.drdisagree.teledrive.domain.model.UserPreferences
import com.drdisagree.teledrive.domain.repository.SettingsRepository
import com.drdisagree.teledrive.presentation.settings.SignedOutSettingsRepository
import com.drdisagree.teledrive.presentation.settings.SignedOutSettingsViewModel
import kotlinx.coroutines.flow.map
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

// Pick the first language exactly once. Keep an explicit System selection, existing
// installs and the Android 13+ per-app locale intact across upgrades and restarts.
internal fun initialLanguage(first: Long, updated: Long, existing: String?): String =
    existing ?: if (first == updated) AppLanguage.HEBREW.code else AppLanguage.SYSTEM.code

private val Context.localPreferences by preferencesDataStore(
    name = "w2t_local",
    produceMigrations = { context ->
        listOf(object : DataMigration<Preferences> {
            override suspend fun shouldMigrate(currentData: Preferences) = currentData[PreferenceKeys.LANGUAGE] == null

            override suspend fun migrate(currentData: Preferences): Preferences {
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                return currentData.toMutablePreferences().apply {
                    this[PreferenceKeys.LANGUAGE] = initialLanguage(
                        info.firstInstallTime, info.lastUpdateTime, currentData[PreferenceKeys.LANGUAGE])
                }
            }

            override suspend fun cleanUp() = Unit
        })
    }
)

private object NoCredentials : CredentialCipher {
    override fun encrypt(plaintext: ByteArray): Nothing = error("Local mode has no credentials")
    override fun decrypt(ciphertext: ByteArray): Nothing = error("Local mode has no credentials")
}

private class LocalSettings(context: Context) : SignedOutSettingsRepository {
    private val storage = SettingsRepositoryImpl(context.applicationContext.localPreferences, NoCredentials)
    override val preferences = storage.preferences.map { it.localOnly(allowLocalLock = true) }

    override suspend fun update(transform: (UserPreferences) -> UserPreferences) =
        storage.update { transform(it.localOnly(allowLocalLock = true)).localOnly(allowLocalLock = true) }

    override suspend fun getTelegramCredentials(): TelegramCredentials? = null
    override suspend fun hasStoredTelegramCredentials() = false
    override suspend fun clearTelegramCredentials() = Unit
    override suspend fun setTelegramCredentials(credentials: TelegramCredentials): Nothing =
        error("Cannot sign in from a local settings session")
}

val localSettingsModule = module {
    single<SettingsRepository> { LocalSettings(get()) }
    viewModel {
        val checker = AndroidPermissionChecker(get())
        SignedOutSettingsViewModel(get(), object : PermissionChecker by checker {
            override fun isRequestable(permission: AppPermission) =
                permission == AppPermission.NOTIFICATIONS && checker.isRequestable(permission)
        })
    }
}
