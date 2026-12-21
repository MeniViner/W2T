package w2t.account

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.drdisagree.teledrive.BuildConfig
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class NativeBoundaryTest {
    @Test fun localUseDoesNotCreateDatabaseAndOnlyOptInBuildShipsNativeLibrary() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = File(context.filesDir, "tdlib")
        assertFalse(database.exists())
        ZipFile(context.applicationInfo.sourceDir).use { apk ->
            assertEquals(BuildConfig.CLOUD_ENABLED, apk.entries().asSequence().any { it.name.endsWith("/libtdjni.so") })
        }
        if (BuildConfig.CLOUD_ENABLED) {
            // Static synchronous query only. Never construct a client or pass credentials.
            val version = Client.execute(TdApi.GetOption("version")) as TdApi.OptionValueString
            assertTrue(version.value.isNotBlank())
        }
        assertFalse(database.exists())
    }
}
