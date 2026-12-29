package com.f22.iosshell;

import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.Contacts;
import android.provider.ContactsContract.Data;
import android.provider.ContactsContract.RawContacts;
import android.telecom.TelecomManager;
import android.telephony.PhoneNumberUtils;
import android.telephony.TelephonyManager;
import android.text.format.DateFormat;
import android.util.LongSparseArray;
import android.util.LruCache;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;

/** One contact, with every phone number its raw contacts hold. */
final class Person {
    long id;
    String lookup, name = "", photo;
    boolean starred;
    final ArrayList<String> numbers = new ArrayList<>(2);
    final ArrayList<Integer> types = new ArrayList<>(2);
    /** What the lists draw, worked out by Tel.contacts() so that scrolling only draws. */
    String shown = "", initials = "", label = "phone";
    // Filled by Tel.details() for the editor.
    String first = "", last = "", email = "";

    String number() {
        return numbers.isEmpty() ? "" : numbers.get(0);
    }

    /** All numbers in one string, for the Rust matchers. */
    String joined() {
        return numbers.isEmpty() ? "" : numbers.size() == 1 ? numbers.get(0) : String.join(" ", numbers);
    }
}

/** One row of Recents: consecutive calls with the same party and outcome, newest first. */
final class Recent {
    final ArrayList<Long> ids = new ArrayList<>(1);
    final ArrayList<long[]> calls = new ArrayList<>(1); // {type, date, duration s}
    String number = "", name;
    int type, numberType;
    long date;
    Person person;
    /** What the row draws, worked out by Tel.recents() so that scrolling only draws. */
    String head = "", sub = "", when = "";

    boolean missed() {
        return type == CallLog.Calls.MISSED_TYPE;
    }

    String title() {
        if (person != null) return person.name;
        if (name != null && !name.isEmpty()) return name;
        return number.isEmpty() ? "No Caller ID" : Tel.pretty(number);
    }
}

/** Contacts, the call log and placing calls: every provider access of the Phone app. */
final class Tel {
    private static final int PHOTOS = 48;
    private static final LruCache<String, Bitmap> photos = new LruCache<>(PHOTOS);
    private static String country;

    static String country(Context c) {
        if (country == null) {
            String iso = null;
            try {
                TelephonyManager tm = c.getSystemService(TelephonyManager.class);
                iso = tm.getNetworkCountryIso();
                if (iso == null || iso.isEmpty()) iso = tm.getSimCountryIso();
            } catch (RuntimeException ignored) {
            }
            if (iso == null || iso.isEmpty()) iso = Locale.getDefault().getCountry();
            country = iso.toUpperCase(Locale.US);
        }
        return country;
    }

    /** The number as people write it. Dial strings with * or # are left alone. */
    static String pretty(String number) {
        if (number == null) return "";
        if (number.indexOf('*') >= 0 || number.indexOf('#') >= 0 || number.length() < 4) return number;
        String f = null;
        try {
            f = PhoneNumberUtils.formatNumber(number, country == null ? Locale.getDefault().getCountry() : country);
        } catch (RuntimeException ignored) {
        }
        return f == null ? number : f;
    }

    /** The last nine digits: enough to tell numbers apart, short enough to ignore prefixes. */
    static String key(String number) {
        if (number == null) return "";
        StringBuilder b = new StringBuilder(12);
        for (int i = number.length() - 1; i >= 0 && b.length() < 9; i--) {
            char ch = number.charAt(i);
            if (ch >= '0' && ch <= '9') b.append(ch);
        }
        return b.toString();
    }

    static String typeLabel(Context c, int type) {
        try {
            return Phone.getTypeLabel(c.getResources(), type, "other").toString().toLowerCase(Locale.getDefault());
        } catch (RuntimeException e) {
            return "phone";
        }
    }

    // ───────────────────────── contacts ─────────────────────────

