package cc.wuersan008.smprintserver;

import android.annotation.TargetApi;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

/** Notification channel setup for Android 8.0+ (not touched on the P1's Android 6). */
@TargetApi(26)
public final class NotificationChannels {

    public static final String CHANNEL_ID = "print_server";

    private NotificationChannels() {
    }

    public static void ensure(Context context) {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
            Context lc = AppLocale.wrap(context);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                    lc.getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(lc.getString(R.string.notification_channel_desc));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }
}
