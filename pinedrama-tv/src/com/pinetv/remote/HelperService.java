package com.pinetv.remote;

import android.app.Notification;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import java.net.ConnectException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps a transparent, focusable window over PineDrama so remote presses come here,
 * and turns them into touches with `input` run through the stick's own adb.
 */
public class HelperService extends Service {
    public static final String TARGET = "com.ss.android.ttmd.video";
    private static final long LONG_PRESS_MS = 600;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Handler work;
    private Shell shell;
    private WindowManager wm;
    private KeyView view;
    private WindowManager.LayoutParams lp;
    private boolean pointer, suspended, toldNoAdb, toldErr, toldBusy, hintShown;
    private volatile boolean adbOk;
    private boolean shaped;
    private volatile boolean connecting;
    private long startedAt, awaySince;
    private int px, py;
    private long okDownAt;
    private boolean okLong;
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile String fg = "";
    private long resumeAt;

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        shell = new Shell(this);
        HandlerThread t = new HandlerThread("pinetv-work");
        t.start();
        work = new Handler(t.getLooper());
        Notification n = new Notification.Builder(this)
                .setContentTitle("PineDrama remote is on")
                .setSmallIcon(android.R.drawable.ic_media_play).build();
        startForeground(1, n);
        Log.i("PineTV", "service created");
        startedAt = SystemClock.uptimeMillis();
        connecting = true;
        work.post(connectTask);
        ui.post(poll);
    }

    @Override
    public int onStartCommand(Intent i, int f, int id) {
        if (!adbOk && !connecting) {
            connecting = true;
            work.post(connectTask);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (shaped) {
            try { shell.exec("wm size reset; wm density reset", 3000); } catch (Exception ignored) { }
        }
        removeView();
        shell.disconnect();
        super.onDestroy();
    }

    // ---- adb connection ----

    private final Runnable connectTask = new Runnable() {
        public void run() {
            if (shell.ready()) return;
            adbOk = false;
            if (!TARGET.equals(fg) && SystemClock.uptimeMillis() > startedAt + 15000) {
                connecting = false;
                return;
            }
            Log.i("PineTV", "connecting to adb");
            try {
                if (!new java.io.File(getFilesDir(), "adbkey").exists()) {
                    toast("On the TV prompt, tick \"Always allow\" and press OK so the remote can control PineDrama.");
                }
                shell.connect();
                shell.exec("appops set " + getPackageName() + " SYSTEM_ALERT_WINDOW allow;"
                        + "appops set " + getPackageName() + " GET_USAGE_STATS allow", 5000);
                if (!TARGET.equals(fg)) shell.exec("wm size reset; wm density reset", 3000);
                adbOk = true;
                connecting = false;
                toldBusy = false;
                Log.i("PineTV", "adb connected");
            } catch (ConnectException e) {
                Log.w("PineTV", "adb connect refused", e);
                if (!toldNoAdb) {
                    toldNoAdb = true;
                    toast("PineDrama remote needs ADB debugging on: Settings > My Fire TV > Developer options.");
                }
                work.postDelayed(this, 10000);
            } catch (java.io.EOFException e) {
                // This adbd accepts one host at a time: someone else (like the PC) is connected.
                Log.w("PineTV", "adbd busy with another host");
                shell.disconnect();
                if (!toldBusy) {
                    toldBusy = true;
                    toast("PineDrama remote is waiting: another device (like your PC) is connected to the TV's ADB.");
                }
                work.postDelayed(this, 30000);
            } catch (Throwable e) {
                Log.w("PineTV", "adb connect failed", e);
                shell.disconnect();
                if (!toldErr) {
                    toldErr = true;
                    toast("PineDrama remote couldn't connect: " + e);
                }
                work.postDelayed(this, 5000);
            }
        }
    };

    private void run(final String cmd) {
        work.post(new Runnable() {
            public void run() {
                try {
                    shell.exec(cmd, 4000);
                } catch (Exception e) {
                    shell.disconnect();
                    adbOk = false;
                }
            }
        });
    }

    /** Gestures are dropped while one is still running, so held keys don't pile up. */
    private void gesture(final String cmd) {
        if (!busy.compareAndSet(false, true)) return;
        work.post(new Runnable() {
            public void run() {
                try {
                    shell.exec(cmd, 4000);
                } catch (Exception e) {
                    shell.disconnect();
                    adbOk = false;
                }
                busy.set(false);
            }
        });
    }

    // ---- which app is in front ----

    private final Runnable poll = new Runnable() {
        public void run() {
            fg = foreground();
            long now = SystemClock.uptimeMillis();
            if (TARGET.equals(fg)) {
                awaySince = 0;
                if (adbOk && !shaped) {
                    shaped = true;
                    // PineDrama is a phone app: give it a phone-shaped area with bars at the sides.
                    HelperService.this.run("wm size 608x1080; wm density 240");
                }
                if (!adbOk && !connecting) {
                    connecting = true;
                    work.post(connectTask);
                }
            } else if (adbOk) {
                if (shaped) {
                    shaped = false;
                    HelperService.this.run("wm size reset; wm density reset");
                }
                // Let go of adb soon after PineDrama leaves, so the PC can use it again.
                if (awaySince == 0) awaySince = now;
                else if (now - awaySince > 20000) {
                    adbOk = false;
                    awaySince = 0;
                    work.post(new Runnable() {
                        public void run() {
                            shell.disconnect();
                        }
                    });
                }
            }
            boolean want = adbOk && TARGET.equals(fg) && !suspended && SystemClock.uptimeMillis() >= resumeAt;
            if (want && view == null) addView();
            else if (!want && view != null && !suspended) removeView();
            if (!TARGET.equals(fg)) pointer = false;
            ui.postDelayed(this, 700);
        }
    };

    private String foreground() {
        try {
            UsageStatsManager u = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            long now = System.currentTimeMillis();
            UsageEvents ev = u.queryEvents(now - 5 * 60 * 1000L, now);
            UsageEvents.Event e = new UsageEvents.Event();
            String last = fg;
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e);
                if (e.getEventType() == UsageEvents.Event.MOVE_TO_FOREGROUND) last = e.getPackageName();
            }
            return last == null ? "" : last;
        } catch (Exception ex) {
            return fg;
        }
    }

    // ---- the key-catching window ----

    private void addView() {
        view = new KeyView(this);
        int type = Build.VERSION.SDK_INT >= 26 ? 2038 /* TYPE_APPLICATION_OVERLAY */
                : WindowManager.LayoutParams.TYPE_PHONE;
        lp = new WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT, type,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        try {
            wm.addView(view, lp);
            view.setFocusable(true);
            view.setFocusableInTouchMode(true);
            view.requestFocus();
            if (!hintShown) {
                hintShown = true;
                toast("Remote: Down = next, Up = previous, OK = pause, Menu or hold OK = pointer");
            }
        } catch (Exception e) {
            view = null;
        }
    }

    private void removeView() {
        if (view == null) return;
        try { wm.removeView(view); } catch (Exception ignored) { }
        view = null;
    }

    private Point screen() {
        Point p = new Point();
        wm.getDefaultDisplay().getRealSize(p);
        return p;
    }

    /** Lets one key reach PineDrama by stepping out of the way for a moment. */
    private void passThrough(int keyCode) {
        removeView();
        resumeAt = SystemClock.uptimeMillis() + 900;
        run("input keyevent " + keyCode);
    }

    private boolean onKey(KeyEvent ev) {
        int code = ev.getKeyCode();
        boolean down = ev.getAction() == KeyEvent.ACTION_DOWN;
        boolean up = ev.getAction() == KeyEvent.ACTION_UP;
        Point s = screen();
        int cx = s.x / 2, cy = s.y / 2;
        switch (code) {
            case KeyEvent.KEYCODE_MENU:
                if (up) togglePointer();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (down && ev.getRepeatCount() == 0) {
                    okDownAt = ev.getDownTime();
                    okLong = false;
                } else if (down && !okLong && ev.getEventTime() - okDownAt >= LONG_PRESS_MS) {
                    okLong = true;
                    togglePointer();
                } else if (up && !okLong) {
                    if (pointer) tapAndWatchKeyboard(px, py);
                    else gesture("input tap " + cx + " " + cy);
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (up) gesture("input tap " + cx + " " + cy);
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (up) {
                    if (pointer) togglePointer();
                    else passThrough(KeyEvent.KEYCODE_BACK);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (!down) return true;
                if (pointer) {
                    movePointer(code, ev.getRepeatCount(), s);
                } else if (code == KeyEvent.KEYCODE_DPAD_DOWN && ev.getRepeatCount() == 0) {
                    gesture("input swipe " + cx + " " + (int) (s.y * 0.75) + " " + cx + " " + (int) (s.y * 0.25) + " 200");
                } else if (code == KeyEvent.KEYCODE_DPAD_UP && ev.getRepeatCount() == 0) {
                    gesture("input swipe " + cx + " " + (int) (s.y * 0.25) + " " + cx + " " + (int) (s.y * 0.75) + " 200");
                }
                return true;
        }
        return false;
    }

    private void togglePointer() {
        pointer = !pointer;
        if (pointer) {
            Point s = screen();
            px = s.x / 2;
            py = s.y / 2;
        }
        if (view != null) view.invalidate();
    }

    private void movePointer(int code, int repeat, Point s) {
        int step = Math.max(8, s.x / 90) * Math.min(1 + repeat / 2, 6);
        int nx = px, ny = py;
        if (code == KeyEvent.KEYCODE_DPAD_UP) ny -= step;
        else if (code == KeyEvent.KEYCODE_DPAD_DOWN) ny += step;
        else if (code == KeyEvent.KEYCODE_DPAD_LEFT) nx -= step;
        else nx += step;
        // Pushing past the top or bottom edge scrolls the page.
        int x = Math.max(1, Math.min(px, s.x - 2));
        if (ny < 0) gesture("input swipe " + x + " " + (int) (s.y * 0.3) + " " + x + " " + (int) (s.y * 0.7) + " 250");
        if (ny >= s.y) gesture("input swipe " + x + " " + (int) (s.y * 0.7) + " " + x + " " + (int) (s.y * 0.3) + " 250");
        px = Math.max(0, Math.min(nx, s.x - 1));
        py = Math.max(0, Math.min(ny, s.y - 1));
        if (view != null) view.invalidate();
    }

    /** Taps at the pointer; if that opened the on-screen keyboard, steps aside until it closes. */
    private void tapAndWatchKeyboard(final int x, final int y) {
        work.post(new Runnable() {
            public void run() {
                try {
                    shell.exec("input tap " + x + " " + y, 4000);
                    Thread.sleep(700);
                    if (keyboardShown()) {
                        ui.post(new Runnable() {
                            public void run() {
                                suspended = true;
                                pointer = false;
                                removeView();
                                work.postDelayed(watchKeyboard, 1000);
                            }
                        });
                    }
                } catch (Exception e) {
                    shell.disconnect();
                    adbOk = false;
                }
            }
        });
    }

    private final Runnable watchKeyboard = new Runnable() {
        public void run() {
            boolean shown;
            try {
                shown = keyboardShown();
            } catch (Exception e) {
                shown = false;
            }
            if (shown && TARGET.equals(fg)) {
                work.postDelayed(this, 1000);
            } else {
                ui.post(new Runnable() {
                    public void run() {
                        suspended = false;
                        resumeAt = SystemClock.uptimeMillis() + 500;
                    }
                });
            }
        }
    };

    private boolean keyboardShown() throws Exception {
        return shell.exec("dumpsys input_method | grep mInputShown", 3000).contains("mInputShown=true");
    }

    private void toast(final String msg) {
        ui.post(new Runnable() {
            public void run() {
                Toast.makeText(HelperService.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    /** Invisible full-screen view that takes the remote's keys and draws the pointer. */
    class KeyView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);

        KeyView(Context c) {
            super(c);
            fill.setColor(0xFFFFFFFF);
            edge.setColor(0xFF000000);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(3f);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent ev) {
            return onKey(ev) || super.dispatchKeyEvent(ev);
        }

        @Override
        protected void onDraw(Canvas c) {
            if (!pointer) return;
            float w = Math.max(36, getWidth() / 40f), h = w;
            Path p = new Path();
            p.moveTo(px, py);
            p.lineTo(px, py + h * 0.9f);
            p.lineTo(px + w * 0.32f, py + h * 0.66f);
            p.lineTo(px + w * 0.55f, py + h * 0.98f);
            p.lineTo(px + w * 0.7f, py + h * 0.9f);
            p.lineTo(px + w * 0.47f, py + h * 0.6f);
            p.lineTo(px + w * 0.85f, py + h * 0.6f);
            p.close();
            c.drawPath(p, fill);
            c.drawPath(p, edge);
        }
    }
}
