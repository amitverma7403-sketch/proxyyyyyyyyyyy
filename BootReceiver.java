package com.nodemax.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Reconnects after the phone restarts or the app is updated, but only if the person had left it connected. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String a = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            return;
        }
        if (KeepAlive.wanted(context)) {
            KeepAlive.start(context);
            KeepAlive.on(context);  // alarms do not survive a restart or an update
        }
    }
}
