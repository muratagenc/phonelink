package com.murat.phonelink;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Toast;

/** Pairing from the PC over USB only. The manifest protects this activity with android.permission.DUMP, which the
 *  adb shell user holds and ordinary apps do not, so no other app on the phone can replace the PC's addresses,
 *  token or certificate pin (security fix 2026-12-29: setup used to be accepted by the exported launcher). */
public class SetupActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String setup = getIntent() == null ? null : getIntent().getStringExtra("setup");
        if (setup != null) {
            try {
                Link link = new Link(this);
                link.applySetup(setup);
                link.setLastId(0);
                Toast.makeText(this, "Connected to the PC settings", Toast.LENGTH_SHORT).show();
                LinkService.start(this);
                LinkService.wake();
            } catch (Exception e) {
                Toast.makeText(this, "Setup failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
        finish();
    }
}
