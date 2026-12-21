package w2t.local

import androidx.compose.foundation.layout.*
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
import androidx.compose.material.icons.rounded.*

@Composable
internal fun ChatPreferences() {
    val prefs = LocalContext.current.getSharedPreferences("chat.import",0)
    var zone by remember { mutableStateOf(prefs.getString("zone",null)) }
    var downloads by remember { mutableStateOf(prefs.getBoolean("downloads",false)) }
    var picker by remember { mutableStateOf(false) }
    val system = tr(R.string.chat_system) + " · " + ZoneId.systemDefault().id
    SettingsGroup(tr(R.string.w_chats)) {
        add { SettingsSwitchRow(tr(R.string.chat_downloads), downloads, {
            downloads = it
            prefs.edit().putBoolean("downloads",it).apply()
        }, icon = Icons.Rounded.Download) }
        add { SettingsClickRow(tr(R.string.w_zone), { picker = true }, zone ?: system, icon = Icons.Rounded.Schedule) }
    }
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
