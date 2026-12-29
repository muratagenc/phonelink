package com.murat.phonelink;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/**
 * Always-on connection to the PC: a long poll (the server answers as soon as a bot sends something, or after ~50 s)
 * plus a sender for replies. Tries every known address of the PC; offline = retries with back-off and on every
 * network change. A 15-minute alarm restarts it if Android ever kills it.
 */
public class LinkService extends Service {
    static final String CH_MSG = "msgs", CH_QUIET = "quiet", CH_STATE = "state";
    static final int STATE_ID = 1;
    private static final Object WAKE = new Object();
    private static volatile Thread poller, sender;
    private static volatile int good = 0;
    private TextToSpeech tts;
    private boolean ttsReady;

    @Override public IBinder onBind(Intent i) { return null; }

    static void start(Context c) {
        Intent i = new Intent(c, LinkService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    /** Something changed (network, new reply typed): stop waiting and try now. */
    static void wake() {
        synchronized (WAKE) { WAKE.notifyAll(); }
        Thread p = poller;
        if (p != null && "backoff".equals(p.getName())) p.interrupt();
    }

    private static void nap(long ms) {
        synchronized (WAKE) { try { WAKE.wait(ms); } catch (InterruptedException ignored) { } }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        channels(this);
        Notification n = stateNote(Msgs.status);
        if (Build.VERSION.SDK_INT >= 34) startForeground(STATE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(STATE_ID, n);
        watchdog(this);
        if (poller == null || !poller.isAlive()) {
            poller = new Thread(this::pollLoop, "poll");
            poller.start();
            getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(
                    new ConnectivityManager.NetworkCallback() {
                        @Override public void onAvailable(Network net) { wake(); }
                    });
        } else wake();
        if (sender == null || !sender.isAlive()) {
            sender = new Thread(this::sendLoop, "send");
            sender.start();
        }
        return START_STICKY;
    }

    static void channels(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH_MSG, "Messages from the PC",
                NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(CH_QUIET, "Low-priority messages",
                NotificationManager.IMPORTANCE_DEFAULT));
        nm.createNotificationChannel(new NotificationChannel(CH_STATE, "Connection status",
                NotificationManager.IMPORTANCE_MIN));
    }

    private Notification stateNote(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH_STATE).setContentTitle("PhoneLink").setContentText(text)
                .setSmallIcon(android.R.drawable.sym_action_chat).setContentIntent(open).setOngoing(true).build();
    }

    private void setStatus(String s) {
        if (s.equals(Msgs.status)) return;
        Msgs.status = s;
        getSystemService(NotificationManager.class).notify(STATE_ID, stateNote(s));
        Msgs.changed();
    }

    static void watchdog(Context c) {
        PendingIntent pi = PendingIntent.getForegroundService(c, 7, new Intent(c, LinkService.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        c.getSystemService(AlarmManager.class).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 15 * 60 * 1000L, pi);
    }

    // ------------------------------------------------------------------ receiving
    private void pollLoop() {
        Link link = new Link(this);
        Msgs msgs = new Msgs(this);
        PowerManager.WakeLock wl = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonelink:handle");
        long backoff = 5000;
        while (true) {
            if (!link.configured()) { setStatus("Not set up yet: connect the phone to the PC by USB"); nap(30000); continue; }
            List<String> urls = link.urls();
            String err = "no address";
            boolean ok = false;
            for (int k = 0; k < urls.size() && !ok; k++) {
                int idx = (good + k) % urls.size();
                String base = urls.get(idx);
                try {
                    if (link.lastId() == 0) {                     // first contact: fill history, no alerts
                        JSONObject h = link.call(base, "GET", "/api/history?limit=200", null, 30000);
                        JSONArray all = h.getJSONArray("messages");
                        msgs.addFromServer(all);
                        long max = 1;
                        for (int i = 0; i < all.length(); i++)
                            if ("out".equals(all.getJSONObject(i).optString("dir")))
                                max = Math.max(max, all.getJSONObject(i).getLong("id"));
                        link.setLastId(max);
                    }
                    setStatus("Connected (" + label(base) + ")");
                    JSONObject r = link.call(base, "GET", "/api/poll?wait=50&after=" + link.lastId(), null, 75000);
                    wl.acquire(15000);
                    try {
                        good = idx;
                        ok = true;
                        backoff = 5000;
                        link.updateUrls(r.optJSONArray("addresses"));
                        JSONArray got = r.getJSONArray("messages");
                        for (JSONObject m : msgs.addFromServer(got)) alert(m);
                        for (int i = 0; i < got.length(); i++)
                            link.setLastId(Math.max(link.lastId(), got.getJSONObject(i).getLong("id")));
                    } finally { if (wl.isHeld()) wl.release(); }
                } catch (Link.Fail e) {
                    err = e.getMessage();
                } catch (Exception e) {
                    err = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
                }
            }
            if (!ok) {
                setStatus("Offline, retrying - " + shorten(err));
                Thread.currentThread().setName("backoff");
                nap(backoff);
                Thread.currentThread().setName("poll");
                backoff = Math.min(backoff * 2, 60000);
            }
        }
    }

    static String label(String url) {
        if (url.contains("127.0.0.1")) return "USB cable";
        if (url.contains("://100.")) return "Tailscale";
        if (url.contains("://192.168.") || url.contains("://10.")) return "home Wi-Fi";
        return url.replace("https://", "");
    }

    private static String shorten(String s) { return s == null ? "" : s.length() > 80 ? s.substring(0, 80) : s; }

    private void alert(JSONObject m) {
        if (!"out".equals(m.optString("dir"))) return;
        Notify.show(this, m);
        if (getSharedPreferences("ui", MODE_PRIVATE).getBoolean("read_aloud", false)) speak(m);
    }

    private void speak(JSONObject m) {
        final String say = "Message from " + m.optString("project").replace('_', ' ') + ". " + m.optString("title")
                + ". " + m.optString("body");
        if (tts == null) {
            tts = new TextToSpeech(this, st -> {
                ttsReady = st == TextToSpeech.SUCCESS;
                if (ttsReady) { tts.setLanguage(Locale.US); tts.speak(say, TextToSpeech.QUEUE_ADD, null, "m"); }
            });
        } else if (ttsReady) tts.speak(say, TextToSpeech.QUEUE_ADD, null, "m");
    }

    // ------------------------------------------------------------------ sending
    private void sendLoop() {
        Link link = new Link(this);
        Msgs msgs = new Msgs(this);
        while (true) {
            List<JSONObject> out = msgs.pending();
            if (out.isEmpty() || !link.configured()) { nap(60000); continue; }
            JSONObject o = out.get(0);
            List<String> urls = link.urls();
            boolean ok = false;
            for (int k = 0; k < urls.size() && !ok; k++) {
                String base = urls.get((good + k) % urls.size());
                try {
                    JSONObject body = new JSONObject().put("text", o.getString("body"))
                            .put("project", o.optString("project", "pc"));
                    if (o.optLong("reply_to") > 0) body.put("reply_to", o.getLong("reply_to"));
                    JSONObject r = link.call(base, "POST", "/api/reply", body, 20000);
                    JSONObject copy = new JSONObject(o.toString()).put("id", r.getLong("id"))
                            .put("project", r.optString("project", o.optString("project"))).put("pending", false);
                    msgs.sent(copy);
                    ok = true;
                } catch (Exception ignored) { }
            }
            if (!ok) nap(15000);
        }
    }

    @Override public void onDestroy() { if (tts != null) tts.shutdown(); super.onDestroy(); }
}
