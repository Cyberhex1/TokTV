package com.pinetv.remote;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

/** Home-screen tile: opens PineDrama, and warns if the remote helper is switched off. */
public class LaunchActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!serviceEnabled()) {
            Toast.makeText(this, "PineDrama remote helper is off, so the remote won't work in the app yet.",
                    Toast.LENGTH_LONG).show();
        }
        Intent i = getPackageManager().getLaunchIntentForPackage(RemoteService.TARGET);
        if (i == null) {
            Toast.makeText(this, "PineDrama isn't installed on this TV.", Toast.LENGTH_LONG).show();
        } else {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(i);
            } catch (Exception e) {
                Toast.makeText(this, "Couldn't open PineDrama: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
        finish();
    }

    private boolean serviceEnabled() {
        String on = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (on == null) return false;
        String me = new ComponentName(this, RemoteService.class).flattenToString();
        String meShort = new ComponentName(this, RemoteService.class).flattenToShortString();
        for (String s : on.split(":")) {
            if (s.equalsIgnoreCase(me) || s.equalsIgnoreCase(meShort)) return true;
        }
        return false;
    }
}
