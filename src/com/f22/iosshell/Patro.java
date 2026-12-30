package com.f22.iosshell;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.SparseArray;

import java.time.LocalDate;

/**
 * The Nepali calendar as the Calendar app and the Home Screen widget show it: names for what the Rust
 * core (sky.rs) works out from the Sun and the Moon. Nothing here comes from the network.
 */
final class Patro {
    static final String[] AD_MONTHS = {"January", "February", "March", "April", "May", "June", "July", "August",
            "September", "October", "November", "December"};

    /** First and last year: of the Nepali month table (lock.rs), or of the Gregorian months (sky.rs). */
    static int first(boolean ad) {
        return ad ? 2000 : 2080;
    }

    static int last(boolean ad) {
        return 2099;
    }

    /** The years of which the festivals are known: those the Nepali table touches. */
    static int firstFest(boolean ad) {
        return ad ? 2023 : 2080;
    }

    static int lastFest(boolean ad) {
        return ad ? 2043 : 2099;
    }

    static String num(boolean ad, int v) {
        return ad ? String.valueOf(v) : Bs.num(v);
    }

    static String monthName(boolean ad, int m) {
        return ad ? AD_MONTHS[m] : Bs.MONTHS[m];
    }

    /** {year, month 0..11, day} of a day in a calendar, or of the nearest one it has. */
    static int[] on(boolean ad, long epoch) {
        if (ad) {
            LocalDate t = LocalDate.ofEpochDay(epoch);
            int y = t.getYear();
            return y < first(true) ? new int[] {first(true), 0, 1} : y > last(true) ? new int[] {last(true), 11, 31}
                    : new int[] {y, t.getMonthValue() - 1, t.getDayOfMonth()};
        }
        Bs b = Bs.of(epoch);
        if (b != null) return new int[] {b.year, b.month, b.day};
        Month m = month(false, first(false), 0);
        if (epoch < m.first) return new int[] {m.year, 0, 1};
        m = month(false, last(false), 11);
        return new int[] {m.year, 11, m.days};
    }

    private static final String[] TITHI = {"प्रतिपदा", "द्वितीया", "तृतीया", "चतुर्थी", "पञ्चमी", "षष्ठी", "सप्तमी",
            "अष्टमी", "नवमी", "दशमी", "एकादशी", "द्वादशी", "त्रयोदशी", "चतुर्दशी"};
    static final String[] NAKSHATRA = {"अश्विनी", "भरणी", "कृत्तिका", "रोहिणी", "मृगशिरा", "आर्द्रा", "पुनर्वसु",
            "पुष्य", "आश्लेषा", "मघा", "पूर्वाफाल्गुनी", "उत्तराफाल्गुनी", "हस्त", "चित्रा", "स्वाती", "विशाखा",
            "अनुराधा", "ज्येष्ठा", "मूल", "पूर्वाषाढा", "उत्तराषाढा", "श्रवण", "धनिष्ठा", "शतभिषा",
            "पूर्वाभाद्रपदा", "उत्तराभाद्रपदा", "रेवती"};

    /** Nepali name, English name; '!' in front is a public holiday. In the order of EVENTS in sky.rs. */
    private static final String[] EVENTS = {
            "!नयाँ वर्ष", "Nepali New Year", "मातातीर्थ औंसी", "Mother's Day", "अक्षय तृतीया", "Akshaya Tritiya",
            "!बुद्ध जयन्ती", "Buddha Jayanti", "श्रमिक दिवस", "Labour Day", "!गणतन्त्र दिवस", "Republic Day",
            "दही चिउरा खाने दिन", "Asar 15, Paddy Day", "हरिशयनी एकादशी", "Harishayani Ekadashi", "गुरु पूर्णिमा", "Guru Purnima",
            "नाग पञ्चमी", "Nag Panchami", "!जनै पूर्णिमा", "Janai Purnima, Raksha Bandhan", "!गाईजात्रा", "Gai Jatra",
            "!श्रीकृष्ण जन्माष्टमी", "Krishna Janmashtami", "कुशे औंसी", "Father's Day", "!हरितालिका तीज", "Haritalika Teej",
            "ऋषि पञ्चमी", "Rishi Panchami", "बाल दिवस", "Children's Day", "!इन्द्रजात्रा", "Indra Jatra",
            "!संविधान दिवस", "Constitution Day", "!घटस्थापना", "Ghatasthapana, Dashain begins", "!फूलपाती", "Fulpati",
            "!महाअष्टमी", "Maha Ashtami", "!महानवमी", "Maha Navami", "!विजया दशमी", "Vijaya Dashami, Tika",
            "कोजाग्रत पूर्णिमा", "Kojagrat Purnima", "काग तिहार", "Kaag Tihar", "कुकुर तिहार", "Kukur Tihar",
            "!लक्ष्मी पूजा", "Laxmi Puja", "!गोवर्धन पूजा, म्हपूजा", "Govardhan Puja, Mha Puja", "!भाइटीका", "Bhai Tika",
            "!छठ पर्व", "Chhath", "हरिबोधिनी एकादशी", "Haribodhini Ekadashi", "गुरु नानक जयन्ती", "Guru Nanak Jayanti",
            "फाल्गुनन्द जयन्ती", "Falgunanda Jayanti", "!योमरी पुन्ही, उधौली", "Yomari Punhi, Udhauli", "!क्रिसमस", "Christmas",
            "!तमु ल्होसार", "Tamu Lhosar", "!पृथ्वी जयन्ती", "Prithvi Jayanti", "!माघे सङ्क्रान्ति", "Maghe Sankranti",
            "स्वस्थानी व्रत सुरु", "Swasthani Vrata begins", "!सहिद दिवस", "Martyrs' Day", "!सोनाम ल्होसार", "Sonam Lhosar",
            "!सरस्वती पूजा", "Saraswati Puja, Basanta Panchami", "!प्रजातन्त्र दिवस", "Democracy Day", "!महाशिवरात्रि", "Maha Shivaratri",
            "!अन्तर्राष्ट्रिय महिला दिवस", "International Women's Day", "!ग्याल्पो ल्होसार", "Gyalpo Lhosar",
            "!फागु पूर्णिमा", "Holi, in the hills", "!फागु पूर्णिमा (तराई)", "Holi, in the Terai", "!घोडेजात्रा", "Ghode Jatra",
            "चैत्र नवरात्रि सुरु", "Chaitra Navaratri begins", "!चैते दशैं", "Chaite Dashain", "!राम नवमी", "Ram Navami"};

