package com.toktv.app;

import android.app.Activity;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Gets the LIVE lists without showing TikTok's website: opens tiktok.com/live in a tiny hidden
 * WebView with images and video blocked, and when the page asks TikTok's LIVE feed for the
 * Following and Recommended lists, makes that same request on the page's behalf, keeps a copy
 * of the answer, and hands it to the page. The WebView is destroyed as soon as the lists arrive,
 * so it doesn't hold memory while you watch.
 */
public final class FeedLoader {
    public interface Callback {
        /** following is null if the page never asked for it (usually: not logged in). */
        void onFeed(List<Feed.Room> following, List<Feed.Room> suggested, List<Feed.Room> gaming, boolean loggedIn);
    }

    private static final long TIMEOUT_MS = 45000;
    private static final long WAIT_FOR_SUGGESTED_MS = 5000;
    private static final String[] KIND_NAMES = {"following", "suggested", "gaming"};

    private final Activity host;
    private final ViewGroup parent;
    private final Callback cb;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView web;
    private List<Feed.Room> follow, sugg, gaming;
    private boolean done;

    public FeedLoader(Activity host, ViewGroup parent, Callback cb) {
        this.host = host;
        this.parent = parent;
        this.cb = cb;
    }

    public static boolean loggedIn() {
        String c = CookieManager.getInstance().getCookie("https://www.tiktok.com");
        return c != null && c.contains("sessionid=");
    }

