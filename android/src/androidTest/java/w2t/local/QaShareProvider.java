package w2t.local;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Instrumentation UID only. Returns generated exports, never accesses the filesystem. */
public final class QaShareProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    private static String name(Uri uri) {
        String path = uri.getLastPathSegment();
        if (path == null || !path.matches("QA-[a-f0-9]{8}\\.(zip|txt)")) throw new IllegalArgumentException();
        return path;
    }

    private static byte[] payload(Uri uri) {
        String filename = name(uri);
        String token = filename.substring(3, 11);
        if (filename.endsWith(".txt")) {
            return ("08/05/2017, 09:12 - Assaf-" + token + ": text only\n"
                + "08/05/2017, 09:13 - Assaf-" + token + ": final line")
                .getBytes(StandardCharsets.UTF_8);
        }
        String transcript = "12/03/2018, 14:30 - Noa-" + token + ": שלום\nMixed text\n"
            + "12/03/2018, 14:31 - Noa-" + token + ": OK\n"
            + "12/03/2018, 14:31 - Noa-" + token + ": OK\n"
            + "12/03/2018, 14:32 - Noa-" + token + ": family.pdf (file attached)\n"
            + "12/03/2018, 14:33 - Noa-" + token + ": family archive";
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
            for (String entry : new String[]{"_chat.txt", "family.pdf"}) {
                ZipEntry item = new ZipEntry(entry);
                item.setTime(1514764800000L);
                zip.putNextEntry(item);
                zip.write((entry.equals("_chat.txt") ? transcript : "%PDF-1.4\n% Synthetic\n%%EOF")
                    .getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        } catch (IOException e) { throw new IllegalStateException(e); }
        return buffer.toByteArray();
    }

    @Override public String getType(Uri uri) {
        return name(uri).endsWith(".txt") ? "text/plain" : "application/zip";
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        MatrixCursor cursor = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cursor.addRow(new Object[]{"WhatsApp Chat with " + name(uri), payload(uri).length});
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException();
        byte[] bytes = payload(uri);
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            try (OutputStream stream = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                stream.write(bytes);
            }
            return pipe[0];
        } catch (IOException e) { throw new FileNotFoundException(); }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
    @Override public int delete(Uri uri, String where, String[] args) { return 0; }
}
