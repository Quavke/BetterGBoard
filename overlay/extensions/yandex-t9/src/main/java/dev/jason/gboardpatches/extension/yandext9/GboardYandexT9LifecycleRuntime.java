package dev.jason.gboardpatches.extension.yandext9;

import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexNeurocorrectEngine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9Engine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;
import dev.jason.gboardpatches.extension.yandext9.input.YandexT9InputController;
import dev.jason.gboardpatches.extension.yandext9.settings.YandexT9Settings;
import dev.jason.gboardpatches.extension.yandext9.settings.YandexT9SetupActivity;
import dev.jason.gboardpatches.extension.yandext9.ui.GboardNativeCandidateBridge;
import dev.jason.gboardpatches.extension.yandext9.ui.YandexT9CandidateBarView;

/**
 * Patched-APK static ABI bridge connecting Gboard's {@link InputMethodService} lifecycle,
 * {@code SoftKeyboardView.dispatchTouchEvent}, and {@code KeyboardViewHolder.dispatchTouchEvent}
 * hooks to {@link YandexT9InputController} and {@link GboardNativeCandidateBridge}.
 *
 * <p>Every entry point is wrapped in {@code try/catch (Throwable)} and fails closed so no error
 * can ever propagate into Gboard.
 */
public final class GboardYandexT9LifecycleRuntime {
    private static final String TAG = "YandexT9Lifecycle";
    private static final int MIN_KEYBOARD_BODY_HEIGHT_DP = 88;
    private static final long POST_START_THEME_RESYNC_DELAY_MS = 120L;
    private static final Object LOCK = new Object();

    private static final AtomicLong uiRenderGeneration = new AtomicLong(0L);
    private static final AtomicLong sessionLifecycleGeneration = new AtomicLong(0L);
    private static final ThreadLocal<MotionEvent> LIVE_MOTION_EVENT = new ThreadLocal<>();

    private static volatile Handler mainHandler;
    private static Runnable pendingThemeResyncRunnable;

    private static WeakReference<InputMethodService> activeService = new WeakReference<>(null);
    private static WeakReference<View> activeInputView = new WeakReference<>(null);
    private static WeakReference<View> activeSoftKeyboardView = new WeakReference<>(null);
    private static WeakReference<EditorInfo> activeEditorInfo = new WeakReference<>(null);
    private static WeakReference<YandexT9CandidateBarView.Handle> activeBarHandle =
            new WeakReference<>(null);
    private static volatile WeakReference<View> cachedBodySoftKeyboardRef =
            new WeakReference<>(null);
    private static volatile WeakReference<View> cachedHeaderSoftKeyboardRef =
            new WeakReference<>(null);
    private static YandexT9InputController controller;

    private static final GboardNativeCandidateBridge.CardTapCallback HEADER_TAP_CALLBACK =
            new GboardNativeCandidateBridge.CardTapCallback() {
                @Override
                public void onCandidateClicked(int index, String text) {
                    YandexT9InputController ctrl;
                    synchronized (LOCK) {
                        ctrl = controller;
                    }
                    if (ctrl != null) {
                        ctrl.onCandidateClicked(index, text, currentEditorPort());
                    }
                }

                @Override
                public void onHeaderToolButtonTapped() {
                    YandexT9InputController ctrl;
                    synchronized (LOCK) {
                        ctrl = controller;
                    }
                    if (ctrl != null) {
                        ctrl.onHeaderToolButtonTapped();
                    }
                }
            };

    private GboardYandexT9LifecycleRuntime() {
    }

    public static void onInputViewStarted(Object service, EditorInfo editorInfo,
            boolean restarting) {
        onInputViewStarted(service, null, editorInfo, restarting);
    }

    public static void onInputViewStarted(InputMethodService service, View inputView,
            EditorInfo editorInfo, boolean restarting) {
        onInputViewStarted((Object) service, inputView, editorInfo, restarting);
    }

