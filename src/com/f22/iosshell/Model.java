package com.f22.iosshell;

import android.content.ComponentName;
import android.content.pm.LauncherActivityInfo;
import android.os.UserHandle;
import android.view.View;

/** A launchable activity. */
final class App {
    LauncherActivityInfo info;
    ComponentName cn;
    UserHandle user;
    String label, pkg, key;
    CharSequence disp;
    int cat;
    long installed;
    boolean system;
}

/** One thing on the home screen: an app icon, a hosted AppWidget, or a built-in widget. */
final class Item {
    static final int APP = 0, WIDGET = 1, BUILTIN = 2;

    int type;
    /** AppWidget id for WIDGET, {@link Builtin} kind for BUILTIN. */
    int id;
    int sx = 1, sy = 1;
    String key;
    App app;
    View view;

    int page, cx, cy;
    /** Current (animated) and target top-left of the cell block, in page pixels. */
    float x, y, tx, ty;
    boolean placed;

    static Item app(App a) {
        Item i = new Item();
        i.app = a;
        i.key = a.key;
        return i;
    }

    static Item widget(int type, int id, int sx, int sy) {
        Item i = new Item();
        i.type = type;
        i.id = id;
        i.sx = sx;
        i.sy = sy;
        return i;
    }

    String save() {
        return type == APP ? "a\t" + key : (type == WIDGET ? "w\t" : "b\t") + id + "\t" + sx + "\t" + sy;
    }

    static Item parse(String line) {
        try {
            String[] f = line.split("\t");
            if (f[0].equals("a")) {
                Item i = new Item();
                i.key = f[1];
                return i;
            }
            return widget(f[0].equals("w") ? WIDGET : BUILTIN, Integer.parseInt(f[1]),
                    Integer.parseInt(f[2]), Integer.parseInt(f[3]));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