    static ArrayList<Person> contacts(Context c) {
        ArrayList<Person> out = new ArrayList<>();
        if (!AppAct.has(c, android.Manifest.permission.READ_CONTACTS)) return out;
        country(c);
        ContentResolver cr = c.getContentResolver();
        LongSparseArray<Person> byId = new LongSparseArray<>();
        try (Cursor k = cr.query(Contacts.CONTENT_URI, new String[] {Contacts._ID, Contacts.LOOKUP_KEY,
                Contacts.DISPLAY_NAME_PRIMARY, Contacts.STARRED, Contacts.PHOTO_THUMBNAIL_URI}, null, null,
                Contacts.SORT_KEY_PRIMARY)) {
            while (k != null && k.moveToNext()) {
                Person p = new Person();
                p.id = k.getLong(0);
                p.lookup = k.getString(1);
                p.name = k.getString(2);
                if (p.name == null) p.name = "";
                p.starred = k.getInt(3) != 0;
                p.photo = k.getString(4);
                byId.put(p.id, p);
                out.add(p);
            }
        } catch (RuntimeException ignored) {
        }
        try (Cursor k = cr.query(Phone.CONTENT_URI, new String[] {Phone.CONTACT_ID, Phone.NUMBER, Phone.TYPE},
                null, null, Phone.IS_SUPER_PRIMARY + " DESC")) {
            while (k != null && k.moveToNext()) {
                Person p = byId.get(k.getLong(0));
                String n = k.getString(1);
                if (p == null || n == null || n.isEmpty()) continue;
                String key = key(n);
                boolean dup = false;
                for (String have : p.numbers) dup |= key(have).equals(key);
                if (dup) continue;
                p.numbers.add(n);
                p.types.add(k.getInt(2));
            }
        } catch (RuntimeException ignored) {
        }
        int warm = 0;
        for (Person p : out) {
            p.shown = !p.name.isEmpty() ? p.name : p.numbers.isEmpty() ? "No Name" : pretty(p.number());
            if (!p.starred) continue;
            p.initials = Ui.initials(p.name);
            if (!p.types.isEmpty()) p.label = typeLabel(c, p.types.get(0));
            // Decoded here, not under the finger. One that cannot be read is not asked for again.
            if (p.photo != null && warm++ < PHOTOS && photo(c, p.photo) == null) p.photo = null;
        }
        return out;
    }

    /** Given, family and e-mail for the editor. */
    static void details(Context c, Person p) {
        try (Cursor k = c.getContentResolver().query(Data.CONTENT_URI, new String[] {Data.MIMETYPE, Data.DATA1, Data.DATA2, Data.DATA3},
                Data.CONTACT_ID + "=? AND " + Data.MIMETYPE + " IN (?,?)",
                new String[] {String.valueOf(p.id), StructuredName.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE}, null)) {
            boolean named = false;
            while (k != null && k.moveToNext()) {
                if (Email.CONTENT_ITEM_TYPE.equals(k.getString(0))) {
                    if (p.email.isEmpty() && k.getString(1) != null) p.email = k.getString(1);
                } else if (!named && (k.getString(2) != null || k.getString(3) != null)) {
                    named = true;
                    p.first = k.getString(2) == null ? "" : k.getString(2);
                    p.last = k.getString(3) == null ? "" : k.getString(3);
                }
            }
            if (!named) p.first = p.name;
        } catch (RuntimeException ignored) {
        }
    }

