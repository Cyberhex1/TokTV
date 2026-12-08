package com.pinetv.remote;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/** Home-screen tile: opens PineDrama, and warns if the remote helper is switched off. */
public class LaunchActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            startService(new Intent(this, HelperService.class));
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't start the remote helper: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        Intent i = getPackageManager().getLaunchIntentForPackage(HelperService.TARGET);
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
}