    public static void onInputViewStarted(Object service, View inputView,
            EditorInfo editorInfo, boolean restarting) {
        try {
            if (!(service instanceof InputMethodService)) {
                return;
            }
            InputMethodService ims = (InputMethodService) service;
            YandexT9Settings.refreshCache(ims);

            YandexT9InputController.EditorFieldInfo fieldInfo =
                    YandexT9InputController.EditorFieldInfo.from(editorInfo);
            boolean eligible = fieldInfo != null && fieldInfo.isEligibleForT9();
            boolean inputViewAttached = inputView != null && inputView.isAttachedToWindow();
            YandexT9Diagnostics.recordStartInputView(
                    fieldInfo != null ? fieldInfo.packageName : "",
                    fieldInfo != null ? fieldInfo.inputType : 0,
                    eligible,
                    inputViewAttached);

            long clearGen = uiRenderGeneration.incrementAndGet();
            long lifecycleGen = sessionLifecycleGeneration.incrementAndGet();
            YandexT9CandidateBarView.invalidateThemeCache();
            cachedBodySoftKeyboardRef = new WeakReference<>(null);
            cachedHeaderSoftKeyboardRef = new WeakReference<>(null);

            YandexT9InputController activeController;
            View previousInputView = null;
            View currentInputView;
            synchronized (LOCK) {
                activeService = new WeakReference<>(ims);
                activeEditorInfo = new WeakReference<>(editorInfo);
                if (inputView != null) {
                    View oldInput = activeInputView.get();
                    if (oldInput != null && oldInput != inputView) {
                        previousInputView = oldInput;
                    }
                    activeInputView = new WeakReference<>(inputView);
                }
                currentInputView = activeInputView.get();
                if (!restarting) {
                    activeSoftKeyboardView.clear();
                }
                activeController = getOrCreateControllerLocked(ims);
            }
            final FrameLayout staleHost = previousInputView instanceof FrameLayout
                    ? (FrameLayout) previousInputView : null;
            final View hostToHide = currentInputView;
            postToMain(() -> {
                if (staleHost != null) {
                    YandexT9CandidateBarView.removeFrom(staleHost);
                }
                if (uiRenderGeneration.get() == clearGen) {
                    hideBarInPlaceNow(hostToHide);
                }
            });
            if (activeController != null) {
                activeController.invalidateCachedLayout();
                activeController.onInputViewStarted(fieldInfo, restarting);
            }
            schedulePostStartThemeResync(lifecycleGen);
        } catch (Throwable t) {
            logAndRecordError("onInputViewStarted", t);
        }
    }

    public static void onSelectionUpdated(Object service, View inputView,
            int selectionStart, int selectionEnd) {
        try {
            YandexT9Diagnostics.recordSelectionUpdated();
            if (!(service instanceof InputMethodService)) {
                return;
            }
            InputMethodService ims = (InputMethodService) service;
            YandexT9InputController activeController;
            synchronized (LOCK) {
                activeService = new WeakReference<>(ims);
                if (inputView != null) {
                    activeInputView = new WeakReference<>(inputView);
                }
                activeController = controller;
            }
            if (activeController == null) {
                return;
            }
            InputConnection ic = ims.getCurrentInputConnection();
            activeController.onSelectionUpdated(
                    selectionStart, selectionEnd,
                    YandexT9InputController.wrapInputConnection(ic));
        } catch (Throwable t) {
            logAndRecordError("onSelectionUpdated", t);
        }
    }

    public static void onFinishInputView() {
        try {
            YandexT9Diagnostics.recordFinishInputView();
            uiRenderGeneration.incrementAndGet();
            sessionLifecycleGeneration.incrementAndGet();
            cancelPendingThemeResync();

            YandexT9InputController activeController;
            View prevInput;
            View prevSoft;
            synchronized (LOCK) {
                activeController = controller;
                prevInput = activeInputView.get();
                prevSoft = activeSoftKeyboardView.get();
                activeEditorInfo.clear();
            }
            if (activeController != null) {
                activeController.onSessionEnded();
            }
            long cleanupGen = uiRenderGeneration.incrementAndGet();
            cleanupOverlaysOnMain(prevInput, prevSoft, cleanupGen);
        } catch (Throwable t) {
            logAndRecordError("onFinishInputView", t);
        }
    }

    public static void onInputWindowHidden() {
        try {
            YandexT9Diagnostics.recordWindowHidden();
            uiRenderGeneration.incrementAndGet();
            sessionLifecycleGeneration.incrementAndGet();
            cancelPendingThemeResync();
            cachedBodySoftKeyboardRef = new WeakReference<>(null);
            cachedHeaderSoftKeyboardRef = new WeakReference<>(null);

            YandexT9InputController activeController;
            View prevInput;
            View prevSoft;
            synchronized (LOCK) {
                activeController = controller;
                prevInput = activeInputView.get();
                prevSoft = activeSoftKeyboardView.get();
                activeEditorInfo.clear();
                activeInputView.clear();
                activeSoftKeyboardView.clear();
            }
            if (activeController != null) {
                activeController.onSessionEnded();
            }
            long cleanupGen = uiRenderGeneration.incrementAndGet();
            cleanupOverlaysOnMain(prevInput, prevSoft, cleanupGen);
        } catch (Throwable t) {
            logAndRecordError("onInputWindowHidden", t);
        }
    }

