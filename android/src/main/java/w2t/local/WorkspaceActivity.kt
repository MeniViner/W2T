package w2t.local

import android.app.Application
import com.drdisagree.teledrive.domain.model.AppLanguage
import com.drdisagree.teledrive.presentation.LocalLanguageSettings
import com.drdisagree.teledrive.presentation.LocalSecurePage
import android.content.Intent
import com.drdisagree.teledrive.presentation.navigation.LocalChats
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.*
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drdisagree.teledrive.core.files.PendingShare
import com.drdisagree.teledrive.domain.model.LayoutDensity
import com.drdisagree.teledrive.domain.repository.SettingsRepository
import com.drdisagree.teledrive.presentation.AppUiState
import com.drdisagree.teledrive.presentation.home.LocalHomePresenter
import com.drdisagree.teledrive.presentation.platform.ProvidePlatformActions
import com.drdisagree.teledrive.presentation.platform.ProvideTvFocus
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.koin.core.context.startKoin
import w2t.drive.localFilesModule

class OfflineApplication : Application(), coil3.SingletonImageLoader.Factory {
    private val files by inject<com.drdisagree.teledrive.domain.repository.FileRepository>()
    override fun newImageLoader(context: coil3.PlatformContext) = localImages(context, files)

    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidContext(this@OfflineApplication)
            modules(offlineModule, localSettingsModule, localFilesModule, localPreviewModule)
        }
    }
}

class WorkspaceActivity : FragmentActivity() {
    private val settings by inject<SettingsRepository>()
    private val pendingShare by inject<PendingShare>()
    private val home by viewModel<DeviceHome>()

    private val account by viewModels<w2t.account.AccountSession>()
    private val cloud by viewModels<w2t.cloud.CloudSession>()
    private val chats by viewModels<ChatSession>()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private val incoming by viewModels<IncomingShares>()
    private fun receive(input: Intent) = incoming.receive(input)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receive(intent)
        enableEdgeToEdge(SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT))
        cloud.observe(account)
        chats.cloud = cloud
        setContent {
            val stored = settings.preferences.collectAsStateWithLifecycle(null).value ?: return@setContent
            val languageManager = if (android.os.Build.VERSION.SDK_INT >= 33)
                getSystemService(android.app.LocaleManager::class.java) else null
            val configured = stored.language.takeIf { it == AppLanguage.HEBREW || it == AppLanguage.ENGLISH } ?: AppLanguage.SYSTEM
            val language = if (android.os.Build.VERSION.SDK_INT >= 33 && languageManager != null) {
                val list = languageManager.applicationLocales
                val osLanguage = if (list.isEmpty) AppLanguage.SYSTEM else AppLanguage.fromCode(list[0]?.toLanguageTag())
                LaunchedEffect(Unit) {
                    if (configured != AppLanguage.SYSTEM && list.isEmpty) {
                        languageManager.applicationLocales = android.os.LocaleList.forLanguageTags(configured.code)
                    }
                    if (stored.language != AppLanguage.SYSTEM) settings.update { it.copy(language = AppLanguage.SYSTEM) }
                }
                osLanguage
            } else configured
            val prefs = stored.copy(language = language)
            var securePages by remember { mutableIntStateOf(0) }
            LaunchedEffect(prefs.blockScreenCapture, prefs.appLockEnabled, securePages) {
                val flag = WindowManager.LayoutParams.FLAG_SECURE
                if (securePages > 0 || prefs.blockScreenCapture || prefs.appLockEnabled) window.addFlags(flag) else window.clearFlags(flag)
            }
            val state = AppUiState(
                loading = false, onboardingComplete = true, theme = prefs.theme, language = prefs.language,
                themeColor = prefs.themeColor, themeStyle = prefs.themeStyle, pureBlack = prefs.pureBlack,
                liquidGlass = prefs.liquidGlass, compactLayout = prefs.layoutDensity == LayoutDensity.COMPACT
            )
            val system = androidx.compose.ui.platform.LocalConfiguration.current
            val localized = remember(system,prefs.language) {
                val language = when (prefs.language) {
                    com.drdisagree.teledrive.domain.model.AppLanguage.SYSTEM -> null
                    com.drdisagree.teledrive.domain.model.AppLanguage.HEBREW -> "he"
                    else -> "en"
                }
                if (language == null) resources else createConfigurationContext(
                    android.content.res.Configuration(system).apply { setLocale(java.util.Locale.forLanguageTag(language)) }
                ).resources
            }
            ProvideTvFocus {
                ProvidePlatformActions {
                    w2t.account.ProtectedWorkspace {
                        w2t.account.AccountHost(
                            account, com.drdisagree.teledrive.BuildConfig.CLOUD_ENABLED,
                            drive = { _, _ -> w2t.cloud.DrivePanel(cloud) }
                        ) {
                            val chatTab: @Composable () -> Unit = remember { { Chats(chats, cloud) } }
                            val filesTab: @Composable () -> Unit = remember { { MediaLibrary(chats,cloud) } }
                            val prefsTab: @Composable () -> Unit = { ChatPreferences() }
                            val setLanguage: ((String) -> Unit)? = if (android.os.Build.VERSION.SDK_INT >= 33 && languageManager != null)
                                { tag -> languageManager.applicationLocales = android.os.LocaleList.forLanguageTags(tag) } else null
                            CompositionLocalProvider(LocalLanguageSettings provides setLanguage,
                                com.drdisagree.teledrive.presentation.LocalEffectiveLanguage provides language,
                                LocalSecurePage provides { body ->
                                    DisposableEffect(Unit) {
                                        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                                        securePages++
                                        onDispose { securePages-- }
                                    }
                                    body()
                                },
                                androidx.compose.ui.platform.LocalResources provides localized,
                                androidx.compose.ui.platform.LocalConfiguration provides localized.configuration,
                                LocalHomePresenter provides home, LocalChats provides chatTab,
                                com.drdisagree.teledrive.presentation.navigation.LocalMediaLibrary provides filesTab,
                                com.drdisagree.teledrive.presentation.navigation.LocalChatSettings provides prefsTab,
                                com.drdisagree.teledrive.presentation.navigation.LocalReadingChat provides (chats.current != null)) {
                                SharedDrive(state, pendingShare, chats, incoming)
                            }
                        }
                    }
                }
            }
        }
    }
}
