package dev.jason.gboardpatches.extension.yandext9.settings;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;

/**
 * Device-protected-storage-aware preferences for Yandex T9 prediction.
 *
 * <p>All reads and writes fail closed and never throw into the host Gboard process.
 */
public final class YandexT9Settings {
    private static final String TAG = "YandexT9Settings";
    public static final String PREF_FILE = "yandex_t9_prefs";

    private static final String KEY_ENABLED = "pref_yandex_t9_enabled";
    private static final String KEY_AUTOCORRECT_ENABLED = "pref_yandex_t9_autocorrect_enabled";
    private static final String KEY_SWIPE_ENABLED = "pref_yandex_t9_swipe_enabled";
    private static final String KEY_MULTI_AUTOCC_ENABLED = "pref_yandex_t9_multi_autocc_enabled";
    private static final String KEY_NEUROCORRECT_ENABLED = "pref_yandex_t9_neurocorrect_enabled";
    private static final String KEY_SETUP_BANNER_DISMISSED = "pref_yandex_t9_setup_banner_dismissed";

    private static final boolean DEFAULT_ENABLED = true;
    private static final boolean DEFAULT_AUTOCORRECT_ENABLED = true;
    private static final boolean DEFAULT_SWIPE_ENABLED = true;
    private static final boolean DEFAULT_MULTI_AUTOCC_ENABLED = true;
    private static final boolean DEFAULT_NEUROCORRECT_ENABLED = false;
    private static final boolean DEFAULT_SETUP_BANNER_DISMISSED = false;

    private YandexT9Settings() {
    }

    public static boolean isEnabled(Context context) {
        return readBoolean(context, KEY_ENABLED, DEFAULT_ENABLED);
    }

    public static void setEnabled(Context context, boolean enabled) {
        writeBoolean(context, KEY_ENABLED, enabled);
    }

    public static boolean isAutocorrectEnabled(Context context) {
        return readBoolean(context, KEY_AUTOCORRECT_ENABLED, DEFAULT_AUTOCORRECT_ENABLED);
    }

    public static void setAutocorrectEnabled(Context context, boolean enabled) {
        writeBoolean(context, KEY_AUTOCORRECT_ENABLED, enabled);
    }

    public static boolean isSwipeEnabled(Context context) {
        return readBoolean(context, KEY_SWIPE_ENABLED, DEFAULT_SWIPE_ENABLED);
    }

    public static void setSwipeEnabled(Context context, boolean enabled) {
        writeBoolean(context, KEY_SWIPE_ENABLED, enabled);
    }

    public static boolean isMultiAutoccEnabled(Context context) {
        return readBoolean(context, KEY_MULTI_AUTOCC_ENABLED, DEFAULT_MULTI_AUTOCC_ENABLED);
    }

    public static void setMultiAutoccEnabled(Context context, boolean enabled) {
        writeBoolean(context, KEY_MULTI_AUTOCC_ENABLED, enabled);
    }

    public static boolean isNeurocorrectEnabled(Context context) {
        return readBoolean(context, KEY_NEUROCORRECT_ENABLED, DEFAULT_NEUROCORRECT_ENABLED);
    }

    public static void setNeurocorrectEnabled(Context context, boolean enabled) {
        writeBoolean(context, KEY_NEUROCORRECT_ENABLED, enabled);
    }

    public static boolean isSetupBannerDismissed(Context context) {
        return readBoolean(context, KEY_SETUP_BANNER_DISMISSED, DEFAULT_SETUP_BANNER_DISMISSED);
    }

    public static void setSetupBannerDismissed(Context context, boolean dismissed) {
        writeBoolean(context, KEY_SETUP_BANNER_DISMISSED, dismissed);
    }

    private static boolean readBoolean(Context context, String key, boolean defaultValue) {
        try {
            SharedPreferences prefs = preferencesOrNull(context);
            if (prefs == null) {
                return defaultValue;
            }
            return prefs.getBoolean(key, defaultValue);
        } catch (Throwable t) {
            logAndRecordError("settings.read:" + key, t);
            return defaultValue;
        }
    }

    private static void writeBoolean(Context context, String key, boolean value) {
        try {
            SharedPreferences prefs = preferencesOrNull(context);
            if (prefs != null) {
                prefs.edit().putBoolean(key, value).apply();
            }
        } catch (Throwable t) {
            logAndRecordError("settings.write:" + key, t);
        }
    }

    private static SharedPreferences preferencesOrNull(Context context) {
        if (context == null) {
            return null;
        }
        try {
            Context appContext = context.getApplicationContext();
            Context base = appContext != null ? appContext : context;
            Context storageContext = base.isDeviceProtectedStorage()
                    ? base
                    : base.createDeviceProtectedStorageContext();
            if (storageContext == null) {
                storageContext = base;
            }
            return storageContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
        } catch (Throwable deError) {
            safeLogWarn("DE SharedPreferences unavailable, falling back to CE", deError);
            try {
                Context appContext = context.getApplicationContext();
                Context fallback = appContext != null ? appContext : context;
                return fallback.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
            } catch (Throwable ceError) {
                logAndRecordError("settings.prefs", ceError);
                return null;
            }
        }
    }

    private static void logAndRecordError(String stage, Throwable error) {
        safeLogWarn(stage + " failed", error);
        YandexT9Diagnostics.recordError(stage, error);
    }

    private static void safeLogWarn(String message, Throwable error) {
        try {
            Log.w(TAG, message, error);
        } catch (Throwable ignored) {
            // Pure-JVM test environments stub android.util.Log.
        }
    }
}