    /**
     * Static ABI entry invoked from {@code KeyboardViewHolder.dispatchTouchEvent(MotionEvent)}.
     * Handles taps on injected native candidate cards inside {@code keyboard_header_view_holder}
     * and classifies header tool button ({@code [⊞]}/{@code [🎙]}) taps accurately without wiping
     * composing state when tapping a candidate card.
     */
    public static boolean interceptHeaderTouch(View headerHolder, MotionEvent event) {
        try {
            if (headerHolder == null || event == null) {
                return false;
            }
            boolean consumed = GboardNativeCandidateBridge.handleHeaderTouch(
                    headerHolder, event, HEADER_TAP_CALLBACK);
            if (consumed) {
                YandexT9Diagnostics.recordTouchConsumed();
            }
            return consumed;
        } catch (Throwable t) {
            logAndRecordError("interceptHeaderTouch", t);
            return false;
        }
    }

    public static boolean interceptSoftKeyboardTouch(View softKeyboardView, MotionEvent event) {
        try {
            if (softKeyboardView == null || event == null) {
                return false;
            }
            YandexT9InputController currentController;
            synchronized (LOCK) {
                currentController = controller;
            }
            if (currentController != null && currentController.isDispatchingSyntheticCancel()) {
                return false;
            }

            boolean isHeader = isHeaderSoftKeyboardView(softKeyboardView);
            YandexT9Diagnostics.recordTouchSeen(isHeader);
            if (isHeader) {
                // Header touches (candidate cards vs [⊞]/[🎙] tool buttons) are classified
                // accurately by interceptHeaderTouch; never wipe composing state here.
                return false;
            }

            InputMethodService ims;
            YandexT9InputController activeController;
            synchronized (LOCK) {
                activeSoftKeyboardView = new WeakReference<>(softKeyboardView);
                ims = activeService.get();
                if (activeInputView.get() == null) {
                    View fallback = findEnclosingInputFrame(softKeyboardView);
                    if (fallback != null) {
                        activeInputView = new WeakReference<>(fallback);
                    }
                }
                activeController = controller;
            }
            if (ims == null || activeController == null) {
                return false;
            }
            if (activeController.isDispatchingSyntheticCancel()) {
                return false;
            }
            InputConnection ic = ims.getCurrentInputConnection();
            if (ic == null) {
                return false;
            }

            MotionEvent previousLiveEvent = LIVE_MOTION_EVENT.get();
            LIVE_MOTION_EVENT.set(event);
            try {
                return activeController.dispatchAndroidMotionEvent(softKeyboardView, event, ic, ims);
            } finally {
                if (previousLiveEvent != null) {
                    LIVE_MOTION_EVENT.set(previousLiveEvent);
                } else {
                    LIVE_MOTION_EVENT.remove();
                }
            }
        } catch (Throwable t) {
            logAndRecordError("interceptSoftKeyboardTouch", t);
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_EXCEPTION,
                    t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }

    private static boolean isHeaderSoftKeyboardView(View softKeyboardView) {
        if (softKeyboardView == null) {
            return true;
        }
        if (softKeyboardView == cachedBodySoftKeyboardRef.get()) {
            return false;
        }
        if (softKeyboardView == cachedHeaderSoftKeyboardRef.get()) {
            return true;
        }
        boolean isHeader = classifyHeaderSoftKeyboardView(softKeyboardView);
        if (isHeader) {
            cachedHeaderSoftKeyboardRef = new WeakReference<>(softKeyboardView);
        } else {
            cachedBodySoftKeyboardRef = new WeakReference<>(softKeyboardView);
        }
        return isHeader;
    }

    private static boolean classifyHeaderSoftKeyboardView(View softKeyboardView) {
        // Prefer explicit resource-name classification before height heuristics so compact,
        // landscape, or floating keyboard bodies (<120dp) are never misclassified as headers.
        View current = softKeyboardView;
        for (int depth = 0; depth < 4 && current != null; depth++) {
            String resName = safeResourceEntryName(current);
            if (!resName.isEmpty()) {
                if (resName.contains("body") || resName.contains("keyboard_body")) {
                    return false;
                }
                if (resName.contains("header")
                        || resName.contains("strip")
                        || resName.contains("access_point")
                        || resName.contains("candidates")) {
                    return true;
                }
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
        }
        Context context = softKeyboardView.getContext();
        float density = context != null
                ? context.getResources().getDisplayMetrics().density : 1f;
        int minBodyHeightPx = Math.max(1, Math.round(MIN_KEYBOARD_BODY_HEIGHT_DP * density));
        int height = softKeyboardView.getHeight();
        return height > 0 && height < minBodyHeightPx;
    }

    private static String safeResourceEntryName(View view) {
        int id = view.getId();
        if (id == View.NO_ID) {
            return "";
        }
        try {
            Resources resources = view.getResources();
            if (resources == null) {
                return "";
            }
            String name = resources.getResourceEntryName(id);
            return name == null ? "" : name.toLowerCase(Locale.ROOT);
        } catch (Resources.NotFoundException notFound) {
            return "";
        } catch (Throwable t) {
            logAndRecordError("safeResourceEntryName", t);
            return "";
        }
    }

    private static void logAndRecordError(String stage, Throwable error) {
        try {
            Log.w(TAG, stage + " failed", error);
        } catch (Throwable ignored) {
            // Pure-JVM environments stub android.util.Log.
        }
        YandexT9Diagnostics.recordError(stage, error);
    }

    private static YandexT9InputController getOrCreateControllerLocked(Context context) {
        if (controller != null) {
            return controller;
        }
        Context appContext = context.getApplicationContext();
        Context safeContext = appContext != null ? appContext : context;
        long longPressTimeoutMs = ViewConfiguration.getLongPressTimeout();
        float touchSlopPx = ViewConfiguration.get(safeContext).getScaledTouchSlop();

        YandexT9Engine engine = YandexT9Engine.getInstance(safeContext);
        YandexNeurocorrectEngine neuro = YandexNeurocorrectEngine.getInstance(safeContext);

        controller = new YandexT9InputController(
                YandexT9InputController.wrapEngine(engine),
                YandexT9InputController.wrapNeurocorrect(neuro),
                YandexT9InputController.wrapSettings(safeContext),
                new RuntimeUiPort(safeContext),
                longPressTimeoutMs,
                touchSlopPx);
        return controller;
    }

    private static View resolveInputView() {
        View inputView;
        View softKeyboardView;
        synchronized (LOCK) {
            inputView = activeInputView.get();
            softKeyboardView = activeSoftKeyboardView.get();
        }
        if (inputView instanceof FrameLayout && inputView.isAttachedToWindow()) {
            return inputView;
        }
        if (softKeyboardView != null) {
            View fallback = findEnclosingInputFrame(softKeyboardView);
            if (fallback != null) {
                synchronized (LOCK) {
                    activeInputView = new WeakReference<>(fallback);
                }
                return fallback;
            }
        }
        return inputView;
    }

    private static View findEnclosingInputFrame(View view) {
        if (view == null) {
            return null;
        }
        FrameLayout best = null;
        ViewParent parent = view.getParent();
        int depth = 0;
        while (parent instanceof View && depth < 16) {
            View parentView = (View) parent;
            int id = parentView.getId();
            if (id == android.R.id.content) {
                break;
            }
            if (parentView instanceof FrameLayout) {
                best = (FrameLayout) parentView;
            }
            if (id == android.R.id.inputArea) {
                break;
            }
            parent = parentView.getParent();
            depth++;
        }
        return best;
    }

    private static YandexT9InputController.TextEditorPort currentEditorPort() {
        InputMethodService ims;
        synchronized (LOCK) {
            ims = activeService.get();
        }
        if (ims == null) {
            return null;
        }
        return YandexT9InputController.wrapInputConnection(ims.getCurrentInputConnection());
    }

    private static Handler getOrCreateMainHandler() {
        Handler handler = mainHandler;
        if (handler == null) {
            handler = new Handler(Looper.getMainLooper());
            mainHandler = handler;
        }
        return handler;
    }

    private static void postToMain(Runnable action) {
        if (action == null) {
            return;
        }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run();
            } else {
                getOrCreateMainHandler().post(() -> {
                    try {
                        action.run();
                    } catch (Throwable t) {
                        logAndRecordError("postToMain.run", t);
                    }
                });
            }
        } catch (Throwable t) {
            logAndRecordError("postToMain", t);
        }
    }

