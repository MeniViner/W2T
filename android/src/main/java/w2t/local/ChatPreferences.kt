package w2t.local

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.settings.*
import java.time.ZoneId
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*

@Composable
internal fun ChatPreferences(vm: ChatSession) {
    val prefs = LocalContext.current.getSharedPreferences("chat.import",0)
    val media = LocalContext.current.getSharedPreferences("media-sync", 0)
    val nameKey = vm.library.preferenceKey()
    var preferred by remember(nameKey) { mutableStateOf(prefs.getString(nameKey, "").orEmpty()) }
    var editName by remember(nameKey) { mutableStateOf(false) }
    if (editName) {
        var draft by remember { mutableStateOf(preferred) }
        AlertDialog(onDismissRequest = { editName = false }, title = { Text(tr(R.string.v5_name)) },
            text = {
                OutlinedTextField(draft, { if (it.length <= 256) draft = it }, singleLine = true,
                    supportingText = { Text(tr(R.string.v5_hint)) })
            }, confirmButton = {
                TextButton({
                    preferred = draft.trim()
                    prefs.edit().putString(nameKey, preferred).apply()
                    editName = false
                }) { Text(tr(R.string.v5_apply)) }
            }, dismissButton = { TextButton({ editName = false }) { Text(tr(R.string.w_cancel)) } })
    }
    var unmetered by remember { mutableStateOf(media.getBoolean(w2t.cloud.UNMETERED, false)) }
    var zone by remember { mutableStateOf(prefs.getString("zone",null)) }
    var downloads by remember { mutableStateOf(prefs.getBoolean("downloads",false)) }
    var group by remember { mutableStateOf(prefs.getBoolean("type", true)) }
    var combined by remember { mutableStateOf(prefs.getBoolean("combineVisuals", true)) }
    var picker by remember { mutableStateOf(false) }
    val system = tr(R.string.chat_system) + " · " + ZoneId.systemDefault().id
    SettingsGroup(tr(R.string.w_chats)) {
        add { SettingsClickRow(tr(R.string.v5_name), { editName = true }, preferred.ifBlank { tr(R.string.v5_hint) },
            icon = Icons.Rounded.Person) }
        add { SettingsSwitchRow(tr(R.string.chat_split), vm.splitChats, vm::changeSplitChats,
            icon = Icons.Rounded.Group) }
        add { SettingsSwitchRow(tr(R.string.chat_downloads), downloads, {
            downloads = it
            prefs.edit().putBoolean("downloads",it).apply()
        }, icon = Icons.Rounded.Download) }
        add { SettingsSwitchRow(tr(R.string.w_type), group, {
            group = it
            prefs.edit().putBoolean("type", it).apply()
        }, icon = Icons.Rounded.Folder) }
        if (group) add {
            SettingsSwitchRow(tr(R.string.f_combine_visuals), combined, {
                combined = it
                prefs.edit().putBoolean("combineVisuals", it).apply()
            }, icon = Icons.Rounded.PhotoLibrary)
        }
        if (com.drdisagree.teledrive.BuildConfig.CLOUD_ENABLED) add {
            SettingsSwitchRow(tr(R.string.backup_unmetered), unmetered, {
                unmetered = it
                media.edit().putBoolean(w2t.cloud.UNMETERED, it).apply()
            }, icon = Icons.Rounded.Wifi)
        }
        add { SettingsClickRow(tr(R.string.w_zone), { picker = true }, ltrValue(zone ?: system), icon = Icons.Rounded.Schedule) }
    }
    StorageControls(vm)
    if (picker) {
        var q by remember { mutableStateOf("") }
        val zones = remember { ZoneId.getAvailableZoneIds().sorted() }
        fun choose(value:String?) {
            prefs.edit().putString("zone",value).apply()
            zone = value
            picker = false
        }
        com.drdisagree.teledrive.presentation.ActionPage(onDismissRequest={picker=false},title={ Text(tr(R.string.w_zone)) },text={
            Column {
                OutlinedTextField(q,{q=it},singleLine=true, placeholder={Text(tr(R.string.cp_zone))})
                LazyColumn(Modifier.fillMaxWidth()) {
                    item { TextButton(onClick={choose(null)}) {Text(system)} }
                    items(zones.filter { it.contains(q.trim(),true) }) { id ->
                        TextButton(onClick={choose(id)}) { Text(id) }
                    }
                }
            }
        },confirmButton={TextButton(onClick={picker=false}) { Text(tr(R.string.w_cancel)) }})
    }
}

