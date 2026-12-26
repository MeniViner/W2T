package w2t.firebase

import android.app.Application
import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import com.drdisagree.teledrive.domain.model.*
import com.drdisagree.teledrive.domain.repository.SettingsRepository
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import w2t.cloud.UNMETERED
import w2t.local.ArchiveStorage

/** Explicit allowlist. No login secrets, local paths, grants, locks or cryptographic material. */
internal class PortableSettings(
    private val storage: ArchiveStorage,
    private val settings: SettingsRepository,
    private val locales: LocaleAccess? = null
) {
    interface LocaleAccess {
        fun read(): AppLanguage
        fun write(language: AppLanguage)
    }

    private val imports = storage.preferences("chat.import")
    private val prefs = storage.preferences("media-sync")

    fun encode(p: UserPreferences) = serialize(p, true)

    private fun serialize(p: UserPreferences, device: Boolean) = JSONObject()
        .put("version", 1)
        .put("theme", p.theme.name).put("color", p.themeColor?.name.orEmpty())
        .put("style", p.themeStyle.name).put("black", p.pureBlack).put("glass", p.liquidGlass)
        .put("battery", p.liquidGlassBatterySaver).put("density", p.layoutDensity.name)
        .put("language", (if (device) locales?.read() ?: p.language else p.language).name)
        .put("view", p.viewMode.name).put("grid", p.gridSize)
        .put("gallery", p.galleryViewMode.name).put("columns", p.galleryGridSize)
        .put("sort", p.sortField.name).put("order", p.sortDirection.name)
        .put("gallerySort", p.gallerySortField.name).put("galleryOrder", p.gallerySortDirection.name)
        .put("cache", p.maxCacheSizeMb).put("background", p.backgroundPlayback)
        .put("resume", p.resumePlayback).put("stream", p.streamBeforeDownload)
        .put("notifications", p.backupNotifications).put("failures", p.failureNotifications)
        .put("wifi", device && prefs.getBoolean(UNMETERED, false))
        .put("zone", if (device) imports.getString("zone", "").orEmpty() else "").put("downloads", device && imports.getBoolean("downloads", false))
        .put("type", !device || imports.getBoolean("type", true)).put("combine", !device || imports.getBoolean("combineVisuals", true))
        .toString()

    suspend fun syncReaderNames(user: GoogleStore, current: () -> Boolean) {
        val names = storage.preferences("w2t.self")
        val library = w2t.local.Library(storage)
        val remote = user.readerNames()
        for (record in library.records()) {
            val id = record.conversationId
            if (library.textOwner(id) != user.owner) continue
            check(current())
            val key = "reader/${user.owner}/$id"
            val local = names.getString(id, null)
            val previous = prefs.getString(key, null)
            val server = remote[id]
            if (server != null && server != previous) {
                check(server.length <= 256 && current())
                check(names.edit().putString(id, server).commit())
                check(prefs.edit().putString(key, server).commit())
            } else if (local != null && local != server && previous == server) {
                check(user.saveName(id, server, local) && current())
                check(prefs.edit().putString(key, local).commit())
            }
        }
    }

    suspend fun sync(user: GoogleStore, current: () -> Boolean) {
        val key = "google-settings/${user.owner}"
        val previous = prefs.getString(key, null)
        val remote = user.settings()
        val local = encode(settings.preferences.first())
        check(current())
        val lastOwner = prefs.getString("settings-owner", null)
        val firstOnSharedDevice = remote == null && previous == null && lastOwner != null && lastOwner != user.owner
        val restore = if (firstOnSharedDevice) serialize(UserPreferences(), false)
            else remote?.takeIf { it != previous || lastOwner != user.owner }
        if (restore != null) {
            val data = JSONObject(restore)
            require(data.getInt("version") == 1)
            val language = AppLanguage.valueOf(data.getString("language"))
            require(language in setOf(AppLanguage.ENGLISH, AppLanguage.HEBREW, AppLanguage.SYSTEM))
            val zone = data.getString("zone").ifEmpty { null }
            if (zone != null) ZoneId.of(zone)
            settings.update { p ->
                check(current())
                p.copy(theme = AppTheme.valueOf(data.getString("theme")),
                    themeColor = data.getString("color").takeIf(String::isNotBlank)?.let(ThemeColor::valueOf),
                    themeStyle = ThemeStyle.valueOf(data.getString("style")),
                    pureBlack = data.getBoolean("black"), liquidGlass = data.getBoolean("glass"),
                    liquidGlassBatterySaver = data.getBoolean("battery"),
                    layoutDensity = LayoutDensity.valueOf(data.getString("density")),
                    language = if (locales == null) language else AppLanguage.SYSTEM,
                    viewMode = ViewMode.valueOf(data.getString("view")), gridSize = data.getInt("grid").coerceIn(1, 12),
                    galleryViewMode = ViewMode.valueOf(data.getString("gallery")),
                    galleryGridSize = data.getInt("columns").coerceIn(1, 12),
                    sortField = FileSortField.valueOf(data.getString("sort")),
                    sortDirection = SortDirection.valueOf(data.getString("order")),
                    gallerySortField = FileSortField.valueOf(data.getString("gallerySort")),
                    gallerySortDirection = SortDirection.valueOf(data.getString("galleryOrder")),
                    maxCacheSizeMb = data.getInt("cache").coerceIn(0, 102400),
                    backgroundPlayback = data.getBoolean("background"), resumePlayback = data.getBoolean("resume"),
                    streamBeforeDownload = data.getBoolean("stream"), backupNotifications = data.getBoolean("notifications"),
                    failureNotifications = data.getBoolean("failures"))
            }
            check(current())
            check(imports.edit().putString("zone", zone).putBoolean("downloads", data.getBoolean("downloads"))
                .putBoolean("type", data.getBoolean("type")).putBoolean("combineVisuals", data.getBoolean("combine")).commit())
            check(prefs.edit().putBoolean(UNMETERED, data.getBoolean("wifi")).commit())
            if (locales != null && locales.read() != language) locales.write(language)
            if (firstOnSharedDevice) check(current() && user.saveSettings(null, restore))
        } else if (local != remote) {
            check(remote != null || previous == null)
            check(user.saveSettings(remote, local))
        }
        check(current() && prefs.edit().putString(key, restore ?: local)
            .putString("settings-owner", user.owner).commit())
    }
}

internal fun localeAccess(app: Application): PortableSettings.LocaleAccess? {
    if (Build.VERSION.SDK_INT < 33) return null
    val manager = app.getSystemService(LocaleManager::class.java) ?: return null
    return object : PortableSettings.LocaleAccess {
        override fun read(): AppLanguage = when (manager.applicationLocales[0]?.language) {
            "he", "iw" -> AppLanguage.HEBREW
            "en" -> AppLanguage.ENGLISH
            else -> AppLanguage.SYSTEM
        }
        override fun write(language: AppLanguage) {
            manager.applicationLocales = if (language == AppLanguage.SYSTEM) LocaleList.getEmptyLocaleList()
                else LocaleList.forLanguageTags(language.code)
        }
    }
}
