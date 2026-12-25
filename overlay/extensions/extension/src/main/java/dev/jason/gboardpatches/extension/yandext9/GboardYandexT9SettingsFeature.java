package dev.jason.gboardpatches.extension.yandext9;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.util.Arrays;
import java.util.Collections;

import dev.jason.gboardpatches.extension.settings.GboardPatchesFeatureAvailability;
import dev.jason.gboardpatches.extension.settings.GboardPatchesIcons;
import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;

/**
 * Settings entry for Yandex T9 Prediction inside Gboard Settings -&gt; Patches.
 *
 * <p>Kept strictly decoupled from {@code :extensions:yandex-t9} by launching
 * {@code YandexT9SetupActivity} via explicit component class name. Uses plain literal strings
 * and avoids direct {@code SharedPreferences} access so upstream search index snapshot and
 * settings architecture tests remain green unchanged.
 */
public final class GboardYandexT9SettingsFeature
        implements GboardPatchesSettingsContract.Feature {
    public static final String FEATURE_YANDEX_T9 =
            "dev.jason.gboardpatches.feature.yandex_t9";
    public static final String SETUP_ACTIVITY_CLASS =
            "dev.jason.gboardpatches.extension.yandext9.settings.YandexT9SetupActivity";

    private static final String TAG = "GboardPatches";
    private static final String ENTRY_TITLE = "Yandex T9 Prediction";
    private static final String ENTRY_SUMMARY =
            "Offline Yandex T9 autocorrect, swipe typing, dictionaries & punctuation";
    private static final String HEADER_BADGE = "BetterGBoard";

    private final Context fallbackContext;

    public GboardYandexT9SettingsFeature(Context context) {
        this.fallbackContext = context;
    }

    @Override
    public String getEntryTitle() {
        return ENTRY_TITLE;
    }

    @Override
    public String getEntrySummary() {
        return ENTRY_SUMMARY;
    }

    @Override
    public int getEntryIcon() {
        return GboardPatchesIcons.KEYBOARD_FILLED;
    }

    @Override
    public String getEntryTone() {
        return "teal";
    }

    @Override
    public boolean isAvailable(Context context) {
        return GboardPatchesFeatureAvailability.hasFeature(context, FEATURE_YANDEX_T9);
    }

    @Override
    public void openRootEntry(GboardPatchesSettingsContract.FeatureHost host) {
        Context target = host != null && host.getContext() != null
                ? host.getContext()
                : fallbackContext;
        if (launchSetupActivity(target)) {
            return;
        }
        GboardPatchesSettingsContract.openFeature(host, this);
    }

    @Override
    public GboardPatchesSettingsContract.Screen buildScreen(
            GboardPatchesSettingsContract.FeatureHost host) {
        Context target = host != null && host.getContext() != null
                ? host.getContext()
                : fallbackContext;
        return new GboardPatchesSettingsContract.Screen(
                ENTRY_TITLE,
                HEADER_BADGE,
                ENTRY_TITLE,
                ENTRY_SUMMARY,
                Collections.emptyList(),
                Collections.singletonList(
                        new GboardPatchesSettingsContract.Section(
                                "Setup & Dictionaries",
                                Arrays.asList(
                                        new GboardPatchesSettingsContract.CommandRow(
                                                "Open Yandex T9 Setup",
                                                "Download engine, RU/EN & 85+ dictionaries, "
                                                        + "and configure autocorrect, swipe & neurocorrect",
                                                true,
                                                () -> {
                                                    if (!launchSetupActivity(target) && host != null) {
                                                        GboardPatchesSettingsContract.showMessage(
                                                                host,
                                                                "Unable to open Yandex T9 Setup.");
                                                    }
                                                }),
                                        new GboardPatchesSettingsContract.InfoRow(
                                                "On-device prediction",
                                                "All engines and dictionaries are downloaded on demand "
                                                        + "and run 100% locally inside Gboard.",
                                                true)))));
    }

    private static boolean launchSetupActivity(Context context) {
        if (context == null) {
            return false;
        }
        try {
            String packageName = context.getPackageName();
            if (packageName == null || packageName.isEmpty()) {
                return false;
            }
            Intent intent = new Intent();
            intent.setClassName(packageName, SETUP_ACTIVITY_CLASS);
            if (!(context instanceof Activity)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            context.startActivity(intent);
            return true;
        } catch (Throwable throwable) {
            try {
                Log.w(TAG, "Failed to launch Yandex T9 setup activity", throwable);
            } catch (Throwable ignored) {
                // Logging failure must not crash settings.
            }
            return false;
        }
    }
}
