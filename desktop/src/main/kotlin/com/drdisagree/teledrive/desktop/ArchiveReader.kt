package com.drdisagree.teledrive.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import w2t.archive.Portable
import w2t.archive.Vault
import w2t.chat.*
import java.io.File
import java.nio.file.Files
import javax.swing.JFileChooser
import java.util.Locale

internal data class Conversation(val title:String,val messages:List<ChatMessage>)

internal fun readBackup(source:File, pass:CharArray): List<Conversation> {
    val temp=Files.createTempDirectory("w2t-reader-").toFile()
    try {
        val encrypted=File(temp,"archive")
        val restored=File(temp,"restored")
        source.inputStream().buffered().use { Portable.unpack(it,encrypted) }
        Vault.restore(encrypted,restored,pass)
        var total=0L
        return restored.listFiles().orEmpty().filter { it.isDirectory }.map { folder ->
            val record=File(folder,"record.json")
            require(record.length() in 1..8388608L)
            val meta=Json.parseToJsonElement(record.readText()).jsonObject
            fun field(name:String)=meta.getValue(name).jsonPrimitive.content
            val txt=File(folder,field("transcript")).canonicalFile
            require(txt.toPath().startsWith(folder.canonicalFile.toPath()))
            total+=txt.length()
            require(txt.length() in 1..16777216L && total<=33554432L)
            Conversation(field("title"),Transcript.parse(txt.readText(),field("zone"),field("dayFirst").toBooleanStrict()))
        }.also { require(it.isNotEmpty()) }
    } finally { pass.fill('\u0000'); temp.deleteRecursively() }
}

@Composable
internal fun ArchiveReader() {
    val he=Locale.getDefault().language in setOf("he","iw")
    fun label(en:String,iw:String)=if(he) iw else en
    var pass by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf(emptyList<Conversation>()) }
    var selected by remember { mutableStateOf<Conversation?>(null) }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.padding(26.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("W2T",style=MaterialTheme.typography.displaySmall)
            val current=selected
            when {
                busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                current!=null -> {
                    TextButton(onClick={selected=null;query=""}) { Text(label("Conversations","שיחות")) }
                    Text(current.title,style=MaterialTheme.typography.titleLarge)
                    OutlinedTextField(query,{query=it},label={Text(label("Search","חיפוש"))})
                    val visible=remember(query,current){current.messages.filter{it.text.contains(query,true)||it.sender?.contains(query,true)==true}}
                    LazyColumn { items(visible) { message ->
                        ListItem(headlineContent={Text(message.text)},supportingContent={Text(message.time+"  "+message.sender.orEmpty())})
                    }}
                }
                rows.isNotEmpty() -> {
                    TextButton(onClick={rows=emptyList()}) { Text(label("Close archive","סגירת הארכיון")) }
                    LazyColumn { items(rows) { row ->
                        TextButton(onClick={selected=row}) { Text(row.title+" · "+row.messages.size) }
                    }}
                }
                else -> {
                    Text(label("Read an encrypted W2T conversation backup offline","קריאת גיבוי שיחות מוצפן של W2T במצב מקומי"))
                    OutlinedTextField(pass,{pass=it},singleLine=true,visualTransformation=PasswordVisualTransformation(),
                        label={Text(label("Recovery passphrase","סיסמת השחזור"))})
                    Button(enabled=pass.length>=12,onClick={
                        val chooser=JFileChooser()
                        if(chooser.showOpenDialog(null)==JFileChooser.APPROVE_OPTION) {
                            val file=chooser.selectedFile
                            val chars=pass.toCharArray()
                            pass="";busy=true;failed=false
                            scope.launch {
                                try { rows=withContext(Dispatchers.IO){readBackup(file,chars)} }
                                catch(e:Exception){ if(e is CancellationException) throw e; failed=true }
                                finally {chars.fill('\u0000');busy=false}
                            }
                        }
                    }) { Text(label("Open backup","פתיחת גיבוי")) }
                    if(failed) Text(label("Check the passphrase, integrity and archive size.","בדקו את הסיסמה, תקינות הגיבוי וגודלו."))
                }
            }
        }
    }
}
