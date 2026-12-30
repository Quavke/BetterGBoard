package dev.jason.gboardpatches.extension.yandext9.input;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import dev.jason.gboardpatches.extension.yandext9.assets.YandexNativeLibraryLoader;
import dev.jason.gboardpatches.extension.yandext9.assets.YandexT9AssetManager;
import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexNeurocorrectEngine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9Engine;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;
import dev.jason.gboardpatches.extension.yandext9.settings.YandexT9Settings;

/**
 * Zero-lag asynchronous state machine and Android {@link InputConnection}/{@link MotionEvent}
 * controller for Yandex T9 tap typing, swipe typing, autocorrect undo, candidate selection,
 * and asynchronous punctuation neurocorrection.
 *
 * <p>Ordinary letter taps, multi-touch taps, ordinary Backspace taps, and non-autocorrecting
 * Space taps pass through natively to stock Gboard ({@code return false}) with zero JNI, zero
 * Binder IPC, and zero recursive view inspection on the Main UI thread. All C++ T9 engine work
 * executes off-thread on a single coalescing {@code YandexT9-QueryWorker} executor.
 */
public final class YandexT9InputController {
    // Standard Android MotionEvent masked action constants (kept pure-Java for JVM tests).
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int ACTION_MOVE = 2;
    public static final int ACTION_CANCEL = 3;
    public static final int ACTION_POINTER_DOWN = 5;
    public static final int ACTION_POINTER_UP = 6;

    // Standard Android InputType bitmasks (kept pure-Java for JVM tests).
    public static final int TYPE_MASK_CLASS = 0x0000000f;
    public static final int TYPE_CLASS_TEXT = 0x00000001;
    public static final int TYPE_CLASS_NUMBER = 0x00000002;
    public static final int TYPE_MASK_VARIATION = 0x00000ff0;
    public static final int TYPE_TEXT_VARIATION_URI = 0x00000010;
    public static final int TYPE_TEXT_VARIATION_EMAIL_ADDRESS = 0x00000020;
    public static final int TYPE_TEXT_VARIATION_PASSWORD = 0x00000080;
    public static final int TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090;
    public static final int TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS = 0x000000d0;
    public static final int TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000e0;
    public static final int TYPE_TEXT_FLAG_CAP_CHARACTERS = 0x00001000;
    public static final int TYPE_TEXT_FLAG_CAP_WORDS = 0x00002000;
    public static final int TYPE_TEXT_FLAG_CAP_SENTENCES = 0x00004000;
    public static final int TYPE_TEXT_FLAG_NO_SUGGESTIONS = 0x00080000;

    public static final int CAP_MODE_LOWER = 0;
    public static final int CAP_MODE_FIRST_UPPER = 1;
    public static final int CAP_MODE_ALL_CAPS = 2;

    /** Maximum bounded wait on Space / clause punctuation for an in-flight async T9 query (<1 frame). */
    public static final long FAST_SPACE_WAIT_MS = 15L;

    private static final int CONTEXT_LOOKBACK_CHARS = 256;
    private static final int AFTER_CURSOR_LOOKAHEAD_CHARS = 64;
    private static final int NEXT_WORD_TAIL_CHARS = 32;
    private static final int MAX_SWIPE_POINTS = 599;
    private static final int MIN_SWIPE_PREVIEW_POINTS = 3;
    private static final float SWIPE_DISTANCE_KEY_WIDTH_FACTOR = 0.55f;
    private static final long SWIPE_PREVIEW_MIN_INTERVAL_MS = 45L;
    private static final long SWIPE_PREVIEW_NEW_KEY_MIN_INTERVAL_MS = 25L;
    private static final float SWIPE_PREVIEW_MIN_MOVE_FACTOR = 0.35f;
    private static final int MAX_LEARNED_WORD_LENGTH = 32;
    private static final int OOV_LEARN_MIN_OCCURRENCES = 3;
    private static final int OOV_SEEN_CACHE_MAX_ENTRIES = 256;
    private static final int MIN_NEURO_WORDS = 3;
    private static final int MIN_NEURO_CHARS = 14;
    private static final int MAX_NEURO_CHARS = 240;
    private static final long COMPOSING_SELECTION_GRACE_MS = 250L;
    private static final long STALE_PREFIX_GRACE_MS = 1000L;
    private static final long DOUBLE_TAP_SHIFT_MS = 300L;

    interface MonotonicClock {
        long nowMs();
    }

    private static final MonotonicClock DEFAULT_MONOTONIC_CLOCK = new MonotonicClock() {
        @Override
        public long nowMs() {
            return System.nanoTime() / 1_000_000L;
        }
    };

    public interface EnginePort {
        boolean ensureLoadedForLocale(String locale);

        default boolean isLocaleReadyFast(String locale) {
            return ensureLoadedForLocale(locale);
        }

        default void ensureLoadedForLocaleAsync(String locale) {
            ensureLoadedForLocale(locale);
        }

        default boolean isNativeLoaded() {
            return true;
        }

        void updateKeyboardLayout(String locale, String layoutId, int width, int height,
                int mostCommonKeyWidth, int mostCommonKeyHeight,
                List<YandexT9ProtoModels.KeyRect> keys);

        YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale, String typedInput,
                List<YandexT9ProtoModels.TouchPoint> points, List<String> prevWords,
                boolean startOfSentence, String fullContext, String packageName, boolean isSwipe,
                int capitalizationMode, boolean autocorrectEnabled);

