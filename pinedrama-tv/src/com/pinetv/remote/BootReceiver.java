package com.pinetv.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the remote helper after the TV boots. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        try {
            c.startService(new Intent(c, HelperService.class));
        } catch (Exception ignored) {
        }
    }
}
