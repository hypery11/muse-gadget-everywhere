package ai.muse.gadgeteverywhere;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Test-only content source owned by the test package (a different package than the app).
 * It runs in its own process and has no Kotlin runtime, so it is plain Java. The body is
 * generated: ?hex=0102 gives those bytes, ?size=N gives N zero bytes. There is no size column.
 */
public class TestFileProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    /** ?delay=N sleeps N ms in query() and getType(); ?openDelay=N sleeps in openFile(): a source that answers slowly. */
    private static void sleep(Uri uri, String param) {
        final String value = uri.getQueryParameter(param);
        if (value == null) return;
        try { Thread.sleep(Long.parseLong(value)); } catch (InterruptedException | NumberFormatException ignored) { }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        sleep(uri, "openDelay");
        final String hex = uri.getQueryParameter("hex");
        final String size = uri.getQueryParameter("size");
        final byte[] fixed;
        final long length;
        if (hex != null) {
            fixed = new byte[hex.length() / 2];
            for (int i = 0; i < fixed.length; i++) fixed[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
            length = fixed.length;
        } else if (size != null) { fixed = null; length = Long.parseLong(size); }
        else throw new FileNotFoundException();
        try {
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            new Thread(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    if (fixed != null) out.write(fixed);
                    else {
                        byte[] zeros = new byte[64 * 1024];
                        for (long left = length; left > 0; ) {
                            int n = (int) Math.min(zeros.length, left);
                            out.write(zeros, 0, n); left -= n;
                        }
                    }
                } catch (IOException ignored) { }
            }).start();
            return pipe[0];
        } catch (IOException e) { throw new FileNotFoundException(); }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { sleep(uri, "delay"); return null; }
    @Override public String getType(Uri uri) { sleep(uri, "delay"); return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