    private static void schedulePostStartThemeResync(long expectedLifecycleGen) {
        try {
            Handler handler = getOrCreateMainHandler();
            Runnable resyncTask = () -> {
                try {
                    if (sessionLifecycleGeneration.get() != expectedLifecycleGen) {
                        return;
                    }
                    View inputView = resolveInputView();
                    View softKeyboardView;
                    synchronized (LOCK) {
                        softKeyboardView = activeSoftKeyboardView.get();
                    }
                    if (inputView instanceof FrameLayout) {
                        YandexT9CandidateBarView.refreshThemeAndLayout(
                                (FrameLayout) inputView, softKeyboardView);
                    }
                } catch (Throwable t) {
                    logAndRecordError("postStartThemeResync", t);
                }
            };
            synchronized (LOCK) {
                if (pendingThemeResyncRunnable != null) {
                    handler.removeCallbacks(pendingThemeResyncRunnable);
                }
                pendingThemeResyncRunnable = resyncTask;
            }
            handler.postDelayed(resyncTask, POST_START_THEME_RESYNC_DELAY_MS);
        } catch (Throwable t) {
            logAndRecordError("schedulePostStartThemeResync", t);
        }
    }

    private static void cancelPendingThemeResync() {
        try {
            Handler handler = mainHandler;
            Runnable prev;
            synchronized (LOCK) {
                prev = pendingThemeResyncRunnable;
                pendingThemeResyncRunnable = null;
            }
            if (handler != null && prev != null) {
                handler.removeCallbacks(prev);
            }
        } catch (Throwable ignored) {
            // Best-effort cancellation.
        }
    }

