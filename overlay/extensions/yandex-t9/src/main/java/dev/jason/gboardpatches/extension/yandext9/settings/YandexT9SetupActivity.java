package dev.jason.gboardpatches.extension.yandext9.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import dev.jason.gboardpatches.extension.yandext9.assets.YandexT9AssetCatalog;
import dev.jason.gboardpatches.extension.yandext9.assets.YandexT9AssetManager;
import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexNeurocorrectEngine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9Engine;

/**
 * Pure-Java programmatic setup and dictionary manager {@link Activity} for Yandex T9.
 *
 * <p>Avoids Android XML layout resource IDs so it never collides with host Gboard's {@code R}
 * class when merged as an extension DEX.
 */
public final class YandexT9SetupActivity extends Activity {
    private static final String TAG = "YandexT9Setup";
    private static final double BYTES_PER_MB = 1024.0 * 1024.0;
    private static final long PROGRESS_THROTTLE_MS = 80L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "YandexT9-Setup");
        t.setDaemon(true);
        return t;
    });

    private YandexT9AssetManager assetManager;
    private Palette palette;

    private TextView statusEngineValue;
    private TextView statusMultiAutoccValue;
    private TextView statusNeuroValue;
    private TextView statusLangsValue;
    private Button quickStartButton;
    private LinearLayout progressContainer;
    private TextView progressLabel;
    private ProgressBar progressBar;

    private Switch enabledSwitch;
    private Switch autocorrectSwitch;
    private Switch swipeSwitch;
    private Switch multiAutoccSwitch;
    private Switch neuroSwitch;
    private Button clearPersonalDictButton;
    private Button deleteNeuroButton;

    private EditText searchInput;
    private TextView languagesHeaderCount;
    private LinearLayout languagesListContainer;

    private Button selfTestButton;
    private Button refreshDiagButton;
    private Button copyLogButton;
    private TextView diagnosticsOutput;

    private volatile boolean busy;
    private volatile boolean destroyed;
    private volatile String lastSelfTestOutput = "";
    private boolean updatingSwitches;
    private String currentFilter = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        palette = Palette.from(this);
        assetManager = YandexT9AssetManager.getInstance(this);

        if (getWindow() != null) {
            getWindow().setStatusBarColor(palette.windowBg);
            getWindow().setNavigationBarColor(palette.windowBg);
        }

        ScrollView scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(palette.windowBg);
        scrollView.setFillViewport(true);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padH = dp(16);
        int padV = dp(16);
        content.setPadding(padH, padV, padH, padV);

        scrollView.setOnApplyWindowInsetsListener((view, insets) -> {
            int topInset = readTopInset(insets);
            int bottomInset = readBottomInset(insets);
            content.setPadding(padH, padV + topInset, padH, padV + bottomInset);
            return insets;
        });

        content.addView(buildHeaderBar());
        content.addView(buildStatusCard());
        content.addView(buildSettingsCard());
        content.addView(buildLanguagesCard());
        content.addView(buildDiagnosticsCard());

        scrollView.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scrollView);

        refreshAllUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAllUi();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        mainHandler.removeCallbacksAndMessages(null);
        worker.shutdown();
        super.onDestroy();
    }

    private View buildHeaderBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barParams.bottomMargin = dp(14);
        bar.setLayoutParams(barParams);

        TextView backBtn = new TextView(this);
        backBtn.setText("\u2190");
        backBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        backBtn.setTextColor(palette.primaryText);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setBackground(rippledRounded(palette.cardBg, dp(20), palette.cardBorder, dp(1)));
        backBtn.setClickable(true);
        backBtn.setFocusable(true);
        backBtn.setContentDescription("Назад");
        backBtn.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(dp(40), dp(40));
        backParams.setMarginEnd(dp(12));
        bar.addView(backBtn, backParams);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText("Yandex T9 для Gboard");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(palette.primaryText);
        titleCol.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Локальный предиктивный ввод, свайп и словари");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        subtitle.setTextColor(palette.secondaryText);
        titleCol.addView(subtitle);

        bar.addView(titleCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return bar;
    }

    private View buildStatusCard() {
        LinearLayout card = createCard();
        card.addView(createSectionTitle("Состояние движка"));

        statusEngineValue = addStatusRow(card, "Ядро T9 (libjni_ykeyboard3.so)");
        statusMultiAutoccValue = addStatusRow(card, "Кросс-раскладка (multi_autocc)");
        statusNeuroValue = addStatusRow(card, "Нейрокорректор (neurocorrect)");
        statusLangsValue = addStatusRow(card, "Установленные языки");

        quickStartButton = createStyledButton(
                "Быстрый старт: Скачать движок + RU + EN + multi_autocc",
                palette.accentBg, palette.accentOnBg);
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnParams.topMargin = dp(12);
        quickStartButton.setOnClickListener(v -> startQuickPresetDownload());
        card.addView(quickStartButton, btnParams);

        progressContainer = new LinearLayout(this);
        progressContainer.setOrientation(LinearLayout.VERTICAL);
        progressContainer.setVisibility(View.GONE);
        LinearLayout.LayoutParams progContainerParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        progContainerParams.topMargin = dp(10);

        progressLabel = new TextView(this);
        progressLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        progressLabel.setTextColor(palette.secondaryText);
        progressContainer.addView(progressLabel);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        LinearLayout.LayoutParams pbParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbParams.topMargin = dp(4);
        progressContainer.addView(progressBar, pbParams);

        card.addView(progressContainer, progContainerParams);
        return card;
    }

    private View buildSettingsCard() {
        LinearLayout card = createCard();
        card.addView(createSectionTitle("Настройки ввода"));

        enabledSwitch = addSwitchRow(card,
                "Включить Yandex T9",
                "Заменяет подсказки и автозамену Gboard для загруженных языков",
                checked -> YandexT9Settings.setEnabled(this, checked));

        autocorrectSwitch = addSwitchRow(card,
                "Автозамена по пробелу",
                "Автоматически подставлять лучший вариант по пробелу (Backspace отменяет)",
                checked -> YandexT9Settings.setAutocorrectEnabled(this, checked));

        swipeSwitch = addSwitchRow(card,
                "Свайп-ввод",
                "Непрерывный ввод жестами с отрисовкой траектории",
                checked -> YandexT9Settings.setSwipeEnabled(this, checked));

        multiAutoccSwitch = addSwitchRow(card,
                "Автоисправление раскладки (multi_autocc)",
                "Распознаёт слова, набранные в неверной RU/EN раскладке",
                checked -> YandexT9Settings.setMultiAutoccEnabled(this, checked));

        neuroSwitch = addSwitchRow(card,
                "Нейрокорректор пунктуации (GGUF ~94 МБ)",
                "Локальная модель расстановки запятых и пробелов (предлагает чип ✨)",
                this::onNeuroSwitchToggled);

        clearPersonalDictButton = createStyledButton(
                "Очистить личный словарь (забыть выученные слова)",
                palette.secondaryBtnBg, palette.accentText);
        LinearLayout.LayoutParams clearDictParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clearDictParams.topMargin = dp(10);
        clearPersonalDictButton.setOnClickListener(v -> confirmClearPersonalDictionaries());
        card.addView(clearPersonalDictButton, clearDictParams);

        deleteNeuroButton = createStyledButton(
                "Удалить модель нейрокорректора (~94 МБ)",
                palette.dangerBg, palette.dangerText);
        LinearLayout.LayoutParams delParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        delParams.topMargin = dp(8);
        deleteNeuroButton.setOnClickListener(v -> confirmDeleteNeurocorrect());
        card.addView(deleteNeuroButton, delParams);

        return card;
    }

    private View buildLanguagesCard() {
        LinearLayout card = createCard();

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = createSectionTitle("Словари языков");
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        headerRow.addView(title, titleParams);

        languagesHeaderCount = new TextView(this);
        languagesHeaderCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        languagesHeaderCount.setTextColor(palette.secondaryText);
        headerRow.addView(languagesHeaderCount);

        card.addView(headerRow);

        searchInput = new EditText(this);
        searchInput.setHint("Поиск языка (ru, русский, english, de...)");
        searchInput.setHintTextColor(palette.secondaryText);
        searchInput.setTextColor(palette.primaryText);
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        searchInput.setSingleLine(true);
        searchInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        searchInput.setBackground(rounded(palette.inputBg, dp(10), palette.cardBorder, dp(1)));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                currentFilter = s != null ? s.toString().trim().toLowerCase(Locale.ROOT) : "";
                rebuildLanguageRows();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchParams.topMargin = dp(8);
        searchParams.bottomMargin = dp(10);
        card.addView(searchInput, searchParams);

        languagesListContainer = new LinearLayout(this);
        languagesListContainer.setOrientation(LinearLayout.VERTICAL);
        card.addView(languagesListContainer);

        return card;
    }

    private View buildDiagnosticsCard() {
        LinearLayout card = createCard();
        card.addView(createSectionTitle("Диагностика и тест движка"));

        selfTestButton = createStyledButton(
                "Проверить движок (Self-Test)",
                palette.accentBg, palette.accentOnBg);
        LinearLayout.LayoutParams selfTestParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        selfTestButton.setOnClickListener(v -> startEngineSelfTest());
        card.addView(selfTestButton, selfTestParams);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = dp(8);
        rowParams.bottomMargin = dp(10);

        refreshDiagButton = createStyledButton(
                "Обновить", palette.secondaryBtnBg, palette.accentText);
        refreshDiagButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        refreshDiagButton.setOnClickListener(v -> refreshDiagnosticsUi());
        LinearLayout.LayoutParams refreshParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        refreshParams.setMarginEnd(dp(6));
        actionRow.addView(refreshDiagButton, refreshParams);

        copyLogButton = createStyledButton(
                "Скопировать лог", palette.secondaryBtnBg, palette.accentText);
        copyLogButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        copyLogButton.setOnClickListener(v -> copyDiagnosticsToClipboard());
        LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        copyParams.setMarginStart(dp(6));
        actionRow.addView(copyLogButton, copyParams);

        card.addView(actionRow, rowParams);

        diagnosticsOutput = new TextView(this);
        diagnosticsOutput.setTypeface(Typeface.MONOSPACE);
        diagnosticsOutput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        diagnosticsOutput.setTextColor(palette.primaryText);
        diagnosticsOutput.setTextIsSelectable(true);
        diagnosticsOutput.setPadding(dp(10), dp(10), dp(10), dp(10));
        diagnosticsOutput.setBackground(rounded(palette.inputBg, dp(10), palette.cardBorder, dp(1)));
        card.addView(diagnosticsOutput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return card;
    }

    private void startEngineSelfTest() {
        if (destroyed || isFinishing() || worker.isShutdown()) {
            return;
        }
        if (busy) {
            Toast.makeText(this, "Дождитесь завершения текущей операции", Toast.LENGTH_SHORT).show();
            return;
        }
        busy = true;
        showProgress("Запуск самопроверки движка...", 0L, -1L);
        updateButtonsEnabledState();

        try {
            worker.execute(() -> {
                String report;
                try {
                    report = YandexT9Engine.getInstance(this).runSelfTest();
                } catch (Throwable t) {
                    Log.w(TAG, "runSelfTest failed", t);
                    YandexT9Diagnostics.recordError("setup.selfTest", t);
                    report = "Self-Test exception: " + t.getClass().getSimpleName()
                            + (t.getMessage() != null ? (": " + t.getMessage()) : "");
                }
                final String finalReport = report != null ? report : "";
                postUi(() -> {
                    lastSelfTestOutput = finalReport;
                    busy = false;
                    hideProgress();
                    refreshAllUi();
                    Toast.makeText(this, "Тест движка завершён", Toast.LENGTH_SHORT).show();
                });
            });
        } catch (RejectedExecutionException rejected) {
            Log.w(TAG, "Self-test execution rejected", rejected);
            YandexT9Diagnostics.recordError("setup.selfTest", rejected);
            busy = false;
            hideProgress();
            updateButtonsEnabledState();
        }
    }

    private void refreshDiagnosticsUi() {
        if (destroyed || isFinishing() || diagnosticsOutput == null) {
            return;
        }
        diagnosticsOutput.setText(buildCombinedDiagnosticsReport());
    }

    private String buildCombinedDiagnosticsReport() {
        StringBuilder sb = new StringBuilder(512);
        sb.append(YandexT9Diagnostics.formatSummary());
        String selfTest = lastSelfTestOutput;
        if (selfTest != null && !selfTest.isEmpty()) {
            if (selfTest.startsWith("===")) {
                sb.append("\n\n").append(selfTest);
            } else {
                sb.append("\n\n=== Self-Test ===\n").append(selfTest);
            }
        }
        return sb.toString();
    }

    private void copyDiagnosticsToClipboard() {
        try {
            Object service = getSystemService(Context.CLIPBOARD_SERVICE);
            if (!(service instanceof ClipboardManager)) {
                Toast.makeText(this, "Буфер обмена недоступен", Toast.LENGTH_SHORT).show();
                return;
            }
            ClipboardManager clipboard = (ClipboardManager) service;
            clipboard.setPrimaryClip(ClipData.newPlainText(
                    "Yandex T9 Diagnostics", buildCombinedDiagnosticsReport()));
            Toast.makeText(this, "Лог диагностики скопирован", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Log.w(TAG, "copyDiagnosticsToClipboard failed", t);
            YandexT9Diagnostics.recordError("setup.copyLog", t);
            Toast.makeText(this, "Не удалось скопировать лог", Toast.LENGTH_SHORT).show();
        }
    }

    private void onNeuroSwitchToggled(boolean checked) {
        if (!checked) {
            YandexT9Settings.setNeurocorrectEnabled(this, false);
            try {
                YandexNeurocorrectEngine.getInstance(this).unloadAsync();
            } catch (Throwable t) {
                Log.w(TAG, "neurocorrect unload failed", t);
                YandexT9Diagnostics.recordError("setup.neuroUnload", t);
            }
            return;
        }
        if (assetManager.isNeurocorrectReady()) {
            YandexT9Settings.setNeurocorrectEnabled(this, true);
            return;
        }
        // Revert switch until user confirms download & download completes.
        setSwitchSilently(neuroSwitch, false);
        long sizeBytes = resolveNeuroDownloadBytes();
        String sizeLabel = sizeBytes > 0 ? formatMb(sizeBytes) : "~94 МБ";
        new AlertDialog.Builder(this)
                .setTitle("Скачать нейрокорректор?")
                .setMessage("Для расстановки пунктуации нужно скачать локальную модель GGUF ("
                        + sizeLabel + ") и нативные библиотеки llama.cpp. Продолжить?")
                .setPositiveButton("Скачать", (dialog, which) -> startNeuroDownload())
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void confirmDeleteNeurocorrect() {
        if (busy) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Удалить нейрокорректор?")
                .setMessage("Локальная модель пунктуации и её библиотеки будут удалены с устройства.")
                .setPositiveButton("Удалить", (dialog, which) -> runAsyncTask(
                        "Удаление нейрокорректора...",
                        listener -> {
                            YandexT9Settings.setNeurocorrectEnabled(this, false);
                            try {
                                YandexNeurocorrectEngine.getInstance(this).unloadAsync();
                            } catch (Throwable t) {
                                Log.w(TAG, "neurocorrect unload before delete failed", t);
                                YandexT9Diagnostics.recordError("setup.neuroDeleteUnload", t);
                            }
                            assetManager.deleteNeurocorrect();
                        },
                        "Модель нейрокорректора удалена"))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void confirmClearPersonalDictionaries() {
        if (busy) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Очистить личный словарь?")
                .setMessage("Все выученные ранее слова и опечатки будут удалены. Основные словари языков останутся на месте.")
                .setPositiveButton("Очистить", (dialog, which) -> runAsyncTask(
                        "Очистка личного словаря...",
                        listener -> YandexT9Engine.getInstance(this).clearPersonalDictionaries(),
                        "Личный словарь очищен"))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void startQuickPresetDownload() {
        runAsyncTask(
                "Загрузка движка, RU, EN и multi_autocc...",
                listener -> {
                    assetManager.downloadPresetRuEn(listener);
                    YandexT9Settings.setSetupBannerDismissed(this, true);
                },
                "Yandex T9 (RU + EN) успешно установлен");
    }

    private void startNeuroDownload() {
        runAsyncTask(
                "Загрузка модели neurocorrect...",
                listener -> {
                    assetManager.downloadNeurocorrect(listener);
                    YandexT9Settings.setNeurocorrectEnabled(this, true);
                },
                "Нейрокорректор установлен и включён");
    }

    private void startLanguageDownload(String langCode) {
        String display = formatLanguageDisplayName(langCode);
        runAsyncTask(
                "Загрузка словаря " + display + "...",
                listener -> assetManager.downloadLanguage(langCode, listener),
                "Словарь " + display + " установлен");
    }

    private void startLanguageDelete(String langCode) {
        String display = formatLanguageDisplayName(langCode);
        runAsyncTask(
                "Удаление словаря " + display + "...",
                listener -> {
                    try {
                        YandexT9Engine.getInstance(this).release();
                    } catch (Throwable t) {
                        Log.w(TAG, "engine release before language delete failed", t);
                        YandexT9Diagnostics.recordError("setup.langDeleteRelease", t);
                    }
                    assetManager.deleteLanguage(langCode);
                },
                "Словарь " + display + " удалён");
    }

    private interface AssetTask {
        void run(YandexT9AssetManager.ProgressListener listener) throws Exception;
    }

    private void runAsyncTask(String initialStage, AssetTask task, String successMessage) {
        if (destroyed || isFinishing() || worker.isShutdown()) {
            return;
        }
        if (busy) {
            Toast.makeText(this, "Дождитесь завершения текущей операции", Toast.LENGTH_SHORT).show();
            return;
        }
        busy = true;
        showProgress(initialStage, 0L, -1L);
        updateButtonsEnabledState();

        try {
            worker.execute(() -> {
                Exception failure = null;
                final long[] lastPostTimeMs = new long[] { 0L };
                final String[] lastStage = new String[] { null };
                try {
                    task.run((stage, bytesRead, totalBytes) -> {
                        if (destroyed || isFinishing()) {
                            return;
                        }
                        long now = SystemClock.uptimeMillis();
                        boolean stageChanged = stage != null ? !stage.equals(lastStage[0]) : lastStage[0] != null;
                        boolean isTerminal = bytesRead <= 0L || (totalBytes > 0L && bytesRead >= totalBytes);
                        if (stageChanged || isTerminal || (now - lastPostTimeMs[0]) >= PROGRESS_THROTTLE_MS) {
                            lastPostTimeMs[0] = now;
                            lastStage[0] = stage;
                            postUi(() -> showProgress(stage, bytesRead, totalBytes));
                        }
                    });
                } catch (Exception e) {
                    failure = e;
                } catch (Throwable t) {
                    failure = new RuntimeException(t.getMessage(), t);
                }
                final Exception finalFailure = failure;
                postUi(() -> {
                    busy = false;
                    hideProgress();
                    refreshAllUi();
                    if (finalFailure != null) {
                        String err = finalFailure.getMessage();
                        Toast.makeText(this,
                                "Ошибка: " + (err != null && !err.isEmpty() ? err : finalFailure.getClass().getSimpleName()),
                                Toast.LENGTH_LONG).show();
                    } else if (successMessage != null) {
                        Toast.makeText(this, successMessage, Toast.LENGTH_SHORT).show();
                    }
                });
            });
        } catch (RejectedExecutionException rejected) {
            busy = false;
            hideProgress();
            updateButtonsEnabledState();
        }
    }

    private void refreshAllUi() {
        if (destroyed || isFinishing()) {
            return;
        }
        boolean coreReady = assetManager.isCoreEngineReady();
        boolean multiReady = assetManager.isMultiAutoccDownloaded();
        boolean neuroReady = assetManager.isNeurocorrectReady();
        Set<String> downloaded = assetManager.getDownloadedLanguages();

        setStatusBadge(statusEngineValue, coreReady);
        setStatusBadge(statusMultiAutoccValue, multiReady);
        setStatusBadge(statusNeuroValue, neuroReady);

        if (downloaded == null || downloaded.isEmpty()) {
            statusLangsValue.setText("Не загружены");
            statusLangsValue.setTextColor(palette.secondaryText);
        } else {
            statusLangsValue.setText(TextUtils.join(", ", downloaded)
                    + " (" + downloaded.size() + ")");
            statusLangsValue.setTextColor(palette.successText);
        }

        updatingSwitches = true;
        try {
            enabledSwitch.setChecked(YandexT9Settings.isEnabled(this));
            autocorrectSwitch.setChecked(YandexT9Settings.isAutocorrectEnabled(this));
            swipeSwitch.setChecked(YandexT9Settings.isSwipeEnabled(this));
            multiAutoccSwitch.setChecked(YandexT9Settings.isMultiAutoccEnabled(this));
            neuroSwitch.setChecked(neuroReady && YandexT9Settings.isNeurocorrectEnabled(this));
        } finally {
            updatingSwitches = false;
        }

        deleteNeuroButton.setVisibility(neuroReady ? View.VISIBLE : View.GONE);
        updateButtonsEnabledState();
        rebuildLanguageRows();
        refreshDiagnosticsUi();
    }

    private void rebuildLanguageRows() {
        if (destroyed || isFinishing() || languagesListContainer == null) {
            return;
        }
        languagesListContainer.removeAllViews();

        YandexT9AssetCatalog catalog = assetManager.getCatalog();
        if (catalog == null) {
            languagesHeaderCount.setText("0");
            TextView empty = new TextView(this);
            empty.setText("Каталог словарей недоступен");
            empty.setTextColor(palette.secondaryText);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            languagesListContainer.addView(empty);
            return;
        }

        List<String> allCodes = new ArrayList<>(catalog.getAllLanguageCodes());
        Set<String> downloaded = assetManager.getDownloadedLanguages();

        List<String> filtered = new ArrayList<>();
        for (String code : allCodes) {
            if (matchesLanguageFilter(code, currentFilter)) {
                filtered.add(code);
            }
        }

        Collections.sort(filtered, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                boolean aDl = downloaded != null && downloaded.contains(a);
                boolean bDl = downloaded != null && downloaded.contains(b);
                if (aDl != bDl) {
                    return aDl ? -1 : 1;
                }
                int aPrio = priorityRank(a);
                int bPrio = priorityRank(b);
                if (aPrio != bPrio) {
                    return Integer.compare(aPrio, bPrio);
                }
                return a.compareToIgnoreCase(b);
            }
        });

        languagesHeaderCount.setText(filtered.size() + " / " + allCodes.size());

        if (filtered.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("Ничего не найдено по запросу \"" + currentFilter + "\"");
            none.setTextColor(palette.secondaryText);
            none.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            none.setPadding(0, dp(8), 0, dp(8));
            languagesListContainer.addView(none);
            return;
        }

        for (int i = 0; i < filtered.size(); i++) {
            String code = filtered.get(i);
            YandexT9AssetCatalog.LanguagePack pack = catalog.getLanguagePack(code);
            boolean isInstalled = downloaded != null && downloaded.contains(code);
            languagesListContainer.addView(buildLanguageRow(code, pack, isInstalled));
            if (i + 1 < filtered.size()) {
                languagesListContainer.addView(createDivider());
            }
        }
    }

    private View buildLanguageRow(String code, YandexT9AssetCatalog.LanguagePack pack,
            boolean installed) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(formatLanguageDisplayName(code) + " (" + code + ")");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        title.setTypeface(installed ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        title.setTextColor(palette.primaryText);
        textCol.addView(title);

        long sizeBytes = pack != null ? pack.getTotalDownloadSize() : 0L;
        String meta = sizeBytes > 0 ? formatMb(sizeBytes) : "—";
        if (installed) {
            meta = meta + " · Установлен \u2713";
        }
        TextView subtitle = new TextView(this);
        subtitle.setText(meta);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        subtitle.setTextColor(installed ? palette.successText : palette.secondaryText);
        textCol.addView(subtitle);

        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button actionBtn = createStyledButton(
                installed ? "Удалить" : "Скачать",
                installed ? palette.dangerBg : palette.secondaryBtnBg,
                installed ? palette.dangerText : palette.accentText);
        actionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        actionBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        actionBtn.setMinWidth(dp(84));
        actionBtn.setMinimumWidth(dp(84));
        actionBtn.setMinHeight(dp(34));
        actionBtn.setMinimumHeight(dp(34));
        actionBtn.setEnabled(!busy);
        actionBtn.setOnClickListener(v -> {
            if (installed) {
                startLanguageDelete(code);
            } else {
                startLanguageDownload(code);
            }
        });
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnParams.setMarginStart(dp(8));
        row.addView(actionBtn, btnParams);

        return row;
    }

    private void showProgress(String stage, long bytesRead, long totalBytes) {
        if (destroyed || isFinishing()) {
            return;
        }
        progressContainer.setVisibility(View.VISIBLE);
        String label = stage != null && !stage.isEmpty() ? stage : "Загрузка...";
        if (totalBytes > 0L) {
            int progress = (int) Math.max(0L, Math.min(1000L, (bytesRead * 1000L) / totalBytes));
            progressBar.setIndeterminate(false);
            progressBar.setProgress(progress);
            progressLabel.setText(label + " (" + formatMb(bytesRead) + " / " + formatMb(totalBytes) + ")");
        } else {
            progressBar.setIndeterminate(true);
            if (bytesRead > 0L) {
                progressLabel.setText(label + " (" + formatMb(bytesRead) + ")");
            } else {
                progressLabel.setText(label);
            }
        }
    }

    private void hideProgress() {
        if (progressContainer != null) {
            progressContainer.setVisibility(View.GONE);
        }
    }

    private void updateButtonsEnabledState() {
        boolean enabled = !busy;
        if (quickStartButton != null) {
            quickStartButton.setEnabled(enabled);
            quickStartButton.setAlpha(enabled ? 1f : 0.55f);
        }
        if (clearPersonalDictButton != null) {
            clearPersonalDictButton.setEnabled(enabled);
            clearPersonalDictButton.setAlpha(enabled ? 1f : 0.55f);
        }
        if (deleteNeuroButton != null) {
            deleteNeuroButton.setEnabled(enabled);
            deleteNeuroButton.setAlpha(enabled ? 1f : 0.55f);
        }
        if (neuroSwitch != null) {
            neuroSwitch.setEnabled(enabled);
        }
        if (selfTestButton != null) {
            selfTestButton.setEnabled(enabled);
            selfTestButton.setAlpha(enabled ? 1f : 0.55f);
        }
    }

    private void setStatusBadge(TextView view, boolean ready) {
        if (ready) {
            view.setText("Установлен \u2713");
            view.setTextColor(palette.successText);
        } else {
            view.setText("Не установлен");
            view.setTextColor(palette.secondaryText);
        }
    }

    private void setSwitchSilently(Switch sw, boolean checked) {
        updatingSwitches = true;
        try {
            sw.setChecked(checked);
        } finally {
            updatingSwitches = false;
        }
    }

    private long resolveNeuroDownloadBytes() {
        try {
            YandexT9AssetCatalog catalog = assetManager.getCatalog();
            if (catalog == null) {
                return 0L;
            }
            YandexT9AssetCatalog.AssetFileEntry entry = catalog.getSharedEntry("neurocorrect");
            return entry != null ? entry.getDownloadSize() : 0L;
        } catch (Throwable t) {
            Log.w(TAG, "resolveNeuroDownloadBytes failed", t);
            YandexT9Diagnostics.recordError("setup.neuroSize", t);
            return 0L;
        }
    }

    private LinearLayout createCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(rounded(palette.cardBg, dp(16), palette.cardBorder, dp(1)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(12);
        card.setLayoutParams(params);
        return card;
    }

    private TextView createSectionTitle(String text) {
        TextView title = new TextView(this);
        title.setText(text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(palette.primaryText);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(8);
        title.setLayoutParams(params);
        return title;
    }

    private TextView addStatusRow(LinearLayout parent, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));

        TextView keyView = new TextView(this);
        keyView.setText(label);
        keyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        keyView.setTextColor(palette.primaryText);
        row.addView(keyView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView valueView = new TextView(this);
        valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        valueView.setTypeface(Typeface.DEFAULT_BOLD);
        valueView.setGravity(Gravity.END);
        row.addView(valueView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        parent.addView(row);
        return valueView;
    }

    private interface BooleanConsumer {
        void accept(boolean value);
    }

    private Switch addSwitchRow(LinearLayout parent, String title, String summary,
            BooleanConsumer onToggle) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        titleView.setTextColor(palette.primaryText);
        textCol.addView(titleView);

        TextView summaryView = new TextView(this);
        summaryView.setText(summary);
        summaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        summaryView.setTextColor(palette.secondaryText);
        textCol.addView(summaryView);

        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (updatingSwitches) {
                return;
            }
            onToggle.accept(isChecked);
        });
        LinearLayout.LayoutParams swParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swParams.setMarginStart(dp(10));
        row.addView(sw, swParams);

        parent.addView(row);
        return sw;
    }

    private Button createStyledButton(String label, int bgColor, int textColor) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setTextColor(textColor);
        btn.setPadding(dp(14), dp(10), dp(14), dp(10));
        btn.setBackground(rippledRounded(bgColor, dp(12), Color.TRANSPARENT, 0));
        return btn;
    }

    private View createDivider() {
        View divider = new View(this);
        divider.setBackgroundColor(palette.cardBorder);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return divider;
    }

    private void postUi(Runnable action) {
        if (destroyed || isFinishing()) {
            return;
        }
        mainHandler.post(() -> {
            if (!destroyed && !isFinishing()) {
                action.run();
            }
        });
    }

    private static int priorityRank(String code) {
        if ("ru".equalsIgnoreCase(code)) {
            return 0;
        }
        if ("en".equalsIgnoreCase(code)) {
            return 1;
        }
        if ("uk".equalsIgnoreCase(code)) {
            return 2;
        }
        return 10;
    }

    private static boolean matchesLanguageFilter(String code, String filter) {
        if (filter == null || filter.isEmpty()) {
            return true;
        }
        if (code.toLowerCase(Locale.ROOT).contains(filter)) {
            return true;
        }
        Locale locale = Locale.forLanguageTag(code.replace('_', '-'));
        String localName = locale.getDisplayName(Locale.getDefault()).toLowerCase(Locale.ROOT);
        if (localName.contains(filter)) {
            return true;
        }
        String enName = locale.getDisplayName(Locale.ENGLISH).toLowerCase(Locale.ROOT);
        return enName.contains(filter);
    }

    private static String formatLanguageDisplayName(String code) {
        if (code == null || code.isEmpty()) {
            return "";
        }
        Locale locale = Locale.forLanguageTag(code.replace('_', '-'));
        String name = locale.getDisplayName(Locale.getDefault());
        if (name == null || name.isEmpty()) {
            return code.toUpperCase(Locale.ROOT);
        }
        int firstCp = name.codePointAt(0);
        return new String(Character.toChars(Character.toTitleCase(firstCp)))
                + name.substring(Character.charCount(firstCp));
    }

    private static String formatMb(long bytes) {
        double mb = Math.max(0L, bytes) / BYTES_PER_MB;
        if (mb < 0.1 && bytes > 0L) {
            return String.format(Locale.US, "%.0f КБ", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.1f МБ", mb);
    }

    @SuppressWarnings("deprecation")
    private static int readTopInset(WindowInsets insets) {
        if (insets == null) {
            return 0;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            return bars.top;
        }
        return insets.getSystemWindowInsetTop();
    }

    @SuppressWarnings("deprecation")
    private static int readBottomInset(WindowInsets insets) {
        if (insets == null) {
            return 0;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            return bars.bottom;
        }
        return insets.getSystemWindowInsetBottom();
    }

    private Drawable rippledRounded(int fillColor, int radiusPx,
            int strokeColor, int strokeWidthPx) {
        GradientDrawable content = rounded(fillColor, radiusPx, strokeColor, strokeWidthPx);
        GradientDrawable mask = rounded(Color.WHITE, radiusPx, Color.TRANSPARENT, 0);
        return new RippleDrawable(ColorStateList.valueOf(palette.rippleColor), content, mask);
    }

    private GradientDrawable rounded(int fillColor, int radiusPx,
            int strokeColor, int strokeWidthPx) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fillColor);
        drawable.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0 && strokeColor != Color.TRANSPARENT) {
            drawable.setStroke(strokeWidthPx, strokeColor);
        }
        return drawable;
    }

    private int dp(int value) {
        float density = getResources().getDisplayMetrics().density;
        return Math.max(1, Math.round(value * density));
    }

    private static final class Palette {
        final int windowBg;
        final int cardBg;
        final int cardBorder;
        final int inputBg;
        final int primaryText;
        final int secondaryText;
        final int accentBg;
        final int accentOnBg;
        final int accentText;
        final int secondaryBtnBg;
        final int successText;
        final int dangerBg;
        final int dangerText;
        final int rippleColor;

        private Palette(int windowBg, int cardBg, int cardBorder, int inputBg,
                int primaryText, int secondaryText, int accentBg, int accentOnBg,
                int accentText, int secondaryBtnBg, int successText,
                int dangerBg, int dangerText, int rippleColor) {
            this.windowBg = windowBg;
            this.cardBg = cardBg;
            this.cardBorder = cardBorder;
            this.inputBg = inputBg;
            this.primaryText = primaryText;
            this.secondaryText = secondaryText;
            this.accentBg = accentBg;
            this.accentOnBg = accentOnBg;
            this.accentText = accentText;
            this.secondaryBtnBg = secondaryBtnBg;
            this.successText = successText;
            this.dangerBg = dangerBg;
            this.dangerText = dangerText;
            this.rippleColor = rippleColor;
        }

        static Palette from(Context context) {
            boolean dark = context != null && (context.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Palette monet = fromMaterialYouApi31(context, dark);
                if (monet != null) {
                    return monet;
                }
            }
            if (dark) {
                return new Palette(
                        0xFF121316,
                        0xFF1E2025,
                        0xFF33363D,
                        0xFF282B31,
                        0xFFE8EAED,
                        0xFF9AA0A6,
                        0xFF8AB4F8,
                        0xFF132238,
                        0xFF8AB4F8,
                        0xFF2A3648,
                        0xFF81C995,
                        0xFF3E2225,
                        0xFFF28B82,
                        0x26FFFFFF);
            }
            return new Palette(
                    0xFFF5F6F8,
                    0xFFFFFFFF,
                    0xFFDADCE0,
                    0xFFF1F3F4,
                    0xFF202124,
                    0xFF5F6368,
                    0xFF1A73E8,
                    0xFFFFFFFF,
                    0xFF1A73E8,
                    0xFFE8F0FE,
                    0xFF137333,
                    0xFFFCE8E6,
                    0xFFC5221F,
                    0x1A000000);
        }

        private static Palette fromMaterialYouApi31(Context context, boolean dark) {
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    if (dark) {
                        return new Palette(
                                context.getColor(android.R.color.system_neutral1_900),
                                context.getColor(android.R.color.system_neutral1_800),
                                context.getColor(android.R.color.system_neutral2_700),
                                context.getColor(android.R.color.system_neutral2_800),
                                context.getColor(android.R.color.system_neutral1_50),
                                context.getColor(android.R.color.system_neutral2_300),
                                context.getColor(android.R.color.system_accent1_200),
                                context.getColor(android.R.color.system_accent1_900),
                                context.getColor(android.R.color.system_accent1_200),
                                context.getColor(android.R.color.system_accent1_800),
                                0xFF81C995,
                                0xFF3E2225,
                                0xFFF28B82,
                                0x26FFFFFF);
                    }
                    return new Palette(
                            context.getColor(android.R.color.system_neutral1_50),
                            context.getColor(android.R.color.system_neutral1_0),
                            context.getColor(android.R.color.system_neutral2_200),
                            context.getColor(android.R.color.system_neutral1_100),
                            context.getColor(android.R.color.system_neutral1_900),
                            context.getColor(android.R.color.system_neutral2_700),
                            context.getColor(android.R.color.system_accent1_600),
                            0xFFFFFFFF,
                            context.getColor(android.R.color.system_accent1_700),
                            context.getColor(android.R.color.system_accent1_100),
                            0xFF137333,
                            0xFFFCE8E6,
                            0xFFC5221F,
                            0x1A000000);
                } catch (Throwable ignored) {
                    return null;
                }
            }
            return null;
        }
    }
}
