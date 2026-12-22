package cc.wuersan008.smprintserver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restores the print server after a reboot (or an app update) when auto-start is enabled. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            Prefs prefs = new Prefs(context);
            if (!prefs.isAutoStart()) return;
            if (!prefs.isRunning()) return;
            PrintServerService.start(context);
        } catch (Throwable ignored) {
        }
    }
}
