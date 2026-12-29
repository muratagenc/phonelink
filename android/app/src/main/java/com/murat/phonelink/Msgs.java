package com.murat.phonelink;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Messages kept on the phone (newest 500) + the outbox of things typed/spoken while the PC was not reachable. */
public class Msgs {
    static final int KEEP = 500;
    private static final Object LOCK = new Object();
    public interface Listener { void changed(); }
    static volatile Listener listener;
    static volatile String status = "Starting...";

    private final File file, outbox;

    Msgs(Context c) {
        file = new File(c.getFilesDir(), "messages.json");
        outbox = new File(c.getFilesDir(), "outbox.json");
    }

    private static JSONArray read(File f) {
        try { return new JSONArray(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)); }
        catch (Exception e) { return new JSONArray(); }
    }

    private static void write(File f, JSONArray a) {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(a.toString().getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();
        } catch (Exception e) { return; }
        tmp.renameTo(f);
    }

    static void changed() { Listener l = listener; if (l != null) l.changed(); }

    List<JSONObject> all() {
        synchronized (LOCK) {
            JSONArray a = read(file);
            List<JSONObject> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) out.add(a.optJSONObject(i));
            for (JSONObject o : pending()) out.add(o);
            return out;
        }
    }

    /** Add server messages (both directions); returns the ones that are new to the phone. */
    List<JSONObject> addFromServer(JSONArray msgs) {
        List<JSONObject> fresh = new ArrayList<>();
        synchronized (LOCK) {
            JSONArray a = read(file);
            java.util.Set<Long> have = new java.util.HashSet<>();
            for (int i = 0; i < a.length(); i++) have.add(a.optJSONObject(i).optLong("id"));
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null || have.contains(m.optLong("id"))) continue;
                a.put(m);
                fresh.add(m);
            }
            JSONArray keep = new JSONArray();
            for (int i = Math.max(0, a.length() - KEEP); i < a.length(); i++) keep.put(a.opt(i));
            write(file, keep);
        }
        if (!fresh.isEmpty()) changed();
        return fresh;
    }

    /** Remember the answer locally (buttons disappear right away). */
    void setAnswer(long id, String answer) {
        synchronized (LOCK) {
            JSONArray a = read(file);
            for (int i = 0; i < a.length(); i++) {
                JSONObject m = a.optJSONObject(i);
                if (m.optLong("id") == id) try { m.put("answer", answer); } catch (Exception ignored) { }
            }
            write(file, a);
        }
        changed();
    }

    // ------------------------------------------------------------------ outbox
    void queue(String project, String text, long replyTo) {
        synchronized (LOCK) {
            JSONArray a = read(outbox);
            try {
                JSONObject o = new JSONObject().put("dir", "in").put("project", project).put("body", text)
                        .put("ts", System.currentTimeMillis() / 1000.0).put("pending", true).put("id", -1);
                if (replyTo > 0) o.put("reply_to", replyTo);
                a.put(o);
            } catch (Exception ignored) { }
            write(outbox, a);
        }
        if (replyTo > 0) setAnswer(replyTo, text); else changed();
    }

    List<JSONObject> pending() {
        synchronized (LOCK) {
            JSONArray a = read(outbox);
            List<JSONObject> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) out.add(a.optJSONObject(i));
            return out;
        }
    }

    /** The first outbox entry was delivered: drop it and keep the server's copy. */
    void sent(JSONObject serverCopy) {
        synchronized (LOCK) {
            JSONArray a = read(outbox), rest = new JSONArray();
            for (int i = 1; i < a.length(); i++) rest.put(a.opt(i));
            write(outbox, rest);
        }
        JSONArray one = new JSONArray();
        one.put(serverCopy);
        addFromServer(one);
        changed();
    }
}
