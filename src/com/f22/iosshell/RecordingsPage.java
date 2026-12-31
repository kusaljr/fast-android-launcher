package com.f22.iosshell;

import android.Manifest;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.MediaPlayer;
import android.text.format.DateFormat;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.Date;

/**
 * Call Recordings library & inline player inside PhoneActivity.
 * Row 0 is an interactive Auto-Record toggle; below it are saved .m4a recordings with
 * inline play/pause, tap-to-seek scrubber, and swipe-to-delete.
 */
final class RecordingsPage extends FrameLayout implements Edge, Page, Liquid.Behind {
    private static final int TITLE = 0, AUTO = 1, HEAD = 2;

    private final PhoneActivity a;
    private final ListV list;
    private final Top top;
    private final ArrayList<CallRecorder.Item> items = new ArrayList<>();
    private final float[] autoKnob;
    private boolean autoOn;

    private MediaPlayer mp;
    private int playingIdx = -1;
    private boolean isPlaying;
    private int playPos, playDur;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (mp != null && isPlaying) {
                try {
                    playPos = mp.getCurrentPosition();
                    playDur = Math.max(playDur, mp.getDuration());
                } catch (RuntimeException ignored) {
                }
                list.invalidate();
                postDelayed(this, 60);
            }
        }
    };

    RecordingsPage(PhoneActivity act) {
        super(act);
        a = act;
        setBackgroundColor(T.group);
        autoOn = CallRecorder.isAuto(a);
        autoKnob = Anim.make(autoOn ? 1 : 0, 380, 1);

        list = new ListV(a, new Cells() {
            @Override
            int count() {
                return 3 + Math.max(1, items.size());
            }

            @Override
            int height(int i) {
                if (i == TITLE) return U.dp(50);
                if (i == AUTO) return U.dp(58);
                if (i == HEAD) return U.dp(42);
                if (items.isEmpty()) return U.dp(220);
                return U.dp(i - HEAD - 1 == playingIdx ? 106 : 68);
            }

            @Override
            boolean card(int i) {
                return i == AUTO || (i > HEAD && !items.isEmpty());
            }

            @Override
            float sep(int i) {
                return i > HEAD && !items.isEmpty() ? U.dp(16) : -1;
            }

            @Override
            boolean pressable(int i) {
                return i == AUTO || (i > HEAD && !items.isEmpty());
            }

            @Override
            boolean live(int i) {
                return i == AUTO || i - HEAD - 1 == playingIdx;
            }

            @Override
            void draw(Canvas c, int i, float w, float h) {
                float d = U.d;
                if (i == TITLE) {
                    Ui.font(34, U.bold, T.label);
                    c.drawText("Recordings", 16 * d, 36 * d, Ui.tp);
                } else if (i == AUTO) {
                    Ui.font(16.5f, U.medium, T.label);
                    c.drawText("Auto-Record Calls", 16 * d, h / 2 - 2 * d, Ui.tp);
                    Ui.font(12.5f, U.regular, T.label2);
                    String sub = CallRecorder.hasPerm(a) ? "Record incoming & outgoing calls automatically" : "Tap to grant Microphone permission";
                    Ui.text(c, sub, 16 * d, h / 2 + 15 * d, w - 92 * d);
                    Ui.toggle(c, w - 16 * d, h / 2, autoKnob[0]);
                } else if (i == HEAD) {
                    Ui.font(13, U.semi, T.label2);
                    c.drawText(items.isEmpty() ? "SAVED RECORDINGS" : "SAVED RECORDINGS  \u00B7  " + items.size(), 24 * d, 28 * d, Ui.tp);
                } else if (items.isEmpty()) {
                    PhoneActivity.empty(c, G.VOICEMAIL, "No Call Recordings", w, h);
                } else {
                    drawItem(c, i - HEAD - 1, items.get(i - HEAD - 1), w, h);
                }
            }

            @Override
            void tap(int i, float x, float y) {
                if (i == AUTO) {
                    if (!CallRecorder.hasPerm(a)) {
                        a.need(Manifest.permission.RECORD_AUDIO, Manifest.permission.WRITE_EXTERNAL_STORAGE);
                        return;
                    }
                    autoOn = !autoOn;
                    CallRecorder.setAuto(a, autoOn);
                    Anim.to(list, autoKnob, autoOn ? 1 : 0);
                    return;
                }
                if (i <= HEAD || items.isEmpty()) return;
                int idx = i - HEAD - 1;
                if (idx == playingIdx && y > U.dp(62) && mp != null && playDur > 0) {
                    float l = U.dp(16), r = getWidth() - U.dp(64);
                    float frac = U.clamp((x - l) / Math.max(1, r - l), 0, 1);
                    int pos = Math.round(frac * playDur);
                    try {
                        mp.seekTo(pos);
                        playPos = pos;
                        list.invalidate();
                    } catch (RuntimeException ignored) {
                    }
                    return;
                }
                togglePlay(idx);
            }

            @Override
            String[] actions(int i) {
                return i <= HEAD || items.isEmpty() ? null : new String[] {"Delete"};
            }

            @Override
            int actionGlyph(int i, int k) {
                return G.TRASH;
            }

            @Override
            void action(int i, int k) {
                int idx = i - HEAD - 1;
                if (idx < 0 || idx >= items.size()) return;
                if (idx == playingIdx) stopPlayer();
                else if (idx < playingIdx) playingIdx--;
                CallRecorder.Item it = items.remove(idx);
                U.bg().post(() -> CallRecorder.delete(it));
                list.reload();
            }
        });
        list.soft = true;

        top = new Top(a, this);
        top.title = "Recordings";
        top.ground = T.group;
        top.left(G.CHEV_L, null, a::pop);
        top.follow(list, U.dp(30));

        addView(list, new LayoutParams(-1, -1));
        addView(top, new LayoutParams(-1, -2));
        load();
    }

    private void drawItem(Canvas c, int idx, CallRecorder.Item it, float w, float h) {
        float d = U.d, topH = 68 * d, mid = topH / 2;
        boolean open = idx == playingIdx;
        boolean active = open && isPlaying;

        // Play / Pause disc on the right
        float bx = w - 32 * d, br = 18 * d;
        Ui.fill.setColor(active ? T.blue : T.fill);
        c.drawCircle(bx, mid, br, Ui.fill);
        G.draw(c, active ? G.PAUSE : G.PLAY, bx + (active ? 0 : 1.5f * d), mid, 16 * d, active ? 0xFFFFFFFF : T.blue);

        // Name
        float maxW = w - 76 * d;
        Ui.font(16.5f, U.semi, open ? T.blue : T.label);
        Ui.text(c, it.name, 16 * d, mid - 4 * d, maxW);

        // Direction arrow + date/time + duration
        G.stamp(c, it.incoming ? G.ARROW_IN : G.ARROW_OUT, 22 * d, mid + 13 * d, 11 * d, T.label2);
        String meta = fmtWhen(it.when) + "  \u00B7  " + fmtDur(it.durationMs);
        Ui.font(13, U.regular, T.label2);
        Ui.text(c, meta, 33 * d, mid + 17.5f * d, maxW - 18 * d);

        if (open) {
            float barY = 78 * d, l = 16 * d, r = w - 16 * d;
            float frac = playDur > 0 ? U.clamp((float) playPos / playDur, 0, 1) : 0;
            Ui.fill.setColor(T.fill);
            c.drawRoundRect(l, barY - 2.5f * d, r, barY + 2.5f * d, 2.5f * d, 2.5f * d, Ui.fill);
            Ui.fill.setColor(T.blue);
            float x = l + (r - l) * frac;
            c.drawRoundRect(l, barY - 2.5f * d, Math.max(l + 5 * d, x), barY + 2.5f * d, 2.5f * d, 2.5f * d, Ui.fill);
            c.drawCircle(x, barY, 5.5f * d, Ui.fill);

            Ui.font(11.5f, U.medium, T.label2, Paint.Align.LEFT);
            c.drawText(fmtDur(playPos), l, barY + 17 * d, Ui.tp);
            Ui.font(11.5f, U.medium, T.label2, Paint.Align.RIGHT);
            c.drawText(fmtDur(playDur > 0 ? playDur : it.durationMs), r, barY + 17 * d, Ui.tp);
        }
    }

    private String fmtWhen(long t) {
        Date dt = new Date(t);
        return DateFormat.getMediumDateFormat(a).format(dt) + ", " + DateFormat.getTimeFormat(a).format(dt);
    }

    private static String fmtDur(long ms) {
        long s = Math.max(0, ms / 1000L);
        long m = s / 60, sec = s % 60;
        return m + ":" + (sec < 10 ? "0" : "") + sec;
    }

    private void togglePlay(int idx) {
        if (idx == playingIdx && mp != null) {
            try {
                if (isPlaying) {
                    mp.pause();
                    isPlaying = false;
                    removeCallbacks(tick);
                } else {
                    mp.start();
                    isPlaying = true;
                    removeCallbacks(tick);
                    post(tick);
                }
                list.invalidate();
                return;
            } catch (RuntimeException ignored) {
            }
        }
        stopPlayer();
        CallRecorder.Item it = items.get(idx);
        try {
            MediaPlayer p = new MediaPlayer();
            p.setDataSource(it.file.getAbsolutePath());
            p.setOnCompletionListener(m -> {
                isPlaying = false;
                playPos = 0;
                removeCallbacks(tick);
                list.invalidate();
            });
            p.prepare();
            p.start();
            mp = p;
            playingIdx = idx;
            isPlaying = true;
            playPos = 0;
            playDur = Math.max(1, p.getDuration());
            list.reload();
            post(tick);
        } catch (Throwable t) {
            stopPlayer();
        }
    }

    private void stopPlayer() {
        removeCallbacks(tick);
        isPlaying = false;
        playingIdx = -1;
        playPos = playDur = 0;
        if (mp != null) {
            try {
                mp.stop();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
            mp = null;
        }
        list.reload();
    }

    private void load() {
        U.bg().post(() -> {
            final ArrayList<CallRecorder.Item> found = CallRecorder.list(a);
            a.ui.post(() -> {
                items.clear();
                items.addAll(found);
                list.reload();
            });
        });
    }

    @Override
    public void onShow() {
        autoOn = CallRecorder.isAuto(a);
        Anim.snap(autoKnob, autoOn ? 1 : 0);
        load();
    }

    @Override
    public void edges(int t, int b, int ime) {
        top.inset(t);
        list.padTop = t + U.dp(48);
        list.padBottom = b + U.dp(16);
        list.reload();
    }

    @Override
    public void draw(Canvas c, float from, float to) {
        c.drawColor(T.group);
        list.behind(c, from, to);
    }

    @Override
    protected void onDetachedFromWindow() {
        stopPlayer();
        super.onDetachedFromWindow();
    }
}
