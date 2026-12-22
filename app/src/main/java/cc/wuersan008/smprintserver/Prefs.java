package cc.wuersan008.smprintserver;

import android.content.Context;
import android.content.SharedPreferences;

/** Persistent app settings. */
public final class Prefs {

    private static final String FILE = "sunmi_print_server";
    private static final String KEY_AUTO_START = "auto_start";
    private static final String KEY_RUNNING = "running";
    private static final String KEY_ROOT_FEATURES = "root_features";
    private static final String KEY_SUMUP_MODE = "sumup_mode";
    private static final String KEY_ORIGINAL_NAME = "original_bt_name";
    private static final String KEY_LANGUAGE = "language";

    public static final String LANG_SYSTEM = "system";
    public static final String LANG_ENGLISH = "en";
    public static final String LANG_CHINESE = "zh";

    private final SharedPreferences sp;

    public Prefs(Context context) {
        Context app = context.getApplicationContext();
        sp = (app != null ? app : context).getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public boolean isAutoStart() {
        return sp.getBoolean(KEY_AUTO_START, true);
    }

    public void setAutoStart(boolean value) {
        sp.edit().putBoolean(KEY_AUTO_START, value).apply();
    }

    public boolean isRunning() {
        return sp.getBoolean(KEY_RUNNING, false);
    }

    public void setRunning(boolean value) {
        sp.edit().putBoolean(KEY_RUNNING, value).apply();
    }

    public boolean isRootFeatures() {
        return sp.getBoolean(KEY_ROOT_FEATURES, false);
    }

    public void setRootFeatures(boolean value) {
        sp.edit().putBoolean(KEY_ROOT_FEATURES, value).apply();
    }

    /** Advertise as a Bixolon SPP-R210 so SumUp Business lists the P1 as a printer. */
    public boolean isSumupMode() {
        return sp.getBoolean(KEY_SUMUP_MODE, true);
    }

    public void setSumupMode(boolean value) {
        sp.edit().putBoolean(KEY_SUMUP_MODE, value).apply();
    }

    public String getOriginalName() {
        return sp.getString(KEY_ORIGINAL_NAME, "");
    }

    public void setOriginalName(String value) {
        sp.edit().putString(KEY_ORIGINAL_NAME, value == null ? "" : value).apply();
    }

    public String getLanguage() {
        return sp.getString(KEY_LANGUAGE, LANG_SYSTEM);
    }

    public void setLanguage(String value) {
        if (!LANG_ENGLISH.equals(value) && !LANG_CHINESE.equals(value)) value = LANG_SYSTEM;
        sp.edit().putString(KEY_LANGUAGE, value).apply();
    }
}
