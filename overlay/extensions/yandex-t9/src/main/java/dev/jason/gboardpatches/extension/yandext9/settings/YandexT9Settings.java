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

    private static final Object CACHE_LOCK = new Object();

    private static volatile SharedPreferences cachedPrefs;
    private static volatile boolean cacheLoaded;
    private static volatile boolean enabled = DEFAULT_ENABLED;
    private static volatile boolean autocorrectEnabled = DEFAULT_AUTOCORRECT_ENABLED;
    private static volatile boolean swipeEnabled = DEFAULT_SWIPE_ENABLED;
    private static volatile boolean multiAutoccEnabled = DEFAULT_MULTI_AUTOCC_ENABLED;
    private static volatile boolean neurocorrectEnabled = DEFAULT_NEUROCORRECT_ENABLED;
    private static volatile boolean setupBannerDismissed = DEFAULT_SETUP_BANNER_DISMISSED;

    private YandexT9Settings() {
    }

    /**
     * Reloads all boolean preferences from {@link SharedPreferences} into in-memory volatile fields
     * so hot {@code MotionEvent} paths never touch disk or IPC.
     */
    public static void refreshCache(Context context) {
        synchronized (CACHE_LOCK) {
            try {
                SharedPreferences prefs = getOrResolvePreferencesLocked(context);
                if (prefs == null) {
                    return;
                }
                enabled = prefs.getBoolean(KEY_ENABLED, DEFAULT_ENABLED);
                autocorrectEnabled = prefs.getBoolean(
                        KEY_AUTOCORRECT_ENABLED, DEFAULT_AUTOCORRECT_ENABLED);
                swipeEnabled = prefs.getBoolean(KEY_SWIPE_ENABLED, DEFAULT_SWIPE_ENABLED);
                multiAutoccEnabled = prefs.getBoolean(
                        KEY_MULTI_AUTOCC_ENABLED, DEFAULT_MULTI_AUTOCC_ENABLED);
                neurocorrectEnabled = prefs.getBoolean(
                        KEY_NEUROCORRECT_ENABLED, DEFAULT_NEUROCORRECT_ENABLED);
                setupBannerDismissed = prefs.getBoolean(
                        KEY_SETUP_BANNER_DISMISSED, DEFAULT_SETUP_BANNER_DISMISSED);
                cacheLoaded = true;
            } catch (Throwable t) {
                logAndRecordError("settings.refreshCache", t);
            }
        }
    }

    static void resetCacheForTests() {
        synchronized (CACHE_LOCK) {
            cachedPrefs = null;
            cacheLoaded = false;
            enabled = DEFAULT_ENABLED;
            autocorrectEnabled = DEFAULT_AUTOCORRECT_ENABLED;
            swipeEnabled = DEFAULT_SWIPE_ENABLED;
            multiAutoccEnabled = DEFAULT_MULTI_AUTOCC_ENABLED;
            neurocorrectEnabled = DEFAULT_NEUROCORRECT_ENABLED;
            setupBannerDismissed = DEFAULT_SETUP_BANNER_DISMISSED;
        }
    }

    public static boolean isEnabled(Context context) {
        ensureCacheLoaded(context);
        return enabled;
    }

    public static void setEnabled(Context context, boolean value) {
        enabled = value;
        writeBoolean(context, KEY_ENABLED, value);
    }

    public static boolean isAutocorrectEnabled(Context context) {
        ensureCacheLoaded(context);
        return autocorrectEnabled;
    }

    public static void setAutocorrectEnabled(Context context, boolean value) {
        autocorrectEnabled = value;
        writeBoolean(context, KEY_AUTOCORRECT_ENABLED, value);
    }

    public static boolean isSwipeEnabled(Context context) {
        ensureCacheLoaded(context);
        return swipeEnabled;
    }

    public static void setSwipeEnabled(Context context, boolean value) {
        swipeEnabled = value;
        writeBoolean(context, KEY_SWIPE_ENABLED, value);
    }

    public static boolean isMultiAutoccEnabled(Context context) {
        ensureCacheLoaded(context);
        return multiAutoccEnabled;
    }

    public static void setMultiAutoccEnabled(Context context, boolean value) {
        multiAutoccEnabled = value;
        writeBoolean(context, KEY_MULTI_AUTOCC_ENABLED, value);
    }

    public static boolean isNeurocorrectEnabled(Context context) {
        ensureCacheLoaded(context);
        return neurocorrectEnabled;
    }

    public static void setNeurocorrectEnabled(Context context, boolean value) {
        neurocorrectEnabled = value;
        writeBoolean(context, KEY_NEUROCORRECT_ENABLED, value);
    }

    public static boolean isSetupBannerDismissed(Context context) {
        ensureCacheLoaded(context);
        return setupBannerDismissed;
    }

    public static void setSetupBannerDismissed(Context context, boolean dismissed) {
        setupBannerDismissed = dismissed;
        writeBoolean(context, KEY_SETUP_BANNER_DISMISSED, dismissed);
    }

    private static void ensureCacheLoaded(Context context) {
        if (cacheLoaded) {
            return;
        }
        if (context == null && cachedPrefs == null) {
            return;
        }
        refreshCache(context);
    }

    private static void writeBoolean(Context context, String key, boolean value) {
        try {
            SharedPreferences prefs = cachedPrefs;
            if (prefs == null && context != null) {
                synchronized (CACHE_LOCK) {
                    prefs = getOrResolvePreferencesLocked(context);
                }
            }
            if (prefs != null) {
                prefs.edit().putBoolean(key, value).apply();
            }
        } catch (Throwable t) {
            logAndRecordError("settings.write:" + key, t);
        }
    }

    private static SharedPreferences getOrResolvePreferencesLocked(Context context) {
        SharedPreferences prefs = cachedPrefs;
        if (prefs != null) {
            return prefs;
        }
        prefs = preferencesOrNull(context);
        if (prefs != null) {
            cachedPrefs = prefs;
        }
        return prefs;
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
