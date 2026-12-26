package w2t.local;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;

/** This Activity runs outside the target UID, so the grant crosses the actual Android boundary. */
public final class QaShareSender extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        String pkg = getPackageName();
        String file = getIntent().getStringExtra("file");
        if (!pkg.matches("com\\.menis10tec\\.w2t\\.qa(\\.cloud)?\\.test") ||
                file == null || !file.matches("QA-[a-f0-9]{8}\\.(zip|txt)")) {
            finish();
            return;
        }
        try {
            String authority = getPackageManager().getProviderInfo(
                new ComponentName(this, QaShareProvider.class), 0).authority;
            Uri uri = new Uri.Builder().scheme("content").authority(authority).appendPath(file).build();
            Intent export = new Intent(Intent.ACTION_SEND);
            export.setClassName(pkg.substring(0, pkg.length() - 5), "w2t.local.WorkspaceActivity");
            export.setType(getContentResolver().getType(uri));
            export.setClipData(ClipData.newRawUri("QA", uri));
            if (file.endsWith(".zip")) export.putExtra(Intent.EXTRA_STREAM, uri);
            export.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(export);
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException(e);
        } finally {
            finish();
        }
    }
}
