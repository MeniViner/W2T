package w2t.local

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/** The durable library and its disposable cache have separate roots on every client. */
internal class ArchiveStorage(
    val noBackupFilesDir: File,
    val cacheDir: File,
    val preferences: (String) -> SharedPreferences
) {
    constructor(context: Context) : this(context.noBackupFilesDir, context.cacheDir,
        { context.getSharedPreferences(it, 0) })
}
