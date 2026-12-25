package dev.jason.gboardpatches.extension.yandext9;

import android.content.Context;
import android.content.Intent;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;
import java.util.List;

import dev.jason.gboardpatches.extension.yandext9.engine.YandexNeurocorrectEngine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9Engine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;
import dev.jason.gboardpatches.extension.yandext9.input.YandexT9InputController;
import dev.jason.gboardpatches.extension.yandext9.settings.YandexT9SetupActivity;
import dev.jason.gboardpatches.extension.yandext9.ui.YandexT9CandidateBarView;

/**
 * Patched-APK static ABI bridge connecting Gboard's {@link InputMethodService} lifecycle and
 * {@code SoftKeyboardView.dispatchTouchEvent} hooks to {@link YandexT9InputController}.
 *
 * <p>Every entry point is wrapped in {@code try/catch (Throwable)} and fails closed so no error
 * can ever propagate into Gboard.
 */
public final class GboardYandexT9LifecycleRuntime {
    private static final Object LOCK = new Object();
    private static volatile Handler mainHandler;

    private static WeakReference<InputMethodService> activeService = new WeakReference<>(null);
    private static WeakReference<View> activeInputView = new WeakReference<>(null);
    private static WeakReference<View> activeSoftKeyboardView = new WeakReference<>(null);
    private static WeakReference<EditorInfo> activeEditorInfo = new WeakReference<>(null);
    private static WeakReference<YandexT9CandidateBarView.Handle> activeBarHandle =
            new WeakReference<>(null);
    private static YandexT9InputController controller;

    private GboardYandexT9LifecycleRuntime() {
    }

    public static void onInputViewStarted(Object service, EditorInfo editorInfo,
            boolean restarting) {
        try {
            if (!(service instanceof InputMethodService)) {
                return;
            }
            InputMethodService ims = (InputMethodService) service;
            YandexT9InputController activeController;
            synchronized (LOCK) {
                activeService = new WeakReference<>(ims);
                activeEditorInfo = new WeakReference<>(editorInfo);
                if (!restarting) {
                    activeSoftKeyboardView.clear();
                }
                activeController = getOrCreateControllerLocked(ims);
            }
            if (activeController != null) {
                activeController.onInputViewStarted(
                        YandexT9InputController.EditorFieldInfo.from(editorInfo), restarting);
            }
        } catch (Throwable ignored) {
            // Never escape into Gboard.
        }
    }

    public static void onSelectionUpdated(Object service, View inputView,
            int selectionStart, int selectionEnd) {
        try {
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
        } catch (Throwable ignored) {
            // Never escape into Gboard.
        }
    }

    public static void onFinishInputView() {
        try {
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
            cleanupOverlaysOnMain(prevInput, prevSoft);
        } catch (Throwable ignored) {
            // Never escape into Gboard.
        }
    }

    public static void onInputWindowHidden() {
        try {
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
            cleanupOverlaysOnMain(prevInput, prevSoft);
        } catch (Throwable ignored) {
            // Never escape into Gboard.
        }
    }

    public static boolean interceptSoftKeyboardTouch(View softKeyboardView, MotionEvent event) {
        try {
            if (softKeyboardView == null || event == null) {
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
            return activeController.dispatchAndroidMotionEvent(softKeyboardView, event, ic, ims);
        } catch (Throwable ignored) {
            return false;
        }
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

    private static void postToMain(Runnable action) {
        if (action == null) {
            return;
        }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run();
            } else {
                Handler handler = mainHandler;
                if (handler == null) {
                    handler = new Handler(Looper.getMainLooper());
                    mainHandler = handler;
                }
                handler.post(() -> {
                    try {
                        action.run();
                    } catch (Throwable ignored) {
                        // Never escape into Gboard.
                    }
                });
            }
        } catch (Throwable ignored) {
            // Never escape into Gboard.
        }
    }

    private static void hideBarOnMain() {
        View currentInput;
        synchronized (LOCK) {
            currentInput = activeInputView.get();
        }
        postToMain(() -> hideBarNow(currentInput));
    }

    private static void cleanupOverlaysOnMain(View capturedInputView, View capturedSoftKeyboardView) {
        postToMain(() -> {
            hideBarNow(capturedInputView);
            if (capturedSoftKeyboardView != null) {
                YandexT9CandidateBarView.clearSwipeTrail(capturedSoftKeyboardView);
            }
            View currentSoft;
            synchronized (LOCK) {
                currentSoft = activeSoftKeyboardView.get();
            }
            if (currentSoft != null && currentSoft != capturedSoftKeyboardView) {
                YandexT9CandidateBarView.clearSwipeTrail(currentSoft);
            }
        });
    }

    private static void hideBarNow(View fallbackInputView) {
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
    }

    private static final class RuntimeUiPort implements YandexT9InputController.UiPort {
        private final Context appContext;
        private final YandexT9CandidateBarView.Listener barListener =
                new YandexT9CandidateBarView.Listener() {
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
                    public void onSettingsClicked() {
                        YandexT9InputController ctrl;
                        synchronized (LOCK) {
                            ctrl = controller;
                        }
                        if (ctrl != null) {
                            ctrl.onSettingsClicked();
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
        public void showCandidates(List<YandexT9ProtoModels.SuggestionItem> suggestions,
                boolean willAutocorrect, String neuroOriginal, String neuroCorrected) {
            postToMain(() -> {
                View inputView = resolveInputView();
                YandexT9CandidateBarView.Placement placement =
                        YandexT9CandidateBarView.resolvePlacement(inputView);
                if (placement == null) {
                    return;
                }
                YandexT9CandidateBarView.Handle handle = YandexT9CandidateBarView.showCandidates(
                        placement, suggestions, willAutocorrect,
                        neuroOriginal, neuroCorrected, barListener);
                synchronized (LOCK) {
                    activeBarHandle = new WeakReference<>(handle);
                }
            });
        }

        @Override
        public void showSetupBanner() {
            postToMain(() -> {
                View inputView = resolveInputView();
                YandexT9CandidateBarView.Placement placement =
                        YandexT9CandidateBarView.resolvePlacement(inputView);
                if (placement == null) {
                    return;
                }
                YandexT9CandidateBarView.Handle handle =
                        YandexT9CandidateBarView.showSetupBanner(placement, barListener);
                synchronized (LOCK) {
                    activeBarHandle = new WeakReference<>(handle);
                }
            });
        }

        @Override
        public void hideBar() {
            hideBarOnMain();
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
                } catch (Throwable ignored) {
                    // Launch failure must never crash Gboard.
                }
            });
        }

        @Override
        public void dispatchSyntheticCancel() {
            View softKeyboardView;
            YandexT9InputController ctrl;
            synchronized (LOCK) {
                softKeyboardView = activeSoftKeyboardView.get();
                ctrl = controller;
            }
            if (softKeyboardView == null || ctrl == null) {
                return;
            }
            MotionEvent cancelEvent = MotionEvent.obtain(
                    ctrl.getLastDownTimeMs(),
                    ctrl.getLastEventTimeMs(),
                    MotionEvent.ACTION_CANCEL,
                    ctrl.getLastTouchX(),
                    ctrl.getLastTouchY(),
                    0);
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
