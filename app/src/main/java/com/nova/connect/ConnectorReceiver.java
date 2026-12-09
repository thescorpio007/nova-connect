package com.nova.connect;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class ConnectorReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String a = i.getAction();
        if (a == null || a.indexOf(':') < 0) return;
        if (a.startsWith("allowall:")) { Connector.allowAll(c); return; }
        Connector.decide(c, a.substring(a.indexOf(':') + 1), a.startsWith("allow:"));
    }
}
