package com.toktv.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** LIVE rooms read from TikTok's LIVE feed responses, kept in memory for the home screen and player. */
public final class Feed {
    public static final class Room {
        public String user, nick, title, avatar, cover, roomId, streamData, hls;
        public boolean live = true;
        public long followers;
        public final long at = System.currentTimeMillis();
        public long viewers;
        /** Set when this card is for someone you follow who is a guest in another creator's LIVE. */
        public String guestUser, guestNick;
        /** Followed people found in this room's guest seats (from the room data, when TikTok sends it). */
        public final List<String[]> followedGuests = new ArrayList<>();
    }

    public static final List<Room> following = new ArrayList<>();
    public static final List<Room> suggested = new ArrayList<>();
    public static final List<Room> gaming = new ArrayList<>();
    private static final Map<String, Room> byUser = new HashMap<>();
    public static long updatedAt;

    private Feed() { }

    public static synchronized Room find(String user) {
        if (user == null) return null;
        Room r = byUser.get(user.toLowerCase());
        return r != null ? r : extra.get(user.toLowerCase());
    }

    /** Only rooms in the Following/Suggested lists (not search results). */
    public static synchronized Room findListed(String user) {
        return user == null ? null : byUser.get(user.toLowerCase());
    }

    public static synchronized void set(List<Room> follow, List<Room> sugg, List<Room> games) {
        if (follow != null) {
            following.clear();
            following.addAll(follow);
        }
        // Someone you follow is a guest in a LIVE that showed up in another list: list that LIVE in
        // Following too, under the guest's name (watching opens the host's LIVE).
        if (follow != null || sugg != null || games != null) {
            List<Room> pool = new ArrayList<>();
            if (follow != null) pool.addAll(follow);
            if (sugg != null) pool.addAll(sugg);
            if (games != null) pool.addAll(games);
            for (Room host : pool) {
                if (host.guestUser != null) continue;
                for (String[] g : host.followedGuests) {
                    if (contains(following, g[0]) || containsGuestRoom(following, host.user)) continue;
                    Room r = new Room();
                    r.user = host.user;
                    r.nick = g[1];
                    r.guestUser = g[0];
                    r.guestNick = g[1];
                    r.title = "Guest in " + host.nick + "'s LIVE";
                    r.avatar = g[2] != null ? g[2] : host.avatar;
                    r.cover = host.cover;
                    r.roomId = host.roomId;
                    r.streamData = host.streamData;
                    r.hls = host.hls;
                    r.viewers = host.viewers;
                    following.add(r);
                }
            }
        }
        if (sugg != null) {
            suggested.clear();
            // Don't repeat people already in Following.
            for (Room r : sugg) if (!contains(following, r.user)) suggested.add(r);
        }
        if (games != null) {
            gaming.clear();
            for (Room r : games) if (!contains(following, r.user) && !contains(suggested, r.user)) gaming.add(r);
        }
        byUser.clear();
        for (Room r : gaming) byUser.put(r.user.toLowerCase(), r);
        for (Room r : suggested) byUser.put(r.user.toLowerCase(), r);
        for (Room r : following) byUser.put(r.user.toLowerCase(), r);
        updatedAt = System.currentTimeMillis();
    }

    private static boolean containsGuestRoom(List<Room> l, String host) {
        for (Room r : l) if (r.user.equalsIgnoreCase(host)) return true;
        return false;
    }

    private static boolean contains(List<Room> l, String user) {
        for (Room r : l) if (r.user.equalsIgnoreCase(user)) return true;
        return false;
    }

    /** All usernames in display order (Following first), for Up/Down in the player. */
    public static synchronized JSONArray allUsers() {
        JSONArray a = new JSONArray();
        for (Room r : following) a.put(r.user);
        for (Room r : suggested) a.put(r.user);
        for (Room r : gaming) a.put(r.user);
        return a;
    }

