package ai.muse.gadgeteverywhere;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/** Lets the tests reset the probe and wait for what it received: call("reset") and call("await", arg = milliseconds). */
public class IntentProbeProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if ("reset".equals(method)) {
            IntentProbe.reset();
            return Bundle.EMPTY;
        }
        if ("await".equals(method)) {
            try {
                Bundle seen = IntentProbe.await(Long.parseLong(arg));
                Bundle out = new Bundle();
                out.putBoolean("received", seen != null);
                if (seen != null) out.putAll(seen);
                return out;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return null;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
