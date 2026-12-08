package com.pinetv.remote;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;

/**
 * Turns Fire TV remote presses into touch gestures while PineDrama is on screen.
 * Feed mode: Down = next, Up = previous, OK = tap (pause/play).
 * Pointer mode (Menu or hold OK): D-pad moves a cursor, OK taps there, Back/Menu hides it.
 * Outside PineDrama every key passes through untouched.
 */
public class RemoteService extends AccessibilityService {
    public static final String TARGET = "com.ss.android.ttmd.video";
    private static final long LONG_PRESS_MS = 600;
    private static final long SWIPE_GAP_MS = 350;

    private final Handler h = new Handler();
    private boolean active;
    private boolean hintShown;
    private WindowManager wm;
    private PointerView pointer;
    private WindowManager.LayoutParams lp;
    private int px, py;
    private long okDownAt;
    private boolean okLongFired;
    private long lastSwipe;

    @Override
    protected void onServiceConnected() {
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || e.getPackageName() == null) return;
        String pkg = e.getPackageName().toString();
        if (pkg.equals(getPackageName())) return;
        boolean now = pkg.equals(TARGET);
        if (now == active) return;
        active = now;
        if (!active) {
            hidePointer();
        } else if (!hintShown) {
            hintShown = true;
            toast("Remote: Down = next, Up = previous, OK = pause, Menu or hold OK = pointer");
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent i) {
        hidePointer();
        return super.onUnbind(i);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent ev) {
        if (!active) return false;
        int code = ev.getKeyCode();
        int act = ev.getAction();
        boolean down = act == KeyEvent.ACTION_DOWN;
        boolean up = act == KeyEvent.ACTION_UP;

        switch (code) {
            case KeyEvent.KEYCODE_MENU:
                if (up) togglePointer();
                return true;

            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (down && ev.getRepeatCount() == 0) {
                    okDownAt = ev.getDownTime();
                    okLongFired = false;
                } else if (down && !okLongFired && ev.getEventTime() - okDownAt >= LONG_PRESS_MS) {
                    okLongFired = true;
                    togglePointer();
                } else if (up && !okLongFired) {
                    if (pointer != null) tap(px, py);
                    else tapCenter();
                }
                return true;

            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (up) tapCenter();
                return true;

            case KeyEvent.KEYCODE_BACK:
                if (pointer != null) {
                    if (up) hidePointer();
                    return true;
                }
                return false;

            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (pointer != null) {
                    if (down) movePointer(code, ev.getRepeatCount());
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) return false;
                if (down && ev.getRepeatCount() == 0) {
                    long t = SystemClock.uptimeMillis();
                    if (t - lastSwipe >= SWIPE_GAP_MS) {
                        lastSwipe = t;
                        swipeFeed(code == KeyEvent.KEYCODE_DPAD_DOWN);
                    }
                }
                return true;
        }
        return false;
    }

    // ---- gestures ----

    private Point screen() {
        Point p = new Point();
        wm.getDefaultDisplay().getRealSize(p);
        return p;
    }

    private void swipeFeed(boolean next) {
        Point s = screen();
        float x = s.x / 2f;
        float a = s.y * 0.72f, b = s.y * 0.28f;
        swipe(x, next ? a : b, x, next ? b : a, 220);
    }

    private void tapCenter() {
        Point s = screen();
        tap(s.x / 2, s.y / 2);
    }

    private void tap(float x, float y) {
        Path p = new Path();
        p.moveTo(x, y);
        gesture(p, 60);
    }

    private void swipe(float x1, float y1, float x2, float y2, long ms) {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        gesture(p, ms);
    }

    private void gesture(Path p, long ms) {
        try {
            GestureDescription g = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, ms)).build();
            dispatchGesture(g, null, null);
        } catch (Exception ignored) {
        }
    }

    // ---- pointer ----

    private void togglePointer() {
        if (pointer != null) hidePointer();
        else showPointer();
    }

    private void showPointer() {
        if (pointer != null || wm == null) return;
        Point s = screen();
        px = s.x / 2;
        py = s.y / 2;
        pointer = new PointerView(this);
        int size = Math.max(36, s.x / 40);
        lp = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.x = px;
        lp.y = py;
        try {
            wm.addView(pointer, lp);
            toast("Pointer on: OK clicks, Back hides it");
        } catch (Exception e) {
            pointer = null;
            toast("Couldn't show the pointer: " + e.getMessage());
        }
    }

    private void hidePointer() {
        if (pointer == null) return;
        try {
            wm.removeView(pointer);
        } catch (Exception ignored) {
        }
        pointer = null;
    }

    private void movePointer(int code, int repeat) {
        Point s = screen();
        int base = Math.max(8, s.x / 90);
        int step = base * Math.min(1 + repeat / 2, 6);
        int dx = 0, dy = 0;
        if (code == KeyEvent.KEYCODE_DPAD_UP) dy = -step;
        else if (code == KeyEvent.KEYCODE_DPAD_DOWN) dy = step;
        else if (code == KeyEvent.KEYCODE_DPAD_LEFT) dx = -step;
        else dx = step;
        int nx = px + dx, ny = py + dy;
        // Pushing past the top or bottom edge scrolls the page instead.
        if (ny < 0 || ny > s.y - 1) {
            long t = SystemClock.uptimeMillis();
            if (t - lastSwipe >= SWIPE_GAP_MS) {
                lastSwipe = t;
                float x = Math.max(1, Math.min(px, s.x - 2));
                if (ny < 0) swipe(x, s.y * 0.3f, x, s.y * 0.7f, 250);
                else swipe(x, s.y * 0.7f, x, s.y * 0.3f, 250);
            }
        }
        px = Math.max(0, Math.min(nx, s.x - 1));
        py = Math.max(0, Math.min(ny, s.y - 1));
        lp.x = px;
        lp.y = py;
        try {
            wm.updateViewLayout(pointer, lp);
        } catch (Exception ignored) {
        }
    }

    private void toast(final String msg) {
        h.post(new Runnable() {
            public void run() {
                Toast.makeText(RemoteService.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    /** Arrow cursor whose tip is the view's top-left corner, so the tap lands at (px, py). */
    static class PointerView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);

        PointerView(Context c) {
            super(c);
            fill.setColor(0xFFFFFFFF);
            edge.setColor(0xFF000000);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(3f);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), hgt = getHeight();
            Path p = new Path();
            p.moveTo(2, 2);
            p.lineTo(2, hgt * 0.9f);
            p.lineTo(w * 0.32f, hgt * 0.66f);
            p.lineTo(w * 0.55f, hgt * 0.98f);
            p.lineTo(w * 0.7f, hgt * 0.9f);
            p.lineTo(w * 0.47f, hgt * 0.6f);
            p.lineTo(w * 0.85f, hgt * 0.6f);
            p.close();
            c.drawPath(p, fill);
            c.drawPath(p, edge);
        }
    }
}
