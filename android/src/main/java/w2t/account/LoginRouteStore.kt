package w2t.account

import android.app.Application
import android.util.AtomicFile
import com.drdisagree.teledrive.core.crypto.KeystoreManager
import java.io.File

internal class LoginRouteStore(app: Application) {
    private val file = AtomicFile(File(app.noBackupFilesDir, "w2t-proxy-v1"))
    private val cipher by lazy { KeystoreManager() }

    @Synchronized
    fun read(): LoginRoutes {
        if (!file.baseFile.exists()) return LoginRoutes()
        val bytes = cipher.decrypt(file.readFully())
        return try { LoginRoutes.decode(bytes) } finally { bytes.fill(0) }
    }

    @Synchronized
    fun write(routes: LoginRoutes) {
        val bytes = routes.bytes()
        val sealed = try { cipher.encrypt(bytes) } finally { bytes.fill(0) }
        val out = file.startWrite()
        try {
            out.write(sealed)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }
}
