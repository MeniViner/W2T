package w2t.cloud

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveWakeInstrumentedTest {
    @Test fun schedulerMatchesBuildAndOnlyKeepsResumableWork() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val component = ComponentName(app, ArchiveJob::class.java)
        val cloud = app.packageName == "com.menis10tec.w2t.qa.cloud"
        require(cloud || app.packageName == "com.menis10tec.w2t.qa")
        val info = try { app.packageManager.getServiceInfo(component, 0) }
            catch (_: PackageManager.NameNotFoundException) { null }
        if (!cloud) {
            assertNull(info)
            assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(android.Manifest.permission.INTERNET))
            return
        }
        assertEquals("android.permission.BIND_JOB_SERVICE", requireNotNull(info).permission)
        assertEquals(PackageManager.PERMISSION_GRANTED,
            app.checkSelfPermission(android.Manifest.permission.RECEIVE_BOOT_COMPLETED))
        val id = 20261228 // test-only job, no access to the production job ID or private preferences
        val jobs = requireNotNull(app.getSystemService(JobScheduler::class.java))
        val wake = ArchiveWake(app, id)
        val pending = mapOf("resume" to true, "binding" to "qa", "pending/qa/synthetic" to true)
        try {
            wake.reconcile(pending)
            val initial = requireNotNull(jobs.getPendingJob(id))
            assertEquals(component, initial.service)
            assertTrue(initial.isPersisted)
            assertTrue(initial.isPeriodic)
            assertEquals(JobInfo.NETWORK_TYPE_ANY, initial.networkType)
            wake.reconcile(pending + (UNMETERED to true))
            assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, jobs.getPendingJob(id)?.networkType)
            wake.reconcile(pending - "resume")
            assertNull(jobs.getPendingJob(id))
            wake.reconcile(pending + ("binding" to "another"))
            assertNull(jobs.getPendingJob(id))
        } finally {
            jobs.cancel(id)
        }
        // Opt in only on a disposable emulator. The shell harness kills this process,
        // forces a no-credentials wake, reboots, verifies persistence and cancels this ID.
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments()
                .getString("w2tWakeAcrossBoot") == "true") {
            check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
            check(!app.getSharedPreferences("media-sync", 0).getBoolean("resume", false))
            wake.reconcile(pending + (UNMETERED to true))
            assertTrue(requireNotNull(jobs.getPendingJob(id)).isPersisted)
        }
    }
}
