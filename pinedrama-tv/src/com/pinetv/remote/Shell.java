package com.pinetv.remote;

import android.content.Context;

/** Runs shell commands as the shell user through the stick's own adb, reconnecting when needed. */
public class Shell {
    private final Context ctx;
    private Adb adb;

    public Shell(Context c) {
        ctx = c;
    }

    public synchronized boolean ready() {
        return adb != null && !adb.isClosed();
    }

    /** Connects (may wait for the TV's Allow prompt). Throws if adb debugging is off. */
    public synchronized void connect() throws Exception {
        if (ready()) return;
        Adb a = new Adb(ctx);
        a.connect();
        adb = a;
    }

    public void disconnect() {
        Adb a;
        synchronized (this) {
            a = adb;
            adb = null;
        }
        if (a != null) a.close();
    }

    /** Runs a command and returns its output (waits up to timeoutMs). */
    public String exec(String cmd, long timeoutMs) throws Exception {
        Adb a;
        synchronized (this) {
            a = adb;
        }
        if (a == null || a.isClosed()) throw new IllegalStateException("not connected");
        final StringBuilder sb = new StringBuilder();
        Adb.Stream s = a.open("shell:" + cmd, new Adb.Listener() {
            public void onData(byte[] d) {
                synchronized (sb) {
                    try { sb.append(new String(d, "UTF-8")); } catch (Exception ignored) { }
                }
            }
        });
        long until = System.currentTimeMillis() + timeoutMs;
        while (!s.isDead() && System.currentTimeMillis() < until) Thread.sleep(25);
        synchronized (sb) {
            return sb.toString();
        }
    }
}