    static String event(int id) {
        String s = EVENTS[id * 2];
        return holiday(id) ? s.substring(1) : s;
    }

    static String english(int id) {
        return EVENTS[id * 2 + 1];
    }

    static boolean holiday(int id) {
        return EVENTS[id * 2].charAt(0) == '!';
    }

    /** With its half of the month: a waxing (शुक्ल) and a waning (कृष्ण) moon count to fourteen each. */
    static String tithi(int t) {
        return t == 14 ? "पूर्णिमा" : t == 29 ? "औंसी" : (t < 15 ? "शुक्ल " : "कृष्ण ") + TITHI[t % 15];
    }

    static String tithiShort(int t) {
        return t == 14 ? "पूर्णिमा" : t == 29 ? "औंसी" : TITHI[t % 15];
    }

    /** "६:५३", twelve hours: next to a sun it needs no more. */
    static String time(int min) {
        return time(false, min);
    }

    static String time(boolean ad, int min) {
        int h = min / 60 % 12, m = min % 60;
        return num(ad, h == 0 ? 12 : h) + ":" + (m < 10 ? num(ad, 0) : "") + num(ad, m);
    }

    // ───────────────────────── a day ─────────────────────────

    static final class Day {
        long epoch;
        int tithi, nakshatra, rise, set;
    }

    private static Day day;

    /** What the sky does on a day. Main thread; the last one is kept, since the widget redraws every minute. */
    static Day day(long epoch) {
        if (day == null || day.epoch != epoch) {
            int[] o = new int[4];
            Core.nativePatro(epoch, o);
            day = new Day();
            day.epoch = epoch;
            day.tithi = o[0];
            day.nakshatra = o[1];
            day.rise = o[2];
            day.set = o[3];
        }
        return day;
    }

    // ───────────────────────── a month ─────────────────────────

    static final class Month {
        boolean ad;
        int year, month, days, lead, nEvents;
        long first;
        /** For each day from 1: its tithi, whether it is a public holiday, whether anything is on. */
        final int[] tithi = new int[33];
        final boolean[] off = new boolean[33], busy = new boolean[33];
        /** day << 8 | event, in order. */
        int[] events;

        /** The Gregorian day of a day of this month. */
        LocalDate date(int d) {
            return LocalDate.ofEpochDay(first + d - 1);
        }
    }

    private static final SparseArray<Month> months = new SparseArray<>();

    private static int key(boolean ad, int year, int month) {
        return (year * 12 + month) * 2 + (ad ? 1 : 0);
    }

    static boolean known(boolean ad, int year, int month) {
        synchronized (months) {
            return months.get(key(ad, year, month)) != null;
        }
    }

    /** Null outside the years there are. Any thread. */
    static Month month(boolean ad, int year, int month) {
        int key = key(ad, year, month);
        synchronized (months) {
            Month m = months.get(key);
            if (m != null) return m;
        }
        int[] o = new int[Core.PATRO_MONTH];
        if (!Core.nativePatroMonth(ad, year, month, o)) return null;
        Month m = new Month();
        m.ad = ad;
        m.year = year;
        m.month = month;
        m.first = o[0];
        m.days = o[1];
        m.nEvents = o[2];
        m.lead = (int) Math.floorMod(m.first + 4, 7L); // 1 January 1970 was a Thursday; Sunday first
        m.events = new int[m.nEvents];
        for (int d = 1; d <= m.days; d++) {
            m.tithi[d] = o[2 + d];
            m.off[d] = (m.lead + d - 1) % 7 == 6; // Saturday is the weekly holiday
        }
        for (int i = 0; i < m.nEvents; i++) {
            int e = m.events[i] = o[35 + i];
            m.busy[e >> 8] = true;
            if (holiday(e & 255)) m.off[e >> 8] = true;
        }
        synchronized (months) {
            months.put(key, m);
        }
        return m;
    }

    // ───────────────────────── the Moon ─────────────────────────

    private static final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** The Moon as it stands on a tithi: lit from the right while it grows, from the left while it wanes. */
    static void moon(Canvas c, float cx, float cy, float r, int tithi) {
        float k = (float) Math.cos((tithi + 0.5) * Math.PI / 15); // 1 new .. -1 full
        boolean grows = tithi < 15;
        int lit = 0xFFECECF1, dark = 0xFF48484C;
        if (tithi == 14) k = -1;
        if (tithi == 29) k = 1;
        p.setColor(dark);
        c.drawCircle(cx, cy, r, p);
        p.setColor(lit);
        c.drawArc(cx - r, cy - r, cx + r, cy + r, grows ? -90 : 90, 180, true, p);
        // the edge of the shadow is half an ellipse: it takes from the lit half, or adds to it
        p.setColor(k > 0 ? dark : lit);
        float w = r * Math.abs(k);
        c.drawOval(cx - w, cy - r, cx + w, cy + r, p);
    }

    private Patro() {}
}
