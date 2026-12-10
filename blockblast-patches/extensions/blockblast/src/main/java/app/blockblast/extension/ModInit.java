/*
 * Block Blast patches (Morphe). Licensed under the GNU General Public License v3.0.
 */
package app.blockblast.extension;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.util.Log;

/**
 * Starts the extension features that need the app lifecycle. The patches declare this provider
 * in the manifest: Android creates providers when the app starts, before any activity, and it
 * needs no change to the app classes (which the NetEase wrapper keeps encrypted).
 */
public final class ModInit extends ContentProvider {
    @Override
    public boolean onCreate() {
        try {
            ScoreMod.init(getContext());
        } catch (Throwable t) {
            Log.e(ScoreMod.TAG, "Score multiplier: init", t);
        }
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
