package w2t.local

import android.content.SharedPreferences
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import w2t.ingest.Source
import w2t.ingest.StreamImport

/** One isolated synthetic client. Construct again from the same root to simulate process loss. */
internal class HostLibrary(val root: File, clock: () -> Long = System::currentTimeMillis) {
    private val stores = mutableMapOf<String, SharedPreferences>()
    val storage = ArchiveStorage(root, File(root, "cache")) { name ->
        stores.getOrPut(name) { DiskPreferences(File(root, "$name.json")) }
    }
    val library = Library(storage, now = clock)
    val prefs = storage.preferences("media-sync")

    suspend fun stage(vararg inputs: File): Snapshot =
        library.stage("", "Asia/Jerusalem", true, "Untitled") { dir ->
            StreamImport(dir).read(inputs.map { file -> Source(file.name, file.length(), file::inputStream) })
        }

    suspend fun ingest(vararg inputs: File): Snapshot {
        val staged = stage(*inputs)
        return when (val plan = library.plan(staged)) {
            is ImportPlan.Identical -> library.commitIdentical(plan.record, staged)
            is ImportPlan.Merge -> library.commitMerge(plan.record, staged, plan.alignment)
            ImportPlan.New -> library.commitNew(staged, waitForCloud = true)
            else -> error("Unexpected import decision: $plan")
        }
    }
}

/** Real files, fresh instances on restart, no Android runtime or shared in-memory preferences. */
private class DiskPreferences(private val file: File) : SharedPreferences {
    private val data = mutableMapOf<String, Any>()
    init {
        if (file.isFile) {
            val json = JSONObject(file.readText())
            for (key in json.keys()) {
                val value = json.get(key)
                data[key.drop(1)] = when (key.first()) {
                    'L' -> json.getLong(key)
                    'S' -> (value as JSONArray).let { a -> List(a.length()) { a.getString(it) }.toSet() }
                    else -> value
                }
            }
        }
    }
    override fun getAll() = data.toMap()
    override fun contains(key: String) = key in data
    override fun getString(key: String, def: String?) = data[key] as String? ?: def
    override fun getInt(key: String, def: Int) = data[key] as Int? ?: def
    override fun getLong(key: String, def: Long) = data[key] as Long? ?: def
    override fun getFloat(key: String, def: Float) = data[key] as Float? ?: def
    override fun getBoolean(key: String, def: Boolean) = data[key] as Boolean? ?: def
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, def: Set<String>?) = data[key] as Set<String>? ?: def
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        val edits = mutableMapOf<String, Any?>()
        var reset = false
        override fun putString(k: String, v: String?) = apply { edits[k] = v }
        override fun putStringSet(k: String, v: Set<String>?) = apply { edits[k] = v?.toSet() }
        override fun putLong(k: String, v: Long) = apply { edits[k] = v }
        override fun putBoolean(k: String, v: Boolean) = apply { edits[k] = v }
        override fun putFloat(k: String, v: Float) = apply { edits[k] = v }
        override fun putInt(k: String, v: Int) = apply { edits[k] = v }
        override fun remove(k: String) = apply { edits[k] = null }
        override fun clear() = apply { reset = true }
        override fun apply() { check(commit()) }
        override fun commit(): Boolean {
            if (reset) data.clear()
            for ((key, value) in edits) if (value == null) data.remove(key) else data[key] = value
            val json = JSONObject()
            data.forEach { (key, value) ->
                when (value) {
                    is Long -> json.put("L$key", value)
                    is Set<*> -> json.put("S$key", JSONArray(value))
                    else -> json.put("V$key", value)
                }
            }
            file.writeText(json.toString())
            return true
        }
    }
}
