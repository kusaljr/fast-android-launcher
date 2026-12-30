package com.f22.iosshell;

import android.content.pm.ProviderInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.system.Os;

import java.io.FileDescriptor;
import java.lang.reflect.Method;

/**
 * Not part of the app's process: what the helper (rust_helper) becomes for the moment it takes to
 * give the app the writing end of a pipe, as the shell user. With the reading end as its input it
 * then turns into the helper again, and all of Java is gone from it.
 */
public final class Meet {
    private static final String SHELL = "com.android.shell";
    private static final int TRIES = 60;

    /** The helper's own path, and the app's uid. */
    public static void main(String[] a) throws Exception {
        for (int i = 0; i < TRIES; i++) {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            boolean met = false;
            try {
                met = give(pipe[1], Integer.parseInt(a[1]));
            } catch (Throwable t) {
                System.err.println(t);
            }
            pipe[1].close();
            if (met) {
                Os.dup2(pipe[0].getFileDescriptor(), 0); // unlike the original, kept across exec
                pipe[0].close();
                Os.execv(a[0], new String[] {"iosshell_helper", a[1], "serve"});
            }
            pipe[0].close();
            Thread.sleep(3000);
        }
        System.exit(1); // the app does not come back
    }

    private static boolean give(ParcelFileDescriptor end, int uid) throws Exception {
        Object am = service("activity", "android.app.IActivityManager");
        IBinder token = new Binder();
        Object holder = method(am, "getContentProviderExternal", 4).invoke(am, HelperLink.AUTHORITY, 0, token, "iosshell");
        if (holder == null) return false;
        try {
            ProviderInfo info = (ProviderInfo) holder.getClass().getField("info").get(holder);
            Object provider = holder.getClass().getField("provider").get(holder);
            if (provider == null || info.applicationInfo.uid != uid) return false;
            Bundle b = new Bundle();
            b.putParcelable("pipe", end);
            Object who = Class.forName("android.content.AttributionSource").getConstructor(int.class, String.class, String.class)
                    .newInstance(Os.getuid(), SHELL, null);
            return method(provider, "call", 5).invoke(provider, who, HelperLink.AUTHORITY, "hello", null, b) != null;
        } finally {
            method(am, "removeContentProviderExternalAsUser", 3).invoke(am, HelperLink.AUTHORITY, token, 0);
        }
    }

    private static Object service(String name, String type) throws Exception {
        Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        return Class.forName(type + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
    }

    private static Method method(Object o, String name, int args) throws NoSuchMethodException {
        for (Method m : o.getClass().getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == args) {
                m.setAccessible(true);
                return m;
            }
        }
        throw new NoSuchMethodException(name);
    }

    private Meet() {}
}