    private static void hideBarOnMain(long expectedRenderGen) {
        View currentInput;
        synchronized (LOCK) {
            currentInput = activeInputView.get();
        }
        postToMain(() -> {
            if (uiRenderGeneration.get() != expectedRenderGen) {
                return;
            }
            hideBarInPlaceNow(currentInput);
        });
    }

    private static void cleanupOverlaysOnMain(
            View capturedInputView, View capturedSoftKeyboardView, long expectedRenderGen) {
        postToMain(() -> {
            if (uiRenderGeneration.get() != expectedRenderGen) {
                return;
            }
            detachBarNow(capturedInputView);
            if (capturedSoftKeyboardView != null) {
                YandexT9CandidateBarView.removeSwipeTrailImmediately(capturedSoftKeyboardView);
            }
            View currentSoft;
            synchronized (LOCK) {
                currentSoft = activeSoftKeyboardView.get();
            }
            if (currentSoft != null && currentSoft != capturedSoftKeyboardView) {
                YandexT9CandidateBarView.removeSwipeTrailImmediately(currentSoft);
            }
        });
    }

    private static void hideOverlayOnlyNow(View fallbackInputView) {
        YandexT9CandidateBarView.Handle handle;
        View currentInput;
        synchronized (LOCK) {
            handle = activeBarHandle.get();
            currentInput = activeInputView.get();
        }
        if (handle != null) {
            handle.hide();
        }
        if (fallbackInputView instanceof FrameLayout) {
            YandexT9CandidateBarView.hideFrom((FrameLayout) fallbackInputView);
        }
        if (currentInput instanceof FrameLayout && currentInput != fallbackInputView) {
            YandexT9CandidateBarView.hideFrom((FrameLayout) currentInput);
        }
        GboardNativeCandidateBridge.restoreMiddleToolbarViews();
    }

    private static void hideBarInPlaceNow(View fallbackInputView) {
        GboardNativeCandidateBridge.clear();
        hideOverlayOnlyNow(fallbackInputView);
    }

    private static void detachBarNow(View fallbackInputView) {
        GboardNativeCandidateBridge.clear();
        YandexT9CandidateBarView.Handle handle;
        View currentInput;
        synchronized (LOCK) {
            handle = activeBarHandle.get();
            activeBarHandle.clear();
            currentInput = activeInputView.get();
        }
        if (handle != null) {
            handle.close();
        }
        if (fallbackInputView instanceof FrameLayout) {
            YandexT9CandidateBarView.removeFrom((FrameLayout) fallbackInputView);
        }
        if (currentInput instanceof FrameLayout && currentInput != fallbackInputView) {
            YandexT9CandidateBarView.removeFrom((FrameLayout) currentInput);
        }
        GboardNativeCandidateBridge.restoreMiddleToolbarViews();
    }

