package w2t.local;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.ResultReceiver;
import android.provider.OpenableColumns;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;

/** Runs in the instrumentation APK's own UID. No application classes or app-private paths. */
public final class DelayedShareReceiver extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Intent share = getIntent();
        String pkg = getPackageName();
        ResultReceiver reply = share.getParcelableExtra("result");
        if (reply == null || !pkg.matches("com\\.menis10tec\\.w2t\\.qa(\\.cloud)?\\.test")
                || !(Intent.ACTION_SEND_MULTIPLE.equals(share.getAction()) || Intent.ACTION_SEND.equals(share.getAction()))) {
            finish();
            return;
        }
        String authority = pkg.substring(0, pkg.length() - 5) + ".attachment";
        new Thread(() -> {
            Bundle result = new Bundle();
            try {
                Thread.sleep(1500);
                int expected = share.getIntExtra("batchCount", 2);
                boolean photos = share.hasExtra("batchCount");
                if (expected < 1 || expected > 100) throw new IllegalArgumentException();
                ArrayList<Uri> streams;
                if (Intent.ACTION_SEND.equals(share.getAction())) {
                    streams = new ArrayList<>();
                    streams.add(share.getParcelableExtra(Intent.EXTRA_STREAM));
                } else streams = share.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                ClipData clip = share.getClipData();
                if (streams == null || streams.size() != expected || clip == null || clip.getItemCount() != expected)
                    throw new IllegalArgumentException();
                for (int i = 0; i < streams.size(); i++) {
                    Uri uri = streams.get(i);
                    if (!authority.equals(uri.getAuthority()) || !"content".equals(uri.getScheme())
                            || !uri.equals(clip.getItemAt(i).getUri())) throw new IllegalArgumentException();
                    if (checkCallingOrSelfUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED) throw new IllegalStateException();
                    try (android.database.Cursor cursor = getContentResolver().query(uri,
                            new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                        if (cursor == null || !cursor.moveToFirst()) throw new IllegalStateException();
                        result.putString("name" + i, cursor.getString(0));
                    }
                    result.putString("type" + i, getContentResolver().getType(uri));
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    try (InputStream stream = getContentResolver().openInputStream(uri)) {
                        byte[] buffer = new byte[8192];
                        int n;
                        while ((n = stream.read(buffer)) > 0) digest.update(buffer, 0, n);
                    }
                    result.putByteArray("sha" + i, digest.digest());
                    if (i == 0 || photos) {
                        try (InputStream in = getContentResolver().openInputStream(uri)) {
                            ExifInterface exif = new ExifInterface(in);
                            result.putString(photos ? "date" + i : "date", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
                            if (photos) result.putString("offset" + i, exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL));
                            result.putInt("orientation", exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0));
                        }
                    } else {
                        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                        try {
                            retriever.setDataSource(this, uri);
                            result.putString("video", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE));
                        } finally {
                            retriever.release();
                        }
                    }
                }
                reply.send(RESULT_OK, result);
            } catch (Exception e) {
                result.putString("error", e.getClass().getSimpleName());
                reply.send(RESULT_CANCELED, result);
            } finally {
                runOnUiThread(this::finish);
            }
        }).start();
    }
}
