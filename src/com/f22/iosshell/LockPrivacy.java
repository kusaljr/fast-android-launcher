package com.f22.iosshell;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Decides what a locked phone may say about a notification. Plain Java with no Android types, so it
 * can be exercised on the host (tools/LockPrivacyTest.java). Errs towards hiding: a needlessly
 * hidden card costs a glance, a needlessly shown one leaks to whoever is holding the phone.
 */
final class LockPrivacy {
    private LockPrivacy() {
    }

    /** Values of Notification.visibility. */
    static final int PUBLIC = 1, SECRET = -1;

    /** Apps whose notifications are personal whatever visibility they claim (parts of package names). */
    private static final String[] APPS = {
            // conversations, mail and social
            "messag", "messenger", "whatsapp", "securesms", "telegram", "com.facebook", "viber", "imo.android",
            "discord", "slack", "snapchat", "instagram", "twitter", "tiktok", "musically", "linkedin", "reddit",
            "skype", "tencent.mm", "kakao.talk", "naver.line", "threema", "com.wire", "element.android", "microsoft.teams",
            "android.gm", "email", "mail", "outlook", "dialer", "incallui", "telecom", ".mms", ".sms",
            // money
            "bank", "wallet", "pay", "esewa", "khalti", "fonepay", "imepay", "connectips", "finance", "money",
            "paisa", "nmb", "nabil", "nicasia", "crypto", "binance", "coinbase", "revolut", "trading", "meroshare",
            // sign-in and secrets
            "authenticator", "authy", "2fa", "bitwarden", "password", "lastpass", "keepass", "dashlane"};

    /** Enough on its own, digits or not. */
    private static final Pattern SECRETS = Pattern.compile(
            "\\b(otp|totp|2fa|mfa|passcode|password|passwd|one[- ]time|cvv|"
                    + "(verification|security|login|log-in|sign-in|signin|access|auth\\w*|confirmation|activation|reset) (code|pin|number))\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** Only together with a run of digits. */
    private static final Pattern CODE_WORD = Pattern.compile(
            "\\b(code|pin|verif\\w*|authenticat\\w*|token|log ?in|sign ?in)\\b", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern CODE = Pattern.compile("\\p{Nd}{3,}|\\p{Nd}{2,}[- ]\\p{Nd}{2,}|\\b[A-Z]{1,3}-\\p{Nd}{4,}");
    private static final Pattern PREFIXED = Pattern.compile("\\b[A-Z]{1,3}-\\p{Nd}{4,8}\\b"); // "G-123456"
    /** Money moving, or an account being touched. */
    private static final Pattern MONEY = Pattern.compile(
            "\\b(credited|debited|withdrawn|withdrawal|transaction|transferred|a/c|bank|(account|available|avl\\.?) (balance|bal)|"
                    + "(npr|inr|usd|eur|gbp|rs)\\.? ?\\p{Nd}|card ending|new (login|sign-in|device)|suspicious)|[$\u20AC\u00A3\u20B9\u0930\u0942] ?\\p{Nd}",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    static boolean personalApp(String pkg) {
        String p = pkg.toLowerCase(Locale.ROOT);
        for (String s : APPS) if (p.contains(s)) return true;
        return false;
    }

    /** Values of Notification.category that are about a person, or that a person wrote. */
    static boolean personalCategory(String cat) {
        if (cat == null) return false;
        switch (cat) {
            case "msg":
            case "email":
            case "social":
            case "call":
            case "missed_call":
            case "voicemail":
            case "reminder":
            case "event":
                return true;
            default:
                return false;
        }
    }

    static boolean secretText(String s) {
        return SECRETS.matcher(s).find() || PREFIXED.matcher(s).find() || MONEY.matcher(s).find()
                || CODE_WORD.matcher(s).find() && CODE.matcher(s).find();
    }

    /** True if only the app's name may be shown. */
    static boolean hide(int visibility, boolean message, String cat, String pkg, String title, String text) {
        return visibility != PUBLIC || message || personalCategory(cat) || personalApp(pkg)
                || secretText(title + " " + text);
    }

    static String placeholder(boolean message) {
        return message ? "New Message" : "Notification";
    }
}
