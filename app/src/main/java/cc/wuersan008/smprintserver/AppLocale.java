package cc.wuersan008.smprintserver;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;

import java.util.Locale;

/**
 * In-app language selection: follow system, English, or Simplified Chinese.
 * "Follow system" maps Chinese device locales to Simplified Chinese and everything else
 * to English, so unsupported device languages fall back to English.
 */
public final class AppLocale {

    private AppLocale() {
    }

    public static Locale systemLocale() {
        Locale locale = Resources.getSystem().getConfiguration().locale;
        if (locale == null) locale = Locale.getDefault();
        if (locale != null && "zh".equalsIgnoreCase(locale.getLanguage())) {
            return Locale.SIMPLIFIED_CHINESE;
        }
        return Locale.ENGLISH;
    }

    public static Locale resolveLocale(Context context) {
        String setting = new Prefs(context).getLanguage();
        if (Prefs.LANG_ENGLISH.equals(setting)) return Locale.ENGLISH;
        if (Prefs.LANG_CHINESE.equals(setting)) return Locale.SIMPLIFIED_CHINESE;
        return systemLocale();
    }

    /** Return a context whose resources use the currently selected app language. */
    public static Context wrap(Context base) {
        if (base == null) return null;
        Locale target = resolveLocale(base);
        Configuration config = new Configuration(base.getResources().getConfiguration());
        config.setLocale(target);
        return base.createConfigurationContext(config);
    }

    public static String getString(Context base, int resId, Object... args) {
        Context c = wrap(base);
        if (args != null && args.length > 0) return c.getString(resId, args);
        return c.getString(resId);
    }
}
