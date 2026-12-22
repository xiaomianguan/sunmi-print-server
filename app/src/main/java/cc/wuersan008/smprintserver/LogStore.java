package cc.wuersan008.smprintserver;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedList;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/** Small in-memory ring buffer of activity messages shown in the UI log card. */
public final class LogStore {

    public static final String TAG = "SunmiPrintServer";
    private static final int MAX_LINES = 250;
    private static final LinkedList<String> LINES = new LinkedList<>();
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    private LogStore() {
    }

    public static void add(String message) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String line = time + "  " + message;
        synchronized (LINES) {
            LINES.addLast(line);
            while (LINES.size() > MAX_LINES) {
                LINES.removeFirst();
            }
        }
        Log.i(TAG, message);
        notifyListeners();
    }

    private static void notifyListeners() {
        for (Runnable r : LISTENERS) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public static String getText() {
        StringBuilder sb = new StringBuilder();
        synchronized (LINES) {
            for (String line : LINES) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        return sb.toString();
    }

    public static void clear() {
        synchronized (LINES) {
            LINES.clear();
        }
        notifyListeners();
    }

    public static void addListener(Runnable r) {
        LISTENERS.addIfAbsent(r);
    }

    public static void removeListener(Runnable r) {
        LISTENERS.remove(r);
    }
}
