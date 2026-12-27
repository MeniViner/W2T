package w2t.local

import android.app.Application
import com.drdisagree.teledrive.domain.model.AppLanguage
import com.drdisagree.teledrive.presentation.settings.AppLanguageRow
import com.drdisagree.teledrive.presentation.settings.LocalAppLanguageRow
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
    internal val updates by lazy { UpdateAlerts(this) }
    internal val archive by lazy { w2t.cloud.ArchiveSessions(this) }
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

    private val sessions get() = (application as OfflineApplication).archive
    private val account get() = sessions.account
    private val cloud get() = sessions.cloud
    private val chats by viewModels<ChatSession>()

    override fun onStop() {
        chats.leaveLocked()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        cloud.google.request()
        if (releaseUpdates) {
            val alerts = (application as OfflineApplication).updates
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { applicationContext.pruneOldUpdates() }
                runCatching { alerts.schedule() }
                alerts.check()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private val incoming by viewModels<IncomingShares>()
    private fun receive(input: Intent) {
        if (releaseUpdates && input.action == OPEN_UPDATE) {
            lifecycleScope.launch { (application as OfflineApplication).updates.check(opened = true) }
        } else incoming.receive(input)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receive(intent)
        enableEdgeToEdge(SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT))
        chats.cloud = cloud
        setContent {
            LaunchedEffect(cloud.revision) { chats.refresh() }
            val stored = settings.preferences.collectAsStateWithLifecycle(null).value ?: return@setContent
            val languageManager = if (android.os.Build.VERSION.SDK_INT >= 33)
                getSystemService(android.app.LocaleManager::class.java) else null
            val configured = stored.language.takeIf { it == AppLanguage.HEBREW || it == AppLanguage.ENGLISH } ?: AppLanguage.SYSTEM
            var tags by remember { mutableStateOf(
                if (android.os.Build.VERSION.SDK_INT >= 33 && languageManager != null)
                    languageManager.applicationLocales.toLanguageTags() else ""
            ) }
            val language = if (android.os.Build.VERSION.SDK_INT >= 33 && languageManager != null) {
                // System and an explicit language can resolve to the same locale, so
                // returning from Settings does not necessarily recreate this activity.
                DisposableEffect(languageManager) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME)
                            tags = languageManager.applicationLocales.toLanguageTags()
                    }
                    lifecycle.addObserver(observer)
                    onDispose { lifecycle.removeObserver(observer) }
                }
                LaunchedEffect(Unit) {
                    if (configured != AppLanguage.SYSTEM && languageManager.applicationLocales.isEmpty) {
                        languageManager.applicationLocales = android.os.LocaleList.forLanguageTags(configured.code)
                        tags = languageManager.applicationLocales.toLanguageTags()
                    }
                    if (stored.language != AppLanguage.SYSTEM) settings.update { it.copy(language = AppLanguage.SYSTEM) }
                }
                if (tags.isBlank()) configured else effectiveLanguage(AppLanguage.SYSTEM, tags)
            } else configured
            val system = androidx.compose.ui.platform.LocalConfiguration.current
            val prefs = stored.copy(language = effectiveLanguage(language, system.locales.toLanguageTags()))
            var securePages by remember { mutableIntStateOf(0) }
            var secureWindow by remember { mutableStateOf(false) }
            val privateChat = chats.folders.folder == ChatFolder.LOCKED
            LaunchedEffect(prefs.blockScreenCapture, prefs.appLockEnabled, securePages, privateChat) {
                val flag = WindowManager.LayoutParams.FLAG_SECURE
                if (privateChat || securePages > 0 || prefs.blockScreenCapture || prefs.appLockEnabled) window.addFlags(flag) else window.clearFlags(flag)
                secureWindow = (window.attributes.flags and flag) != 0
            }
            val state = AppUiState(
                loading = false, onboardingComplete = true, theme = prefs.theme, language = prefs.language,
                themeColor = prefs.themeColor, themeStyle = prefs.themeStyle, pureBlack = prefs.pureBlack,
                liquidGlass = prefs.liquidGlass, compactLayout = prefs.layoutDensity == LayoutDensity.COMPACT
            )
            val localized = remember(system,prefs.language) {
                createConfigurationContext(android.content.res.Configuration(system).apply {
                    setLocale(java.util.Locale.forLanguageTag(prefs.language.code))
                }).resources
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
                            val prefsTab: @Composable () -> Unit = { ChatPreferences(chats) }
                            val languageRow = remember(prefs.language, language) { AppLanguageRow(
                                effective = prefs.language,
                                systemDefault = language == AppLanguage.SYSTEM,
                                openSystem = {
                                    android.os.Build.VERSION.SDK_INT >= 33 && languageManager != null && openAppLanguageSettings(android.os.Build.VERSION.SDK_INT, packageName) { uri ->
                                        startActivity(Intent(android.provider.Settings.ACTION_APP_LOCALE_SETTINGS,
                                            android.net.Uri.parse(uri)))
                                    }
                                },
                                select = { choice ->
                                    if (android.os.Build.VERSION.SDK_INT >= 33 && languageManager != null) {
                                        languageManager.applicationLocales = android.os.LocaleList.forLanguageTags(choice.code)
                                        tags = languageManager.applicationLocales.toLanguageTags()
                                    } else lifecycleScope.launch { settings.update { it.copy(language = choice) } }
                                }
                            ) }
                            val platformFeedback = androidx.compose.ui.platform.LocalHapticFeedback.current
                            val feedback = remember(platformFeedback) {
                                TouchFeedback(getSharedPreferences("w2t.device", 0), platformFeedback)
                            }
                            CompositionLocalProvider(LocalAppLanguageRow provides languageRow,
                                androidx.compose.ui.platform.LocalHapticFeedback provides feedback,
                                com.drdisagree.teledrive.presentation.settings.sections.LocalTouchFeedbackRow provides {
                                    TouchFeedbackSetting(feedback)
                                },
                                w2t.cloud.LocalVideoWindowSecure provides (secureWindow || securePages > 0 ||
                                    prefs.blockScreenCapture || prefs.appLockEnabled),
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
                                com.drdisagree.teledrive.presentation.settings.LocalChatAbout provides { ChatAbout() },
                                LocalHomePresenter provides home, LocalChats provides chatTab,
                                com.drdisagree.teledrive.presentation.navigation.LocalMediaLibrary provides filesTab,
                                com.drdisagree.teledrive.presentation.navigation.LocalChatSettings provides prefsTab,
                                com.drdisagree.teledrive.presentation.navigation.LocalReadingChat provides (chats.current != null)) {
                                SharedDrive(state, pendingShare, chats, incoming)
                                if (releaseUpdates && incoming.current == null && !chats.busy && chats.sources.isEmpty()) {
                                    UpdatePrompt((application as OfflineApplication).updates)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