    /** Parses a /webcast/feed/ response: {data:[{type, data:{room}}...]}. Returns null if it isn't one. */
    public static List<Room> parse(String body) {
        try {
            JSONObject o = new JSONObject(body);
            JSONArray data = o.optJSONArray("data");
            List<Room> out = new ArrayList<>();
            if (data == null) return o.has("status_code") ? out : null;
            for (int i = 0; i < data.length(); i++) {
                JSONObject item = data.optJSONObject(i);
                Room r = parseRoom(item == null ? null : item.optJSONObject("data"));
                if (r != null && !contains(out, r.user)) out.add(r);
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** One LIVE room object (as found in the LIVE feeds and in LIVE search results). */
    public static Room parseRoom(JSONObject room) {
        if (room == null) return null;
        JSONObject owner = room.optJSONObject("owner");
        if (owner == null) return null;
        Room r = new Room();
        r.user = owner.optString("display_id", "");
        if (r.user.length() == 0) return null;
        r.nick = owner.optString("nickname", r.user);
        r.title = room.optString("title", "");
        r.viewers = room.optLong("user_count", 0);
        r.roomId = room.optString("id_str", "");
        r.avatar = pickUrl(owner.optJSONObject("avatar_thumb"));
        r.cover = pickUrl(room.optJSONObject("cover"));
        JSONObject su = room.optJSONObject("stream_url");
        if (su != null) {
            JSONObject core = su.optJSONObject("live_core_sdk_data");
            JSONObject pull = core == null ? null : core.optJSONObject("pull_data");
            if (pull != null) r.streamData = pull.optString("stream_data", null);
            JSONObject map = su.optJSONObject("hls_pull_url_map");
            if (map != null) {
                for (String k : new String[]{"FULL_HD1", "HD1", "SD1", "SD2"}) {
                    String u = map.optString(k, "");
                    if (u.startsWith("http")) { r.hls = u; break; }
                }
            }
            if (r.hls == null && su.optString("hls_pull_url", "").startsWith("http")) r.hls = su.optString("hls_pull_url");
        }
        findFollowedGuests(room, r, 0);
        if (!r.followedGuests.isEmpty()) {
            // Someone you follow is in this LIVE as a guest: say so on the card.
            StringBuilder w = new StringBuilder("With ");
            for (int i = 0; i < r.followedGuests.size(); i++) {
                if (i > 0) w.append(", ");
                w.append(r.followedGuests.get(i)[1]);
            }
            r.title = w + (r.title.length() > 0 ? " · " + r.title : "");
        }
        return r;
    }

    /**
     * Looks through a room for other users (guest seats, co-hosts, battle opponents) that the
     * logged-in viewer follows: TikTok marks those with follow_info.follow_status 1 (following)
     * or 2 (friends). The room's owner and the stream data are skipped.
     */
    private static void findFollowedGuests(Object o, Room r, int depth) {
        if (depth > 8 || o == null) return;
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length() && i < 60; i++) findFollowedGuests(a.opt(i), r, depth + 1);
            return;
        }
        if (!(o instanceof JSONObject)) return;
        JSONObject j = (JSONObject) o;
        String id = j.optString("display_id", "");
        if (id.length() > 0 && !id.equalsIgnoreCase(r.user)) {
            JSONObject fi = j.optJSONObject("follow_info");
            int st = fi == null ? 0 : fi.optInt("follow_status", 0);
            if (st == 1 || st == 2) {
                for (String[] g : r.followedGuests) if (g[0].equalsIgnoreCase(id)) return;
                r.followedGuests.add(new String[]{id, j.optString("nickname", id), pickUrl(j.optJSONObject("avatar_thumb"))});
            }
            return;
        }
        java.util.Iterator<String> it = j.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k.equals("owner") || k.equals("stream_url") || k.equals("cover") || k.equals("avatar_thumb")) continue;
            findFollowedGuests(j.opt(k), r, depth + 1);
        }
    }

    /** Makes rooms found elsewhere (search) playable by name without adding them to the lists. */
    public static synchronized void remember(List<Room> rooms) {
        for (Room r : rooms) {
            String k = r.user.toLowerCase();
            if (!byUser.containsKey(k) || extra.containsKey(k)) extra.put(k, r);
        }
    }

    private static final Map<String, Room> extra = new HashMap<>();

    private static String pickUrl(JSONObject img) {
        if (img == null) return null;
        JSONArray l = img.optJSONArray("url_list");
        if (l == null) return null;
        String first = null;
        for (int i = 0; i < l.length(); i++) {
            String u = l.optString(i, "");
            if (!u.startsWith("http")) continue;
            if (first == null) first = u;
            if (!u.contains(".heic") && !u.contains("heif")) return u;
        }
        return first;
    }
}
