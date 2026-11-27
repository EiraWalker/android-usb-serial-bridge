package io.github.eirawalker.usbserialbridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;

/** Native Android discovery. This provider offers no tables, files, or hardware operations. */
public final class BridgeProvider extends ContentProvider {
    private IBinder endpoint;

    @Override public boolean onCreate() {
        endpoint = new BridgeBinder(getContext());
        return true;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!Wire.GET_BRIDGE.equals(method)) return null;
        Bundle result = new Bundle();
        result.putBinder(Wire.BINDER_KEY, endpoint);
        return result;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        throw new UnsupportedOperationException();
    }

    @Override public String getType(Uri uri) {
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