    private static final class RuntimeUiPort implements YandexT9InputController.UiPort {
        private final Context appContext;
        private final YandexT9CandidateBarView.Listener barListener =
                new YandexT9CandidateBarView.Listener() {
                    @Override
                    public void onNeurocorrectClicked(String originalSentence,
                            String correctedSentence) {
                        YandexT9InputController ctrl;
                        synchronized (LOCK) {
                            ctrl = controller;
                        }
                        if (ctrl != null) {
                            ctrl.onNeurocorrectClicked(
                                    originalSentence, correctedSentence, currentEditorPort());
                        }
                    }

                    @Override
                    public void onNeurocorrectDismissed() {
                        YandexT9InputController ctrl;
                        synchronized (LOCK) {
                            ctrl = controller;
                        }
                        if (ctrl != null) {
                            ctrl.onNeurocorrectDismissed();
                        }
                    }

                    @Override
                    public void onSetupDownloadClicked() {
                        YandexT9InputController ctrl;
                        synchronized (LOCK) {
                            ctrl = controller;
                        }
                        if (ctrl != null) {
                            ctrl.onSetupDownloadClicked();
                        }
                    }

                    @Override
                    public void onSetupBannerDismissed() {
                        YandexT9InputController ctrl;
                        synchronized (LOCK) {
                            ctrl = controller;
                        }
                        if (ctrl != null) {
                            ctrl.onSetupBannerDismissed();
                        }
                    }
                };

        RuntimeUiPort(Context appContext) {
            this.appContext = appContext;
        }

        @Override
        public void showCandidates(
                List<YandexT9ProtoModels.SuggestionItem> suggestions,
                String verbatimTyped,
                boolean willAutocorrect,
                String neuroOriginal,
                String neuroCorrected) {
            final long renderGen = uiRenderGeneration.incrementAndGet();
            final boolean hasNeuro = neuroOriginal != null && !neuroOriginal.isEmpty()
                    && neuroCorrected != null && !neuroCorrected.isEmpty()
                    && !neuroOriginal.equals(neuroCorrected);
            postToMain(() -> {
                if (uiRenderGeneration.get() != renderGen) {
                    return;
                }
                View inputView = resolveInputView();
                if (hasNeuro) {
                    GboardNativeCandidateBridge.clear();
                    View softKeyboardView;
                    synchronized (LOCK) {
                        softKeyboardView = activeSoftKeyboardView.get();
                    }
                    YandexT9CandidateBarView.Placement placement =
                            YandexT9CandidateBarView.resolvePlacement(inputView, softKeyboardView);
                    if (placement == null) {
                        return;
                    }
                    YandexT9CandidateBarView.Handle handle =
                            YandexT9CandidateBarView.showNeurocorrect(
                                    placement, neuroOriginal, neuroCorrected, barListener);
                    if (handle != null) {
                        synchronized (LOCK) {
                            activeBarHandle = new WeakReference<>(handle);
                        }
                    }
                    return;
                }

                // Word predictions are ALWAYS injected into Gboard's real original candidate cards
                // (ZERO overlay strip over Frosted Glass).
                hideOverlayOnlyNow(inputView);
                GboardNativeCandidateBridge.bindCandidates(
                        inputView, suggestions, verbatimTyped, willAutocorrect);
            });
        }

        @Override
        public void showSwipePreview(List<YandexT9ProtoModels.SuggestionItem> suggestions) {
            final long renderGen = uiRenderGeneration.incrementAndGet();
            postToMain(() -> {
                if (uiRenderGeneration.get() != renderGen) {
                    return;
                }
                View inputView = resolveInputView();
                if (suggestions == null || suggestions.isEmpty()) {
                    hideBarInPlaceNow(inputView);
                    return;
                }
                boolean boundNative = GboardNativeCandidateBridge.bindCandidatesAndReportBound(
                        inputView, suggestions, "", false);
                if (boundNative) {
                    hideOverlayOnlyNow(inputView);
                    return;
                }
                // Gboard's header is currently showing toolbar icons (no candidate slots yet):
                // show passive transparent 3-slot swipe preview over untouched Frosted Glass.
                GboardNativeCandidateBridge.clear();
                View softKeyboardView;
                synchronized (LOCK) {
                    softKeyboardView = activeSoftKeyboardView.get();
                }
                YandexT9CandidateBarView.Placement placement =
                        YandexT9CandidateBarView.resolvePlacement(inputView, softKeyboardView);
                if (placement == null) {
                    return;
                }
                YandexT9CandidateBarView.Handle handle =
                        YandexT9CandidateBarView.showSwipePreview(placement, suggestions);
                if (handle != null) {
                    synchronized (LOCK) {
                        activeBarHandle = new WeakReference<>(handle);
                    }
                }
            });
        }