    /** Who a number belongs to: id, name and picture only. Null if nobody, or without the permission. */
    static Person find(Context c, String number) {
        if (number == null || number.isEmpty() || !AppAct.has(c, android.Manifest.permission.READ_CONTACTS)) return null;
        Uri u = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        try (Cursor k = c.getContentResolver().query(u, new String[] {ContactsContract.PhoneLookup.CONTACT_ID,
                ContactsContract.PhoneLookup.LOOKUP_KEY, ContactsContract.PhoneLookup.DISPLAY_NAME,
                ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI, ContactsContract.PhoneLookup.TYPE}, null, null, null)) {
            if (k != null && k.moveToFirst()) {
                Person p = new Person();
                p.id = k.getLong(0);
                p.lookup = k.getString(1);
                p.name = k.getString(2) == null ? "" : k.getString(2);
                p.photo = k.getString(3);
                p.numbers.add(number);
                p.types.add(k.getInt(4));
                return p;
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    static Bitmap photo(Context c, String uri) {
        if (uri == null) return null;
        Bitmap b = photos.get(uri);
        if (b != null) return b;
        try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(uri))) {
            b = BitmapFactory.decodeStream(in);
        } catch (Exception ignored) {
        }
        if (b != null) photos.put(uri, b);
        return b;
    }

    static void star(Context c, Person p, boolean on) {
        ContentValues v = new ContentValues();
        v.put(Contacts.STARRED, on ? 1 : 0);
        try {
            c.getContentResolver().update(Contacts.CONTENT_URI, v, Contacts._ID + "=?", new String[] {String.valueOf(p.id)});
            p.starred = on;
        } catch (RuntimeException ignored) {
        }
    }

    static void delete(Context c, Person p) {
        try {
            c.getContentResolver().delete(Contacts.getLookupUri(p.id, p.lookup), null, null);
        } catch (RuntimeException ignored) {
        }
    }

    /** Creates the contact (id 0) or rewrites its name, numbers and e-mail. False if the provider refused. */
    static boolean save(Context c, Person p, String first, String last, ArrayList<String> numbers, ArrayList<Integer> types, String email) {
        ContentResolver cr = c.getContentResolver();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        long raw = -1;
        if (p.id != 0) {
            try (Cursor k = cr.query(RawContacts.CONTENT_URI, new String[] {RawContacts._ID},
                    RawContacts.CONTACT_ID + "=?", new String[] {String.valueOf(p.id)}, RawContacts._ID)) {
                if (k != null && k.moveToFirst()) raw = k.getLong(0);
            } catch (RuntimeException ignored) {
            }
            if (raw < 0) return false;
            String who = String.valueOf(p.id);
            for (String mime : new String[] {StructuredName.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE}) {
                ops.add(ContentProviderOperation.newDelete(Data.CONTENT_URI)
                        .withSelection(Data.CONTACT_ID + "=? AND " + Data.MIMETYPE + "=?", new String[] {who, mime}).build());
            }
        } else {
            ops.add(ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                    .withValue(RawContacts.ACCOUNT_TYPE, null).withValue(RawContacts.ACCOUNT_NAME, null).build());
        }
        ops.add(row(raw, StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.GIVEN_NAME, first)
                .withValue(StructuredName.FAMILY_NAME, last).build());
        for (int i = 0; i < numbers.size(); i++) {
            ops.add(row(raw, Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, numbers.get(i))
                    .withValue(Phone.TYPE, types.get(i)).build());
        }
        if (!email.isEmpty()) {
            ops.add(row(raw, Email.CONTENT_ITEM_TYPE).withValue(Email.ADDRESS, email).withValue(Email.TYPE, Email.TYPE_HOME).build());
        }
        try {
            cr.applyBatch(ContactsContract.AUTHORITY, ops);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static ContentProviderOperation.Builder row(long raw, String mime) {
        ContentProviderOperation.Builder b = ContentProviderOperation.newInsert(Data.CONTENT_URI).withValue(Data.MIMETYPE, mime);
        return raw < 0 ? b.withValueBackReference(Data.RAW_CONTACT_ID, 0) : b.withValue(Data.RAW_CONTACT_ID, raw);
    }

    // ───────────────────────── call log ─────────────────────────

    static ArrayList<Recent> recents(Context c, ArrayList<Person> people) {
        ArrayList<Recent> out = new ArrayList<>();
        if (!AppAct.has(c, android.Manifest.permission.READ_CALL_LOG)) return out;
        HashMap<String, Person> byKey = new HashMap<>();
        for (Person p : people) for (String n : p.numbers) byKey.putIfAbsent(key(n), p);
        Uri u = CallLog.Calls.CONTENT_URI.buildUpon().appendQueryParameter(CallLog.Calls.LIMIT_PARAM_KEY, "500").build();
        try (Cursor k = c.getContentResolver().query(u, new String[] {CallLog.Calls._ID, CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION,
                CallLog.Calls.CACHED_NUMBER_TYPE}, null, null, CallLog.Calls.DATE + " DESC")) {
            Recent prev = null;
            String prevKey = null;
            while (k != null && k.moveToNext()) {
                String n = k.getString(1);
                if (n == null) n = "";
                int type = k.getInt(3);
                long date = k.getLong(4);
                String key = key(n);
                boolean missed = type == CallLog.Calls.MISSED_TYPE;
                if (prev != null && key.equals(prevKey) && !key.isEmpty() && missed == (prev.type == CallLog.Calls.MISSED_TYPE)
                        && prev.date - date < 86400000L) {
                    prev.ids.add(k.getLong(0));
                    prev.calls.add(new long[] {type, date, k.getLong(5)});
                    continue;
                }
                Recent r = new Recent();
                r.ids.add(k.getLong(0));
                r.calls.add(new long[] {type, date, k.getLong(5)});
                r.number = n;
                r.name = k.getString(2);
                r.type = type;
                r.date = date;
                r.numberType = k.getInt(6);
                r.person = key.length() >= 7 ? byKey.get(key) : null;
                out.add(r);
                prev = r;
                prevKey = key;
            }
        } catch (RuntimeException ignored) {
        }
        When when = new When(c);
        for (Recent r : out) {
            r.head = r.title() + (r.ids.size() > 1 ? " (" + r.ids.size() + ")" : "");
            r.when = when.of(r.date);
            r.sub = r.person != null || r.name != null && !r.name.isEmpty()
                    ? typeLabel(c, r.numberType == 0 ? Phone.TYPE_MOBILE : r.numberType) : r.number.isEmpty() ? "unknown" : "phone";
        }
        return out;
    }

    static void deleteCalls(Context c, ArrayList<Long> ids) {
        try {
            if (ids == null) {
                c.getContentResolver().delete(CallLog.Calls.CONTENT_URI, null, null);
                return;
            }
            StringBuilder b = new StringBuilder(CallLog.Calls._ID + " IN (");
            for (int i = 0; i < ids.size(); i++) b.append(i > 0 ? "," : "").append(ids.get(i));
            c.getContentResolver().delete(CallLog.Calls.CONTENT_URI, b.append(')').toString(), null);
        } catch (RuntimeException ignored) {
        }
    }

    /** "11:10", "Yesterday", "Monday" or a short date, as the Recents list words it. */
    /** Dates as Recents writes them. Building the formats is the slow part, so a list shares one. */
    static final class When {
        private final long day0;
        private final java.text.DateFormat time, date;

        When(Context c) {
            Calendar now = Calendar.getInstance();
            now.set(Calendar.HOUR_OF_DAY, 0);
            now.set(Calendar.MINUTE, 0);
            now.set(Calendar.SECOND, 0);
            now.set(Calendar.MILLISECOND, 0);
            day0 = now.getTimeInMillis();
            time = DateFormat.getTimeFormat(c);
            date = DateFormat.getDateFormat(c);
        }

        String of(long t) {
            if (t >= day0) return time.format(new Date(t));
            if (t >= day0 - 86400000L) return "Yesterday";
            if (t >= day0 - 6 * 86400000L) return DateFormat.format("EEEE", t).toString();
            return date.format(new Date(t));
        }
    }

    static String when(Context c, long t) {
        return new When(c).of(t);
    }

    static String duration(long s) {
        if (s <= 0) return "";
        if (s < 60) return s + " sec";
        if (s < 3600) return s / 60 + " min" + (s % 60 != 0 ? " " + s % 60 + " sec" : "");
        return s / 3600 + " hr " + (s % 3600) / 60 + " min";
    }

    // ───────────────────────── actions ─────────────────────────

    /** Places the call through Telecom. Our own in-call screen takes it from there. */
    static void call(Context c, String number) {
        if (number == null || number.trim().isEmpty()) return;
        Uri u = Uri.fromParts("tel", number.trim(), null);
        try {
            c.getSystemService(TelecomManager.class).placeCall(u, new Bundle());
        } catch (RuntimeException e) {
            open(c, new Intent(Intent.ACTION_DIAL, u));
        }
    }

    static void sms(Context c, String number) {
        open(c, new Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)));
    }

    static void whatsapp(Context c, String number) {
        String e164 = null;
        try {
            e164 = PhoneNumberUtils.formatNumberToE164(number, country(c));
        } catch (RuntimeException ignored) {
        }
        String digits = (e164 != null ? e164 : number).replaceAll("[^0-9]", "");
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/" + digits));
        if (!open(c, new Intent(i).setPackage("com.whatsapp"))) open(c, i);
    }

    static boolean open(Context c, Intent i) {
        try {
            c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Tel() {}
}
