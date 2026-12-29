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
import android.media.AudioAttributes;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Always-on connection to the PC: a long poll (the server answers as soon as a bot sends something, or after ~50 s)
 * plus a sender for replies. Tries every known address of the PC; offline = retries with back-off and on every
 * network change. A 15-minute alarm restarts it if Android ever kills it.
 */
public class LinkService extends Service {
    static final String CH_MSG = "msgs", CH_QUIET = "quiet", CH_STATE = "state", CH_ALARM = "pcalarm";
    static final String ACT_STOP_RING = "com.murat.phonelink.STOP_RING";
    static final String ACT_STOP_SPEAK = "com.murat.phonelink.STOP_SPEAK";   // v3: stop reading aloud
    static final String CH_SPEAK = "speak";
    static final int SPEAK_ID = 3;
    static volatile boolean speaking;          // shown as a "Stop reading" button in the app
    static final long RING_MS = 2 * 60 * 1000L;
    private static volatile Ringtone ring;
    static final int STATE_ID = 1;
    private static final Object WAKE = new Object();
    private static volatile Thread poller, sender;
    private static volatile int good = 0;
    /** phonelink2: tell me when the PC is off. Down = no address answered for PC_DOWN_MS
     *  while the phone itself has working internet; one alert when it goes down, one when it is back. */
    static final long PC_DOWN_MS = 3 * 60 * 1000L;
    static final int PC_ALERT_ID = 2;
    private long downSince = 0;
    private boolean downAlerted = false;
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
        if (intent != null && ACT_STOP_RING.equals(intent.getAction())) stopRing();
        if (intent != null && ACT_STOP_SPEAK.equals(intent.getAction())) stopSpeaking();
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
        NotificationChannel al = new NotificationChannel(CH_ALARM, "PC is off (rings)", NotificationManager.IMPORTANCE_HIGH);
        al.setSound(null, null);              // the app plays the alarm sound itself (alarm volume, loops)
        al.enableVibration(true);
        al.setVibrationPattern(new long[]{0, 800, 400, 800, 400, 800});
        al.setBypassDnd(true);
        nm.createNotificationChannel(al);
        nm.createNotificationChannel(new NotificationChannel(CH_SPEAK, "Reading aloud (Stop button)",
                NotificationManager.IMPORTANCE_LOW));    // shows the button, makes no sound of its own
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
                        pcUp();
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
                pcDown(err);
                Thread.currentThread().setName("backoff");
                nap(backoff);
                Thread.currentThread().setName("poll");
                backoff = Math.min(backoff * 2, 60000);
            }
        }
    }

    /** True when Android says the phone's own network reaches the internet (validated). */
    private boolean phoneOnline() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        Network n = cm.getActiveNetwork();
        NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
        return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    private static String hhmm(long t) { return new SimpleDateFormat("HH:mm", Locale.US).format(new Date(t)); }

    private void pcDown(String err) {
        long now = System.currentTimeMillis();
        if (!phoneOnline()) {                 // our own internet is out: say so, never blame the PC
            downSince = 0;
            setStatus("Phone has no internet - " + shorten(err));
            return;
        }
        if (downSince == 0) downSince = now;
        long mins = (now - downSince) / 60000;
        setStatus("PC not answering since " + hhmm(downSince) + (mins > 0 ? " (" + mins + " min)" : "")
                + " - " + shorten(err));
        if (!downAlerted && now - downSince >= PC_DOWN_MS) {
            downAlerted = true;
            startRing();
            pcNote("PC is OFF or unreachable",
                    "No answer from the PC since " + hhmm(downSince) + " (your phone's internet works). "
                    + "Power cut, crash or its internet is down. I will tell you when it is back.");
        }
    }

    private void pcUp() {
        if (downAlerted) {
            stopRing();
            long mins = (System.currentTimeMillis() - downSince) / 60000;
            pcNote("PC is back", "The PC answers again (was unreachable about " + mins + " min, since "
                    + hhmm(downSince) + ").");
        }
        downAlerted = false;
        downSince = 0;
    }

    private void pcNote(String title, String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        boolean down = ring != null;
        PendingIntent stop = PendingIntent.getForegroundService(this, 8,
                new Intent(this, LinkService.class).setAction(ACT_STOP_RING), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, down ? CH_ALARM : CH_MSG).setContentTitle(title)
                .setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_notify_error).setContentIntent(open).setAutoCancel(true)
                .setDeleteIntent(stop);
        if (down) b.setCategory(Notification.CATEGORY_ALARM)
                .addAction(new Notification.Action.Builder(null, "Stop ringing", stop).build());
        Notification n = b.build();
        getSystemService(NotificationManager.class).notify(PC_ALERT_ID, n);
    }

    /** Ring like an alarm (alarm stream, so it sounds with the ringer on silent), for RING_MS or until stopped. */
    private void startRing() {
        try {
            stopRing();
            android.net.Uri u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (u == null) u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            Ringtone r = RingtoneManager.getRingtone(this, u);
            if (r == null) return;
            r.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            if (Build.VERSION.SDK_INT >= 28) r.setLooping(true);
            r.play();
            ring = r;
            new Thread(() -> { try { Thread.sleep(RING_MS); } catch (InterruptedException ignored) { }
                if (ring == r) stopRing(); }, "ring-timer").start();
        } catch (Exception ignored) { }
    }

    static void stopRing() {
        Ringtone r = ring;
        ring = null;
        if (r != null) try { r.stop(); } catch (Exception ignored) { }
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

    private int utter;

    private void speak(JSONObject m) {
        final String say = "Message from " + m.optString("project").replace('_', ' ') + ". " + m.optString("title")
                + ". " + m.optString("body");
        final String id = "m" + (++utter);
        if (tts == null) {
            tts = new TextToSpeech(this, st -> {
                ttsReady = st == TextToSpeech.SUCCESS;
                if (ttsReady) {
                    tts.setLanguage(Locale.US);
                    tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
                        @Override public void onStart(String u) { }
                        @Override public void onDone(String u) { if (!tts.isSpeaking()) spoke(); }
                        @Override public void onError(String u) { if (!tts.isSpeaking()) spoke(); }
                        @Override public void onStop(String u, boolean interrupted) { spoke(); }
                    });
                    say(say, id);
                }
            });
        } else if (ttsReady) say(say, id);
    }

    private void say(String text, String id) {
        tts.speak(text, TextToSpeech.QUEUE_ADD, null, id);
        speaking = true;
        PendingIntent stop = PendingIntent.getForegroundService(this, 9,
                new Intent(this, LinkService.class).setAction(ACT_STOP_SPEAK), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CH_SPEAK).setContentTitle("PhoneLink is reading aloud")
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "Stop reading", stop).build()).build();
        getSystemService(NotificationManager.class).notify(SPEAK_ID, n);
        Msgs.changed();
    }

    /** Stop now and drop the queued messages (they stay in the chat, just unread aloud). */
    private void stopSpeaking() {
        if (tts != null) try { tts.stop(); } catch (Exception ignored) { }
        spoke();
    }

    private void spoke() {
        speaking = false;
        getSystemService(NotificationManager.class).cancel(SPEAK_ID);
        Msgs.changed();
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
