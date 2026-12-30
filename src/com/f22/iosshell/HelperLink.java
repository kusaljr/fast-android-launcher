package com.f22.iosshell;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

/**
 * The app's end of the helper (rust_helper): a small Rust program that ADB starts and that may do what
 * an app may not, switch mobile data. It introduces itself here (see Meet) with a pipe to write to.
 * The manifest lets in only holders of DUMP, and this only the shell user.
 */
public final class HelperLink extends ContentProvider {
    static final String AUTHORITY = "com.f22.iosshell.helper";
    private static ParcelFileDescriptor pipe;

    /** The helper runs: somebody still holds the other end. */
    static synchronized boolean ready() {
        if (pipe == null) return false;
        StructPollfd p = new StructPollfd();
        p.fd = pipe.getFileDescriptor();
        p.events = (short) OsConstants.POLLOUT;
        try {
            Os.poll(new StructPollfd[] {p}, 0);
            if ((p.revents & (OsConstants.POLLERR | OsConstants.POLLNVAL)) == 0) return true;
        } catch (ErrnoException ignored) {
        }
        drop();
        return false;
    }

    /** Asks for mobile data on or off, without waiting. False: the helper is not running. */
    static synchronized boolean data(boolean on) {
        if (!ready()) return false;
        try {
            return Os.write(pipe.getFileDescriptor(), new byte[] {(byte) (on ? '1' : '0')}, 0, 1) == 1;
        } catch (ErrnoException | java.io.IOException e) {
            drop();
            return false;
        }
    }

    private static void drop() {
        try {
            if (pipe != null) pipe.close();
        } catch (java.io.IOException ignored) {
        }
        pipe = null;
    }

    @Override
    public Bundle call(String method, String arg, Bundle x) {
        int uid = Binder.getCallingUid();
        if (uid != Process.SHELL_UID && uid != 0) throw new SecurityException("shell only");
        if (x == null || !"hello".equals(method)) return null;
        x.setClassLoader(ParcelFileDescriptor.class.getClassLoader());
        ParcelFileDescriptor p = x.getParcelable("pipe");
        if (p == null) return null;
        synchronized (HelperLink.class) {
            drop();
            pipe = p;
        }
        return new Bundle();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
        return null;
    }

    @Override
    public String getType(Uri u) {
        return null;
    }

    @Override
    public Uri insert(Uri u, ContentValues v) {
        return null;
    }

    @Override
    public int delete(Uri u, String s, String[] a) {
        return 0;
    }

    @Override
    public int update(Uri u, ContentValues v, String s, String[] a) {
        return 0;
    }
}