        @Override
        public void showSetupBanner() {
            final long renderGen = uiRenderGeneration.incrementAndGet();
            postToMain(() -> {
                if (uiRenderGeneration.get() != renderGen) {
                    return;
                }
                GboardNativeCandidateBridge.clear();
                View inputView = resolveInputView();
                View softKeyboardView;
                synchronized (LOCK) {
                    softKeyboardView = activeSoftKeyboardView.get();
                }
                YandexT9CandidateBarView.Placement placement =
                        YandexT9CandidateBarView.resolvePlacement(inputView, softKeyboardView);
                if (placement == null) {
                    return;
                }
                YandexT9CandidateBarView.Handle handle =
                        YandexT9CandidateBarView.showSetupBanner(placement, barListener);
                if (handle != null) {
                    synchronized (LOCK) {
                        activeBarHandle = new WeakReference<>(handle);
                    }
                }
            });
        }

        @Override
        public void hideBar() {
            final long renderGen = uiRenderGeneration.incrementAndGet();
            hideBarOnMain(renderGen);
        }

        @Override
        public String getNativeCenterCandidateText() {
            return GboardNativeCandidateBridge.getCapturedStockCenterText();
        }

        @Override
        public void onComposingWordUpdatedOnUiThread(String composingWord) {
            GboardNativeCandidateBridge.onComposingWordUpdated(composingWord);
        }

        @Override
        public void runOnUiThread(Runnable action) {
            postToMain(action);
        }

        @Override
        public void updateSwipeTrail(List<YandexT9ProtoModels.TouchPoint> points) {
            postToMain(() -> {
                View softKeyboardView;
                synchronized (LOCK) {
                    softKeyboardView = activeSoftKeyboardView.get();
                }
                if (softKeyboardView != null) {
                    YandexT9CandidateBarView.updateSwipeTrail(softKeyboardView, points);
                }
            });
        }

        @Override
        public void clearSwipeTrail() {
            postToMain(() -> {
                View softKeyboardView;
                synchronized (LOCK) {
                    softKeyboardView = activeSoftKeyboardView.get();
                }
                if (softKeyboardView != null) {
                    YandexT9CandidateBarView.clearSwipeTrail(softKeyboardView);
                }
            });
        }

        @Override
        public void openSetupActivity() {
            postToMain(() -> {
                try {
                    Intent intent = new Intent(appContext, YandexT9SetupActivity.class);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    appContext.startActivity(intent);
                } catch (Throwable t) {
                    logAndRecordError("openSetupActivity", t);
                }
            });
        }

        @Override
        public void dispatchSyntheticCancel(long gestureDownTimeMs) {
            View softKeyboardView;
            YandexT9InputController ctrl;
            synchronized (LOCK) {
                softKeyboardView = activeSoftKeyboardView.get();
                ctrl = controller;
            }
            if (softKeyboardView == null || ctrl == null) {
                return;
            }
            MotionEvent liveEvent = LIVE_MOTION_EVENT.get();
            MotionEvent cancelEvent;
            if (liveEvent != null) {
                cancelEvent = MotionEvent.obtain(liveEvent);
                if (cancelEvent != null) {
                    cancelEvent.setAction(MotionEvent.ACTION_CANCEL);
                }
            } else {
                long cancelDownTime = gestureDownTimeMs > 0L
                        ? gestureDownTimeMs : ctrl.getLastDownTimeMs();
                cancelEvent = MotionEvent.obtain(
                        cancelDownTime,
                        ctrl.getLastEventTimeMs(),
                        MotionEvent.ACTION_CANCEL,
                        ctrl.getLastTouchX(),
                        ctrl.getLastTouchY(),
                        0);
            }
            if (cancelEvent == null) {
                return;
            }
            try {
                ctrl.runWithSyntheticCancelGuard(
                        () -> softKeyboardView.dispatchTouchEvent(cancelEvent));
            } finally {
                cancelEvent.recycle();
            }
        }
    }
}