    /**
     * Fast path first: ask TikTok's LIVE feed directly with the requests the page made last time
     * (about a second). Only if that doesn't work, load the hidden page (the slow, 10-40 s way).
     */
    public void start() {
        final android.content.Context app = host.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Feed.Room>[] got = direct(app);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (done) return;
                        if (got != null) {
                            android.util.Log.i("TokTV", "feed: direct refresh worked");
                            follow = got[0];
                            sugg = got[1];
                            gaming = got[2];
                            finish();
                        } else {
                            android.util.Log.i("TokTV", "feed: direct refresh unavailable, loading page");
                            startPage();
                        }
                    }
                });
            }
        }, "feed-direct").start();
    }

    private void startPage() {
        web = new WebView(host);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUserAgentString(Prefs.DESKTOP_UA);
        s.setBlockNetworkImage(true);
        s.setLoadsImagesAutomatically(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        web.setBackgroundColor(Color.BLACK);
        web.setFocusable(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return !r.getUrl().toString().startsWith("https://www.tiktok.com/");
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return intercept(r);
            }
        });
        // Full size (the page only fetches its Recommended and Gaming rows when it lays them out),
        // but behind the app's own opaque screen, so it is never seen.
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -1);
        parent.addView(web, 0, lp);
        web.loadUrl("https://www.tiktok.com/live");
        ui.postDelayed(timeout, TIMEOUT_MS);
    }

    private final Runnable timeout = new Runnable() {
        @Override
        public void run() { finish(); }
    };

    private final Runnable finishRunnable = new Runnable() {
        @Override
        public void run() { finish(); }
    };

    public void cancel() {
        done = true;
        destroy();
    }

    private void finish() {
        if (done) return;
        done = true;
        destroy();
        cb.onFeed(follow, sugg, gaming, loggedIn());
    }

    private void destroy() {
        ui.removeCallbacks(timeout);
        ui.removeCallbacks(finishRunnable);
        if (web != null) {
            web.stopLoading();
            parent.removeView(web);
            web.destroy();
            web = null;
        }
    }

    // ---------------------------------------------------------------- Requests (background thread)

    private WebResourceResponse intercept(WebResourceRequest r) {
        String url = r.getUrl().toString();
        String host = r.getUrl().getHost();
        host = host == null ? "" : host.toLowerCase();
        if (done) return empty();
        if (url.contains("/webcast/feed/")) {
            int ci = url.indexOf("channel_id=");
            android.util.Log.i("TokTV", "feed request " + (ci >= 0 ? url.substring(ci, Math.min(url.length(), ci + 20)) : "?"));
            int kind = -1;
            if (url.contains("channel_id=42&") || url.endsWith("channel_id=42")) kind = 0;
            else if (url.contains("channel_id=87&") || url.endsWith("channel_id=87")) kind = 1;
            else if (url.contains("channel_id=1111006&") || url.endsWith("channel_id=1111006")) kind = 2;
            if (kind < 0) return empty();
            // Only the first page of each list is replayed later (not "load more" pages).
            if (!saved[kind]) {
                saved[kind] = true;
                saveRequest(this.host.getApplicationContext(), kind, url, r.getRequestHeaders());
            }
            return proxyFeed(r, kind);
        }
        if (isHeavy(host, url)) return empty();
        return null;
    }

    /** Video, images, chat and trackers: none of it is needed to get the lists. */
    static boolean isHeavy(String host, String url) {
        String path = url.split("\\?")[0].toLowerCase();
        if (host.startsWith("pull-") || host.contains("-pull") || host.startsWith("v16") || host.startsWith("v19")
                || host.startsWith("v77") || host.contains("webcast-") && host.contains("cdn")) return true;
        if (path.endsWith(".flv") || path.endsWith(".m3u8") || path.endsWith(".ts") || path.endsWith(".mp4")
                || path.endsWith(".webp") || path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png")
                || path.endsWith(".gif") || path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ttf")
                || path.endsWith(".mp3") || path.contains("~tplv")) return true;
        if (host.startsWith("im-") || url.contains("/webcast/im/") || url.contains("/linkmic") 
                || url.contains("/event/feed") || url.contains("/event/recommend") || url.contains("/wallet_api/")) return true;
        return MainActivity.isBlocked(host);
    }

    private final boolean[] saved = new boolean[3];

    private WebResourceResponse proxyFeed(WebResourceRequest r, final int kind) {
        String[] body = new String[1];
        WebResourceResponse resp = proxy(r, body);
        final List<Feed.Room> rooms = body[0] == null ? null : Feed.parse(body[0]);
        if (rooms != null) saveBody(host.getApplicationContext(), kind, body[0]);
        ui.post(new Runnable() {
            @Override
            public void run() { onList(kind, rooms); }
        });
        return resp;
    }

    /**
     * Makes the page's own request for it (same URL, headers and cookies), keeps a copy of the
     * answer in bodyOut[0] and returns it to the page. Runs on the WebView's network thread.
     */
    static WebResourceResponse proxy(WebResourceRequest r, String[] bodyOut) {
        try {
            String url = r.getUrl().toString();
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            for (Map.Entry<String, String> h : r.getRequestHeaders().entrySet()) {
                c.setRequestProperty(h.getKey(), h.getValue());
            }
            c.setRequestProperty("User-Agent", Prefs.DESKTOP_UA);
            c.setRequestProperty("Origin", "https://www.tiktok.com");
            c.setRequestProperty("Referer", "https://www.tiktok.com/");
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            String cookies = CookieManager.getInstance().getCookie(url);
            if (cookies != null) c.setRequestProperty("Cookie", cookies);
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while (in != null && (n = in.read(buf)) > 0) out.write(buf, 0, n);
            if (in != null) in.close();
            String ctype = c.getContentType();
            c.disconnect();
            final byte[] body = out.toByteArray();
            bodyOut[0] = new String(body, "UTF-8");
            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "https://www.tiktok.com");
            headers.put("Access-Control-Allow-Credentials", "true");
            String reason = code >= 400 ? "Error" : "OK";
            return new WebResourceResponse(ctype != null && ctype.contains("json") ? "application/json" : "text/plain",
                    "utf-8", code, reason, headers, new ByteArrayInputStream(body));
        } catch (Exception e) {
            return empty();
        }
    }

    private void onList(int kind, List<Feed.Room> rooms) {
        android.util.Log.i("TokTV", "feed list " + kind + ": " + (rooms == null ? "unreadable" : rooms.size() + " rooms"));
        if (done || rooms == null) return;
        if (kind == 0) follow = rooms; else if (kind == 1) sugg = rooms; else gaming = rooms;
        if (follow != null && sugg != null && gaming != null) finish();
        else if (follow != null) {
            ui.removeCallbacks(finishRunnable);
            ui.postDelayed(finishRunnable, WAIT_FOR_SUGGESTED_MS);
        } else if (!loggedIn()) {
            // Logged out: the page never asks for Following.
            ui.removeCallbacks(finishRunnable);
            ui.postDelayed(finishRunnable, WAIT_FOR_SUGGESTED_MS);
        }
    }

    // ---------------------------------------------------------------- Saved lists and requests

    private static java.io.File dir(android.content.Context c) {
        java.io.File d = new java.io.File(c.getFilesDir(), "feed");
        d.mkdirs();
        return d;
    }

    private static void write(java.io.File f, String text) {
        try {
            java.io.File tmp = new java.io.File(f.getPath() + ".tmp");
            java.io.FileOutputStream o = new java.io.FileOutputStream(tmp);
            o.write(text.getBytes("UTF-8"));
            o.close();
            tmp.renameTo(f);
        } catch (Exception ignored) { }
    }

    private static String read(java.io.File f) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return new String(out.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    private static void saveRequest(android.content.Context c, int kind, String url, Map<String, String> headers) {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("url", url);
            org.json.JSONObject h = new org.json.JSONObject();
            for (Map.Entry<String, String> e : headers.entrySet()) h.put(e.getKey(), e.getValue());
            o.put("headers", h);
            write(new java.io.File(dir(c), KIND_NAMES[kind] + ".req"), o.toString());
        } catch (Exception ignored) { }
    }

    /**
     * Keeps the last answer for each list, so the next launch shows the lists instantly (marked
     * with how old they are) while fresh ones load. A copy also goes to the app's external files
     * folder (feed-*.json), readable over adb, to see what TikTok sends.
     */
    private static void saveBody(android.content.Context c, int kind, String body) {
        write(new java.io.File(dir(c), KIND_NAMES[kind] + ".json"), body);
        try {
            java.io.File ext = c.getExternalFilesDir(null);
            if (ext != null) write(new java.io.File(ext, "feed-" + KIND_NAMES[kind] + ".json"), body);
        } catch (Exception ignored) { }
    }

    /** Puts the last saved lists into Feed (with their real age). Returns false if there were none. */
    public static boolean loadSaved(android.content.Context c) {
        java.io.File f0 = new java.io.File(dir(c), "following.json");
        if (!f0.exists()) return false;
        List<Feed.Room>[] l = parseAll(read(f0), read(new java.io.File(dir(c), "suggested.json")),
                read(new java.io.File(dir(c), "gaming.json")));
        if (l[0] == null) return false;
        Feed.set(l[0], l[1], l[2]);
        Feed.updatedAt = f0.lastModified();
        return true;
    }

    @SuppressWarnings("unchecked")
    private static List<Feed.Room>[] parseAll(String a, String b, String g) {
        return new List[]{a == null ? null : Feed.parse(a), b == null ? null : Feed.parse(b), g == null ? null : Feed.parse(g)};
    }

    /** Replays the saved requests with today's cookies. Null if Following can't be fetched this way. */
    @SuppressWarnings("unchecked")
    private static List<Feed.Room>[] direct(android.content.Context c) {
        if (!loggedIn()) return null;
        List<Feed.Room>[] out = new List[3];
        String[] bodies = new String[3];
        for (int k = 0; k < 3; k++) {
            String req = read(new java.io.File(dir(c), KIND_NAMES[k] + ".req"));
            if (req == null) { if (k == 0) return null; continue; }
            try {
                org.json.JSONObject o = new org.json.JSONObject(req);
                String url = o.getString("url");
                HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
                con.setConnectTimeout(6000);
                con.setReadTimeout(8000);
                org.json.JSONObject h = o.optJSONObject("headers");
                if (h != null) {
                    java.util.Iterator<String> it = h.keys();
                    while (it.hasNext()) {
                        String key = it.next();
                        if (key.equalsIgnoreCase("Accept-Encoding")) continue;
                        con.setRequestProperty(key, h.optString(key));
                    }
                }
                con.setRequestProperty("User-Agent", Prefs.DESKTOP_UA);
                con.setRequestProperty("Origin", "https://www.tiktok.com");
                con.setRequestProperty("Referer", "https://www.tiktok.com/live");
                String cookies = CookieManager.getInstance().getCookie(url);
                if (cookies != null) con.setRequestProperty("Cookie", cookies);
                if (con.getResponseCode() != 200) { con.disconnect(); if (k == 0) return null; continue; }
                InputStream in = con.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
                con.disconnect();
                String body = new String(bo.toByteArray(), "UTF-8");
                org.json.JSONObject j = new org.json.JSONObject(body);
                // A refused replay comes back with a non-zero status_code or without data.
                if (j.optInt("status_code", -1) != 0 || j.optJSONArray("data") == null) {
                    android.util.Log.i("TokTV", "feed direct " + KIND_NAMES[k] + ": refused (status " + j.optInt("status_code", -1) + ")");
                    if (k == 0) return null;
                    continue;
                }
                out[k] = Feed.parse(body);
                bodies[k] = body;
            } catch (Exception e) {
                android.util.Log.i("TokTV", "feed direct " + KIND_NAMES[k] + ": " + e);
                if (k == 0) return null;
            }
        }
        if (out[0] == null) return null;
        for (int k = 0; k < 3; k++) if (bodies[k] != null) saveBody(c, k, bodies[k]);
        return out;
    }

    static WebResourceResponse empty() {
        return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
    }
}
