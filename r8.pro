# R8 keep rules for Fast Launcher (combined with aapt2's manifest keep rules).
-allowaccessmodification
-repackageclasses 'a'

# JNI entry points in libiosshell.so (Java_com_f22_iosshell_Core_native*)
-keep class com.f22.iosshell.Core {
    static native <methods>;
}

# Invoked by iosshell_helper via /system/bin/app_process
-keep class com.f22.iosshell.Meet {
    public static void main(java.lang.String[]);
}

# Android framework components (belt-and-braces alongside aapt2.pro)
-keep class * extends android.app.Application { <init>(...); }
-keep class * extends android.app.Activity { <init>(...); }
-keep class * extends android.app.Service { <init>(...); }
-keep class * extends android.content.BroadcastReceiver { <init>(...); }
-keep class * extends android.content.ContentProvider { <init>(...); }
