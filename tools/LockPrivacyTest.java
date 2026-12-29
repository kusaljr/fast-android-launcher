package com.f22.iosshell;

/** Host check of LockPrivacy: javac -d /tmp/lp src/com/f22/iosshell/LockPrivacy.java tools/LockPrivacyTest.java && java -cp /tmp/lp com.f22.iosshell.LockPrivacyTest */
final class LockPrivacyTest {
    private static int bad;

    private static void check(boolean want, boolean got, String what) {
        if (want != got) {
            bad++;
            System.out.println("FAIL (want hidden=" + want + "): " + what);
        }
    }

    public static void main(String[] a) {
        String[] secret = {"Your OTP is 482913", "G-482913 is your Google verification code", "Use code 482 913 to log in",
                "Security code: 9921", "\u092F\u094B code \u0967\u0968\u0969\u096A \u0939\u094B", "Your one-time password expires soon", "PIN 4821",
                "NPR 5,000 has been debited", "Rs. 120 paid", "A/C 00123 credited", "$40.00 at Cafe", "\u0930\u0942 500 received",
                "New login from Chrome", "Your verification code has been sent", "Card ending 4411"};
        for (String s : secret) check(true, LockPrivacy.secretText(s), s);
        String[] plain = {"Fully charged", "Rain expected at 5 pm", "Download complete", "Updating 12 apps",
                "Screenshot saved", "Opinion: a new code of conduct", "2026 budget session begins"};
        for (String s : plain) check(false, LockPrivacy.secretText(s), s);

        for (String p : new String[]{"com.whatsapp", "com.facebook.orca", "org.thoughtcrime.securesms", "org.telegram.messenger",
                "com.google.android.gm", "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.f1soft.esewa",
                "com.khalti", "com.instagram.android", "com.azure.authenticator"}) check(true, LockPrivacy.personalApp(p), p);
        for (String p : new String[]{"com.android.systemui", "android", "com.android.vending", "com.pasal.app", "com.rudrakx.calendar",
                "com.android.shell"}) check(false, LockPrivacy.personalApp(p), p);

        String app = "com.android.vending";
        check(false, LockPrivacy.hide(1, false, null, app, "Updated", "3 apps"), "public");
        check(true, LockPrivacy.hide(0, false, null, app, "Updated", "3 apps"), "private");
        check(true, LockPrivacy.hide(-1, false, null, app, "Updated", "3 apps"), "secret");
        check(true, LockPrivacy.hide(1, true, null, app, "Asha", "hi"), "public conversation");
        check(true, LockPrivacy.hide(1, false, "email", app, "Asha", "hi"), "public email");
        check(true, LockPrivacy.hide(1, false, null, app, "Verification", "482913"), "code split over title and text");
        System.out.println(bad == 0 ? "LockPrivacy: ok" : bad + " failed");
        if (bad != 0) System.exit(1);
    }
}
