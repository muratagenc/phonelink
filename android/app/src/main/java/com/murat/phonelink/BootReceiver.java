package com.murat.phonelink;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the connection after the phone restarts or the app is updated. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (new Link(c).configured()) LinkService.start(c);
    }
}