internal enum class AboutLink(val url: String) {
    RELEASES("https://github.com/MeniViner/W2T/releases"),
    PROJECT("https://github.com/MeniViner/W2T"),
    SUPPORT("https://github.com/MeniViner/W2T/issues"),
    PRIVACY("https://gist.github.com/MeniViner/0aa86c10ff80e94ce1e8329dc5984822"),
    LICENSE("https://github.com/MeniViner/W2T/blob/main/LICENSE"),
    TELEDRIVE("https://github.com/Mahmud0808/TeleDrive"),
    HEEBO("https://github.com/google/fonts/blob/main/ofl/heebo/OFL.txt")
}

internal fun openAboutLink(link: AboutLink, launch: (String) -> Unit): Boolean = try {
    launch(link.url)
    true
} catch (_: android.content.ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

@Composable
internal fun ChatAbout() {
    val context = LocalContext.current
    val version = com.drdisagree.teledrive.presentation.platform.LocalAppVersion.current
    val icon = remember(context) {
        context.packageManager.getApplicationIcon(context.applicationInfo).toBitmap(144, 144).asImageBitmap()
    }
    var licenses by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val arrow: @Composable () -> Unit = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) }
    fun visit(link: AboutLink) {
        failed = !openAboutLink(link) { url ->
            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        }
    }
    Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.primaryContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Image(icon, null, Modifier.size(48.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text("W2T", style = MaterialTheme.typography.titleLarge)
                Text(ltrValue(version), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
    SettingsGroup(tr(R.string.up_group)) {
        if (releaseUpdates) add { UpdatePermissionRow() }
        if (com.drdisagree.teledrive.BuildConfig.APPLICATION_ID == "com.menis10tec.w2t") add { UpdateRow() }
        if (com.drdisagree.teledrive.BuildConfig.APPLICATION_ID != "com.menis10tec.w2t") add { SettingsClickRow(tr(R.string.a_updates), { visit(AboutLink.RELEASES) }, trailing = arrow, icon = Icons.Rounded.Update) }
    }
    SettingsGroup(tr(R.string.rc_privacy)) {
        add { SettingsClickRow(tr(R.string.rc_contact), { visit(AboutLink.SUPPORT) }, trailing = arrow, icon = Icons.Rounded.Feedback) }
        add { SettingsClickRow(tr(R.string.rc_policy_link), { visit(AboutLink.PRIVACY) },
            tr(R.string.a_policy), trailing = arrow, icon = Icons.Rounded.PrivacyTip) }
    }
    SettingsGroup(tr(R.string.a_licenses)) {
        add { SettingsClickRow("TeleDrive", { visit(AboutLink.TELEDRIVE) }, tr(R.string.rc_credits), trailing = arrow, icon = Icons.Rounded.Source) }
        add { SettingsClickRow(tr(R.string.v5_licenses), { licenses = true }, "Apache 2.0 · Heebo", trailing = arrow, icon = Icons.Rounded.Article) }
    }
    if (licenses) com.drdisagree.teledrive.presentation.SlidePage({ licenses = false }) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                TextButton({ licenses = false }) { Text(tr(R.string.w_back)) }
                SettingsGroup(tr(R.string.v5_licenses)) {
                    add { SettingsClickRow("Apache 2.0", { visit(AboutLink.LICENSE) }, trailing = arrow, icon = Icons.Rounded.Article) }
                    add { SettingsClickRow("Heebo · SIL OFL 1.1", { visit(AboutLink.HEEBO) }, trailing = arrow, icon = Icons.Rounded.TextFields) }
                }
            }
        }
    }
    if (failed) {
        val message = tr(R.string.a_link_failed)
        LaunchedEffect(message) {
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
            failed = false
        }
    }
}
