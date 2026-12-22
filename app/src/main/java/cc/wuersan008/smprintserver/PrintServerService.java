package cc.wuersan008.smprintserver;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Foreground service that keeps the print server alive while the screen is off. */
public class PrintServerService extends Service implements ServerEngine.Listener {

    public static final String ACTION_START = "cc.wuersan008.smprintserver.action.START";
    public static final String ACTION_STOP = "cc.wuersan008.smprintserver.action.STOP";
    public static final String ACTION_REFRESH = "cc.wuersan008.smprintserver.action.REFRESH";

    private static final int NOTIFICATION_ID = 1;
    private static final int REQ_ACTIVITY = 1;
    private static final int REQ_STOP = 2;

    private ServerEngine engine;
    private boolean foreground = false;
    private PowerManager.WakeLock wakeLock;

    public static void start(Context context) {
        Intent i = new Intent(context, PrintServerService.class);
        i.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(i);
        } else {
            context.startService(i);
        }
    }

    public static void stop(Context context) {
        Intent i = new Intent(context, PrintServerService.class);
        i.setAction(ACTION_STOP);
        context.startService(i);
    }

    /** Rebuild the notification in the current app language. */
    public static void refresh(Context context) {
        Intent i = new Intent(context, PrintServerService.class);
        i.setAction(ACTION_REFRESH);
        context.startService(i);
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(AppLocale.wrap(newBase));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        engine = ServerEngine.get(this);
        engine.addListener(this);
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SunmiPrintServer:server");
                wakeLock.setReferenceCounted(false);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_REFRESH.equals(action)) {
            if (foreground) {
                updateNotification();
                return START_STICKY;
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            engine.stopServer();
            engine.getPrefs().setRunning(false);
            releaseWakeLock();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent == null) {
            // Restarted by the system: only continue if the server is supposed to be running.
            if (!engine.getPrefs().isRunning()) {
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        if (!foreground) {
            NotificationChannels.ensure(this);
            Notification n = buildNotification();
            startForeground(NOTIFICATION_ID, n);
            foreground = true;
        }
        engine.startServer();
        acquireWakeLock();
        updateNotification();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        engine.removeListener(this);
        releaseWakeLock();
        if (foreground) {
            stopForegroundCompat();
            foreground = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onServerStateChanged() {
        updateNotification();
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
            stopForeground(true);
        }
        foreground = false;
    }

    private void updateNotification() {
        if (!foreground) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification());
        } catch (Throwable ignored) {
        }
    }

    private String statusText(Context lc) {
        if (!engine.isServerStarted()) return lc.getString(R.string.notification_status_stopped);
        if (!engine.isBluetoothOn()) return lc.getString(R.string.state_waiting_bt);
        if (engine.isClientConnected()) {
            return lc.getString(R.string.state_printing_for, engine.getClientDisplay());
        }
        if (engine.isListening()) return lc.getString(R.string.state_waiting_client);
        if (engine.getListenError() != null && engine.getListenError().length() > 0) {
            return lc.getString(R.string.state_bt_error, engine.getListenError());
        }
        return lc.getString(R.string.state_starting);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, REQ_ACTIVITY, open,
                PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stop = new Intent(this, PrintServerService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, REQ_STOP, stop,
                PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, NotificationChannels.CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        Context lc = AppLocale.wrap(this);
        b.setSmallIcon(R.drawable.ic_stat_printer);
        b.setContentTitle(lc.getString(R.string.app_name));
        b.setContentText(statusText(lc));
        b.setContentIntent(contentIntent);
        b.setOngoing(true);
        b.setOnlyAlertOnce(true);
        b.setShowWhen(false);
        b.setPriority(Notification.PRIORITY_LOW);
        b.addAction(android.R.drawable.ic_menu_close_clear_cancel,
                lc.getString(R.string.notification_action_stop), stopIntent);
        return b.build();
    }
}
