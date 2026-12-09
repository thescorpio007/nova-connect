package com.nova.connect;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        if (P.on(c, "autostart", true)) MonitorService.start(c);
    }
}
