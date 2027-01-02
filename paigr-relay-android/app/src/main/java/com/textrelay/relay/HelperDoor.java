package com.textrelay.relay;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;

import com.textrelay.relay.shell.ShellMain;

/**
 * Where the helper hands itself over once it runs (ShellMain). Only Android's shell user can reach it: the permission it
 * takes is one no app can have, and who's asking is looked at again here. It holds no data.
 */
public final class HelperDoor extends ContentProvider {
    @Override
    public Bundle call(String method, String word, Bundle given) {
        int uid = Binder.getCallingUid();
        if (uid != Process.SHELL_UID && uid != 0) throw new SecurityException("not for uid " + uid);
        IBinder helper = given == null ? null : given.getBinder(ShellMain.HELPER);
        if (!ShellMain.HELPER.equals(method) || word == null || helper == null || getContext() == null) return null;
        IBinder app = CallDesk.get(getContext()).helper.came(word, helper);
        if (app == null) return null;
        Bundle back = new Bundle();
        back.putBinder(ShellMain.APP, app);
        return back;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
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
    public int delete(Uri uri, String where, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String where, String[] args) {
        return 0;
    }
}