        default YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale,
                String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
                List<String> prevWords, boolean startOfSentence, String fullContext,
                String packageName, boolean isSwipe, boolean isFinalSwipe,
                int capitalizationMode, boolean autocorrectEnabled) {
            return querySuggestions(locale, typedInput, points, prevWords, startOfSentence,
                    fullContext, packageName, isSwipe, capitalizationMode, autocorrectEnabled);
        }

        default boolean isKnownDictionaryWord(String locale, String word) {
            return true;
        }

        default long getPersonalDictClearEpoch() {
            return 0L;
        }

        void recordAcceptedWord(String locale, String typedWord, String acceptedWord,
                String prevWord, boolean isSwipe);

        void savePersonalDictionariesAsync();
    }

    public interface NeurocorrectPort {
        boolean isAvailable();

        void requestCorrectionAsync(String sentence, YandexNeurocorrectEngine.Callback callback);
    }

    public interface TextEditorPort {
        CharSequence getTextBeforeCursor(int n);

        default CharSequence getTextAfterCursor(int n) {
            return "";
        }

        boolean setComposingText(CharSequence text, int newCursorPosition);

        boolean commitText(CharSequence text, int newCursorPosition);

        boolean finishComposingText();

        boolean deleteSurroundingText(int beforeLength, int afterLength);

        void beginBatchEdit();

        void endBatchEdit();
    }

    public interface SettingsPort {
        boolean isEnabled();

        boolean isAutocorrectEnabled();

        boolean isSwipeEnabled();

        boolean isMultiAutoccEnabled();

        boolean isNeurocorrectEnabled();

        boolean isCoreEngineReady();

        default boolean isLanguageDownloaded(String locale) {
            return true;
        }

        boolean isSetupBannerDismissed();

        void dismissSetupBanner();
    }

    public interface UiPort {
        void showCandidates(List<YandexT9ProtoModels.SuggestionItem> suggestions,
                String verbatimTyped, boolean willAutocorrect,
                String neuroOriginal, String neuroCorrected);

        default void showSwipePreview(List<YandexT9ProtoModels.SuggestionItem> suggestions) {
            showCandidates(suggestions, "", false, null, null);
        }

        void showSetupBanner();

        void hideBar();

        void updateSwipeTrail(List<YandexT9ProtoModels.TouchPoint> points);

        void clearSwipeTrail();

        void openSetupActivity();

        void dispatchSyntheticCancel(long gestureDownTimeMs);

        default String getNativeCenterCandidateText() {
            return null;
        }

        default void onComposingWordUpdatedOnUiThread(String composingWord) {
        }

        default void runOnUiThread(Runnable action) {
            if (action != null) {
                action.run();
            }
        }
    }

    public static final class EditorFieldInfo {
        public final int inputType;
        public final String packageName;

        public EditorFieldInfo(int inputType, String packageName) {
            this.inputType = inputType;
            this.packageName = packageName == null ? "" : packageName;
        }

        public static EditorFieldInfo from(EditorInfo editorInfo) {
            if (editorInfo == null) {
                return null;
            }
            return new EditorFieldInfo(editorInfo.inputType, editorInfo.packageName);
        }

        public boolean isEligibleForT9() {
            int inputClass = inputType & TYPE_MASK_CLASS;
            if (inputClass != TYPE_CLASS_TEXT) {
                return false;
            }
            // Respect explicit opt-out (e.g. OTP/code/custom sensitive fields that omit password variation).
            if ((inputType & TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0) {
                return false;
            }
            int variation = inputType & TYPE_MASK_VARIATION;
            return variation != TYPE_TEXT_VARIATION_PASSWORD
                    && variation != TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    && variation != TYPE_TEXT_VARIATION_WEB_PASSWORD
                    && variation != TYPE_TEXT_VARIATION_URI
                    && variation != TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                    && variation != TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS;
        }

        public boolean isCapCharacters() {
            return (inputType & TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0;
        }

        public boolean isCapWords() {
            return (inputType & TYPE_TEXT_FLAG_CAP_WORDS) != 0;
        }
    }

    private static final class AutocorrectionUndo {
        final String rawWord;
        final String committedWord;
        final String trailingText;
        final int deleteLength;

        AutocorrectionUndo(String rawWord, String committedWord, String trailingText,
                int deleteLength) {
            this.rawWord = rawWord;
            this.committedWord = committedWord;
            this.trailingText = trailingText != null ? trailingText : " ";
            this.deleteLength = deleteLength;
        }
    }

    private static final class ContextWindow {
        final String fullContext;
        final List<String> prevWords;
        final boolean startOfSentence;

        ContextWindow(String fullContext, List<String> prevWords, boolean startOfSentence) {
            this.fullContext = fullContext;
            this.prevWords = prevWords;
            this.startOfSentence = startOfSentence;
        }

        String lastPrevWord() {
            return prevWords.isEmpty() ? "" : prevWords.get(prevWords.size() - 1);
        }
    }

    private static final class PointerTrack {
        final int pointerId;
        final GboardKeyLayoutInspector.KeyInfo downKey;
        final float downX;
        final float downY;
        final long downTimeMs;
        final boolean startedShifted;
        boolean committedOnRollover;
        boolean delegatedToStock;

        PointerTrack(int pointerId, GboardKeyLayoutInspector.KeyInfo downKey,
                float downX, float downY, long downTimeMs, boolean startedShifted) {
            this.pointerId = pointerId;
            this.downKey = downKey;
            this.downX = downX;
            this.downY = downY;
            this.downTimeMs = downTimeMs;
            this.startedShifted = startedShifted;
        }
    }

    private static final class PendingWarmup {
        final long sessionGen;
        final String locale;

        PendingWarmup(long sessionGen, String locale) {
            this.sessionGen = sessionGen;
            this.locale = locale;
        }
    }

    private static final class PendingLayoutSync {
        final long sessionGen;
        final String locale;
        final String layoutId;
        final int width;
        final int height;
        final int mostCommonKeyWidth;
        final int mostCommonKeyHeight;
        final List<YandexT9ProtoModels.KeyRect> protoKeyRects;

        PendingLayoutSync(long sessionGen, GboardKeyLayoutInspector.LayoutSnapshot layout) {
            this.sessionGen = sessionGen;
            this.locale = layout.locale;
            this.layoutId = layout.layoutId;
            this.width = layout.width;
            this.height = layout.height;
            this.mostCommonKeyWidth = layout.mostCommonKeyWidth;
            this.mostCommonKeyHeight = layout.mostCommonKeyHeight;
            this.protoKeyRects = layout.protoKeyRects;
        }
    }

    private static final class AcceptedWordTask {
        final String layoutLocale;
        final String typedWord;
        final String acceptedWord;
        final String prevWord;
        final boolean isSwipe;
        final boolean fromEngineSuggestion;
        final boolean confirmedDictionaryWord;

        AcceptedWordTask(String layoutLocale, String typedWord, String acceptedWord,
                String prevWord, boolean isSwipe, boolean fromEngineSuggestion,
                boolean confirmedDictionaryWord) {
            this.layoutLocale = layoutLocale;
            this.typedWord = typedWord;
            this.acceptedWord = acceptedWord;
            this.prevWord = prevWord;
            this.isSwipe = isSwipe;
            this.fromEngineSuggestion = fromEngineSuggestion;
            this.confirmedDictionaryWord = confirmedDictionaryWord;
        }
    }

    private static final class PendingQuery {
        final long querySeq;
        final long sessionGen;
        final long wordGen;
        final long composingSeq;
        final String locale;
        final String typedWord;
        final List<YandexT9ProtoModels.TouchPoint> tapPoints;
        final String packageName;
        final int capMode;
        final boolean suppressAutocorrect;
        final boolean needContextRefresh;
        final boolean allowUntrackedPrefix;
        final boolean isSecondTapPrefixReverify;
        final boolean hadEditorPrefixAttached;
        final TextEditorPort editor;

        PendingQuery(long querySeq, long sessionGen, long wordGen, long composingSeq,
                String locale, String typedWord, List<YandexT9ProtoModels.TouchPoint> tapPoints,
                String packageName, int capMode, boolean suppressAutocorrect,
                boolean needContextRefresh, boolean allowUntrackedPrefix,
                boolean isSecondTapPrefixReverify, boolean hadEditorPrefixAttached,
                TextEditorPort editor) {
            this.querySeq = querySeq;
            this.sessionGen = sessionGen;
            this.wordGen = wordGen;
            this.composingSeq = composingSeq;
            this.locale = locale;
            this.typedWord = typedWord;
            this.tapPoints = tapPoints;
            this.packageName = packageName;
            this.capMode = capMode;
            this.suppressAutocorrect = suppressAutocorrect;
            this.needContextRefresh = needContextRefresh;
            this.allowUntrackedPrefix = allowUntrackedPrefix;
            this.isSecondTapPrefixReverify = isSecondTapPrefixReverify;
            this.hadEditorPrefixAttached = hadEditorPrefixAttached;
            this.editor = editor;
        }
    }

    private static final class ResolvedWordContext {
        final ContextWindow context;
        final String editorPrefix;
        final String reconciledFullWord;
        final boolean shouldReverifyOnNextTap;
        final String afterWordSuffix;

        ResolvedWordContext(ContextWindow context, String editorPrefix,
                String reconciledFullWord, boolean shouldReverifyOnNextTap,
                String afterWordSuffix) {
            this.context = context;
            this.editorPrefix = editorPrefix != null ? editorPrefix : "";
            this.reconciledFullWord = reconciledFullWord != null ? reconciledFullWord : "";
            this.shouldReverifyOnNextTap = shouldReverifyOnNextTap;
            this.afterWordSuffix = afterWordSuffix != null ? afterWordSuffix : "";
        }
    }

    private static final class AutocorrectCommitOutcome {
        final boolean replaced;
        final String originalWord;
        final String committedWord;

        private AutocorrectCommitOutcome(boolean replaced, String originalWord,
                String committedWord) {
            this.replaced = replaced;
            this.originalWord = originalWord != null ? originalWord : "";
            this.committedWord = committedWord != null ? committedWord : this.originalWord;
        }

        static AutocorrectCommitOutcome replaced(String originalWord, String committedWord) {
            return new AutocorrectCommitOutcome(true, originalWord, committedWord);
        }

        static AutocorrectCommitOutcome preserved(String originalWord) {
            return new AutocorrectCommitOutcome(false, originalWord, originalWord);
        }
    }

    private static final class PendingSwipePreview {
        final long sessionGen;
        final long swipeGestureGen;
        final String locale;
        final List<YandexT9ProtoModels.TouchPoint> points;
        final boolean shiftedAtStart;
        final boolean fieldCapChars;
        final boolean fieldCapWords;
        final boolean userCapsLockSnapshot;
        final boolean userSingleShiftSnapshot;
        final boolean shiftConsumedSnapshot;
        final String packageName;
        final TextEditorPort editor;

        PendingSwipePreview(long sessionGen, long swipeGestureGen, String locale,
                List<YandexT9ProtoModels.TouchPoint> points, boolean shiftedAtStart,
                boolean fieldCapChars, boolean fieldCapWords, boolean userCapsLockSnapshot,
                boolean userSingleShiftSnapshot, boolean shiftConsumedSnapshot,
                String packageName, TextEditorPort editor) {
            this.sessionGen = sessionGen;
            this.swipeGestureGen = swipeGestureGen;
            this.locale = locale;
            this.points = points;
            this.shiftedAtStart = shiftedAtStart;
            this.fieldCapChars = fieldCapChars;
            this.fieldCapWords = fieldCapWords;
            this.userCapsLockSnapshot = userCapsLockSnapshot;
            this.userSingleShiftSnapshot = userSingleShiftSnapshot;
            this.shiftConsumedSnapshot = shiftConsumedSnapshot;
            this.packageName = packageName;
            this.editor = editor;
        }
    }

    private static final class PendingSwipe {
        final long sessionGen;
        final long wordGen;
        final String locale;
        final List<YandexT9ProtoModels.TouchPoint> points;
        final boolean shiftedAtStart;
        final boolean fieldCapChars;
        final boolean fieldCapWords;
        final boolean userCapsLockSnapshot;
        final boolean userSingleShiftSnapshot;
        final boolean shiftConsumedSnapshot;
        final String packageName;
        final TextEditorPort editor;

        PendingSwipe(long sessionGen, long wordGen, String locale,
                List<YandexT9ProtoModels.TouchPoint> points, boolean shiftedAtStart,
                boolean fieldCapChars, boolean fieldCapWords, boolean userCapsLockSnapshot,
                boolean userSingleShiftSnapshot, boolean shiftConsumedSnapshot,
                String packageName, TextEditorPort editor) {
            this.sessionGen = sessionGen;
            this.wordGen = wordGen;
            this.locale = locale;
            this.points = points;
            this.shiftedAtStart = shiftedAtStart;
            this.fieldCapChars = fieldCapChars;
            this.fieldCapWords = fieldCapWords;
            this.userCapsLockSnapshot = userCapsLockSnapshot;
            this.userSingleShiftSnapshot = userSingleShiftSnapshot;
            this.shiftConsumedSnapshot = shiftConsumedSnapshot;
            this.packageName = packageName;
            this.editor = editor;
        }
    }

    private static final class PendingPostCommit {
        final long sessionGen;
        final long wordGen;
        final String locale;
        final String packageName;
        final TextEditorPort editor;
        final boolean runNextWord;
        final boolean runNeurocorrect;
        final boolean passedThroughSpace;
        final String passedThroughDeletedSuffix;
        final String passedThroughPunctuation;

        PendingPostCommit(long sessionGen, long wordGen, String locale, String packageName,
                TextEditorPort editor, boolean runNextWord, boolean runNeurocorrect,
                boolean passedThroughSpace, String passedThroughDeletedSuffix,
                String passedThroughPunctuation) {
            this.sessionGen = sessionGen;
            this.wordGen = wordGen;
            this.locale = locale;
            this.packageName = packageName;
            this.editor = editor;
            this.runNextWord = runNextWord;
            this.runNeurocorrect = runNeurocorrect;
            this.passedThroughSpace = passedThroughSpace;
            this.passedThroughDeletedSuffix = passedThroughDeletedSuffix;
            this.passedThroughPunctuation = passedThroughPunctuation;
        }
    }

    private final EnginePort engine;
    private final NeurocorrectPort neurocorrect;
    private final SettingsPort settings;
    private final UiPort ui;
    private final long longPressTimeoutMs;
    private final float touchSlopPx;
    private final Executor queryExecutor;
    private final long fastSpaceWaitMs;
    private volatile MonotonicClock monotonicClock = DEFAULT_MONOTONIC_CLOCK;

    // Lock discipline: NEVER nest stateLock and queryLock; never invoke engine/editor/ui under lock.
    private final Object stateLock = new Object();
    private final Object queryLock = new Object();

    // Session & engine warm-up state (guarded by stateLock)
    private long sessionGeneration;
    private long wordGeneration;
    private long composingSeq;
    private long completedComposingSeq;
    private long lastResultComposingSeq;
    private EditorFieldInfo activeEditorField;
    private String activeLocale = "en";
    private int lastSyncedLayoutHash;
    private String lastSyncedLayoutId = "";
    private final Set<String> warmupInFlightLocales = new HashSet<>();
    private final Set<String> failedLocales = new HashSet<>();

    // Composing & suggestion state (guarded by stateLock)
    private final StringBuilder composingWord = new StringBuilder();
    private String composingAfterSuffix = "";
    private final List<YandexT9ProtoModels.TouchPoint> composingTapPoints = new ArrayList<>();
    private long composingStartTimeMs;
    private long lastComposingEditMonotonicMs;
    private boolean composingWasSwipe;
    private boolean editorPrefixAttached;
    private boolean mayHaveUntrackedEditorPrefix = true;
    private boolean reverifyPrefixOnNextTap;
    private boolean suppressAutocorrectForCurrentWord;
    private YandexT9ProtoModels.SuggestionsResult lastResult =
            YandexT9ProtoModels.SuggestionsResult.empty();
    private AutocorrectionUndo lastAutocorrection;
    private String lastPrevWord = "";
    private String lastNeuroRequestedSentence = "";
    private String pendingNeuroOriginal;
    private String pendingNeuroCorrected;
    private boolean showingNextWordBar;
    private String lastNextWordContextTail = "";
    private long lastCommitMonotonicMs;
    private String lastBarLocale = "";
    private boolean autoInsertedTrailingSpace;
    private long swipeGestureGen;
    private boolean swipePreviewShown;

    // Shift / Auto-Shift tracking (guarded by stateLock)
    private boolean userSingleShift;
    private boolean userCapsLock;
    private boolean shiftConsumedWhileLayoutShifted;
    private boolean lastShiftTapEnabledShift;
    private long lastShiftTapTimeMs;

    // Active touch gesture & layout cache state
    private boolean dispatchingSyntheticCancel;
    private GboardKeyLayoutInspector.LayoutSnapshot cachedGestureLayout;
    private int cachedLayoutViewIdHash;
    private int cachedLayoutWidth;
    private int cachedLayoutHeight;
    private boolean layoutCacheDirty = true;
    private boolean gestureActive;
    private int activePointerId = -1;
    private float lastTouchX;
    private float lastTouchY;
    private long gestureDownTimeMs;
    private long lastEventTimeMs;
    private boolean gestureConsumed;
    private boolean swiping;
    private boolean swipeStartedShifted;
    private long lastSwipePreviewEnqueueMs;
    private int lastSwipePreviewVisitedKeys;
    private float lastSwipePreviewX;
    private float lastSwipePreviewY;
    private final List<PointerTrack> activePointers = new ArrayList<>(4);
    private final List<YandexT9ProtoModels.TouchPoint> swipePoints = new ArrayList<>();
    private final Set<GboardKeyLayoutInspector.KeyInfo> visitedLetterKeys = new LinkedHashSet<>();

    // Async coalescing worker queue (guarded by queryLock)
    private long latestQuerySeq;
    private boolean workerDrainScheduled;
    private final ArrayDeque<PendingWarmup> pendingWarmups = new ArrayDeque<>();
    private PendingLayoutSync pendingLayoutSync;
    private final ArrayDeque<AcceptedWordTask> pendingAcceptedWords = new ArrayDeque<>();
    private PendingSwipe pendingSwipe;
    private PendingQuery pendingQuery;
    private PendingSwipePreview pendingSwipePreview;
    private PendingPostCommit pendingPostCommit;
    private long cachedWordContextSessionGen = -1L;
    private long cachedWordContextWordGen = -1L;
    private ContextWindow cachedWordContext;
    private String cachedWordEditorPrefix = "";
    private String cachedWordAfterSuffix = "";
    private long cachedSwipeContextSessionGen = -1L;
    private long cachedSwipeContextGestureGen = -1L;
    private ContextWindow cachedSwipeContext;

    // Bounded in-memory LRU tracking OOV words before admitting them to personal dictionary.
    private long lastObservedClearEpoch;
    private final Map<String, Integer> oovSeenCounts =
            new LinkedHashMap<String, Integer>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > OOV_SEEN_CACHE_MAX_ENTRIES;
                }
            };

    private final Runnable workerDrainTask = new Runnable() {
        @Override
        public void run() {
            drainWorkerQueue();
        }
    };

    public YandexT9InputController(
            EnginePort engine,
            NeurocorrectPort neurocorrect,
            SettingsPort settings,
            UiPort ui,
            long longPressTimeoutMs,
            float touchSlopPx) {
        this(engine, neurocorrect, settings, ui, longPressTimeoutMs, touchSlopPx,
                createDefaultQueryExecutor(), FAST_SPACE_WAIT_MS);
    }

    /**
     * Package-private constructor allowing pure-JVM unit tests to inject a deterministic
     * {@link Executor} and bounded Space wait duration.
     */
    YandexT9InputController(
            EnginePort engine,
            NeurocorrectPort neurocorrect,
            SettingsPort settings,
            UiPort ui,
            long longPressTimeoutMs,
            float touchSlopPx,
            Executor queryExecutor,
            long fastSpaceWaitMs) {
        this.engine = engine;
        this.neurocorrect = neurocorrect;
        this.settings = settings;
        this.ui = ui;
        this.longPressTimeoutMs = Math.max(150L, longPressTimeoutMs);
        this.touchSlopPx = Math.max(4f, touchSlopPx);
        this.queryExecutor = queryExecutor != null ? queryExecutor : createDefaultQueryExecutor();
        this.fastSpaceWaitMs = Math.max(0L, fastSpaceWaitMs);
    }

    private static Executor createDefaultQueryExecutor() {
        return Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "YandexT9-QueryWorker");
                t.setDaemon(true);
                return t;
            }
        });
    }

    public boolean isDispatchingSyntheticCancel() {
        return dispatchingSyntheticCancel;
    }

    public void runWithSyntheticCancelGuard(Runnable action) {
        if (action == null) {
            return;
        }
        dispatchingSyntheticCancel = true;
        try {
            action.run();
        } finally {
            dispatchingSyntheticCancel = false;
        }
    }

    public long getLastDownTimeMs() {
        return gestureDownTimeMs;
    }

    public long getLastEventTimeMs() {
        return lastEventTimeMs;
    }

    public float getLastTouchX() {
        return lastTouchX;
    }

    public float getLastTouchY() {
        return lastTouchY;
    }

    public String getComposingWord() {
        synchronized (stateLock) {
            return composingWord.toString();
        }
    }

    /**
     * Marks the cached {@link GboardKeyLayoutInspector.LayoutSnapshot} dirty so the next touch
     * event performs a fresh layout inspection.
     */
    public void invalidateCachedLayout() {
        synchronized (stateLock) {
            layoutCacheDirty = true;
        }
    }

    void setMonotonicClockForTest(MonotonicClock clock) {
        this.monotonicClock = clock != null ? clock : DEFAULT_MONOTONIC_CLOCK;
    }

    GboardKeyLayoutInspector.LayoutSnapshot getCachedGestureLayout() {
        synchronized (stateLock) {
            return cachedGestureLayout;
        }
    }

    void setCachedGestureLayoutForTest(GboardKeyLayoutInspector.LayoutSnapshot layout) {
        synchronized (stateLock) {
            this.cachedGestureLayout = layout;
            this.layoutCacheDirty = (layout == null);
        }
    }

    boolean isLayoutCacheDirtyForTest() {
        synchronized (stateLock) {
            return layoutCacheDirty;
        }
    }

    public void onInputViewStarted(EditorFieldInfo editorFieldInfo, boolean restarting) {
        synchronized (stateLock) {
            sessionGeneration++;
            wordGeneration++;
            activeEditorField = editorFieldInfo;
            lastSyncedLayoutHash = 0;
            lastSyncedLayoutId = "";
            warmupInFlightLocales.clear();
            failedLocales.clear();
            resetComposingStateLocked();
            mayHaveUntrackedEditorPrefix = true;
            clearNextWordBarStateLocked();
            lastAutocorrection = null;
            autoInsertedTrailingSpace = false;
            lastCommitMonotonicMs = 0L;
            resetGestureStateLocked(true);
            layoutCacheDirty = true;
            resetShiftStateLocked();
            lastNeuroRequestedSentence = "";
            stateLock.notifyAll();
        }
        clearPendingQueriesOnReset();
        ui.onComposingWordUpdatedOnUiThread("");
        ui.clearSwipeTrail();
        if (!settings.isEnabled()) {
            YandexT9Diagnostics.recordBypass(YandexT9Diagnostics.BYPASS_DISABLED, "pref_disabled");
            ui.hideBar();
            return;
        }
        if (editorFieldInfo == null || !editorFieldInfo.isEligibleForT9()) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_INELIGIBLE_FIELD,
                    describeEditorField(editorFieldInfo));
            ui.hideBar();
            return;
        }
        if (!settings.isCoreEngineReady()) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_SETUP_INCOMPLETE, "core_not_ready");
            if (!settings.isSetupBannerDismissed()) {
                ui.showSetupBanner();
            } else {
                ui.hideBar();
            }
            return;
        }
        ui.hideBar();
    }

    public void onSelectionUpdated(int selectionStart, int selectionEnd, TextEditorPort editor) {
        boolean showBanner = false;
        boolean hideBar = false;
        String composingToVerify = null;
        boolean withinStalePrefixWindow = false;
        AutocorrectionUndo undoToVerify = null;
        boolean verifyNextWordBar = false;
        boolean withinCommitGrace = false;
        String expectedNextWordTail = "";
        boolean verifyAutoSpace = false;
        long expectedSessionGen;
        long expectedWordGen;

        synchronized (stateLock) {
            expectedSessionGen = sessionGeneration;
            expectedWordGen = wordGeneration;
            if (activeEditorField == null || !activeEditorField.isEligibleForT9()
                    || !settings.isEnabled()) {
                wordGeneration++;
                resetComposingStateLocked();
                clearNextWordBarStateLocked();
                lastAutocorrection = null;
                autoInsertedTrailingSpace = false;
                hideBar = true;
                stateLock.notifyAll();
            } else if (!settings.isCoreEngineReady()) {
                wordGeneration++;
                resetComposingStateLocked();
                clearNextWordBarStateLocked();
                lastAutocorrection = null;
                autoInsertedTrailingSpace = false;
                if (!settings.isSetupBannerDismissed()) {
                    showBanner = true;
                } else {
                    hideBar = true;
                }
                stateLock.notifyAll();
            } else if (selectionStart < 0 || selectionStart != selectionEnd) {
                wordGeneration++;
                resetComposingStateLocked();
                mayHaveUntrackedEditorPrefix = true;
                clearNextWordBarStateLocked();
                lastAutocorrection = null;
                autoInsertedTrailingSpace = false;
                hideBar = true;
                stateLock.notifyAll();
            } else if (editor != null) {
                long nowMs = monotonicClock.nowMs();
                if (composingWord.length() > 0) {
                    long elapsedSinceEdit = lastComposingEditMonotonicMs > 0L
                            ? (nowMs - lastComposingEditMonotonicMs) : Long.MAX_VALUE;
                    boolean withinGrace = elapsedSinceEdit >= 0L
                            && elapsedSinceEdit < COMPOSING_SELECTION_GRACE_MS;
                    if (!withinGrace) {
                        composingToVerify = composingWord.toString();
                        withinStalePrefixWindow = elapsedSinceEdit >= 0L
                                && elapsedSinceEdit < STALE_PREFIX_GRACE_MS;
                    }
                } else {
                    long elapsedSinceCommit = lastCommitMonotonicMs > 0L
                            ? (nowMs - lastCommitMonotonicMs) : Long.MAX_VALUE;
                    withinCommitGrace = elapsedSinceCommit >= 0L
                            && elapsedSinceCommit < COMPOSING_SELECTION_GRACE_MS;
                    if (lastAutocorrection != null && !withinCommitGrace) {
                        undoToVerify = lastAutocorrection;
                    }
                    if (showingNextWordBar || pendingNeuroCorrected != null) {
                        verifyNextWordBar = true;
                        expectedNextWordTail = lastNextWordContextTail;
                    } else if (autoInsertedTrailingSpace && !withinCommitGrace) {
                        verifyAutoSpace = true;
                    }
                }
            }
        }

        // Perform any required Binder IPC outside stateLock (skipped completely during 250ms typing grace).
        if (composingToVerify != null) {
            CharSequence before = safeTextBeforeCursor(editor, composingToVerify.length() + 4);
            String beforeStr = before != null ? before.toString() : "";
            boolean exactMatch = beforeStr.endsWith(composingToVerify)
                    || endsWithIgnoreCase(beforeStr, composingToVerify);
            boolean stalePrefix = withinStalePrefixWindow
                    && isStaleComposingPrefix(beforeStr, composingToVerify);
            if (!exactMatch && !stalePrefix) {
                synchronized (stateLock) {
                    if (sessionGeneration == expectedSessionGen && wordGeneration == expectedWordGen
                            && composingWord.toString().equals(composingToVerify)) {
                        wordGeneration++;
                        resetComposingStateLocked();
                        mayHaveUntrackedEditorPrefix = true;
                        clearNextWordBarStateLocked();
                        autoInsertedTrailingSpace = false;
                        hideBar = true;
                        stateLock.notifyAll();
                    }
                }
            }
        } else {
            if (undoToVerify != null) {
                String expected = undoToVerify.committedWord + undoToVerify.trailingText;
                CharSequence before = safeTextBeforeCursor(editor, expected.length() + 4);
                String beforeStr = before != null ? before.toString() : "";
                if (!beforeStr.endsWith(expected)) {
                    synchronized (stateLock) {
                        if (lastAutocorrection == undoToVerify) {
                            lastAutocorrection = null;
                        }
                    }
                }
            }
            if (verifyNextWordBar) {
                String beforeTail = safeTextBeforeCursor(editor, NEXT_WORD_TAIL_CHARS).toString();
                boolean editorEmpty = beforeTail.isEmpty();
                boolean contextDiverged = !withinCommitGrace
                        && !beforeTail.equals(expectedNextWordTail);
                if (editorEmpty || contextDiverged) {
                    synchronized (stateLock) {
                        if (sessionGeneration == expectedSessionGen
                                && wordGeneration == expectedWordGen
                                && composingWord.length() == 0) {
                            mayHaveUntrackedEditorPrefix = true;
                            clearNextWordBarStateLocked();
                            autoInsertedTrailingSpace = false;
                            hideBar = true;
                        }
                    }
                }
            } else if (verifyAutoSpace) {
                String tail = safeTextBeforeCursor(editor, 2).toString();
                if (!tail.endsWith(" ")) {
                    synchronized (stateLock) {
                        if (sessionGeneration == expectedSessionGen
                                && wordGeneration == expectedWordGen) {
                            autoInsertedTrailingSpace = false;
                        }
                    }
                }
            }
        }

        if (showBanner) {
            ui.showSetupBanner();
        } else if (hideBar) {
            ui.hideBar();
        }
    }

    public void onSessionEnded() {
        synchronized (stateLock) {
            sessionGeneration++;
            wordGeneration++;
            lastSyncedLayoutHash = 0;
            lastSyncedLayoutId = "";
            warmupInFlightLocales.clear();
            failedLocales.clear();
            resetComposingStateLocked();
            clearNextWordBarStateLocked();
            lastAutocorrection = null;
            autoInsertedTrailingSpace = false;
            lastCommitMonotonicMs = 0L;
            resetGestureStateLocked(true);
            layoutCacheDirty = true;
            resetShiftStateLocked();
            activeEditorField = null;
            stateLock.notifyAll();
        }
        clearPendingQueriesOnReset();
        ui.clearSwipeTrail();
        ui.hideBar();
        if (engine != null) {
            engine.savePersonalDictionariesAsync();
        }
    }

    /**
     * Called when the user taps Gboard's native header buttons (e.g. toolbar {@code [⊞]} or voice
     * mic {@code [🎙]}). Safely clears composing/next-word tracking without altering editor text
     * and hides our candidate bar so Gboard's native toolbar uncovers cleanly.
     */
    public void onHeaderToolButtonTapped() {
        synchronized (stateLock) {
            wordGeneration++;
            resetComposingStateLocked();
            mayHaveUntrackedEditorPrefix = true;
            clearNextWordBarStateLocked();
            lastAutocorrection = null;
            autoInsertedTrailingSpace = false;
            stateLock.notifyAll();
        }
        clearPendingWordQueryOnly();
        ui.onComposingWordUpdatedOnUiThread("");
        ui.clearSwipeTrail();
        ui.hideBar();
    }

    /**
     * Called when the user dismisses the Neurocorrect banner ({@code ✕}). Clears the pending
     * correction and restores current candidates (if any) or hides the candidate bar.
     */
    public void onNeurocorrectDismissed() {
        List<YandexT9ProtoModels.SuggestionItem> currentSuggestions;
        String verbatim;
        boolean currentWillAutocorrect;
        boolean hasSuggestions;
        synchronized (stateLock) {
            pendingNeuroOriginal = null;
            pendingNeuroCorrected = null;
            verbatim = composingWord.toString() + composingAfterSuffix;
            currentSuggestions = lastResult != null
                    ? lastResult.suggestions
                    : Collections.<YandexT9ProtoModels.SuggestionItem>emptyList();
            hasSuggestions = !currentSuggestions.isEmpty()
                    && (!verbatim.isEmpty() || showingNextWordBar);
            currentWillAutocorrect = resolveAutocorrectCandidateLocked() != null;
            if (!hasSuggestions) {
                clearNextWordBarStateLocked();
            }
        }
        if (hasSuggestions) {
            ui.showCandidates(currentSuggestions, verbatim, currentWillAutocorrect, null, null);
        } else {
            ui.hideBar();
        }
    }

    public void onSetupBannerDismissed() {
        settings.dismissSetupBanner();
        ui.hideBar();
    }

    public void onSetupDownloadClicked() {
        ui.openSetupActivity();
    }

    /**
     * Processes a touch event on Gboard's {@code SoftKeyboardView}.
     *
     * @return {@code true} to consume the touch event (preventing stock Gboard from handling it),
     *         or {@code false} to pass through to stock Gboard.
     */
    public boolean onTouchEvent(
            GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor,
            int actionMasked,
            int pointerId,
            float x,
            float y,
            long eventTimeMs) {
        long downTime = actionMasked == ACTION_DOWN ? eventTimeMs : gestureDownTimeMs;
        return onTouchEventInternal(layout, editor, actionMasked, pointerId, x, y,
                downTime, eventTimeMs);
    }

    private boolean onTouchEventInternal(
            GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor,
            int actionMasked,
            int pointerId,
            float x,
            float y,
            long rawDownTimeMs,
            long eventTimeMs) {
        if (dispatchingSyntheticCancel) {
            return false;
        }

        lastTouchX = x;
        lastTouchY = y;
        lastEventTimeMs = eventTimeMs;

        // Pre-flight eligibility checks: pass through transparently to stock Gboard when inactive.
        if (!settings.isEnabled()) {
            if (actionMasked == ACTION_DOWN) {
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_DISABLED, "pref_disabled");
            }
            if (actionMasked == ACTION_DOWN || actionMasked == ACTION_CANCEL) {
                resetGestureAndTrail(false);
            }
            return false;
        }
        if (activeEditorField == null || !activeEditorField.isEligibleForT9() || editor == null) {
            if (actionMasked == ACTION_DOWN) {
                String detail = editor == null
                        ? "null_ic"
                        : describeEditorField(activeEditorField);
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_INELIGIBLE_FIELD, detail);
            }
            if (actionMasked == ACTION_DOWN || actionMasked == ACTION_CANCEL) {
                resetGestureAndTrail(false);
            }
            return false;
        }
        if (layout == null) {
            if (actionMasked == ACTION_DOWN) {
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_NO_LAYOUT, "null_layout");
            }
            if (actionMasked == ACTION_DOWN || actionMasked == ACTION_CANCEL) {
                resetGestureAndTrail(false);
            }
            return false;
        }
        if (!layout.isAlphabeticKeyboard()) {
            if (actionMasked == ACTION_DOWN) {
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_TOO_FEW_LETTERS,
                        "letters=" + layout.letterKeyCount + "/"
                                + GboardKeyLayoutInspector.MIN_ALPHABETIC_LETTER_KEYS
                                + " keys=" + layout.keys.size()
                                + " locale=" + layout.locale);
                synchronized (stateLock) {
                    wordGeneration++;
                    resetComposingStateLocked();
                    mayHaveUntrackedEditorPrefix = true;
                    clearNextWordBarStateLocked();
                    lastAutocorrection = null;
                    autoInsertedTrailingSpace = false;
                    layoutCacheDirty = true;
                    stateLock.notifyAll();
                }
                clearPendingWordQueryOnly();
                ui.onComposingWordUpdatedOnUiThread("");
                ui.hideBar();
            }
            if (actionMasked == ACTION_DOWN || actionMasked == ACTION_CANCEL) {
                resetGestureAndTrail(false);
            }
            return false;
        }

        // Fast cached readiness checks — ZERO disk stat(), ZERO engine.lock, ZERO JNI on UI thread.
        if (!settings.isCoreEngineReady()) {
            if (actionMasked == ACTION_DOWN) {
                resetGestureAndTrail(false);
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_SETUP_INCOMPLETE,
                        "core_not_ready locale=" + layout.locale);
                if (!settings.isSetupBannerDismissed()) {
                    ui.showSetupBanner();
                } else {
                    ui.hideBar();
                }
            }
            return false;
        }
        if (!settings.isLanguageDownloaded(layout.locale)) {
            if (actionMasked == ACTION_DOWN) {
                resetGestureAndTrail(false);
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_LOCALE_NOT_DOWNLOADED,
                        "locale=" + layout.locale);
                ui.hideBar();
            }
            return false;
        }
        if (engine == null) {
            if (actionMasked == ACTION_DOWN) {
                resetGestureAndTrail(false);
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_NATIVE_LOAD_FAILED,
                        "locale=" + layout.locale);
                ui.hideBar();
            }
            return false;
        }

        if (!engine.isLocaleReadyFast(layout.locale)) {
            boolean alreadyFailed;
            boolean scheduleWarmup = false;
            long currentSessionGen;
            synchronized (stateLock) {
                currentSessionGen = sessionGeneration;
                alreadyFailed = failedLocales.contains(layout.locale);
                if (!alreadyFailed && !warmupInFlightLocales.contains(layout.locale)) {
                    warmupInFlightLocales.add(layout.locale);
                    scheduleWarmup = true;
                }
            }
            if (alreadyFailed) {
                if (actionMasked == ACTION_DOWN) {
                    resetGestureAndTrail(false);
                    String reason = !engine.isNativeLoaded()
                            ? YandexT9Diagnostics.BYPASS_NATIVE_LOAD_FAILED
                            : YandexT9Diagnostics.BYPASS_DICT_OPEN_FAILED;
                    YandexT9Diagnostics.recordBypass(reason, "locale=" + layout.locale);
                    ui.hideBar();
                }
                return false;
            }
            if (scheduleWarmup) {
                enqueueLocaleWarmup(currentSessionGen, layout.locale);
            }
            // If queryExecutor ran synchronously (e.g. unit tests) and failed, bail cleanly.
            boolean failedNow;
            synchronized (stateLock) {
                failedNow = failedLocales.contains(layout.locale);
            }
            if (failedNow) {
                if (actionMasked == ACTION_DOWN) {
                    resetGestureAndTrail(false);
                }
                return false;
            }
        } else if (actionMasked == ACTION_DOWN) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_NONE, "locale=" + layout.locale);
        }

        syncLayoutIfNeededAsync(layout);

        boolean consumed;
        switch (actionMasked) {
            case ACTION_DOWN:
                consumed = handleActionDown(layout, editor, pointerId, x, y,
                        rawDownTimeMs, eventTimeMs);
                break;
            case ACTION_POINTER_DOWN:
                consumed = handleActionPointerDown(layout, editor, pointerId, x, y, eventTimeMs);
                break;
            case ACTION_MOVE:
                consumed = handleActionMove(layout, editor, pointerId, x, y, eventTimeMs);
                break;
            case ACTION_UP:
                consumed = handleActionUp(layout, editor, pointerId, x, y, eventTimeMs, true);
                break;
            case ACTION_POINTER_UP:
                consumed = handleActionUp(layout, editor, pointerId, x, y, eventTimeMs, false);
                break;
            case ACTION_CANCEL:
                synchronized (stateLock) {
                    layoutCacheDirty = true;
                }
                resetGestureAndTrail(true);
                consumed = false;
                break;
            default:
                consumed = gestureConsumed;
                break;
        }
        if (consumed) {
            YandexT9Diagnostics.recordTouchConsumed();
        }
        return consumed;
    }

    public void onCandidateClicked(int index, String candidateText, TextEditorPort editor) {
        if (candidateText == null || candidateText.isEmpty() || editor == null) {
            return;
        }
        String rawWord;
        boolean wasSwipe;
        boolean wasNextWordBar;
        String prevWord;
        String locale;
        String pkgName;
        synchronized (stateLock) {
            if (activeEditorField == null || !activeEditorField.isEligibleForT9()) {
                return;
            }
            rawWord = composingWord.toString();
            wasSwipe = composingWasSwipe;
            wasNextWordBar = showingNextWordBar;
            prevWord = lastPrevWord;
            locale = activeLocale;
            pkgName = activeEditorField.packageName;
        }

        String before = safeTextBeforeCursor(
                editor, Math.max(CONTEXT_LOOKBACK_CHARS, rawWord.length() + 16)).toString();
        String after = safeTextAfterCursor(editor, AFTER_CURSOR_LOOKAHEAD_CHARS).toString();
        String liveWord = extractTrailingWordToken(before);
        String afterWord = extractLeadingWordToken(after);
        String typedForStats = rawWord;
        boolean isExplicitNextWord = wasNextWordBar && rawWord.isEmpty() && liveWord.isEmpty();
        boolean committed = true;
        boolean insertedTrailingSpace;
        String effectiveCandidate;

        if (isExplicitNextWord) {
            // Explicit next-word prediction bar: never delete the previous committed word.
            effectiveCandidate = deduplicatePrecedingWordOverlap(before, candidateText);
            boolean needsLeadingSpace = needsLeadingSpaceBeforeWord(before);
            String trailingSpace = (!after.isEmpty() && !needsTrailingSpaceBefore(after))
                    ? "" : " ";
            insertedTrailingSpace = !trailingSpace.isEmpty();
            commitDelimiterPreservingWord(
                    editor, (needsLeadingSpace ? " " : "") + effectiveCandidate + trailingSpace);
        } else {
            // Active word / composing candidate tap (including mid-word cursor placement or when
            // composingWord desynced after Backspace/long-press/hit-bias): ALWAYS resolve BOTH
            // the contiguous word token before cursor AND any trailing word suffix after cursor
            // so we replace the whole word cleanly and never leave trailing halves or append.
            String targetBefore;
            if (!rawWord.isEmpty()
                    && endsWithIgnoreCase(before, rawWord)
                    && rawWord.length() > liveWord.length()) {
                targetBefore = before.substring(before.length() - rawWord.length());
            } else {
                targetBefore = liveWord;
            }
            String targetAfter = !targetBefore.isEmpty() ? afterWord : "";
            String beforeTarget = before.substring(0, before.length() - targetBefore.length());
            String afterRemainder = after.substring(targetAfter.length());
            effectiveCandidate = deduplicatePrecedingWordOverlap(beforeTarget, candidateText);
            String trailingSpace = (!afterRemainder.isEmpty()
                    && !needsTrailingSpaceBefore(afterRemainder)) ? "" : " ";

            if (!targetBefore.isEmpty() || !targetAfter.isEmpty()) {
                typedForStats = targetBefore + targetAfter;
                if (targetAfter.isEmpty() && effectiveCandidate.equals(targetBefore)) {
                    insertedTrailingSpace = !trailingSpace.isEmpty();
                    commitDelimiterPreservingWord(editor, trailingSpace);
                } else {
                    boolean deleted = false;
                    editor.beginBatchEdit();
                    try {
                        editor.finishComposingText();
                        if (editor.deleteSurroundingText(
                                targetBefore.length(), targetAfter.length())) {
                            editor.commitText(effectiveCandidate + trailingSpace, 1);
                            deleted = true;
                        }
                    } finally {
                        editor.endBatchEdit();
                    }
                    committed = deleted;
                    insertedTrailingSpace = deleted && !trailingSpace.isEmpty();
                }
            } else {
                boolean needsLeadingSpace = needsLeadingSpaceBeforeWord(before);
                insertedTrailingSpace = !trailingSpace.isEmpty();
                commitDelimiterPreservingWord(
                        editor, (needsLeadingSpace ? " " : "") + effectiveCandidate + trailingSpace);
            }
        }

        long sessionGen;
        long nextWordGen;
        boolean confirmedDict;
        synchronized (stateLock) {
            confirmedDict = isConfirmedSuggestionInLastResultLocked(candidateText)
                    || isConfirmedSuggestionInLastResultLocked(effectiveCandidate);
            wordGeneration++;
            sessionGen = sessionGeneration;
            nextWordGen = wordGeneration;
            resetComposingStateLocked();
            mayHaveUntrackedEditorPrefix = !committed;
            lastAutocorrection = null;
            autoInsertedTrailingSpace = insertedTrailingSpace;
            lastCommitMonotonicMs = monotonicClock.nowMs();
            stateLock.notifyAll();
        }
        ui.onComposingWordUpdatedOnUiThread("");

        if (!committed) {
            ui.hideBar();
            return;
        }
        boolean fromEngineSuggestion = (index >= 0)
                && (isExplicitNextWord || !effectiveCandidate.equalsIgnoreCase(typedForStats));
        enqueueAcceptedWord(locale, typedForStats, effectiveCandidate, prevWord, wasSwipe,
                fromEngineSuggestion, confirmedDict);
        if (!insertedTrailingSpace) {
            ui.hideBar();
        }
        enqueuePostCommit(sessionGen, nextWordGen, locale, pkgName, editor,
                insertedTrailingSpace, true, false, null, null);
    }

    public void onNeurocorrectClicked(String originalSentence, String correctedSentence,
            TextEditorPort editor) {
        if (originalSentence == null || originalSentence.isEmpty()
                || correctedSentence == null || correctedSentence.isEmpty()
                || editor == null) {
            return;
        }
        CharSequence beforeSeq = safeTextBeforeCursor(
                editor, Math.max(CONTEXT_LOOKBACK_CHARS, originalSentence.length() + 16));
        if (beforeSeq == null) {
            return;
        }
        String before = beforeSeq.toString();
        boolean trailingSpace = false;
        int deleteLen = 0;
        if (before.endsWith(originalSentence + " ")) {
            trailingSpace = true;
            deleteLen = originalSentence.length() + 1;
        } else if (before.endsWith(originalSentence)) {
            deleteLen = originalSentence.length();
        } else {
            clearPendingNeuro();
            return;
        }

        String replacement = trailingSpace ? (correctedSentence + " ") : correctedSentence;
        editor.beginBatchEdit();
        try {
            editor.finishComposingText();
            if (editor.deleteSurroundingText(deleteLen, 0)) {
                editor.commitText(replacement, 1);
            }
        } finally {
            editor.endBatchEdit();
        }

        synchronized (stateLock) {
            wordGeneration++;
            resetComposingStateLocked();
            mayHaveUntrackedEditorPrefix = false;
            clearNextWordBarStateLocked();
            lastAutocorrection = null;
            autoInsertedTrailingSpace = false;
            lastCommitMonotonicMs = monotonicClock.nowMs();
            lastNeuroRequestedSentence = correctedSentence;
            stateLock.notifyAll();
        }
        clearPendingWordQueryOnly();
        ui.onComposingWordUpdatedOnUiThread("");
        ui.hideBar();
    }

    private boolean handleActionDown(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, int pointerId, float x, float y,
            long rawDownTimeMs, long eventTimeMs) {
        // Keep cachedGestureLayout valid across taps; only reset per-gesture pointer/swipe state.
        resetGestureAndTrail(false);
        gestureActive = true;
        activePointerId = pointerId;
        gestureDownTimeMs = rawDownTimeMs > 0L ? rawDownTimeMs : eventTimeMs;

        GboardKeyLayoutInspector.KeyInfo key = layout.findKeyAt(x, y);
        swipeStartedShifted = layout.shifted;

        if (!layout.shifted && (key == null || key.kind != GboardKeyLayoutInspector.KeyKind.SHIFT)) {
            synchronized (stateLock) {
                userSingleShift = false;
                userCapsLock = false;
                shiftConsumedWhileLayoutShifted = false;
                lastShiftTapEnabledShift = false;
            }
        }

        if (key == null) {
            return false;
        }

        PointerTrack track = new PointerTrack(pointerId, key, x, y, eventTimeMs, layout.shifted);
        activePointers.add(track);

        switch (key.kind) {
            case LETTER:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                }
                visitedLetterKeys.add(key);
                swipePoints.add(new YandexT9ProtoModels.TouchPoint(
                        Math.round(x), Math.round(y), 0, pointerId));
                // Always pass ACTION_DOWN through so Gboard displays native popup/highlight/haptics.
                return false;

            case SPACE: {
                boolean hasComposing;
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                    hasComposing = composingWord.length() > 0;
                    if (!hasComposing) {
                        autoInsertedTrailingSpace = false;
                        mayHaveUntrackedEditorPrefix = false;
                    }
                }
                if (!hasComposing) {
                    track.delegatedToStock = true;
                }
                return false;
            }

            case BACKSPACE: {
                boolean hasComposing;
                boolean hasUndo;
                boolean hideStaleBar = false;
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                    hasComposing = composingWord.length() > 0;
                    hasUndo = lastAutocorrection != null;
                    if (!hasComposing && !hasUndo) {
                        autoInsertedTrailingSpace = false;
                        mayHaveUntrackedEditorPrefix = true;
                        hideStaleBar = showingNextWordBar || pendingNeuroCorrected != null;
                        clearNextWordBarStateLocked();
                    }
                }
                if (!hasComposing && !hasUndo) {
                    if (hideStaleBar) {
                        ui.hideBar();
                    }
                    track.delegatedToStock = true;
                }
                return false;
            }

            case SHIFT:
                synchronized (stateLock) {
                    applyShiftTapLocked(layout, eventTimeMs);
                    layoutCacheDirty = true;
                }
                track.delegatedToStock = true;
                return false;

            case OTHER:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                }
                if (isClausePunctuation(key.primaryText) && hasPendingPunctuationState()) {
                    // Defer interception decision to ACTION_UP so long-press popups still work.
                    return false;
                }
                synchronized (stateLock) {
                    layoutCacheDirty = true;
                }
                finalizeComposingBeforeStockControlKey(editor);
                track.delegatedToStock = true;
                return false;

            case ENTER:
            default:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                    layoutCacheDirty = true;
                }
                finalizeComposingBeforeStockControlKey(editor);
                track.delegatedToStock = true;
                return false;
        }
    }

    private void applyShiftTapLocked(GboardKeyLayoutInspector.LayoutSnapshot layout,
            long eventTimeMs) {
        if (userCapsLock) {
            userCapsLock = false;
            userSingleShift = false;
            shiftConsumedWhileLayoutShifted = true;
            lastShiftTapEnabledShift = false;
            lastShiftTapTimeMs = 0L;
            return;
        }
        if (lastShiftTapEnabledShift
                && lastShiftTapTimeMs > 0L
                && (eventTimeMs - lastShiftTapTimeMs) >= 0L
                && (eventTimeMs - lastShiftTapTimeMs) <= DOUBLE_TAP_SHIFT_MS) {
            userCapsLock = true;
            userSingleShift = false;
            shiftConsumedWhileLayoutShifted = false;
            lastShiftTapEnabledShift = false;
            lastShiftTapTimeMs = 0L;
            return;
        }
        boolean autoShiftActive = layout != null && layout.shifted
                && !shiftConsumedWhileLayoutShifted
                && !userSingleShift;
        if (autoShiftActive || userSingleShift) {
            // Turning Shift/Auto-Shift OFF must NEVER seed a double-tap Caps Lock promotion.
            userSingleShift = false;
            shiftConsumedWhileLayoutShifted = true;
            lastShiftTapEnabledShift = false;
            lastShiftTapTimeMs = 0L;
        } else {
            userSingleShift = true;
            shiftConsumedWhileLayoutShifted = false;
            lastShiftTapEnabledShift = true;
            lastShiftTapTimeMs = eventTimeMs;
        }
    }

    private boolean handleActionPointerDown(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, int newPointerId, float newX, float newY, long eventTimeMs) {
        if (!gestureActive) {
            return false;
        }
        if (swiping || gestureConsumed) {
            return true;
        }

        // Multi-touch cancels single-finger swipe detection so fast two-thumb typing never swipes.
        visitedLetterKeys.clear();
        swipePoints.clear();

        // Rollover: commit any still-held earlier letter pointer in press order (matches Gboard's
        // native multi-touch rollover order) with ZERO ACTION_CANCEL!
        for (int i = 0; i < activePointers.size(); i++) {
            PointerTrack held = activePointers.get(i);
            if (!held.committedOnRollover && !held.delegatedToStock
                    && held.downKey != null
                    && held.downKey.kind == GboardKeyLayoutInspector.KeyKind.LETTER) {
                long elapsed = Math.max(0L, eventTimeMs - held.downTimeMs);
                if (elapsed < longPressTimeoutMs) {
                    held.committedOnRollover = true;
                    handleLetterTapOptimistic(
                            held.downKey, held.downX, held.downY, eventTimeMs, layout, editor);
                }
            }
        }

        GboardKeyLayoutInspector.KeyInfo secondKey = layout.findKeyAt(newX, newY);
        activePointerId = newPointerId;
        if (secondKey == null) {
            return false;
        }

        PointerTrack secondTrack = new PointerTrack(
                newPointerId, secondKey, newX, newY, eventTimeMs, layout.shifted);
        activePointers.add(secondTrack);

        switch (secondKey.kind) {
            case LETTER:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                }
                return false;

            case SPACE: {
                boolean hasComposing;
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                    hasComposing = composingWord.length() > 0;
                    if (!hasComposing) {
                        autoInsertedTrailingSpace = false;
                        mayHaveUntrackedEditorPrefix = false;
                    }
                }
                if (!hasComposing) {
                    secondTrack.delegatedToStock = true;
                }
                return false;
            }

            case BACKSPACE: {
                boolean hasComposing;
                boolean hasUndo;
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                    hasComposing = composingWord.length() > 0;
                    hasUndo = lastAutocorrection != null;
                    if (!hasComposing && !hasUndo) {
                        mayHaveUntrackedEditorPrefix = true;
                    }
                }
                if (!hasComposing && !hasUndo) {
                    secondTrack.delegatedToStock = true;
                }
                return false;
            }

            case SHIFT:
                synchronized (stateLock) {
                    applyShiftTapLocked(layout, eventTimeMs);
                    layoutCacheDirty = true;
                }
                secondTrack.delegatedToStock = true;
                return false;

            case OTHER:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                }
                if (isClausePunctuation(secondKey.primaryText) && hasPendingPunctuationState()) {
                    return false;
                }
                synchronized (stateLock) {
                    layoutCacheDirty = true;
                }
                finalizeComposingBeforeStockControlKey(editor);
                secondTrack.delegatedToStock = true;
                return false;

            case ENTER:
            default:
                synchronized (stateLock) {
                    lastShiftTapTimeMs = 0L;
                    lastShiftTapEnabledShift = false;
                    layoutCacheDirty = true;
                }
                finalizeComposingBeforeStockControlKey(editor);
                secondTrack.delegatedToStock = true;
                return false;
        }
    }

    private boolean handleActionMove(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, int pointerId, float x, float y, long eventTimeMs) {
        if (!gestureActive) {
            return false;
        }
        if (swiping) {
            PointerTrack track = findPointerTrack(pointerId);
            long downTime = track != null ? track.downTimeMs : gestureDownTimeMs;
            long elapsed = Math.max(0L, eventTimeMs - downTime);
            appendSwipePoint(x, y, elapsed, pointerId);
            List<YandexT9ProtoModels.TouchPoint> trailSnapshot = new ArrayList<>(swipePoints);
            ui.updateSwipeTrail(trailSnapshot);
            if (pointerId == activePointerId || activePointerId < 0) {
                GboardKeyLayoutInspector.KeyInfo currentLetter = layout.findLetterKeyAt(x, y);
                if (currentLetter != null) {
                    visitedLetterKeys.add(currentLetter);
                }
                maybeEnqueueSwipePreview(layout, editor, x, y, eventTimeMs, trailSnapshot);
            }
            return true;
        }
        if (gestureConsumed) {
            return true;
        }

        PointerTrack track = findPointerTrack(pointerId);
        if (track == null || track.delegatedToStock || track.committedOnRollover
                || track.downKey == null) {
            return false;
        }

        long elapsed = Math.max(0L, eventTimeMs - track.downTimeMs);
        float dx = x - track.downX;
        float dy = y - track.downY;
        float dist = (float) Math.hypot(dx, dy);

        if (track.downKey.kind == GboardKeyLayoutInspector.KeyKind.SPACE) {
            if ((Math.abs(dx) > touchSlopPx && Math.abs(dx) > Math.abs(dy))
                    || elapsed >= longPressTimeoutMs) {
                // Delegate to preserve Spacebar Cursor Trackpad and language switcher long-press.
                synchronized (stateLock) {
                    wordGeneration++;
                    resetComposingStateLocked();
                    mayHaveUntrackedEditorPrefix = true;
                    clearNextWordBarStateLocked();
                    lastAutocorrection = null;
                    autoInsertedTrailingSpace = false;
                    layoutCacheDirty = true;
                    stateLock.notifyAll();
                }
                clearPendingWordQueryOnly();
                ui.onComposingWordUpdatedOnUiThread("");
                ui.hideBar();
                track.delegatedToStock = true;
            }
            return false;
        }

        if (track.downKey.kind == GboardKeyLayoutInspector.KeyKind.BACKSPACE) {
            if (dist > touchSlopPx || elapsed >= longPressTimeoutMs) {
                // Delegate to preserve swipe-to-delete and hold-to-repeat Backspace.
                synchronized (stateLock) {
                    wordGeneration++;
                    resetComposingStateLocked();
                    mayHaveUntrackedEditorPrefix = true;
                    clearNextWordBarStateLocked();
                    lastAutocorrection = null;
                    autoInsertedTrailingSpace = false;
                    stateLock.notifyAll();
                }
                clearPendingWordQueryOnly();
                ui.onComposingWordUpdatedOnUiThread("");
                ui.hideBar();
                track.delegatedToStock = true;
            }
            return false;
        }

        if (track.downKey.kind == GboardKeyLayoutInspector.KeyKind.OTHER
                && isClausePunctuation(track.downKey.primaryText)) {
            if (dist > touchSlopPx || elapsed >= longPressTimeoutMs) {
                finalizeComposingBeforeStockControlKey(editor, false);
                track.delegatedToStock = true;
            }
            return false;
        }

        if (track.downKey.kind != GboardKeyLayoutInspector.KeyKind.LETTER) {
            track.delegatedToStock = true;
            return false;
        }

        if (elapsed >= longPressTimeoutMs) {
            // Preserve Gboard Long-Press Editing Shortcuts and popup accents (e.g. 'е'->'ё').
            finalizeComposingBeforeStockControlKey(editor, true);
            track.delegatedToStock = true;
            return false;
        }

        // Buffer pre-threshold single-finger letter drags (cleared on multi-touch/cancel) so the
        // initial swipe trajectory preserves exact (x, y) points from ACTION_DOWN onwards.
        if (activePointers.size() == 1) {
            boolean swipeReady = settings.isSwipeEnabled()
                    && engine != null && engine.isLocaleReadyFast(layout.locale);
            if (swipeReady) {
                appendSwipePoint(x, y, elapsed, pointerId);
            }
            GboardKeyLayoutInspector.KeyInfo currentLetter = layout.findLetterKeyAt(x, y);
            if (currentLetter != null) {
                visitedLetterKeys.add(currentLetter);
            }
            float swipeThreshold = layout.mostCommonKeyWidth * SWIPE_DISTANCE_KEY_WIDTH_FACTOR;
            if (visitedLetterKeys.size() >= 2 && dist > swipeThreshold) {
                if (swipeReady) {
                    synchronized (stateLock) {
                        swiping = true;
                        swipeGestureGen++;
                        swipePreviewShown = false;
                    }
                    gestureConsumed = true;
                    ui.dispatchSyntheticCancel(gestureDownTimeMs);
                    List<YandexT9ProtoModels.TouchPoint> trailSnapshot =
                            new ArrayList<>(swipePoints);
                    ui.updateSwipeTrail(trailSnapshot);
                    if (trailSnapshot.size() >= MIN_SWIPE_PREVIEW_POINTS) {
                        enqueueSwipePreview(layout, editor, x, y, eventTimeMs, trailSnapshot);
                    }
                    return true;
                }
                // Cold-start / disabled-swipe fallback: hand off the drag to stock Gboard and
                // prevent ACTION_UP from committing the starting letter as an accidental tap.
                // Preserve untracked-prefix reconciliation (true) in case stock commits a letter.
                finalizeComposingBeforeStockControlKey(editor, true);
                swipePoints.clear();
                visitedLetterKeys.clear();
                track.delegatedToStock = true;
                return false;
            }
        }

        return false;
    }

    private boolean handleActionUp(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, int pointerId, float x, float y,
            long eventTimeMs, boolean isFinalUp) {
        if (!gestureActive) {
            if (isFinalUp) {
                resetGestureAndTrail(false);
            }
            return false;
        }

        boolean wasSwiping = swiping;
        boolean wasConsumed = gestureConsumed;
        long cancelDownTime = gestureDownTimeMs;

        if (wasSwiping) {
            if (!isFinalUp && pointerId != activePointerId) {
                removePointerTrack(pointerId);
                return true;
            }
            PointerTrack track = removePointerTrack(pointerId);
            long downTime = track != null ? track.downTimeMs : gestureDownTimeMs;
            long elapsed = Math.max(0L, eventTimeMs - downTime);
            List<YandexT9ProtoModels.TouchPoint> collectedSwipe = new ArrayList<>(swipePoints);
            int rx = Math.round(x);
            int ry = Math.round(y);
            int clampedElapsed = (int) Math.min(Integer.MAX_VALUE, elapsed);
            if (!collectedSwipe.isEmpty()) {
                YandexT9ProtoModels.TouchPoint prev =
                        collectedSwipe.get(collectedSwipe.size() - 1);
                if (clampedElapsed < prev.timestampMs) {
                    clampedElapsed = prev.timestampMs;
                }
                boolean isDuplicateTail =
                        collectedSwipe.size() >= 2 && rx == prev.x && ry == prev.y;
                if (!isDuplicateTail && collectedSwipe.size() < MAX_SWIPE_POINTS + 1) {
                    collectedSwipe.add(new YandexT9ProtoModels.TouchPoint(
                            rx, ry, clampedElapsed, pointerId));
                }
            } else {
                collectedSwipe.add(new YandexT9ProtoModels.TouchPoint(
                        rx, ry, clampedElapsed, pointerId));
            }
            boolean shiftedAtStart = swipeStartedShifted;
            if (isFinalUp) {
                // Keep swipePreviewShown=true across ACTION_UP so any early abort in executeSwipe
                // or subsequent cancel still cleans up the passive preview bar with zero flicker.
                resetGestureAndTrail(false, false);
            } else {
                synchronized (stateLock) {
                    swiping = false;
                    swipeGestureGen++;
                }
                swipePoints.clear();
                visitedLetterKeys.clear();
                clearPendingSwipePreview();
                ui.clearSwipeTrail();
            }
            handleSwipeFinishedAsync(collectedSwipe, shiftedAtStart, layout, editor);
            return true;
        }

        PointerTrack track = removePointerTrack(pointerId);
        updateActivePointerAfterRemoval();

        if (wasConsumed) {
            if (isFinalUp) {
                resetGestureAndTrail(false);
            }
            return true;
        }

        if (track == null || track.delegatedToStock || track.committedOnRollover
                || track.downKey == null) {
            if (isFinalUp) {
                resetGestureAndTrail(false);
            }
            return false;
        }

        long elapsed = Math.max(0L, eventTimeMs - track.downTimeMs);
        if (elapsed >= longPressTimeoutMs) {
            finalizeComposingBeforeStockControlKey(
                    editor, track.downKey.kind == GboardKeyLayoutInspector.KeyKind.LETTER);
            if (isFinalUp) {
                resetGestureAndTrail(false);
            }
            return false;
        }

        GboardKeyLayoutInspector.KeyInfo key = track.downKey;
        if (isFinalUp) {
            resetGestureAndTrail(false);
        }

        if (key.kind == GboardKeyLayoutInspector.KeyKind.LETTER) {
            // Zero-lag pass-through: resolve release key, update RAM state, enqueue async query!
            GboardKeyLayoutInspector.KeyInfo releaseKey = layout.findKeyAt(x, y);
            boolean useReleaseKey = releaseKey != null
                    && releaseKey.kind == GboardKeyLayoutInspector.KeyKind.LETTER;
            GboardKeyLayoutInspector.KeyInfo effectiveKey = useReleaseKey ? releaseKey : key;
            float tapX = useReleaseKey ? x : track.downX;
            float tapY = useReleaseKey ? y : track.downY;
            handleLetterTapOptimistic(effectiveKey, tapX, tapY, eventTimeMs, layout, editor);
            return false;
        }

        if (key.kind == GboardKeyLayoutInspector.KeyKind.SPACE) {
            boolean consumed = handleSpaceTap(layout, editor, cancelDownTime);
            if (consumed && !isFinalUp) {
                gestureConsumed = true;
            }
            return consumed;
        }

        if (key.kind == GboardKeyLayoutInspector.KeyKind.BACKSPACE) {
            boolean consumed = handleBackspaceTap(layout, editor, cancelDownTime);
            if (consumed && !isFinalUp) {
                gestureConsumed = true;
            }
            return consumed;
        }

        if (key.kind == GboardKeyLayoutInspector.KeyKind.OTHER
                && isClausePunctuation(key.primaryText)) {
            boolean consumed = handleClausePunctuationTap(
                    key.primaryText, layout, editor, cancelDownTime);
            if (consumed && !isFinalUp) {
                gestureConsumed = true;
            }
            return consumed;
        }

        return false;
    }

    private PointerTrack findPointerTrack(int pointerId) {
        for (int i = 0; i < activePointers.size(); i++) {
            PointerTrack track = activePointers.get(i);
            if (track.pointerId == pointerId) {
                return track;
            }
        }
        return null;
    }

    private PointerTrack removePointerTrack(int pointerId) {
        for (int i = 0; i < activePointers.size(); i++) {
            PointerTrack track = activePointers.get(i);
            if (track.pointerId == pointerId) {
                return activePointers.remove(i);
            }
        }
        return null;
    }

    private void updateActivePointerAfterRemoval() {
        if (activePointers.isEmpty()) {
            activePointerId = -1;
        } else {
            activePointerId = activePointers.get(activePointers.size() - 1).pointerId;
        }
    }

    private boolean hasPendingPunctuationState() {
        synchronized (stateLock) {
            return composingWord.length() > 0 || autoInsertedTrailingSpace;
        }
    }

    /**
     * Optimistically appends a tapped letter to in-memory composing state and schedules a
     * coalescing async T9 query on {@code YandexT9-QueryWorker}. Runs in {@code < 0.02ms} on the
     * Main UI thread with zero JNI and zero Binder IPC (except when separating after an intercepted
     * swipe word).
     */
    private void handleLetterTapOptimistic(GboardKeyLayoutInspector.KeyInfo key, float x, float y,
            long eventTimeMs, GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor) {
        String rawCh = key.primaryText;
        if (rawCh == null || rawCh.isEmpty()) {
            if (key.charCode <= 0) {
                return;
            }
            rawCh = new String(Character.toChars(key.charCode));
        }

        // If user just swiped a word and starts typing a new word without Space, insert a
        // separating space before returning false so Gboard commits the new letter after it.
        String prevSwipedToCommit = null;
        String prevWordForSwipe = "";
        synchronized (stateLock) {
            if (composingWasSwipe && composingWord.length() > 0) {
                prevSwipedToCommit = composingWord.toString();
                prevWordForSwipe = lastPrevWord;
                wordGeneration++;
                resetComposingStateLocked();
                mayHaveUntrackedEditorPrefix = false;
            }
        }
        if (prevSwipedToCommit != null) {
            editor.finishComposingText();
            if (needsLeadingSpaceBeforeWord(safeTextBeforeCursor(editor, 8))) {
                editor.commitText(" ", 1);
            }
            enqueueAcceptedWord(layout.locale, "", prevSwipedToCommit, prevWordForSwipe,
                    true, true, true);
        }

        String typedNow;
        List<YandexT9ProtoModels.TouchPoint> tapPointsSnapshot;
        String pkgName;
        int capMode;
        boolean suppressAc;
        boolean startingNewWord;
        boolean allowUntrackedPrefix = false;
        boolean isSecondTapReverify = false;
        boolean hadPrefixAttached;
        long sessionGen;
        long currentWordGen;
        long currentComposingSeq;

        synchronized (stateLock) {
            startingNewWord = composingWord.length() == 0;
            boolean layoutShifted = layout.shifted || key.uppercase;
            boolean fieldCapChars = activeEditorField != null && activeEditorField.isCapCharacters();
            boolean fieldCapWords = activeEditorField != null && activeEditorField.isCapWords();
            boolean effectiveUppercase;

            if (!layoutShifted) {
                userSingleShift = false;
                userCapsLock = false;
                shiftConsumedWhileLayoutShifted = false;
                lastShiftTapEnabledShift = false;
                effectiveUppercase = fieldCapChars;
            } else if (userCapsLock || fieldCapChars) {
                effectiveUppercase = true;
            } else if (userSingleShift) {
                effectiveUppercase = true;
                userSingleShift = false;
                shiftConsumedWhileLayoutShifted = true;
            } else if (startingNewWord) {
                if (!shiftConsumedWhileLayoutShifted || fieldCapWords) {
                    effectiveUppercase = true;
                    shiftConsumedWhileLayoutShifted = true;
                } else {
                    effectiveUppercase = false;
                }
            } else {
                // Single-shot shift (or auto-shift) already capitalized letter #1; lowercase 2nd+.
                effectiveUppercase = false;
            }

            String committedChar = resolveCasedLetter(rawCh, key.charCode, effectiveUppercase);

            if (startingNewWord) {
                wordGeneration++;
                composingStartTimeMs = eventTimeMs;
                composingTapPoints.clear();
                editorPrefixAttached = false;
                reverifyPrefixOnNextTap = false;
                allowUntrackedPrefix = mayHaveUntrackedEditorPrefix;
                mayHaveUntrackedEditorPrefix = false;
                suppressAutocorrectForCurrentWord = false;
            } else if (reverifyPrefixOnNextTap) {
                isSecondTapReverify = true;
                reverifyPrefixOnNextTap = false;
            }
            clearNextWordBarStateLocked();
            autoInsertedTrailingSpace = false;
            lastAutocorrection = null;
            composingWord.append(committedChar);
            if (!editorPrefixAttached) {
                int relMs = (int) Math.max(0L, Math.min(Integer.MAX_VALUE,
                        eventTimeMs - composingStartTimeMs));
                composingTapPoints.add(new YandexT9ProtoModels.TouchPoint(
                        Math.round(x), Math.round(y), relMs, 0));
            }

            composingSeq++;
            sessionGen = sessionGeneration;
            currentWordGen = wordGeneration;
            currentComposingSeq = composingSeq;
            typedNow = composingWord.toString();
            tapPointsSnapshot = (!editorPrefixAttached
                    && composingTapPoints.size() == typedNow.length())
                    ? new ArrayList<>(composingTapPoints)
                    : Collections.<YandexT9ProtoModels.TouchPoint>emptyList();
            pkgName = activeEditorField != null ? activeEditorField.packageName : "";
            capMode = computeCapMode(typedNow, userCapsLock || fieldCapChars);
            suppressAc = suppressAutocorrectForCurrentWord;
            hadPrefixAttached = editorPrefixAttached;
            lastComposingEditMonotonicMs = monotonicClock.nowMs();
        }

        // Synchronously clear stale stock center text & sync live composing word BEFORE returning
        // false to Gboard, preventing a 120Hz VSYNC race with async bindCandidates().
        ui.onComposingWordUpdatedOnUiThread(typedNow);
        enqueueCoalescingQuery(sessionGen, currentWordGen, currentComposingSeq,
                layout.locale, typedNow, tapPointsSnapshot, pkgName, capMode,
                suppressAc, startingNewWord || isSecondTapReverify,
                allowUntrackedPrefix, isSecondTapReverify, hadPrefixAttached, editor);
    }

    /**
     * Handles Space {@code ACTION_UP}: performs a bounded {@link #FAST_SPACE_WAIT_MS} micro-wait
     * when a query for the current word is still in flight, then passes Space through natively to
     * Gboard unless Yandex T9 autocorrects or stock Gboard's center candidate would mutate the word.
     *
     * @return {@code true} if Space was intercepted, {@code false} to pass through to Gboard.
     */
    private boolean handleSpaceTap(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, long cancelDownTime) {
        String rawWord;
        boolean wasSwipe;
        String prevWord;
        String pkgName;
        String candidate0;
        boolean confirmedRawWord;
        long targetWordGen;
        long targetSeq;

        synchronized (stateLock) {
            if (composingWord.length() == 0) {
                autoInsertedTrailingSpace = false;
                return false;
            }
            targetWordGen = wordGeneration;
            targetSeq = composingSeq;
            awaitCurrentComposingQueryLocked(sessionGeneration, targetWordGen, targetSeq);

            if (composingWord.length() == 0) {
                autoInsertedTrailingSpace = false;
                return false;
            }
            rawWord = composingWord.toString();
            wasSwipe = composingWasSwipe;
            prevWord = lastPrevWord;
            pkgName = activeEditorField != null ? activeEditorField.packageName : "";
            candidate0 = resolveAutocorrectCandidateLocked();
            confirmedRawWord = isConfirmedSuggestionInLastResultLocked(rawWord);
        }

        String stockCenter = ui.getNativeCenterCandidateText();
        boolean yandexAutocorrects = (candidate0 != null);
        boolean stockWouldMutate = (stockCenter != null && !stockCenter.isEmpty()
                && !stockCenter.equalsIgnoreCase(rawWord));
        String committed = yandexAutocorrects ? candidate0 : rawWord;
        boolean fromEngineSuggestion = yandexAutocorrects || wasSwipe;

        long sessionGen;
        long nextWordGen;
        synchronized (stateLock) {
            wordGeneration++;
            sessionGen = sessionGeneration;
            nextWordGen = wordGeneration;
            resetComposingStateLocked();
            mayHaveUntrackedEditorPrefix = false;
            autoInsertedTrailingSpace = false;
            lastCommitMonotonicMs = monotonicClock.nowMs();
            if (yandexAutocorrects) {
                lastAutocorrection = new AutocorrectionUndo(
                        rawWord, committed, " ", committed.length() + 1);
            } else {
                lastAutocorrection = null;
            }
            stateLock.notifyAll();
        }
        ui.onComposingWordUpdatedOnUiThread("");

        if (!yandexAutocorrects && !stockWouldMutate) {
            // Native Space pass-through: ZERO ACTION_CANCEL, ZERO Binder IPC on UI thread!
            enqueueAcceptedWord(layout.locale, rawWord, committed, prevWord, wasSwipe,
                    fromEngineSuggestion, confirmedRawWord);
            enqueuePostCommit(sessionGen, nextWordGen, layout.locale, pkgName, editor,
                    true, true, true, null, null);
            return false;
        }

        // Intercept Space to apply Yandex autocorrect or prevent stock Delight5 mutation.
        ui.dispatchSyntheticCancel(cancelDownTime);
        if (yandexAutocorrects) {
            AutocorrectCommitOutcome outcome =
                    applyAutocorrectOrPreserveWord(editor, rawWord, committed, " ");
            if (outcome.replaced) {
                committed = outcome.committedWord;
                if (!outcome.originalWord.equals(rawWord)
                        || !outcome.committedWord.equals(candidate0)) {
                    synchronized (stateLock) {
                        if (lastAutocorrection != null
                                && candidate0.equals(lastAutocorrection.committedWord)) {
                            lastAutocorrection = new AutocorrectionUndo(
                                    outcome.originalWord, outcome.committedWord, " ",
                                    outcome.committedWord.length() + 1);
                        }
                    }
                }
            } else {
                synchronized (stateLock) {
                    lastAutocorrection = null;
                }
                committed = outcome.originalWord;
                fromEngineSuggestion = false;
            }
        } else {
            // Preserve correctly spelled word in place without delete+rewrite!
            commitDelimiterPreservingWord(editor, " ");
        }

        boolean confirmedCommitted = confirmedRawWord && committed.equalsIgnoreCase(rawWord);
        enqueueAcceptedWord(layout.locale, rawWord, committed, prevWord, wasSwipe,
                fromEngineSuggestion, confirmedCommitted);
        enqueuePostCommit(sessionGen, nextWordGen, layout.locale, pkgName, editor,
                true, true, false, null, null);
        return true;
    }

    /**
     * Handles Backspace {@code ACTION_UP}:
     * <ul>
     *   <li>Pending Yandex autocorrect undo -> intercept, restore raw word, async query.</li>
     *   <li>Just-swiped composing word -> intercept, delete entire swiped word.</li>
     *   <li>Ordinary composing Backspace -> pass through natively ({@code return false}), pop 1
     *       codepoint in RAM, enqueue async query (or next-word / hideBar if now empty).</li>
     *   <li>Non-composing Backspace -> pass through natively ({@code return false}).</li>
     * </ul>
     */
    private boolean handleBackspaceTap(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, long cancelDownTime) {
        AutocorrectionUndo undo;
        synchronized (stateLock) {
            undo = lastAutocorrection;
        }

        if (undo != null) {
            String expected = undo.committedWord + undo.trailingText;
            if (canUndoLastAutocorrection(editor)) {
                ui.dispatchSyntheticCancel(cancelDownTime);
                if (replaceEditorSuffix(editor, expected, undo.rawWord)) {
                    String pkgName;
                    int capMode;
                    long sessionGen;
                    long currentWordGen;
                    long currentComposingSeq;
                    synchronized (stateLock) {
                        wordGeneration++;
                        lastAutocorrection = null;
                        autoInsertedTrailingSpace = false;
                        clearNextWordBarStateLocked();
                        composingWord.setLength(0);
                        composingWord.append(undo.rawWord);
                        composingAfterSuffix = "";
                        composingTapPoints.clear();
                        composingWasSwipe = false;
                        editorPrefixAttached = !undo.rawWord.isEmpty();
                        reverifyPrefixOnNextTap = false;
                        mayHaveUntrackedEditorPrefix = false;
                        suppressAutocorrectForCurrentWord = true;
                        composingSeq++;
                        sessionGen = sessionGeneration;
                        currentWordGen = wordGeneration;
                        currentComposingSeq = composingSeq;
                        pkgName = activeEditorField != null ? activeEditorField.packageName : "";
                        boolean fieldCapChars = activeEditorField != null
                                && activeEditorField.isCapCharacters();
                        capMode = computeCapMode(undo.rawWord, userCapsLock || fieldCapChars);
                        lastComposingEditMonotonicMs = monotonicClock.nowMs();
                        stateLock.notifyAll();
                    }
                    ui.onComposingWordUpdatedOnUiThread(undo.rawWord);
                    enqueueCoalescingQuery(sessionGen, currentWordGen, currentComposingSeq,
                            layout.locale, undo.rawWord,
                            Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                            pkgName, capMode, true, true, false, false,
                            !undo.rawWord.isEmpty(), editor);
                    return true;
                }
            }

            // Editor diverged externally from undo target: clear stale undo and pass through!
            boolean hasComposing;
            synchronized (stateLock) {
                lastAutocorrection = null;
                autoInsertedTrailingSpace = false;
                hasComposing = composingWord.length() > 0;
                if (!hasComposing) {
                    clearNextWordBarStateLocked();
                }
            }
            if (!hasComposing) {
                ui.hideBar();
                return false;
            }
        }

        boolean wasSwipe;
        String prevComposing;
        String remaining;
        List<YandexT9ProtoModels.TouchPoint> tapPointsSnapshot;
        String pkgName;
        int capMode = CAP_MODE_LOWER;
        boolean suppressAc = false;
        boolean hadPrefixAttached = false;
        long sessionGen;
        long currentWordGen;
        long currentComposingSeq;

        synchronized (stateLock) {
            wasSwipe = composingWasSwipe;
            prevComposing = composingWord.toString();
            pkgName = activeEditorField != null ? activeEditorField.packageName : "";
            autoInsertedTrailingSpace = false;
            if (wasSwipe && composingWord.length() > 0) {
                wordGeneration++;
                resetComposingStateLocked();
                remaining = "";
                tapPointsSnapshot = Collections.emptyList();
                sessionGen = sessionGeneration;
                currentWordGen = wordGeneration;
                currentComposingSeq = composingSeq;
                stateLock.notifyAll();
            } else if (composingWord.length() > 0) {
                int lastCpStart = composingWord.offsetByCodePoints(composingWord.length(), -1);
                composingWord.delete(lastCpStart, composingWord.length());
                if (!composingTapPoints.isEmpty()) {
                    composingTapPoints.remove(composingTapPoints.size() - 1);
                }
                remaining = composingWord.toString();
                if (remaining.isEmpty()) {
                    wordGeneration++;
                    resetComposingStateLocked();
                    mayHaveUntrackedEditorPrefix = true;
                    lastCommitMonotonicMs = monotonicClock.nowMs();
                    tapPointsSnapshot = Collections.emptyList();
                } else {
                    composingSeq++;
                    tapPointsSnapshot = (!editorPrefixAttached
                            && composingTapPoints.size() == remaining.length())
                            ? new ArrayList<>(composingTapPoints)
                            : Collections.<YandexT9ProtoModels.TouchPoint>emptyList();
                    boolean fieldCapChars = activeEditorField != null
                            && activeEditorField.isCapCharacters();
                    capMode = computeCapMode(remaining, userCapsLock || fieldCapChars);
                    suppressAc = suppressAutocorrectForCurrentWord;
                    hadPrefixAttached = editorPrefixAttached;
                    lastComposingEditMonotonicMs = monotonicClock.nowMs();
                }
                sessionGen = sessionGeneration;
                currentWordGen = wordGeneration;
                currentComposingSeq = composingSeq;
                stateLock.notifyAll();
            } else {
                mayHaveUntrackedEditorPrefix = true;
                clearNextWordBarStateLocked();
                return false;
            }
        }

        if (wasSwipe) {
            ui.dispatchSyntheticCancel(cancelDownTime);
            ui.onComposingWordUpdatedOnUiThread("");
            if (!replaceEditorSuffix(editor, prevComposing, "")) {
                editor.finishComposingText();
                editor.deleteSurroundingText(1, 0);
            }
            synchronized (stateLock) {
                lastCommitMonotonicMs = monotonicClock.nowMs();
            }
            enqueuePostCommit(sessionGen, currentWordGen, layout.locale, pkgName, editor,
                    true, false, false, null, null);
            return true;
        }

        // Ordinary composing Backspace: sync bridge BEFORE returning false to Gboard!
        // Keep needContextRefresh=false so the worker reuses cached ContextWindow + afterSuffix
        // without racing Gboard's async Backspace deletion in the host editor.
        ui.onComposingWordUpdatedOnUiThread(remaining);
        if (remaining.isEmpty()) {
            enqueuePostCommit(sessionGen, currentWordGen, layout.locale, pkgName, editor,
                    true, false, false, prevComposing, null);
        } else {
            enqueueCoalescingQuery(sessionGen, currentWordGen, currentComposingSeq,
                    layout.locale, remaining, tapPointsSnapshot, pkgName, capMode,
                    suppressAc, false, false, false, hadPrefixAttached, editor);
        }
        return false;
    }

    /**
     * Handles clause-ending punctuation ({@code . , ! ? : ;}) with the same bounded 15ms
     * micro-wait as Space, preserving ellipsis ({@code ...}) and native pass-through when no
     * autocorrection or auto-space stripping is needed.
     */
    private boolean handleClausePunctuationTap(String punct,
            GboardKeyLayoutInspector.LayoutSnapshot layout, TextEditorPort editor,
            long cancelDownTime) {
        String rawWord = "";
        boolean wasSwipe = false;
        String prevWord = "";
        String pkgName = "";
        String candidate0 = null;
        boolean confirmedRawWord = false;
        boolean hasComposing;
        boolean checkAutoSpace = false;

        synchronized (stateLock) {
            hasComposing = composingWord.length() > 0;
            if (hasComposing) {
                awaitCurrentComposingQueryLocked(sessionGeneration, wordGeneration, composingSeq);
                hasComposing = composingWord.length() > 0;
            }
            if (hasComposing) {
                rawWord = composingWord.toString();
                wasSwipe = composingWasSwipe;
                prevWord = lastPrevWord;
                pkgName = activeEditorField != null ? activeEditorField.packageName : "";
                candidate0 = resolveAutocorrectCandidateLocked();
                confirmedRawWord = isConfirmedSuggestionInLastResultLocked(rawWord);
            } else if (autoInsertedTrailingSpace) {
                checkAutoSpace = true;
                pkgName = activeEditorField != null ? activeEditorField.packageName : "";
            }
        }

        if (hasComposing) {
            String stockCenter = ui.getNativeCenterCandidateText();
            boolean yandexAutocorrects = (candidate0 != null);
            boolean stockWouldMutate = (stockCenter != null && !stockCenter.isEmpty()
                    && !stockCenter.equalsIgnoreCase(rawWord));
            String committed = yandexAutocorrects ? candidate0 : rawWord;
            boolean fromEngineSuggestion = yandexAutocorrects || wasSwipe;

            long sessionGen;
            long nextWordGen;
            synchronized (stateLock) {
                wordGeneration++;
                sessionGen = sessionGeneration;
                nextWordGen = wordGeneration;
                resetComposingStateLocked();
                mayHaveUntrackedEditorPrefix = false;
                clearNextWordBarStateLocked();
                autoInsertedTrailingSpace = false;
                lastCommitMonotonicMs = monotonicClock.nowMs();
                if (yandexAutocorrects) {
                    lastAutocorrection = new AutocorrectionUndo(
                            rawWord, committed, punct, committed.length() + punct.length());
                } else {
                    lastAutocorrection = null;
                }
                stateLock.notifyAll();
            }
            ui.onComposingWordUpdatedOnUiThread("");

            if (!yandexAutocorrects && !stockWouldMutate) {
                ui.hideBar();
                enqueueAcceptedWord(layout.locale, rawWord, committed, prevWord, wasSwipe,
                        fromEngineSuggestion, confirmedRawWord);
                enqueuePostCommit(sessionGen, nextWordGen, layout.locale, pkgName, editor,
                        false, true, false, null, punct);
                return false;
            }

            ui.dispatchSyntheticCancel(cancelDownTime);
            if (yandexAutocorrects) {
                AutocorrectCommitOutcome outcome =
                        applyAutocorrectOrPreserveWord(editor, rawWord, committed, punct);
                if (outcome.replaced) {
                    committed = outcome.committedWord;
                    if (!outcome.originalWord.equals(rawWord)
                            || !outcome.committedWord.equals(candidate0)) {
                        synchronized (stateLock) {
                            if (lastAutocorrection != null
                                    && candidate0.equals(lastAutocorrection.committedWord)) {
                                lastAutocorrection = new AutocorrectionUndo(
                                        outcome.originalWord, outcome.committedWord, punct,
                                        outcome.committedWord.length() + punct.length());
                            }
                        }
                    }
                } else {
                    synchronized (stateLock) {
                        lastAutocorrection = null;
                    }
                    committed = outcome.originalWord;
                    fromEngineSuggestion = false;
                }
            } else {
                // Preserve correctly spelled word in place without delete+rewrite!
                commitDelimiterPreservingWord(editor, punct);
            }
            boolean confirmedCommitted = confirmedRawWord && committed.equalsIgnoreCase(rawWord);
            enqueueAcceptedWord(layout.locale, rawWord, committed, prevWord, wasSwipe,
                    fromEngineSuggestion, confirmedCommitted);
            ui.hideBar();
            enqueuePostCommit(sessionGen, nextWordGen, layout.locale, pkgName, editor,
                    false, true, false, null, null);
            return true;
        }

        if (checkAutoSpace) {
            boolean endsWithSpace = safeTextBeforeCursor(editor, 2).toString().endsWith(" ");
            long sessionGen;
            long nextWordGen;
            synchronized (stateLock) {
                wordGeneration++;
                sessionGen = sessionGeneration;
                nextWordGen = wordGeneration;
                clearNextWordBarStateLocked();
                autoInsertedTrailingSpace = false;
                lastAutocorrection = null;
                lastCommitMonotonicMs = monotonicClock.nowMs();
                stateLock.notifyAll();
            }
            if (endsWithSpace) {
                ui.dispatchSyntheticCancel(cancelDownTime);
                if (!replaceEditorSuffix(editor, " ", punct)) {
                    editor.finishComposingText();
                    editor.commitText(punct, 1);
                }
                ui.hideBar();
                enqueuePostCommit(sessionGen, nextWordGen, layout.locale, pkgName, editor,
                        false, true, false, null, null);
                return true;
            }
        }

        return false;
    }

    private void handleSwipeFinishedAsync(List<YandexT9ProtoModels.TouchPoint> points,
            boolean shiftedAtStart, GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor) {
        if (points == null || points.size() < 2) {
            hideOrphanedSwipePreviewIfNeeded();
            return;
        }

        String prevComposing = null;
        boolean prevWasSwipe = false;
        String prevWord = "";
        long sessionGen;
        long swipeWordGen;
        boolean fieldCapChars;
        boolean fieldCapWords;
        boolean capsLockSnapshot;
        boolean singleShiftSnapshot;
        boolean shiftConsumedSnapshot;
        String pkgName;

        synchronized (stateLock) {
            if (composingWord.length() > 0) {
                prevComposing = composingWord.toString();
                prevWasSwipe = composingWasSwipe;
                prevWord = lastPrevWord;
            }
            wordGeneration++;
            sessionGen = sessionGeneration;
            swipeWordGen = wordGeneration;
            resetComposingStateLocked();
            clearNextWordBarStateLocked();
            autoInsertedTrailingSpace = false;
            lastAutocorrection = null;
            fieldCapChars = activeEditorField != null && activeEditorField.isCapCharacters();
            fieldCapWords = activeEditorField != null && activeEditorField.isCapWords();
            capsLockSnapshot = userCapsLock;
            singleShiftSnapshot = userSingleShift;
            shiftConsumedSnapshot = shiftConsumedWhileLayoutShifted;
            pkgName = activeEditorField != null ? activeEditorField.packageName : "";
            stateLock.notifyAll();
        }

        // Only learn the previous word automatically on chained swipes; never learn abandoned
        // partial tap fragments when the user switches mid-word into a swipe gesture.
        if (prevComposing != null && prevWasSwipe) {
            enqueueAcceptedWord(layout.locale, prevComposing, prevComposing, prevWord,
                    true, true, true);
        }

        PendingSwipe task = new PendingSwipe(
                sessionGen,
                swipeWordGen,
                layout.locale,
                points,
                shiftedAtStart,
                fieldCapChars,
                fieldCapWords,
                capsLockSnapshot,
                singleShiftSnapshot,
                shiftConsumedSnapshot,
                pkgName,
                editor);
        synchronized (queryLock) {
            pendingQuery = null;
            pendingSwipePreview = null;
            pendingPostCommit = null;
            pendingSwipe = task;
        }
        scheduleWorkerDrain();
    }

    private void awaitCurrentComposingQueryLocked(long expectedSessionGen,
            long expectedWordGen, long targetSeq) {
        if (fastSpaceWaitMs <= 0L || completedComposingSeq >= targetSeq) {
            return;
        }
        long deadlineNs = System.nanoTime() + (fastSpaceWaitMs * 1_000_000L);
        while (completedComposingSeq < targetSeq
                && sessionGeneration == expectedSessionGen
                && wordGeneration == expectedWordGen
                && composingWord.length() > 0) {
            long remainingNs = deadlineNs - System.nanoTime();
            if (remainingNs <= 0L) {
                break;
            }
            long waitMs = remainingNs / 1_000_000L;
            int waitNanos = (int) (remainingNs % 1_000_000L);
            try {
                stateLock.wait(waitMs, waitNanos);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    // ---- Async Coalescing Worker Queue (YandexT9-QueryWorker) ----

    private void enqueueLocaleWarmup(long sessionGen, String locale) {
        synchronized (queryLock) {
            boolean alreadyQueued = false;
            for (PendingWarmup existing : pendingWarmups) {
                if (existing.sessionGen == sessionGen && existing.locale.equals(locale)) {
                    alreadyQueued = true;
                    break;
                }
            }
            if (!alreadyQueued) {
                pendingWarmups.addLast(new PendingWarmup(sessionGen, locale));
            }
        }
        scheduleWorkerDrain();
    }

    private void syncLayoutIfNeededAsync(GboardKeyLayoutInspector.LayoutSnapshot layout) {
        boolean hideStaleLocaleBar = false;
        boolean needEngineSync = false;
        long currentSessionGen;
        synchronized (stateLock) {
            currentSessionGen = sessionGeneration;
            String prevLocale = activeLocale;
            activeLocale = layout.locale;
            boolean localeChanged = prevLocale != null && !prevLocale.equals(layout.locale);
            boolean barLocaleMismatch = !lastBarLocale.isEmpty()
                    && !lastBarLocale.equals(layout.locale);
            if (composingWord.length() == 0 && (localeChanged || barLocaleMismatch)
                    && (showingNextWordBar || pendingNeuroCorrected != null)) {
                clearNextWordBarStateLocked();
                autoInsertedTrailingSpace = false;
                hideStaleLocaleBar = true;
            }
            if (layout.keysHash != lastSyncedLayoutHash
                    || !layout.layoutId.equals(lastSyncedLayoutId)) {
                lastSyncedLayoutHash = layout.keysHash;
                lastSyncedLayoutId = layout.layoutId;
                needEngineSync = true;
            }
        }
        if (hideStaleLocaleBar) {
            ui.hideBar();
        }
        if (needEngineSync) {
            PendingLayoutSync syncTask = new PendingLayoutSync(currentSessionGen, layout);
            synchronized (queryLock) {
                pendingLayoutSync = syncTask;
            }
            scheduleWorkerDrain();
        }
    }

    private void enqueueAcceptedWord(String layoutLocale, String typedWord,
            String acceptedWord, String prevWord, boolean isSwipe,
            boolean fromEngineSuggestion, boolean confirmedDictionaryWord) {
        if (engine == null || acceptedWord == null || acceptedWord.trim().isEmpty()) {
            return;
        }
        synchronized (queryLock) {
            pendingAcceptedWords.addLast(new AcceptedWordTask(
                    layoutLocale, typedWord, acceptedWord, prevWord, isSwipe,
                    fromEngineSuggestion, confirmedDictionaryWord));
        }
        scheduleWorkerDrain();
    }

    private void maybeEnqueueSwipePreview(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, float x, float y, long eventTimeMs,
            List<YandexT9ProtoModels.TouchPoint> points) {
        if (points == null || points.size() < MIN_SWIPE_PREVIEW_POINTS) {
            return;
        }
        long dt = eventTimeMs - lastSwipePreviewEnqueueMs;
        boolean visitedNewKey = visitedLetterKeys.size() > lastSwipePreviewVisitedKeys;
        long minInterval = visitedNewKey
                ? SWIPE_PREVIEW_NEW_KEY_MIN_INTERVAL_MS
                : SWIPE_PREVIEW_MIN_INTERVAL_MS;
        if (dt >= 0L && dt < minInterval) {
            return;
        }
        float moveDist = (float) Math.hypot(x - lastSwipePreviewX, y - lastSwipePreviewY);
        float minMove = Math.max(
                touchSlopPx, layout.mostCommonKeyWidth * SWIPE_PREVIEW_MIN_MOVE_FACTOR);
        if (!visitedNewKey && moveDist < minMove) {
            return;
        }
        enqueueSwipePreview(layout, editor, x, y, eventTimeMs, points);
    }

    private void enqueueSwipePreview(GboardKeyLayoutInspector.LayoutSnapshot layout,
            TextEditorPort editor, float x, float y, long eventTimeMs,
            List<YandexT9ProtoModels.TouchPoint> points) {
        if (points == null || points.size() < MIN_SWIPE_PREVIEW_POINTS) {
            return;
        }
        lastSwipePreviewEnqueueMs = eventTimeMs;
        lastSwipePreviewVisitedKeys = visitedLetterKeys.size();
        lastSwipePreviewX = x;
        lastSwipePreviewY = y;

        long sessionGen;
        long gestureGen;
        boolean fieldCapChars;
        boolean fieldCapWords;
        boolean capsLockSnapshot;
        boolean singleShiftSnapshot;
        boolean shiftConsumedSnapshot;
        String pkgName;
        synchronized (stateLock) {
            if (!swiping) {
                return;
            }
            sessionGen = sessionGeneration;
            gestureGen = swipeGestureGen;
            fieldCapChars = activeEditorField != null && activeEditorField.isCapCharacters();
            fieldCapWords = activeEditorField != null && activeEditorField.isCapWords();
            capsLockSnapshot = userCapsLock;
            singleShiftSnapshot = userSingleShift;
            shiftConsumedSnapshot = shiftConsumedWhileLayoutShifted;
            pkgName = activeEditorField != null ? activeEditorField.packageName : "";
        }
        PendingSwipePreview previewTask = new PendingSwipePreview(
                sessionGen,
                gestureGen,
                layout.locale,
                points,
                swipeStartedShifted,
                fieldCapChars,
                fieldCapWords,
                capsLockSnapshot,
                singleShiftSnapshot,
                shiftConsumedSnapshot,
                pkgName,
                editor);
        synchronized (queryLock) {
            pendingSwipePreview = previewTask;
        }
        scheduleWorkerDrain();
    }

    private void clearPendingSwipePreview() {
        synchronized (queryLock) {
            pendingSwipePreview = null;
            cachedSwipeContext = null;
            cachedSwipeContextSessionGen = -1L;
            cachedSwipeContextGestureGen = -1L;
        }
    }

    private void enqueueCoalescingQuery(long sessionGen, long wordGen, long composingSeqNum,
            String locale, String typedWord, List<YandexT9ProtoModels.TouchPoint> tapPoints,
            String packageName, int capMode, boolean suppressAutocorrect,
            boolean needContextRefresh, boolean allowUntrackedPrefix,
            boolean isSecondTapPrefixReverify, boolean hadEditorPrefixAttached,
            TextEditorPort editor) {
        boolean droppedOld = false;
        synchronized (queryLock) {
            long seq = ++latestQuerySeq;
            boolean mergedRefresh = needContextRefresh;
            boolean mergedAllowUntracked = allowUntrackedPrefix;
            boolean mergedSecondTapReverify = isSecondTapPrefixReverify;
            if (pendingQuery != null) {
                if (pendingQuery.sessionGen == sessionGen && pendingQuery.wordGen == wordGen) {
                    mergedRefresh = mergedRefresh || pendingQuery.needContextRefresh;
                    mergedAllowUntracked = mergedAllowUntracked || pendingQuery.allowUntrackedPrefix;
                    mergedSecondTapReverify = mergedSecondTapReverify
                            || pendingQuery.isSecondTapPrefixReverify;
                }
                droppedOld = true;
            }
            // Active typing supersedes any pending next-word prediction.
            pendingPostCommit = null;
            pendingQuery = new PendingQuery(
                    seq,
                    sessionGen,
                    wordGen,
                    composingSeqNum,
                    locale,
                    typedWord,
                    tapPoints,
                    packageName,
                    capMode,
                    suppressAutocorrect,
                    mergedRefresh,
                    mergedAllowUntracked,
                    mergedSecondTapReverify,
                    hadEditorPrefixAttached,
                    editor);
        }
        if (droppedOld) {
            YandexT9Diagnostics.recordAsyncDrop();
        }
        scheduleWorkerDrain();
    }

    private void enqueuePostCommit(long sessionGen, long wordGen, String locale,
            String packageName, TextEditorPort editor, boolean runNextWord,
            boolean runNeurocorrect, boolean passedThroughSpace,
            String passedThroughDeletedSuffix, String passedThroughPunctuation) {
        synchronized (queryLock) {
            pendingQuery = null;
            pendingPostCommit = new PendingPostCommit(
                    sessionGen,
                    wordGen,
                    locale,
                    packageName,
                    editor,
                    runNextWord,
                    runNeurocorrect,
                    passedThroughSpace,
                    passedThroughDeletedSuffix,
                    passedThroughPunctuation);
        }
        scheduleWorkerDrain();
    }

    private void clearPendingQueriesOnReset() {
        synchronized (queryLock) {
            pendingWarmups.clear();
            pendingLayoutSync = null;
            pendingSwipe = null;
            pendingQuery = null;
            pendingSwipePreview = null;
            pendingPostCommit = null;
            cachedWordContext = null;
            cachedWordEditorPrefix = "";
            cachedWordAfterSuffix = "";
            cachedWordContextSessionGen = -1L;
            cachedWordContextWordGen = -1L;
            cachedSwipeContext = null;
            cachedSwipeContextSessionGen = -1L;
            cachedSwipeContextGestureGen = -1L;
        }
    }

    private void clearPendingWordQueryOnly() {
        synchronized (queryLock) {
            pendingQuery = null;
            pendingPostCommit = null;
            cachedWordContext = null;
            cachedWordEditorPrefix = "";
            cachedWordAfterSuffix = "";
            cachedWordContextSessionGen = -1L;
            cachedWordContextWordGen = -1L;
        }
    }

    private void scheduleWorkerDrain() {
        synchronized (queryLock) {
            if (workerDrainScheduled) {
                return;
            }
            workerDrainScheduled = true;
        }
        try {
            queryExecutor.execute(workerDrainTask);
        } catch (Throwable t) {
            synchronized (queryLock) {
                workerDrainScheduled = false;
                pendingWarmups.clear();
            }
            synchronized (stateLock) {
                warmupInFlightLocales.clear();
                stateLock.notifyAll();
            }
            YandexT9Diagnostics.recordError("queryWorker.execute", t);
        }
    }

    private void drainWorkerQueue() {
        try {
            while (true) {
                PendingWarmup warmup = null;
                PendingLayoutSync layoutSync = null;
                AcceptedWordTask accepted = null;
                PendingSwipe swipe = null;
                PendingQuery query = null;
                PendingSwipePreview swipePreview = null;
                PendingPostCommit postCommit = null;

                synchronized (queryLock) {
                    if (!pendingWarmups.isEmpty()) {
                        warmup = pendingWarmups.pollFirst();
                    } else if (pendingLayoutSync != null) {
                        layoutSync = pendingLayoutSync;
                        pendingLayoutSync = null;
                    } else if (!pendingAcceptedWords.isEmpty()) {
                        accepted = pendingAcceptedWords.pollFirst();
                    } else if (pendingSwipe != null) {
                        swipe = pendingSwipe;
                        pendingSwipe = null;
                    } else if (pendingQuery != null) {
                        query = pendingQuery;
                        pendingQuery = null;
                    } else if (pendingSwipePreview != null) {
                        swipePreview = pendingSwipePreview;
                        pendingSwipePreview = null;
                    } else if (pendingPostCommit != null) {
                        postCommit = pendingPostCommit;
                        pendingPostCommit = null;
                    } else {
                        workerDrainScheduled = false;
                        return;
                    }
                }

                try {
                    if (warmup != null) {
                        executeWarmup(warmup);
                    } else if (layoutSync != null) {
                        executeLayoutSync(layoutSync);
                    } else if (accepted != null) {
                        recordAcceptedWordRouted(
                                accepted.layoutLocale,
                                accepted.typedWord,
                                accepted.acceptedWord,
                                accepted.prevWord,
                                accepted.isSwipe,
                                accepted.fromEngineSuggestion,
                                accepted.confirmedDictionaryWord);
                    } else if (swipe != null) {
                        executeSwipe(swipe);
                    } else if (query != null) {
                        executeWordQuery(query);
                    } else if (swipePreview != null) {
                        executeSwipePreview(swipePreview);
                    } else if (postCommit != null) {
                        executePostCommit(postCommit);
                    }
                } catch (Throwable t) {
                    YandexT9Diagnostics.recordError("queryWorker.task", t);
                }
            }
        } catch (Throwable fatal) {
            synchronized (queryLock) {
                workerDrainScheduled = false;
                pendingWarmups.clear();
            }
            synchronized (stateLock) {
                warmupInFlightLocales.clear();
                stateLock.notifyAll();
            }
            YandexT9Diagnostics.recordError("queryWorker.drain", fatal);
        }
    }

    private void executeWarmup(PendingWarmup warmup) {
        boolean ready = false;
        boolean completedNormally = false;
        boolean sameSession = false;
        try {
            if (engine == null || isSessionStale(warmup.sessionGen)) {
                return;
            }
            ready = engine.isLocaleReadyFast(warmup.locale);
            if (!ready) {
                engine.ensureLoadedForLocaleAsync(warmup.locale);
                ready = engine.isLocaleReadyFast(warmup.locale);
            }
            completedNormally = true;
        } finally {
            synchronized (stateLock) {
                if (sessionGeneration == warmup.sessionGen) {
                    sameSession = true;
                    warmupInFlightLocales.remove(warmup.locale);
                    if (completedNormally) {
                        if (ready) {
                            failedLocales.remove(warmup.locale);
                        } else {
                            failedLocales.add(warmup.locale);
                        }
                    }
                }
            }
        }
        if (!sameSession || !completedNormally) {
            return;
        }
        if (ready) {
            YandexT9Diagnostics.recordBypass(
                    YandexT9Diagnostics.BYPASS_NONE, "locale=" + warmup.locale);
        } else {
            String reason = !engine.isNativeLoaded()
                    ? YandexT9Diagnostics.BYPASS_NATIVE_LOAD_FAILED
                    : YandexT9Diagnostics.BYPASS_DICT_OPEN_FAILED;
            YandexT9Diagnostics.recordBypass(reason, "locale=" + warmup.locale);
            ui.hideBar();
        }
    }

    private void executeLayoutSync(PendingLayoutSync layoutSync) {
        if (engine == null || isSessionStale(layoutSync.sessionGen)) {
            return;
        }
        if (!engine.isLocaleReadyFast(layoutSync.locale)) {
            return;
        }
        engine.updateKeyboardLayout(
                layoutSync.locale,
                layoutSync.layoutId,
                layoutSync.width,
                layoutSync.height,
                layoutSync.mostCommonKeyWidth,
                layoutSync.mostCommonKeyHeight,
                layoutSync.protoKeyRects);
    }

    private void executeWordQuery(PendingQuery q) {
        boolean completed = false;
        try {
            if (isQueryStale(q)) {
                YandexT9Diagnostics.recordAsyncDrop();
                return;
            }
            if (engine == null || !engine.isLocaleReadyFast(q.locale)) {
                return;
            }

            ResolvedWordContext resolved = resolveWordContextOnWorker(q);

            ContextWindow ctx = resolved.context;
            String afterSuffix = resolved.afterWordSuffix;
            String effectiveTypedWord = q.typedWord;
            List<YandexT9ProtoModels.TouchPoint> effectiveTapPoints = q.tapPoints;
            int effectiveCapMode = q.capMode;
            boolean effectiveSuppressAc = q.suppressAutocorrect;
            String queryWord;
            boolean staleBeforeQuery = false;
            synchronized (stateLock) {
                if (sessionGeneration != q.sessionGen
                        || wordGeneration != q.wordGen
                        || composingSeq != q.composingSeq) {
                    staleBeforeQuery = true;
                    queryWord = effectiveTypedWord;
                } else {
                    if (!resolved.reconciledFullWord.isEmpty()
                            && !resolved.reconciledFullWord.equals(q.typedWord)) {
                        String reconciled = resolved.reconciledFullWord;
                        effectiveTypedWord = reconciled;
                        effectiveTapPoints = Collections.emptyList();
                        int replaceEnd = Math.min(composingWord.length(), q.typedWord.length());
                        if (composingWord.substring(0, replaceEnd).equals(q.typedWord)) {
                            composingWord.replace(0, replaceEnd, reconciled);
                        }
                        composingTapPoints.clear();
                        editorPrefixAttached = true;
                        reverifyPrefixOnNextTap = false;
                    } else if (!resolved.editorPrefix.isEmpty() && !q.hadEditorPrefixAttached) {
                        String prefix = resolved.editorPrefix;
                        effectiveTypedWord = prefix + q.typedWord;
                        effectiveTapPoints = Collections.emptyList();
                        if (!editorPrefixAttached) {
                            composingWord.insert(0, prefix);
                            composingTapPoints.clear();
                            editorPrefixAttached = true;
                        }
                        if (resolved.shouldReverifyOnNextTap) {
                            reverifyPrefixOnNextTap = true;
                        }
                    } else if (resolved.shouldReverifyOnNextTap) {
                        reverifyPrefixOnNextTap = true;
                    }

                    composingAfterSuffix = afterSuffix;
                    if (!afterSuffix.isEmpty()) {
                        queryWord = effectiveTypedWord + afterSuffix;
                        effectiveTapPoints = Collections.emptyList();
                        effectiveSuppressAc = true;
                    } else {
                        queryWord = effectiveTypedWord;
                    }
                    if (!queryWord.equals(q.typedWord)) {
                        boolean fieldCapChars = activeEditorField != null
                                && activeEditorField.isCapCharacters();
                        effectiveCapMode = computeCapMode(
                                queryWord, userCapsLock || fieldCapChars);
                    }
                }
            }
            if (staleBeforeQuery) {
                YandexT9Diagnostics.recordAsyncDrop();
                return;
            }

            YandexT9ProtoModels.SuggestionsResult result = safeQuerySuggestions(
                    q.locale,
                    queryWord,
                    effectiveTapPoints,
                    ctx.prevWords,
                    ctx.startOfSentence,
                    ctx.fullContext,
                    q.packageName,
                    false,
                    effectiveCapMode,
                    effectiveSuppressAc);

            boolean applied = false;
            boolean willAutocorrect = false;
            synchronized (stateLock) {
                if (sessionGeneration == q.sessionGen
                        && wordGeneration == q.wordGen
                        && composingSeq == q.composingSeq) {
                    lastResult = result;
                    lastResultComposingSeq = q.composingSeq;
                    lastPrevWord = ctx.lastPrevWord();
                    lastBarLocale = q.locale != null ? q.locale : "";
                    swipePreviewShown = false;
                    willAutocorrect = resolveAutocorrectCandidateLocked() != null;
                    if (q.composingSeq > completedComposingSeq) {
                        completedComposingSeq = q.composingSeq;
                    }
                    stateLock.notifyAll();
                    applied = true;
                    completed = true;
                }
            }
            if (!applied) {
                YandexT9Diagnostics.recordAsyncDrop();
                return;
            }
            if (result.suggestions.isEmpty()) {
                ui.hideBar();
            } else {
                ui.showCandidates(
                        result.suggestions, queryWord, willAutocorrect, null, null);
            }
        } finally {
            if (!completed) {
                synchronized (stateLock) {
                    if (sessionGeneration == q.sessionGen && wordGeneration == q.wordGen
                            && q.composingSeq > completedComposingSeq) {
                        completedComposingSeq = q.composingSeq;
                    }
                    stateLock.notifyAll();
                }
            }
        }
    }

    private ResolvedWordContext resolveWordContextOnWorker(PendingQuery q) {
        if (!q.needContextRefresh) {
            synchronized (queryLock) {
                if (cachedWordContext != null
                        && cachedWordContextSessionGen == q.sessionGen
                        && cachedWordContextWordGen == q.wordGen) {
                    return new ResolvedWordContext(
                            cachedWordContext, cachedWordEditorPrefix, "", false,
                            cachedWordAfterSuffix);
                }
            }
        }
        CharSequence before = safeTextBeforeCursor(q.editor, CONTEXT_LOOKBACK_CHARS);
        String afterWord = extractLeadingWordToken(
                safeTextAfterCursor(q.editor, AFTER_CURSOR_LOOKAHEAD_CHARS));
        String liveTrailingWord = extractTrailingWordToken(before);

        if (q.isSecondTapPrefixReverify) {
            String reconciled = reconcileSecondTapWord(liveTrailingWord, q.typedWord);
            String stripFromContext = !reconciled.isEmpty() ? liveTrailingWord : q.typedWord;
            ContextWindow ctx = extractContext(before, stripFromContext);
            synchronized (queryLock) {
                cachedWordContextSessionGen = q.sessionGen;
                cachedWordContextWordGen = q.wordGen;
                cachedWordContext = ctx;
                cachedWordEditorPrefix = "";
                cachedWordAfterSuffix = afterWord;
            }
            return new ResolvedWordContext(ctx, "", reconciled, false, afterWord);
        }

        String discoveredPrefix = "";
        boolean shouldReverify = false;
        if (q.allowUntrackedPrefix && !q.hadEditorPrefixAttached && !liveTrailingWord.isEmpty()) {
            discoveredPrefix = resolveUntrackedEditorPrefix(liveTrailingWord, q.typedWord);
            // Two ambiguous 1-char resume cases that resolve cleanly on tap #2:
            // (a) Single-char Backspace residue (e.g. "д" + "е") where len==1 couldn't be
            //     distinguished from 1-char hit-bias ("g" vs "h") on tap #1.
            // (b) Repeated-letter Backspace resume (e.g. "рос" + "с" before Gboard commits "с")
            //     where endsWithIgnoreCase("рос", "с") couldn't tell if "с" had landed yet.
            if (q.typedWord.length() == 1) {
                boolean singleCharAmbiguous = discoveredPrefix.isEmpty()
                        && liveTrailingWord.length() == 1
                        && !liveTrailingWord.equalsIgnoreCase(q.typedWord);
                boolean repeatedCharAmbiguous = !discoveredPrefix.isEmpty()
                        && endsWithIgnoreCase(liveTrailingWord, q.typedWord);
                shouldReverify = singleCharAmbiguous || repeatedCharAmbiguous;
            }
        }
        String stripFromContext = !discoveredPrefix.isEmpty() ? liveTrailingWord : q.typedWord;
        ContextWindow ctx = extractContext(before, stripFromContext);
        synchronized (queryLock) {
            cachedWordContextSessionGen = q.sessionGen;
            cachedWordContextWordGen = q.wordGen;
            cachedWordContext = ctx;
            cachedWordEditorPrefix = discoveredPrefix;
            cachedWordAfterSuffix = afterWord;
        }
        return new ResolvedWordContext(ctx, discoveredPrefix, "", shouldReverify, afterWord);
    }

    private static int resolveSwipeCapMode(boolean shiftedAtStart, boolean fieldCapChars,
            boolean fieldCapWords, boolean userCapsLockSnapshot,
            boolean userSingleShiftSnapshot, boolean shiftConsumedSnapshot,
            boolean startOfSentence) {
        if (!shiftedAtStart) {
            return fieldCapChars ? CAP_MODE_ALL_CAPS : CAP_MODE_LOWER;
        }
        if (userCapsLockSnapshot || fieldCapChars) {
            return CAP_MODE_ALL_CAPS;
        }
        if (userSingleShiftSnapshot || !shiftConsumedSnapshot
                || startOfSentence || fieldCapWords) {
            return CAP_MODE_FIRST_UPPER;
        }
        return CAP_MODE_LOWER;
    }

    private static boolean shouldConsumeSingleShiftOnSwipe(boolean shiftedAtStart,
            boolean fieldCapChars, boolean fieldCapWords, boolean userCapsLockSnapshot,
            boolean userSingleShiftSnapshot, boolean shiftConsumedSnapshot,
            boolean startOfSentence) {
        if (!shiftedAtStart || userCapsLockSnapshot || fieldCapChars) {
            return false;
        }
        return userSingleShiftSnapshot || !shiftConsumedSnapshot
                || startOfSentence || fieldCapWords;
    }

    private boolean isSwipePreviewStale(PendingSwipePreview p) {
        synchronized (stateLock) {
            return sessionGeneration != p.sessionGen
                    || swipeGestureGen != p.swipeGestureGen
                    || !swiping;
        }
    }

    private void executeSwipePreview(PendingSwipePreview p) {
        if (engine == null || isSwipePreviewStale(p)) {
            return;
        }
        if (!engine.isLocaleReadyFast(p.locale)) {
            return;
        }

        ContextWindow ctx;
        synchronized (queryLock) {
            if (cachedSwipeContext != null
                    && cachedSwipeContextSessionGen == p.sessionGen
                    && cachedSwipeContextGestureGen == p.swipeGestureGen) {
                ctx = cachedSwipeContext;
            } else {
                ctx = null;
            }
        }
        if (ctx == null) {
            CharSequence beforeCursor = safeTextBeforeCursor(p.editor, CONTEXT_LOOKBACK_CHARS);
            ctx = extractContext(beforeCursor, "");
            synchronized (queryLock) {
                cachedSwipeContextSessionGen = p.sessionGen;
                cachedSwipeContextGestureGen = p.swipeGestureGen;
                cachedSwipeContext = ctx;
            }
        }

        int swipeCapMode = resolveSwipeCapMode(
                p.shiftedAtStart,
                p.fieldCapChars,
                p.fieldCapWords,
                p.userCapsLockSnapshot,
                p.userSingleShiftSnapshot,
                p.shiftConsumedSnapshot,
                ctx.startOfSentence);

        YandexT9ProtoModels.SuggestionsResult result = safeQuerySuggestions(
                p.locale, "", p.points, ctx.prevWords, ctx.startOfSentence,
                ctx.fullContext, p.packageName, true, false, swipeCapMode, false);

        List<YandexT9ProtoModels.SuggestionItem> displaySuggestions =
                result.suggestions.isEmpty()
                        ? Collections.<YandexT9ProtoModels.SuggestionItem>emptyList()
                        : applyCapModeToSuggestions(result.suggestions, swipeCapMode);

        if (displaySuggestions == null || displaySuggestions.isEmpty()
                || displaySuggestions.get(0) == null
                || displaySuggestions.get(0).text == null
                || displaySuggestions.get(0).text.isEmpty()) {
            return;
        }
        // Match stock Gboard and Yuri Keyboard: live mid-swipe preview shows top-1 only.
        List<YandexT9ProtoModels.SuggestionItem> topOnly =
                Collections.singletonList(displaySuggestions.get(0));
        synchronized (stateLock) {
            if (sessionGeneration != p.sessionGen
                    || swipeGestureGen != p.swipeGestureGen
                    || !swiping) {
                return;
            }
            swipePreviewShown = true;
        }
        ui.showSwipePreview(topOnly);
    }

    private void executeSwipe(final PendingSwipe s) {
        if (engine == null || isWordStale(s.sessionGen, s.wordGen)) {
            hideOrphanedSwipePreviewIfNeeded();
            return;
        }
        if (!engine.isLocaleReadyFast(s.locale)) {
            hideOrphanedSwipePreviewIfNeeded();
            return;
        }

        final CharSequence beforeCursor = safeTextBeforeCursor(s.editor, CONTEXT_LOOKBACK_CHARS);
        final ContextWindow ctx = extractContext(beforeCursor, "");

        final int swipeCapMode = resolveSwipeCapMode(
                s.shiftedAtStart,
                s.fieldCapChars,
                s.fieldCapWords,
                s.userCapsLockSnapshot,
                s.userSingleShiftSnapshot,
                s.shiftConsumedSnapshot,
                ctx.startOfSentence);
        final boolean consumeSingleShift = shouldConsumeSingleShiftOnSwipe(
                s.shiftedAtStart,
                s.fieldCapChars,
                s.fieldCapWords,
                s.userCapsLockSnapshot,
                s.userSingleShiftSnapshot,
                s.shiftConsumedSnapshot,
                ctx.startOfSentence);

        YandexT9ProtoModels.SuggestionsResult result = safeQuerySuggestions(
                s.locale, "", s.points, ctx.prevWords, ctx.startOfSentence,
                ctx.fullContext, s.packageName, true, true, swipeCapMode, false);

        final List<YandexT9ProtoModels.SuggestionItem> displaySuggestions =
                result.suggestions.isEmpty()
                        ? Collections.<YandexT9ProtoModels.SuggestionItem>emptyList()
                        : applyCapModeToSuggestions(result.suggestions, swipeCapMode);

        final YandexT9ProtoModels.SuggestionsResult displayResult =
                (displaySuggestions == null || displaySuggestions.isEmpty())
                        ? YandexT9ProtoModels.SuggestionsResult.empty()
                        : new YandexT9ProtoModels.SuggestionsResult(
                                displaySuggestions,
                                result.willAutocorrect,
                                result.emojis,
                                result.isBlocked);

        ui.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                boolean staleBeforeCommit = false;
                boolean hideOrphanedPreview = false;
                synchronized (stateLock) {
                    if (sessionGeneration != s.sessionGen || wordGeneration != s.wordGen) {
                        staleBeforeCommit = true;
                        if (swipePreviewShown && !swiping) {
                            swipePreviewShown = false;
                            hideOrphanedPreview = true;
                        }
                    } else if (consumeSingleShift) {
                        userSingleShift = false;
                        shiftConsumedWhileLayoutShifted = true;
                    }
                }
                if (staleBeforeCommit) {
                    if (hideOrphanedPreview) {
                        ui.hideBar();
                    }
                    return;
                }

                if (displaySuggestions == null || displaySuggestions.isEmpty()
                        || displaySuggestions.get(0) == null
                        || displaySuggestions.get(0).text == null
                        || displaySuggestions.get(0).text.isEmpty()) {
                    synchronized (stateLock) {
                        swipePreviewShown = false;
                    }
                    ui.hideBar();
                    return;
                }

                String topWord = displaySuggestions.get(0).text;
                synchronized (stateLock) {
                    lastComposingEditMonotonicMs = monotonicClock.nowMs();
                }

                String liveBefore = safeTextBeforeCursor(
                        s.editor, AFTER_CURSOR_LOOKAHEAD_CHARS).toString();
                boolean addLeadingSpace = needsLeadingSpaceBeforeWord(liveBefore);
                String contextBeforeSwipe = addLeadingSpace ? (liveBefore + " ") : liveBefore;
                String committedSwipeWord = deduplicatePrecedingWordOverlap(
                        contextBeforeSwipe, topWord);
                s.editor.beginBatchEdit();
                try {
                    s.editor.finishComposingText();
                    if (addLeadingSpace) {
                        s.editor.commitText(" ", 1);
                    }
                    s.editor.commitText(committedSwipeWord, 1);
                } finally {
                    s.editor.endBatchEdit();
                }

                boolean staleAfterCommit = false;
                boolean hideOrphanedAfterCommit = false;
                synchronized (stateLock) {
                    if (sessionGeneration != s.sessionGen || wordGeneration != s.wordGen) {
                        staleAfterCommit = true;
                        if (swipePreviewShown && !swiping) {
                            swipePreviewShown = false;
                            hideOrphanedAfterCommit = true;
                        }
                    } else {
                        composingWord.setLength(0);
                        composingWord.append(committedSwipeWord);
                        composingAfterSuffix = "";
                        composingTapPoints.clear();
                        composingWasSwipe = true;
                        mayHaveUntrackedEditorPrefix = false;
                        suppressAutocorrectForCurrentWord = false;
                        swipePreviewShown = false;
                        lastResult = displayResult;
                        lastPrevWord = ctx.lastPrevWord();
                        lastBarLocale = s.locale != null ? s.locale : "";
                        lastComposingEditMonotonicMs = monotonicClock.nowMs();
                        completedComposingSeq = composingSeq;
                        stateLock.notifyAll();
                    }
                }
                if (staleAfterCommit) {
                    if (hideOrphanedAfterCommit) {
                        ui.hideBar();
                    }
                    return;
                }
                ui.showCandidates(displaySuggestions, committedSwipeWord, false, null, null);
            }
        });
    }

    private void hideOrphanedSwipePreviewIfNeeded() {
        boolean shouldHide = false;
        synchronized (stateLock) {
            if (swipePreviewShown && !swiping) {
                swipePreviewShown = false;
                shouldHide = true;
            }
        }
        if (shouldHide) {
            ui.hideBar();
        }
    }

    private void executePostCommit(PendingPostCommit pc) {
        if (isWordStale(pc.sessionGen, pc.wordGen)) {
            return;
        }
        CharSequence beforeSeq = safeTextBeforeCursor(pc.editor, CONTEXT_LOOKBACK_CHARS);
        String beforeStr = beforeSeq != null ? beforeSeq.toString() : "";

        // Reconcile native pass-through timing when the worker wakes before Gboard finishes
        // applying the trailing Space / Backspace / Punctuation edit to the host editor.
        if (pc.passedThroughDeletedSuffix != null && !pc.passedThroughDeletedSuffix.isEmpty()
                && endsWithIgnoreCase(beforeStr, pc.passedThroughDeletedSuffix)) {
            beforeStr = beforeStr.substring(
                    0, beforeStr.length() - pc.passedThroughDeletedSuffix.length());
        } else if (pc.passedThroughSpace && !beforeStr.isEmpty() && !beforeStr.endsWith(" ")) {
            beforeStr = beforeStr + " ";
        } else if (pc.passedThroughPunctuation != null && !pc.passedThroughPunctuation.isEmpty()
                && !beforeStr.endsWith(pc.passedThroughPunctuation)) {
            beforeStr = beforeStr + pc.passedThroughPunctuation;
        }

        if (pc.runNextWord) {
            if (beforeStr.isEmpty()) {
                synchronized (stateLock) {
                    if (sessionGeneration == pc.sessionGen && wordGeneration == pc.wordGen
                            && composingWord.length() == 0) {
                        clearNextWordBarStateLocked();
                        autoInsertedTrailingSpace = false;
                    }
                }
                ui.hideBar();
            } else if (engine != null && engine.isLocaleReadyFast(pc.locale)) {
                ContextWindow ctx = extractContext(beforeStr, "");
                int nextCapMode;
                synchronized (stateLock) {
                    if (sessionGeneration != pc.sessionGen || wordGeneration != pc.wordGen
                            || composingWord.length() > 0) {
                        return;
                    }
                    boolean fieldCapChars = activeEditorField != null
                            && activeEditorField.isCapCharacters();
                    if (userCapsLock || fieldCapChars) {
                        nextCapMode = CAP_MODE_ALL_CAPS;
                    } else if (ctx.startOfSentence) {
                        nextCapMode = CAP_MODE_FIRST_UPPER;
                    } else {
                        nextCapMode = CAP_MODE_LOWER;
                    }
                }

                YandexT9ProtoModels.SuggestionsResult nextResult = safeQuerySuggestions(
                        pc.locale, "", Collections.<YandexT9ProtoModels.TouchPoint>emptyList(),
                        ctx.prevWords, ctx.startOfSentence, ctx.fullContext,
                        pc.packageName, false, nextCapMode, false);

                String tail = beforeStr.length() > NEXT_WORD_TAIL_CHARS
                        ? beforeStr.substring(beforeStr.length() - NEXT_WORD_TAIL_CHARS)
                        : beforeStr;
                String neuroOrig;
                String neuroCorr;
                boolean hasContent;
                synchronized (stateLock) {
                    if (sessionGeneration != pc.sessionGen || wordGeneration != pc.wordGen
                            || composingWord.length() > 0) {
                        return;
                    }
                    lastResult = nextResult;
                    lastPrevWord = ctx.lastPrevWord();
                    neuroOrig = pendingNeuroOriginal;
                    neuroCorr = pendingNeuroCorrected;
                    hasContent = !nextResult.suggestions.isEmpty()
                            || (neuroCorr != null && !neuroCorr.isEmpty());
                    if (hasContent) {
                        showingNextWordBar = !nextResult.suggestions.isEmpty();
                        lastNextWordContextTail = tail;
                        lastBarLocale = pc.locale != null ? pc.locale : "";
                    } else {
                        clearNextWordBarStateLocked();
                    }
                }
                if (!hasContent) {
                    ui.hideBar();
                } else {
                    ui.showCandidates(nextResult.suggestions, "", false, neuroOrig, neuroCorr);
                }
            }
        }

        if (pc.runNeurocorrect && !isWordStale(pc.sessionGen, pc.wordGen)) {
            maybeRequestNeurocorrect(pc.editor, beforeStr);
        }
    }

    private boolean isSessionStale(long expectedSessionGen) {
        synchronized (stateLock) {
            return sessionGeneration != expectedSessionGen;
        }
    }

    private boolean isWordStale(long expectedSessionGen, long expectedWordGen) {
        synchronized (stateLock) {
            return sessionGeneration != expectedSessionGen || wordGeneration != expectedWordGen;
        }
    }

    private boolean isQueryStale(PendingQuery q) {
        synchronized (stateLock) {
            return sessionGeneration != q.sessionGen
                    || wordGeneration != q.wordGen
                    || composingSeq != q.composingSeq;
        }
    }

    // ---- Editor & Autocorrect Helpers ----

    private boolean canUndoLastAutocorrection(TextEditorPort editor) {
        AutocorrectionUndo undo;
        synchronized (stateLock) {
            undo = lastAutocorrection;
        }
        if (undo == null || editor == null) {
            return false;
        }
        String expected = undo.committedWord + undo.trailingText;
        CharSequence before = safeTextBeforeCursor(editor, undo.deleteLength + 4);
        return before != null && before.toString().endsWith(expected);
    }

    private static void commitDelimiterPreservingWord(TextEditorPort editor, String delimiter) {
        if (editor == null) {
            return;
        }
        editor.beginBatchEdit();
        try {
            editor.finishComposingText();
            if (delimiter != null && !delimiter.isEmpty()) {
                editor.commitText(delimiter, 1);
            }
        } finally {
            editor.endBatchEdit();
        }
    }

    /**
     * Atomically applies an autocorrection to the live editor word immediately preceding the
     * cursor, with three safety invariants:
     * <ol>
     *   <li>If the live editor word already matches {@code replacementWord} verbatim (exact case),
     *       commits ONLY {@code delimiter} in place (ZERO {@code deleteSurroundingText}, ZERO
     *       whole-word rewrite).</li>
     *   <li>If {@code rawWord} is only a truncated trailing suffix of a longer {@code liveWord}
     *       (e.g. {@code "ление"} inside {@code "посление"}), aborts the partial replacement and
     *       preserves {@code liveWord} in place so mangled words like {@code "послетние"} can
     *       never happen.</li>
     *   <li>Handles 1-character Gboard spatial hit-bias mismatches of the same word length while
     *       refusing completely diverged external text.</li>
     * </ol>
     */
    private AutocorrectCommitOutcome applyAutocorrectOrPreserveWord(
            TextEditorPort editor,
            String rawWord,
            String replacementWord,
            String delimiter) {
        if (editor == null || replacementWord == null || replacementWord.isEmpty()) {
            return AutocorrectCommitOutcome.preserved(rawWord);
        }
        String before = safeTextBeforeCursor(
                editor, Math.max(CONTEXT_LOOKBACK_CHARS, rawWord.length() + 16)).toString();
        String liveWord = extractTrailingWordToken(before);

        // Mid-word safety: never autocorrect half a word when cursor sits inside an existing word.
        String afterWord = extractLeadingWordToken(
                safeTextAfterCursor(editor, AFTER_CURSOR_LOOKAHEAD_CHARS));
        if (!afterWord.isEmpty()) {
            commitDelimiterPreservingWord(editor, delimiter);
            return AutocorrectCommitOutcome.preserved(liveWord.isEmpty() ? rawWord : liveWord);
        }

        // Invariant 1: Editor already has the exact replacement word -> never delete+rewrite!
        if (!liveWord.isEmpty() && liveWord.equals(replacementWord)) {
            commitDelimiterPreservingWord(editor, delimiter);
            return AutocorrectCommitOutcome.preserved(liveWord);
        }
        if (liveWord.isEmpty() && before.endsWith(replacementWord)) {
            commitDelimiterPreservingWord(editor, delimiter);
            return AutocorrectCommitOutcome.preserved(replacementWord);
        }

        // Invariant 2: Partial-suffix desync guard (e.g. liveWord="посление", rawWord="ление")!
        if (!liveWord.isEmpty()
                && !rawWord.isEmpty()
                && liveWord.length() > rawWord.length()
                && endsWithIgnoreCase(liveWord, rawWord)) {
            commitDelimiterPreservingWord(editor, delimiter);
            return AutocorrectCommitOutcome.preserved(liveWord);
        }

        // Resolve exact deletion target matching the full live word before cursor.
        String targetToDelete = null;
        if (!rawWord.isEmpty()
                && endsWithIgnoreCase(before, rawWord)
                && liveWord.length() <= rawWord.length()) {
            targetToDelete = before.substring(before.length() - rawWord.length());
        } else if (!liveWord.isEmpty() && isCompatibleSameWord(liveWord, rawWord)) {
            targetToDelete = liveWord;
        }

        if (targetToDelete == null || targetToDelete.isEmpty()) {
            commitDelimiterPreservingWord(editor, delimiter);
            return AutocorrectCommitOutcome.preserved(rawWord);
        }
        String beforeTarget = before.substring(0, before.length() - targetToDelete.length());
        String effectiveReplacement = deduplicatePrecedingWordOverlap(beforeTarget, replacementWord);
        if (effectiveReplacement == null || effectiveReplacement.isEmpty()
                || targetToDelete.equals(effectiveReplacement)) {
            commitDelimiterPreservingWord(editor, delimiter);
            return AutocorrectCommitOutcome.preserved(targetToDelete);
        }

        editor.beginBatchEdit();
        try {
            editor.finishComposingText();
            if (!editor.deleteSurroundingText(targetToDelete.length(), 0)) {
                if (delimiter != null && !delimiter.isEmpty()) {
                    editor.commitText(delimiter, 1);
                }
                return AutocorrectCommitOutcome.preserved(targetToDelete);
            }
            editor.commitText(effectiveReplacement + (delimiter != null ? delimiter : ""), 1);
            return AutocorrectCommitOutcome.replaced(targetToDelete, effectiveReplacement);
        } finally {
            editor.endBatchEdit();
        }
    }

    static String extractLeadingWordToken(CharSequence textAfterCursor) {
        if (textAfterCursor == null || textAfterCursor.length() == 0) {
            return "";
        }
        String text = textAfterCursor.toString();
        int end = 0;
        boolean sawLetterOrDigit = false;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            if (!isWordTokenCodePoint(cp)) {
                break;
            }
            if (Character.isLetterOrDigit(cp)) {
                sawLetterOrDigit = true;
            }
            end += Character.charCount(cp);
        }
        if (!sawLetterOrDigit || end <= 0) {
            return "";
        }
        // Trim trailing non-letter/digit chars (e.g. "вет-" before space) while preserving leading
        // interior joiners ("-то" in "кто|-то", "'t" in "don|'t").
        while (end > 0) {
            int cp = text.codePointBefore(end);
            if (Character.isLetterOrDigit(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return end > 0 ? text.substring(0, end) : "";
    }

    static boolean needsTrailingSpaceBefore(CharSequence textAfterWord) {
        if (textAfterWord == null || textAfterWord.length() == 0) {
            return true;
        }
        int cp = Character.codePointAt(textAfterWord, 0);
        if (Character.isWhitespace(cp)) {
            return false;
        }
        return cp != '.' && cp != ',' && cp != '!' && cp != '?' && cp != ':' && cp != ';'
                && cp != ')' && cp != ']' && cp != '}' && cp != '\u00bb' && cp != '\u2026';
    }

    /**
     * Guards against multi-word suggestions duplicating the immediately preceding word before the
     * active target (e.g. {@code "баг "} + {@code "баг рунета"} -> {@code "рунета"}). Single-word
     * suggestions are returned untouched so intentional repeats ({@code "да да"}) still work.
     */
    static String deduplicatePrecedingWordOverlap(String textBeforeTarget, String candidate) {
        if (textBeforeTarget == null || textBeforeTarget.isEmpty()
                || candidate == null || candidate.isEmpty()) {
            return candidate;
        }
        String trimmedCand = candidate.trim();
        int splitIdx = -1;
        for (int i = 0; i < trimmedCand.length(); i++) {
            if (Character.isWhitespace(trimmedCand.charAt(i))) {
                splitIdx = i;
                break;
            }
        }
        if (splitIdx <= 0) {
            return candidate;
        }
        if (!Character.isWhitespace(textBeforeTarget.charAt(textBeforeTarget.length() - 1))) {
            return candidate;
        }
        String firstToken = trimmedCand.substring(0, splitIdx);
        String remainder = trimmedCand.substring(splitIdx).trim();
        if (remainder.isEmpty()) {
            return candidate;
        }
        String prevWord = extractTrailingWordToken(rtrim(textBeforeTarget));
        if (!prevWord.isEmpty() && prevWord.equalsIgnoreCase(firstToken)) {
            return remainder;
        }
        return candidate;
    }

    static String extractTrailingWordToken(CharSequence textBeforeCursor) {
        if (textBeforeCursor == null || textBeforeCursor.length() == 0) {
            return "";
        }
        String text = textBeforeCursor.toString();
        int start = text.length();
        boolean sawLetterOrDigit = false;
        while (start > 0) {
            int cp = text.codePointBefore(start);
            if (!isWordTokenCodePoint(cp)) {
                break;
            }
            if (Character.isLetterOrDigit(cp)) {
                sawLetterOrDigit = true;
            }
            start -= Character.charCount(cp);
        }
        if (!sawLetterOrDigit || start >= text.length()) {
            return "";
        }
        // Trim leading non-letter/digit chars (e.g. opening '-' or '\'' in "-привкт" / "'hello")
        // while preserving interior hyphens/apostrophes ("кто-то", "don't").
        while (start < text.length()) {
            int cp = text.codePointAt(start);
            if (Character.isLetterOrDigit(cp)) {
                break;
            }
            start += Character.charCount(cp);
        }
        return start < text.length() ? text.substring(start) : "";
    }

    private static boolean isWordTokenCodePoint(int cp) {
        return Character.isLetterOrDigit(cp) || cp == '\'' || cp == '\u2019' || cp == '-';
    }

    static String resolveUntrackedEditorPrefix(String liveTrailingWord, String typedWord) {
        if (liveTrailingWord == null || liveTrailingWord.isEmpty()
                || typedWord == null || typedWord.isEmpty()) {
            return "";
        }
        // Never treat a same-length hit-bias word ("приват" vs "привпт") as a prefix.
        if (isCompatibleSameWord(liveTrailingWord, typedWord)) {
            return "";
        }
        if (endsWithIgnoreCase(liveTrailingWord, typedWord)) {
            if (liveTrailingWord.length() > typedWord.length()) {
                return liveTrailingWord.substring(0, liveTrailingWord.length() - typedWord.length());
            }
            return "";
        }
        int maxOverlap = Math.min(liveTrailingWord.length(), typedWord.length() - 1);
        for (int overlap = maxOverlap; overlap >= 1; overlap--) {
            if (liveTrailingWord.regionMatches(
                    true, liveTrailingWord.length() - overlap, typedWord, 0, overlap)) {
                return liveTrailingWord.substring(0, liveTrailingWord.length() - overlap);
            }
        }
        // Fallthrough when worker ran before Gboard committed the new 1-char tap: only treat
        // liveTrailingWord as an untracked prefix if len >= 2 (avoiding 1-char hit-bias "g"+"h").
        if (typedWord.length() == 1 && liveTrailingWord.length() >= 2) {
            return liveTrailingWord;
        }
        return "";
    }

    /**
     * Resolves ambiguous 1-char / repeated-letter Backspace resume on tap #2 once Gboard has
     * committed tap #1 to the editor (e.g. "рос"+'с'+'и' -> "росси", "д"+'е'+'д' -> "дед").
     */
    static String reconcileSecondTapWord(String liveTrailingWord, String currentTypedWord) {
        if (liveTrailingWord == null || liveTrailingWord.isEmpty()
                || currentTypedWord == null || currentTypedWord.length() < 2) {
            return "";
        }
        if (liveTrailingWord.equalsIgnoreCase(currentTypedWord)) {
            return "";
        }
        // Case A: Repeated-letter Backspace resume where tap #1 was under-counted by 1 char
        // (e.g. "рос"+'с' gave composing="рос", tap #2 'и' gives typed="роси", live="росс" or "росси").
        // Checked before isCompatibleSameWord because "росс" vs "роси" have the same length (diff=1).
        int lastStart = currentTypedWord.offsetByCodePoints(currentTypedWord.length(), -1);
        String stem = currentTypedWord.substring(0, lastStart);
        String lastChar = currentTypedWord.substring(lastStart);
        if (stem.length() >= 2 && startsWithIgnoreCase(liveTrailingWord, stem)) {
            if (liveTrailingWord.length() > currentTypedWord.length()
                    && endsWithIgnoreCase(liveTrailingWord, lastChar)) {
                return liveTrailingWord;
            }
            if (liveTrailingWord.length() >= currentTypedWord.length()
                    && !endsWithIgnoreCase(liveTrailingWord, lastChar)) {
                int stemLastStart = stem.offsetByCodePoints(stem.length(), -1);
                String stemLastChar = stem.substring(stemLastStart);
                String extra = liveTrailingWord.substring(stem.length());
                if (extra.equalsIgnoreCase(stemLastChar)) {
                    return liveTrailingWord + lastChar;
                }
            }
        }
        if (isCompatibleSameWord(liveTrailingWord, currentTypedWord)) {
            return "";
        }
        // Case B: Unattached leading prefix (e.g. "д"+"е"+"д" where live="де" or "дед", typed="ед").
        String missingPrefix = resolveUntrackedEditorPrefix(liveTrailingWord, currentTypedWord);
        if (!missingPrefix.isEmpty()) {
            return missingPrefix + currentTypedWord;
        }
        return "";
    }

    private static boolean startsWithIgnoreCase(String text, String prefix) {
        if (text == null || prefix == null || text.length() < prefix.length()) {
            return false;
        }
        return text.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static boolean isCompatibleSameWord(String liveWord, String rawWord) {
        if (liveWord == null || rawWord == null || liveWord.isEmpty() || rawWord.isEmpty()) {
            return false;
        }
        if (liveWord.equalsIgnoreCase(rawWord)) {
            return true;
        }
        // Tolerate 1-character spatial target bias from stock Gboard on same-length words >= 3 chars.
        if (liveWord.length() < 3 || liveWord.length() != rawWord.length()) {
            return false;
        }
        String a = liveWord.toLowerCase(java.util.Locale.ROOT);
        String b = rawWord.toLowerCase(java.util.Locale.ROOT);
        int diffs = 0;
        for (int i = 0; i < a.length(); i++) {
            if (a.charAt(i) != b.charAt(i)) {
                diffs++;
                if (diffs > 1) {
                    return false;
                }
            }
        }
        return diffs <= 1;
    }

    private boolean replaceEditorSuffix(TextEditorPort editor, String expectedOld, String newText) {
        if (editor == null) {
            return false;
        }
        editor.beginBatchEdit();
        try {
            editor.finishComposingText();
            if (expectedOld != null && !expectedOld.isEmpty()) {
                String before = safeTextBeforeCursor(editor, expectedOld.length() + 4).toString();
                boolean matched = before.endsWith(expectedOld)
                        || endsWithIgnoreCase(before, expectedOld);
                if (!matched) {
                    return false;
                }
                if (!editor.deleteSurroundingText(expectedOld.length(), 0)) {
                    return false;
                }
            }
            if (newText != null && !newText.isEmpty()) {
                editor.commitText(newText, 1);
            }
            return true;
        } finally {
            editor.endBatchEdit();
        }
    }

    private static boolean isClausePunctuation(String text) {
        if (text == null || text.length() != 1) {
            return false;
        }
        char c = text.charAt(0);
        return c == '.' || c == ',' || c == '!' || c == '?' || c == ':' || c == ';';
    }

    private String resolveAutocorrectCandidateLocked() {
        if (composingWord.length() == 0
                || !composingAfterSuffix.isEmpty()
                || composingWasSwipe
                || suppressAutocorrectForCurrentWord
                || lastResultComposingSeq != composingSeq
                || !settings.isAutocorrectEnabled()
                || lastResult == null
                || !lastResult.willAutocorrect
                || lastResult.suggestions.isEmpty()) {
            return null;
        }
        YandexT9ProtoModels.SuggestionItem top = lastResult.suggestions.get(0);
        if (top == null || top.text == null || top.text.isEmpty()) {
            return null;
        }
        String effectiveTop = !lastPrevWord.isEmpty()
                ? deduplicatePrecedingWordOverlap(lastPrevWord + " ", top.text)
                : top.text;
        if (effectiveTop == null || effectiveTop.isEmpty()
                || composingWord.toString().equals(effectiveTop)) {
            return null;
        }
        return effectiveTop;
    }

    private boolean isConfirmedSuggestionInLastResultLocked(String word) {
        if (word == null || word.isEmpty() || lastResult == null || lastResult.suggestions.isEmpty()) {
            return false;
        }
        if (composingWord.length() > 0 && lastResultComposingSeq != composingSeq) {
            return false;
        }
        for (int i = 0; i < lastResult.suggestions.size(); i++) {
            YandexT9ProtoModels.SuggestionItem item = lastResult.suggestions.get(i);
            if (item == null || item.text == null || item.text.isEmpty()) {
                continue;
            }
            if (item.text.equalsIgnoreCase(word)
                    && (!item.additionalForms.isEmpty()
                            || item.typeFlags != 0
                            || (item.tag != null && !item.tag.isEmpty()))) {
                return true;
            }
            for (int f = 0; f < item.additionalForms.size(); f++) {
                String form = item.additionalForms.get(f);
                if (form != null && form.equalsIgnoreCase(word)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void finalizeComposingBeforeStockControlKey(TextEditorPort editor) {
        finalizeComposingBeforeStockControlKey(editor, false);
    }

    private void finalizeComposingBeforeStockControlKey(
            TextEditorPort editor, boolean allowUntrackedPrefixResume) {
        boolean wasSwipe;
        synchronized (stateLock) {
            wasSwipe = composingWasSwipe && composingWord.length() > 0;
            wordGeneration++;
            resetComposingStateLocked();
            mayHaveUntrackedEditorPrefix = allowUntrackedPrefixResume;
            clearNextWordBarStateLocked();
            lastAutocorrection = null;
            autoInsertedTrailingSpace = false;
            stateLock.notifyAll();
        }
        clearPendingWordQueryOnly();
        ui.onComposingWordUpdatedOnUiThread("");
        if (wasSwipe && editor != null) {
            editor.finishComposingText();
        }
        ui.hideBar();
    }

    private void maybeRequestNeurocorrect(TextEditorPort editor, CharSequence preReadBefore) {
        if (neurocorrect == null || !settings.isNeurocorrectEnabled() || !neurocorrect.isAvailable()) {
            return;
        }
        CharSequence before = preReadBefore != null
                ? preReadBefore
                : safeTextBeforeCursor(editor, CONTEXT_LOOKBACK_CHARS);
        String sentence = extractSentenceForNeurocorrect(before);
        if (sentence == null) {
            return;
        }

        final long expectedGen;
        synchronized (stateLock) {
            if (sentence.equals(lastNeuroRequestedSentence)) {
                return;
            }
            lastNeuroRequestedSentence = sentence;
            expectedGen = sessionGeneration;
        }

        neurocorrect.requestCorrectionAsync(sentence, (original, corrected, confidence) -> {
            if (original == null || corrected == null || corrected.isEmpty()
                    || original.equals(corrected)) {
                return;
            }
            CharSequence liveBefore = safeTextBeforeCursor(
                    editor, Math.max(CONTEXT_LOOKBACK_CHARS, original.length() + 16));
            String liveStr = liveBefore != null ? liveBefore.toString() : "";
            if (!liveStr.endsWith(original) && !liveStr.endsWith(original + " ")) {
                return;
            }
            String liveTail = liveStr.length() > NEXT_WORD_TAIL_CHARS
                    ? liveStr.substring(liveStr.length() - NEXT_WORD_TAIL_CHARS)
                    : liveStr;
            List<YandexT9ProtoModels.SuggestionItem> currentSuggestions;
            synchronized (stateLock) {
                if (sessionGeneration != expectedGen || composingWord.length() > 0) {
                    return;
                }
                pendingNeuroOriginal = original;
                pendingNeuroCorrected = corrected;
                if (lastNextWordContextTail.isEmpty()) {
                    lastNextWordContextTail = liveTail;
                }
                currentSuggestions = lastResult != null
                        ? lastResult.suggestions
                        : Collections.<YandexT9ProtoModels.SuggestionItem>emptyList();
            }
            ui.showCandidates(currentSuggestions, "", false, original, corrected);
        });
    }

    private YandexT9ProtoModels.SuggestionsResult safeQuerySuggestions(
            String locale, String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
            List<String> prevWords, boolean startOfSentence, String fullContext,
            String packageName, boolean isSwipe, int capitalizationMode,
            boolean suppressAutocorrect) {
        return safeQuerySuggestions(locale, typedInput, points, prevWords, startOfSentence,
                fullContext, packageName, isSwipe, isSwipe, capitalizationMode,
                suppressAutocorrect);
    }

    private YandexT9ProtoModels.SuggestionsResult safeQuerySuggestions(
            String locale, String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
            List<String> prevWords, boolean startOfSentence, String fullContext,
            String packageName, boolean isSwipe, boolean isFinalSwipe, int capitalizationMode,
            boolean suppressAutocorrect) {
        if (engine == null) {
            return YandexT9ProtoModels.SuggestionsResult.empty();
        }
        boolean autocorrectEnabled = settings.isAutocorrectEnabled() && !suppressAutocorrect;
        YandexT9ProtoModels.SuggestionsResult res = engine.querySuggestions(
                locale, typedInput, points, prevWords, startOfSentence,
                fullContext, packageName, isSwipe, isFinalSwipe, capitalizationMode,
                autocorrectEnabled);
        return res != null ? res : YandexT9ProtoModels.SuggestionsResult.empty();
    }

    void appendSwipeMoveHistory(int pointerId, float x, float y, long eventTimeMs) {
        if (!gestureActive || !settings.isEnabled() || !settings.isSwipeEnabled()) {
            return;
        }
        PointerTrack track = findPointerTrack(pointerId);
        if (!swiping) {
            if (gestureConsumed || activePointers.size() != 1 || track == null
                    || track.delegatedToStock || track.committedOnRollover
                    || track.downKey == null
                    || track.downKey.kind != GboardKeyLayoutInspector.KeyKind.LETTER) {
                return;
            }
        }
        long downTime = track != null ? track.downTimeMs : gestureDownTimeMs;
        long elapsed = Math.max(0L, eventTimeMs - downTime);
        appendSwipePoint(x, y, elapsed, pointerId);
    }

    private void appendSwipePoint(float x, float y, long elapsedMs, int pointerId) {
        if (swipePoints.size() >= MAX_SWIPE_POINTS) {
            return;
        }
        int rx = Math.round(x);
        int ry = Math.round(y);
        int clampedElapsed = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, elapsedMs));
        if (!swipePoints.isEmpty()) {
            YandexT9ProtoModels.TouchPoint prev = swipePoints.get(swipePoints.size() - 1);
            int ddx = rx - prev.x;
            int ddy = ry - prev.y;
            if ((ddx * ddx) + (ddy * ddy) < 4) {
                return;
            }
            if (clampedElapsed < prev.timestampMs) {
                clampedElapsed = prev.timestampMs;
            }
        }
        swipePoints.add(new YandexT9ProtoModels.TouchPoint(
                rx, ry, clampedElapsed, pointerId));
    }

    private void resetGestureAndTrail(boolean clearLayoutCache) {
        resetGestureAndTrail(clearLayoutCache, true);
    }

    private void resetGestureAndTrail(boolean clearLayoutCache, boolean hideSwipePreview) {
        boolean hadSwipeTrail;
        boolean hadSwipePreview;
        synchronized (stateLock) {
            hadSwipeTrail = swiping;
            hadSwipePreview = swipePreviewShown;
            resetGestureStateLocked(clearLayoutCache, hideSwipePreview);
        }
        clearPendingSwipePreview();
        if (hadSwipeTrail) {
            ui.clearSwipeTrail();
        }
        if (hideSwipePreview && hadSwipePreview) {
            ui.hideBar();
        }
    }

    private void resetGestureStateLocked(boolean clearLayoutCache) {
        resetGestureStateLocked(clearLayoutCache, true);
    }

    private void resetGestureStateLocked(boolean clearLayoutCache, boolean clearSwipePreviewFlag) {
        gestureActive = false;
        activePointerId = -1;
        gestureConsumed = false;
        swiping = false;
        swipeStartedShifted = false;
        swipeGestureGen++;
        if (clearSwipePreviewFlag) {
            swipePreviewShown = false;
        }
        lastSwipePreviewEnqueueMs = 0L;
        lastSwipePreviewVisitedKeys = 0;
        lastSwipePreviewX = 0f;
        lastSwipePreviewY = 0f;
        activePointers.clear();
        swipePoints.clear();
        visitedLetterKeys.clear();
        if (clearLayoutCache) {
            cachedGestureLayout = null;
            layoutCacheDirty = true;
        }
    }

    private void resetShiftStateLocked() {
        userSingleShift = false;
        userCapsLock = false;
        shiftConsumedWhileLayoutShifted = false;
        lastShiftTapEnabledShift = false;
        lastShiftTapTimeMs = 0L;
    }

    private void clearNextWordBarStateLocked() {
        showingNextWordBar = false;
        lastNextWordContextTail = "";
        lastBarLocale = "";
        pendingNeuroOriginal = null;
        pendingNeuroCorrected = null;
        if (composingWord.length() == 0) {
            lastResult = YandexT9ProtoModels.SuggestionsResult.empty();
        }
    }

    private void recordAcceptedWordRouted(String layoutLocale, String typedWord,
            String acceptedWord, String prevWord, boolean isSwipe,
            boolean fromEngineSuggestion, boolean confirmedDictionaryWord) {
        if (engine == null || acceptedWord == null) {
            return;
        }
        String trimmedAccepted = acceptedWord.trim();
        if (trimmedAccepted.isEmpty()) {
            return;
        }
        String trimmedTyped = typedWord != null ? typedWord.trim() : "";
        String targetLocale = resolvePersonalDictLocale(layoutLocale, trimmedAccepted);
        String routedPrev = targetLocale.equals(layoutLocale) ? prevWord : "";

        if (fromEngineSuggestion
                && (isSwipe || !trimmedAccepted.equalsIgnoreCase(trimmedTyped))) {
            engine.recordAcceptedWord(targetLocale, typedWord, trimmedAccepted, routedPrev, isSwipe);
            return;
        }
        if (!isEligiblePersonalDictWord(trimmedAccepted)) {
            return;
        }
        if (confirmedDictionaryWord || engine.isKnownDictionaryWord(targetLocale, trimmedAccepted)) {
            engine.recordAcceptedWord(targetLocale, typedWord, trimmedAccepted, routedPrev, isSwipe);
            return;
        }
        // OOV word (likely a one-off typo like "прмвет" / "Багтрунета"): require repeated
        // deliberate usage in-session before admitting it to the personal dictionary.
        long clearEpoch = engine.getPersonalDictClearEpoch();
        String key = targetLocale + '\0' + trimmedAccepted.toLowerCase(java.util.Locale.ROOT);
        int seenCount;
        synchronized (oovSeenCounts) {
            if (clearEpoch != lastObservedClearEpoch) {
                oovSeenCounts.clear();
                lastObservedClearEpoch = clearEpoch;
            }
            Integer prev = oovSeenCounts.get(key);
            seenCount = (prev != null ? prev.intValue() : 0) + 1;
            if (seenCount >= OOV_LEARN_MIN_OCCURRENCES) {
                oovSeenCounts.remove(key);
            } else {
                oovSeenCounts.put(key, Integer.valueOf(seenCount));
            }
        }
        if (seenCount >= OOV_LEARN_MIN_OCCURRENCES) {
            engine.recordAcceptedWord(targetLocale, typedWord, trimmedAccepted, routedPrev, isSwipe);
        }
    }

    static boolean isEligiblePersonalDictWord(String word) {
        if (word == null) {
            return false;
        }
        int len = word.length();
        if (len < 2 || len > MAX_LEARNED_WORD_LENGTH) {
            return false;
        }
        int letterCount = 0;
        for (int i = 0; i < len; ) {
            int cp = word.codePointAt(i);
            int step = Character.charCount(cp);
            if (Character.isLetter(cp)) {
                letterCount++;
            } else if ((cp == '-' || cp == '\'' || cp == '\u2019')
                    && i > 0 && (i + step) < len) {
                // Interior hyphen or apostrophe only.
            } else {
                return false;
            }
            i += step;
        }
        return letterCount >= 2;
    }

    static String resolvePersonalDictLocale(String activeLocale, String word) {
        String fallback = (activeLocale != null && !activeLocale.isEmpty()) ? activeLocale : "en";
        if (word == null || word.isEmpty()) {
            return fallback;
        }
        int cyrillic = 0;
        int latin = 0;
        for (int i = 0; i < word.length(); ) {
            int cp = word.codePointAt(i);
            if (cp >= 0x0400 && cp <= 0x052F) {
                cyrillic++;
            } else if ((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')
                    || (cp >= 0x00C0 && cp <= 0x024F) || (cp >= 0x1E00 && cp <= 0x1EFF)) {
                latin++;
            }
            i += Character.charCount(cp);
        }
        if (cyrillic > 0 && latin == 0) {
            return isCyrillicLocaleCode(fallback) ? fallback : "ru";
        }
        if (latin > 0 && cyrillic == 0) {
            return isCyrillicLocaleCode(fallback) ? "en" : fallback;
        }
        return fallback;
    }

    private static boolean isCyrillicLocaleCode(String locale) {
        if (locale == null) {
            return false;
        }
        String base = locale.trim().replace('_', '-').toLowerCase(java.util.Locale.ROOT);
        int sep = base.indexOf('-');
        if (sep > 0) {
            base = base.substring(0, sep);
        }
        return "ru".equals(base) || "uk".equals(base) || "be".equals(base)
                || "kk".equals(base) || "bg".equals(base) || "sr".equals(base)
                || "mk".equals(base) || "ky".equals(base) || "tt".equals(base);
    }

    private static List<YandexT9ProtoModels.SuggestionItem> applyCapModeToSuggestions(
            List<YandexT9ProtoModels.SuggestionItem> raw, int capMode) {
        if (raw == null || raw.isEmpty() || capMode == CAP_MODE_LOWER) {
            return raw;
        }
        List<YandexT9ProtoModels.SuggestionItem> cased = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            YandexT9ProtoModels.SuggestionItem item = raw.get(i);
            if (item == null || item.text == null || item.text.isEmpty()) {
                continue;
            }
            String text = item.text;
            if (capMode == CAP_MODE_ALL_CAPS) {
                text = text.toUpperCase(java.util.Locale.ROOT);
            } else if (capMode == CAP_MODE_FIRST_UPPER) {
                text = capitalizeFirstCodePoint(text);
            }
            cased.add(text.equals(item.text)
                    ? item
                    : new YandexT9ProtoModels.SuggestionItem(
                            text, item.typeFlags, item.tag, item.additionalForms));
        }
        return cased;
    }

    private void resetComposingStateLocked() {
        composingWord.setLength(0);
        composingAfterSuffix = "";
        composingTapPoints.clear();
        composingWasSwipe = false;
        editorPrefixAttached = false;
        reverifyPrefixOnNextTap = false;
        suppressAutocorrectForCurrentWord = false;
        lastComposingEditMonotonicMs = 0L;
        lastResultComposingSeq = 0L;
        lastResult = YandexT9ProtoModels.SuggestionsResult.empty();
        pendingNeuroOriginal = null;
        pendingNeuroCorrected = null;
    }

    private static boolean endsWithIgnoreCase(String text, String suffix) {
        if (text == null || suffix == null || text.length() < suffix.length()) {
            return false;
        }
        return text.regionMatches(true, text.length() - suffix.length(), suffix, 0, suffix.length());
    }

    private static boolean isStaleComposingPrefix(String beforeStr, String currentComposing) {
        if (beforeStr == null || beforeStr.isEmpty()
                || currentComposing == null || currentComposing.length() <= 1) {
            return false;
        }
        if (beforeStr.length() < currentComposing.length()
                && currentComposing.startsWith(beforeStr)) {
            return true;
        }
        int tailStart = beforeStr.length();
        while (tailStart > 0) {
            int cp = beforeStr.codePointBefore(tailStart);
            if (!Character.isLetterOrDigit(cp) && cp != '\'' && cp != '-') {
                break;
            }
            tailStart -= Character.charCount(cp);
        }
        if (tailStart < beforeStr.length()) {
            String trailingToken = beforeStr.substring(tailStart);
            return !trailingToken.isEmpty()
                    && trailingToken.length() < currentComposing.length()
                    && currentComposing.startsWith(trailingToken);
        }
        return false;
    }

    private static String resolveCasedLetter(String rawCh, int lowerCharCode, boolean uppercase) {
        if (uppercase) {
            int cp = rawCh.codePointAt(0);
            if (Character.isUpperCase(cp)) {
                return rawCh;
            }
            return new String(Character.toChars(Character.toUpperCase(cp)));
        }
        if (lowerCharCode > 0) {
            return new String(Character.toChars(Character.toLowerCase(lowerCharCode)));
        }
        int cp = rawCh.codePointAt(0);
        return new String(Character.toChars(Character.toLowerCase(cp)));
    }

    static int computeCapMode(String word, boolean capsLockActive) {
        if (capsLockActive) {
            return CAP_MODE_ALL_CAPS;
        }
        if (word == null || word.isEmpty()) {
            return CAP_MODE_LOWER;
        }
        int letterCount = 0;
        int upperCount = 0;
        boolean firstLetterUpper = false;
        for (int i = 0; i < word.length(); ) {
            int cp = word.codePointAt(i);
            if (Character.isLetter(cp)) {
                boolean upper = Character.isUpperCase(cp);
                if (letterCount == 0) {
                    firstLetterUpper = upper;
                }
                letterCount++;
                if (upper) {
                    upperCount++;
                }
            }
            i += Character.charCount(cp);
        }
        if (letterCount >= 2 && upperCount == letterCount) {
            return CAP_MODE_ALL_CAPS;
        }
        if (firstLetterUpper) {
            return CAP_MODE_FIRST_UPPER;
        }
        return CAP_MODE_LOWER;
    }

    private static String describeEditorField(EditorFieldInfo field) {
        if (field == null) {
            return "null_editor";
        }
        return field.packageName + " inputType=0x" + Integer.toHexString(field.inputType);
    }

    private void clearPendingNeuro() {
        synchronized (stateLock) {
            pendingNeuroOriginal = null;
            pendingNeuroCorrected = null;
        }
    }

    private static CharSequence safeTextBeforeCursor(TextEditorPort editor, int maxChars) {
        if (editor == null || maxChars <= 0) {
            return "";
        }
        try {
            CharSequence seq = editor.getTextBeforeCursor(maxChars);
            return seq != null ? seq : "";
        } catch (Throwable t) {
            YandexT9Diagnostics.recordError("editor.getTextBeforeCursor", t);
            return "";
        }
    }

    private static CharSequence safeTextAfterCursor(TextEditorPort editor, int maxChars) {
        if (editor == null || maxChars <= 0) {
            return "";
        }
        try {
            CharSequence seq = editor.getTextAfterCursor(maxChars);
            return seq != null ? seq : "";
        } catch (Throwable t) {
            YandexT9Diagnostics.recordError("editor.getTextAfterCursor", t);
            return "";
        }
    }

    static ContextWindow extractContext(CharSequence textBeforeCursor, String activeComposingWord) {
        String full = textBeforeCursor != null ? textBeforeCursor.toString() : "";
        String prefix = full;
        if (activeComposingWord != null && !activeComposingWord.isEmpty()
                && endsWithIgnoreCase(full, activeComposingWord)) {
            prefix = full.substring(0, full.length() - activeComposingWord.length());
        }

        String trimmedEnd = rtrim(prefix);
        boolean startOfSentence = trimmedEnd.isEmpty();
        if (!startOfSentence) {
            char last = trimmedEnd.charAt(trimmedEnd.length() - 1);
            startOfSentence = (last == '.' || last == '!' || last == '?'
                    || last == '\n' || last == '\u2026');
        }

        List<String> prevWords = new ArrayList<>(3);
        if (!startOfSentence) {
            int sentenceStart = findSentenceBoundary(prefix);
            String sentencePart = prefix.substring(sentenceStart).trim();
            if (!sentencePart.isEmpty()) {
                String[] rawTokens = sentencePart.split("\\s+");
                int startIdx = Math.max(0, rawTokens.length - 3);
                for (int i = startIdx; i < rawTokens.length; i++) {
                    String cleaned = stripOuterPunctuation(rawTokens[i]);
                    if (!cleaned.isEmpty()) {
                        prevWords.add(cleaned);
                    }
                }
            }
        }
        return new ContextWindow(prefix, Collections.unmodifiableList(prevWords), startOfSentence);
    }

    static String extractSentenceForNeurocorrect(CharSequence textBeforeCursor) {
        if (textBeforeCursor == null || textBeforeCursor.length() == 0) {
            return null;
        }
        String text = textBeforeCursor.toString();
        int boundary = findSentenceBoundary(text);
        String candidate = text.substring(boundary).trim();
        if (candidate.length() < MIN_NEURO_CHARS || candidate.length() > MAX_NEURO_CHARS) {
            return null;
        }
        String[] words = candidate.split("\\s+");
        if (words.length < MIN_NEURO_WORDS) {
            return null;
        }
        return candidate;
    }

    static boolean needsLeadingSpaceBeforeWord(CharSequence textBeforeCursor) {
        if (textBeforeCursor == null || textBeforeCursor.length() == 0) {
            return false;
        }
        char last = textBeforeCursor.charAt(textBeforeCursor.length() - 1);
        if (Character.isWhitespace(last)) {
            return false;
        }
        return last != '(' && last != '[' && last != '{' && last != '"'
                && last != '\'' && last != '\u00ab' && last != '/' && last != '\n';
    }

    private static int findSentenceBoundary(String text) {
        for (int i = text.length() - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == '\n' || c == '.' || c == '!' || c == '?' || c == '\u2026') {
                return i + 1;
            }
        }
        return 0;
    }

    private static String stripOuterPunctuation(String token) {
        int start = 0;
        int end = token.length();
        while (start < end && !Character.isLetterOrDigit(token.codePointAt(start))) {
            start += Character.charCount(token.codePointAt(start));
        }
        while (end > start) {
            int cp = token.codePointBefore(end);
            if (Character.isLetterOrDigit(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return token.substring(start, end);
    }

    private static String rtrim(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    private static String capitalizeFirstCodePoint(String word) {
        if (word == null || word.isEmpty()) {
            return word;
        }
        int cp = word.codePointAt(0);
        if (Character.isUpperCase(cp)) {
            return word;
        }
        int upper = Character.toTitleCase(cp);
        return new String(Character.toChars(upper)) + word.substring(Character.charCount(cp));
    }

    // ---- Android Runtime Adapters (only invoked on device, never during JVM unit tests) ----

    public static EnginePort wrapEngine(YandexT9Engine engine) {
        return new EnginePort() {
            @Override
            public boolean ensureLoadedForLocale(String locale) {
                return engine != null && engine.ensureLoadedForLocale(locale);
            }

            @Override
            public boolean isLocaleReadyFast(String locale) {
                return engine != null && engine.isLocaleReadyFast(locale);
            }

            @Override
            public void ensureLoadedForLocaleAsync(String locale) {
                if (engine != null) {
                    engine.ensureLoadedForLocale(locale);
                }
            }

            @Override
            public boolean isNativeLoaded() {
                return (engine != null && engine.isNativeLoadedFast())
                        || YandexNativeLibraryLoader.isT9Loaded();
            }

            @Override
            public void updateKeyboardLayout(String locale, String layoutId, int width, int height,
                    int mostCommonKeyWidth, int mostCommonKeyHeight,
                    List<YandexT9ProtoModels.KeyRect> keys) {
                if (engine != null) {
                    engine.updateKeyboardLayout(locale, layoutId, width, height,
                            mostCommonKeyWidth, mostCommonKeyHeight, keys);
                }
            }

            @Override
            public YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale,
                    String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
                    List<String> prevWords, boolean startOfSentence, String fullContext,
                    String packageName, boolean isSwipe,
                    int capitalizationMode, boolean autocorrectEnabled) {
                return querySuggestions(locale, typedInput, points, prevWords, startOfSentence,
                        fullContext, packageName, isSwipe, isSwipe, capitalizationMode,
                        autocorrectEnabled);
            }

            @Override
            public YandexT9ProtoModels.SuggestionsResult querySuggestions(String locale,
                    String typedInput, List<YandexT9ProtoModels.TouchPoint> points,
                    List<String> prevWords, boolean startOfSentence, String fullContext,
                    String packageName, boolean isSwipe, boolean isFinalSwipe,
                    int capitalizationMode, boolean autocorrectEnabled) {
                if (engine == null) {
                    return YandexT9ProtoModels.SuggestionsResult.empty();
                }
                return engine.querySuggestions(locale, typedInput, points, prevWords,
                        startOfSentence, fullContext, packageName, isSwipe, isFinalSwipe,
                        capitalizationMode, autocorrectEnabled);
            }

            @Override
            public boolean isKnownDictionaryWord(String locale, String word) {
                return engine != null && engine.isKnownDictionaryWord(locale, word);
            }

            @Override
            public long getPersonalDictClearEpoch() {
                return engine != null ? engine.getPersonalDictClearEpoch() : 0L;
            }

            @Override
            public void recordAcceptedWord(String locale, String typedWord, String acceptedWord,
                    String prevWord, boolean isSwipe) {
                if (engine != null) {
                    engine.recordAcceptedWord(locale, typedWord, acceptedWord, prevWord, isSwipe);
                }
            }

            @Override
            public void savePersonalDictionariesAsync() {
                if (engine != null) {
                    engine.savePersonalDictionariesAsync();
                }
            }
        };
    }

    public static NeurocorrectPort wrapNeurocorrect(YandexNeurocorrectEngine neuro) {
        return new NeurocorrectPort() {
            @Override
            public boolean isAvailable() {
                return neuro != null && neuro.isAvailable();
            }

            @Override
            public void requestCorrectionAsync(String sentence,
                    YandexNeurocorrectEngine.Callback callback) {
                if (neuro != null) {
                    neuro.requestCorrectionAsync(sentence, callback);
                }
            }
        };
    }

    public static SettingsPort wrapSettings(Context context) {
        Context appContext = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        return new SettingsPort() {
            @Override
            public boolean isEnabled() {
                return YandexT9Settings.isEnabled(appContext);
            }

            @Override
            public boolean isAutocorrectEnabled() {
                return YandexT9Settings.isAutocorrectEnabled(appContext);
            }

            @Override
            public boolean isSwipeEnabled() {
                return YandexT9Settings.isSwipeEnabled(appContext);
            }

            @Override
            public boolean isMultiAutoccEnabled() {
                return YandexT9Settings.isMultiAutoccEnabled(appContext);
            }

            @Override
            public boolean isNeurocorrectEnabled() {
                return YandexT9Settings.isNeurocorrectEnabled(appContext);
            }

            @Override
            public boolean isCoreEngineReady() {
                return appContext != null
                        && YandexT9AssetManager.getInstance(appContext).isCoreEngineReady();
            }

            @Override
            public boolean isLanguageDownloaded(String locale) {
                return appContext != null
                        && YandexT9AssetManager.getInstance(appContext).isLanguageDownloaded(locale);
            }

            @Override
            public boolean isSetupBannerDismissed() {
                return YandexT9Settings.isSetupBannerDismissed(appContext);
            }

            @Override
            public void dismissSetupBanner() {
                YandexT9Settings.setSetupBannerDismissed(appContext, true);
            }
        };
    }

    public static TextEditorPort wrapInputConnection(InputConnection ic) {
        if (ic == null) {
            return null;
        }
        return new TextEditorPort() {
            @Override
            public CharSequence getTextBeforeCursor(int n) {
                return ic.getTextBeforeCursor(n, 0);
            }

            @Override
            public CharSequence getTextAfterCursor(int n) {
                return ic.getTextAfterCursor(n, 0);
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                return ic.setComposingText(text, newCursorPosition);
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                return ic.commitText(text, newCursorPosition);
            }

            @Override
            public boolean finishComposingText() {
                return ic.finishComposingText();
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                return ic.deleteSurroundingText(beforeLength, afterLength);
            }

            @Override
            public void beginBatchEdit() {
                ic.beginBatchEdit();
            }

            @Override
            public void endBatchEdit() {
                ic.endBatchEdit();
            }
        };
    }

    public boolean dispatchAndroidMotionEvent(View softKeyboardView, MotionEvent event,
            InputConnection ic, Context context) {
        if (softKeyboardView == null || event == null || ic == null
                || event.getPointerCount() <= 0) {
            return false;
        }
        if (dispatchingSyntheticCancel) {
            return false;
        }
        int actionMasked = event.getActionMasked();
        int actionIndex = event.getActionIndex();
        int pointerId;
        int movePointerIdx = 0;
        float x;
        float y;
        if (actionMasked == MotionEvent.ACTION_POINTER_DOWN
                || actionMasked == MotionEvent.ACTION_POINTER_UP) {
            pointerId = event.getPointerId(actionIndex);
            x = event.getX(actionIndex);
            y = event.getY(actionIndex);
        } else if (actionMasked == MotionEvent.ACTION_MOVE && activePointerId >= 0) {
            int activeIdx = event.findPointerIndex(activePointerId);
            if (activeIdx < 0) {
                activeIdx = 0;
            }
            movePointerIdx = activeIdx;
            pointerId = event.getPointerId(activeIdx);
            x = event.getX(activeIdx);
            y = event.getY(activeIdx);
        } else {
            pointerId = event.getPointerId(0);
            x = event.getX(0);
            y = event.getY(0);
        }

        int viewIdentity = System.identityHashCode(softKeyboardView);
        int viewWidth = softKeyboardView.getWidth();
        int viewHeight = softKeyboardView.getHeight();
        GboardKeyLayoutInspector.LayoutSnapshot cached;
        boolean needInspect;
        synchronized (stateLock) {
            cached = cachedGestureLayout;
            needInspect = layoutCacheDirty
                    || cached == null
                    || cachedLayoutViewIdHash != viewIdentity
                    || cachedLayoutWidth != viewWidth
                    || cachedLayoutHeight != viewHeight;
        }
        if (!needInspect && (actionMasked == MotionEvent.ACTION_DOWN
                || actionMasked == MotionEvent.ACTION_POINTER_DOWN)) {
            if (!GboardKeyLayoutInspector.isSnapshotStillValid(cached, softKeyboardView)) {
                needInspect = true;
            }
        }

        GboardKeyLayoutInspector.LayoutSnapshot layout;
        if (needInspect) {
            layout = GboardKeyLayoutInspector.inspect(softKeyboardView, context);
            synchronized (stateLock) {
                cachedGestureLayout = layout;
                cachedLayoutViewIdHash = viewIdentity;
                cachedLayoutWidth = viewWidth;
                cachedLayoutHeight = viewHeight;
                layoutCacheDirty = (layout == null);
            }
        } else {
            layout = cached;
        }
        if (layout == null) {
            if (actionMasked == MotionEvent.ACTION_DOWN) {
                YandexT9Diagnostics.recordBypass(
                        YandexT9Diagnostics.BYPASS_NO_LAYOUT, "inspect_returned_null");
                resetGestureAndTrail(true);
            }
            return false;
        }
        if (actionMasked == MotionEvent.ACTION_MOVE) {
            int historySize = event.getHistorySize();
            if (historySize > 0 && layout.isAlphabeticKeyboard()
                    && activeEditorField != null && activeEditorField.isEligibleForT9()
                    && settings.isCoreEngineReady()
                    && settings.isLanguageDownloaded(layout.locale)
                    && engine != null && engine.isLocaleReadyFast(layout.locale)) {
                for (int h = 0; h < historySize; h++) {
                    appendSwipeMoveHistory(
                            pointerId,
                            event.getHistoricalX(movePointerIdx, h),
                            event.getHistoricalY(movePointerIdx, h),
                            event.getHistoricalEventTime(h));
                }
            }
        }
        return onTouchEventInternal(layout, wrapInputConnection(ic), actionMasked, pointerId,
                x, y, event.getDownTime(), event.getEventTime());
    }
}
