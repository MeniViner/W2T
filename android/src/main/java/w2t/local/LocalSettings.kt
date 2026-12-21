package w2t.local

import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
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

private val Context.localPreferences by preferencesDataStore(name = "w2t_local")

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
