package com.murat.phonelink;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;

import org.json.JSONArray;
import org.json.JSONObject;

/** One notification per message from the PC: answer buttons (if the bot offered choices) and a Reply box. */
public class Notify {
    static final String KEY_TEXT = "reply_text";

    static void show(Context c, JSONObject m) {
        long id = m.optLong("id");
        String project = m.optString("project", "pc");
        boolean high = "high".equals(m.optString("priority"));
        String title = m.optString("title");
        String body = m.optString("body");
        PendingIntent open = PendingIntent.getActivity(c, (int) id, new Intent(c, MainActivity.class)
                .putExtra("project", project), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(c, high || !"low".equals(m.optString("priority"))
                ? LinkService.CH_MSG : LinkService.CH_QUIET)
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setContentTitle((title.isEmpty() ? project : title))
                .setSubText(project)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setContentIntent(open).setAutoCancel(true)
                .setWhen((long) (m.optDouble("ts", System.currentTimeMillis() / 1000.0) * 1000)).setShowWhen(true);
        JSONArray ch = m.optJSONArray("choices");
        int n = ch == null ? 0 : Math.min(ch.length(), 3);
        for (int i = 0; i < n; i++) {
            String choice = ch.optString(i);
            Intent ri = new Intent(c, ReplyReceiver.class).putExtra("id", id).putExtra("project", project)
                    .putExtra("text", choice);
            PendingIntent pi = PendingIntent.getBroadcast(c, (int) (id * 8 + i), ri,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(c, android.R.drawable.ic_menu_send), choice, pi).build());
        }
        if (n < 3) {
            Intent ri = new Intent(c, ReplyReceiver.class).putExtra("id", id).putExtra("project", project);
            PendingIntent pi = PendingIntent.getBroadcast(c, (int) (id * 8 + 7), ri,
                    PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            RemoteInput in = new RemoteInput.Builder(KEY_TEXT).setLabel("Reply to " + project).build();
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(c, android.R.drawable.ic_menu_edit), "Reply", pi).addRemoteInput(in).build());
        }
        c.getSystemService(NotificationManager.class).notify((int) (id % Integer.MAX_VALUE) + 10, b.build());
    }

    static void done(Context c, long id, String project, String text) {
        Notification n = new Notification.Builder(c, LinkService.CH_QUIET)
                .setSmallIcon(android.R.drawable.sym_action_chat).setSubText(project)
                .setContentTitle("Sent: " + text).setTimeoutAfter(4000).build();
        c.getSystemService(NotificationManager.class).notify((int) (id % Integer.MAX_VALUE) + 10, n);
    }
}
