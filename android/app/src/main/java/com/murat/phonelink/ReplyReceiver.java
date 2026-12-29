package com.murat.phonelink;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** An answer button or the Reply box on a notification. Queued, then sent by LinkService (works offline too). */
public class ReplyReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String text = i.getStringExtra("text");
        Bundle in = RemoteInput.getResultsFromIntent(i);
        if (text == null && in != null) {
            CharSequence cs = in.getCharSequence(Notify.KEY_TEXT);
            text = cs == null ? null : cs.toString();
        }
        if (text == null || text.trim().isEmpty()) return;
        long id = i.getLongExtra("id", 0);
        String project = i.getStringExtra("project");
        new Msgs(c).queue(project == null ? "pc" : project, text.trim(), id);
        Notify.done(c, id, project, text.trim());
        LinkService.start(c);
        LinkService.wake();
    }
}
