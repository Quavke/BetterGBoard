package dev.jason.gboardpatches.extension.yandext9.diagnostics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java, thread-safe runtime diagnostics state shared across lifecycle hooks, layout
 * inspection, input controller, native library loading, dictionary opening, and Setup UI.
 *
 * <p>All methods are lock-free or non-blocking, never throw, and carry zero {@code android.*}
 * dependencies so pure-JVM unit tests can inspect and reset diagnostic state directly.
 */
public final class YandexT9Diagnostics {
    public static final String BYPASS_NONE = "OK";
    public static final String BYPASS_DISABLED = "DISABLED";
    public static final String BYPASS_SETUP_INCOMPLETE = "SETUP_INCOMPLETE";
    public static final String BYPASS_INELIGIBLE_FIELD = "INELIGIBLE_FIELD";
    public static final String BYPASS_NO_LAYOUT = "NO_LAYOUT";
    public static final String BYPASS_TOO_FEW_LETTERS = "TOO_FEW_LETTERS";
    public static final String BYPASS_LOCALE_NOT_DOWNLOADED = "LOCALE_NOT_DOWNLOADED";
    public static final String BYPASS_NATIVE_LOAD_FAILED = "NATIVE_LOAD_FAILED";
    public static final String BYPASS_DICT_OPEN_FAILED = "DICT_OPEN_FAILED";
    public static final String BYPASS_BAR_PLACEMENT_NULL = "BAR_PLACEMENT_NULL";
    public static final String BYPASS_EXCEPTION = "EXCEPTION";

    private static final int MAX_QUERY_LEN = 32;
    private static final int MAX_DETAIL_LEN = 240;

    private static final AtomicInteger startInputViewCount = new AtomicInteger();
    private static final AtomicInteger selectionUpdatedCount = new AtomicInteger();
    private static final AtomicInteger finishInputViewCount = new AtomicInteger();
    private static final AtomicInteger windowHiddenCount = new AtomicInteger();
    private static final AtomicInteger touchSeenCount = new AtomicInteger();
    private static final AtomicInteger headerTouchSeenCount = new AtomicInteger();
    private static final AtomicInteger touchConsumedCount = new AtomicInteger();
    private static final AtomicInteger suggestionsQueryCount = new AtomicInteger();
    private static final AtomicInteger asyncDropCount = new AtomicInteger();
    private static final AtomicInteger errorCount = new AtomicInteger();

    private static volatile boolean hasStartInputView;
    private static volatile String lastPackageName = "";
    private static volatile int lastInputType;
    private static volatile boolean lastFieldEligible;
    private static volatile boolean lastInputViewAttached;

    private static volatile String lastBypassReason = BYPASS_NONE;
    private static volatile String lastBypassDetail = "";

    private static volatile boolean hasLayoutInspection;
    private static volatile String lastViewClass = "";
    private static volatile int lastLayoutWidth;
    private static volatile int lastLayoutHeight;
    private static volatile int lastSoftKeyCount;
    private static volatile int lastLetterCount;
    private static volatile String lastLabelSource = "";
    private static volatile String lastRawSubtype = "";
    private static volatile String lastDetectedLocale = "";

    private static volatile boolean nativeLoadAttempted;
    private static volatile boolean nativeT9Loaded;
    private static volatile String lastNativeDir = "";
    private static volatile String lastNativeLoadError = "";

    private static volatile boolean multiAutoccAttempted;
    private static volatile boolean multiAutoccLoaded;
    private static volatile String lastMultiAutoccError = "";

    private static final ConcurrentHashMap<String, String> openedDicts = new ConcurrentHashMap<>();
    private static volatile String lastDictOpenError = "";

    private static final ConcurrentHashMap<String, String> proximityStates = new ConcurrentHashMap<>();

    private static volatile boolean hasSuggestions;
    private static volatile String lastSuggestLocale = "";
    private static volatile String lastSuggestQuery = "";
    private static volatile int lastSuggestCount;
    private static volatile boolean lastSuggestWillAutocorrect;
    private static volatile boolean lastSuggestIsSwipe;

    private static volatile boolean hasNativeCards;
    private static volatile int lastNativeCardCount;
    private static volatile String lastNativeCardTier = "";
    private static volatile String lastNativeCardTexts = "";

    private static volatile String lastErrorStage = "";
    private static volatile String lastErrorDetail = "";

    private YandexT9Diagnostics() {
    }

    public static void recordStartInputView(
            String packageName,
            int inputType,
            boolean eligible,
            boolean inputViewAttached
    ) {
        startInputViewCount.incrementAndGet();
        lastPackageName = sanitize(packageName, 120);
        lastInputType = inputType;
        lastFieldEligible = eligible;
        lastInputViewAttached = inputViewAttached;
        hasStartInputView = true;
    }

    public static void recordSelectionUpdated() {
        selectionUpdatedCount.incrementAndGet();
    }

    public static void recordFinishInputView() {
        finishInputViewCount.incrementAndGet();
    }

    public static void recordWindowHidden() {
        windowHiddenCount.incrementAndGet();
    }

    public static void recordTouchSeen(boolean isHeaderView) {
        touchSeenCount.incrementAndGet();
        if (isHeaderView) {
            headerTouchSeenCount.incrementAndGet();
        }
    }

    public static void recordTouchConsumed() {
        touchConsumedCount.incrementAndGet();
    }

    public static void recordBypass(String reason, String detail) {
        lastBypassReason = (reason != null && !reason.trim().isEmpty())
                ? sanitize(reason, 64)
                : BYPASS_NONE;
        lastBypassDetail = sanitize(detail, MAX_DETAIL_LEN);
    }

    public static void recordLayoutInspection(
            String viewClass,
            int width,
            int height,
            int softKeyCount,
            int letterCount,
            String labelSource,
            String rawSubtype,
            String detectedLocale
    ) {
        lastViewClass = sanitize(viewClass, 96);
        lastLayoutWidth = width;
        lastLayoutHeight = height;
        lastSoftKeyCount = softKeyCount;
        lastLetterCount = letterCount;
        lastLabelSource = sanitize(labelSource, 32);
        lastRawSubtype = sanitize(rawSubtype, 48);
        lastDetectedLocale = sanitize(detectedLocale, 48);
        hasLayoutInspection = true;
    }

    public static void recordNativeLoad(boolean t9Loaded, String nativeDir, String error) {
        nativeLoadAttempted = true;
        nativeT9Loaded = t9Loaded;
        lastNativeDir = sanitize(nativeDir, MAX_DETAIL_LEN);
        lastNativeLoadError = sanitize(error, MAX_DETAIL_LEN);
    }

    public static void recordMultiAutocc(boolean loaded, String error) {
        multiAutoccAttempted = true;
        multiAutoccLoaded = loaded;
        lastMultiAutoccError = sanitize(error, MAX_DETAIL_LEN);
    }

    public static void recordDictOpen(String locale, long handle, long fileBytes, String error) {
        String key = (locale != null && !locale.trim().isEmpty())
                ? sanitize(locale, 32)
                : "?";
        String err = sanitize(error, MAX_DETAIL_LEN);
        StringBuilder entry = new StringBuilder(64);
        entry.append("handle=").append(handle);
        entry.append(" bytes=").append(fileBytes);
        if (!err.isEmpty()) {
            entry.append(" err=").append(err);
            lastDictOpenError = key + ": " + err;
        }
        openedDicts.put(key, entry.toString());
    }

    public static void recordProximity(String locale, long handle, int keyCount) {
        String key = (locale != null && !locale.trim().isEmpty())
                ? sanitize(locale, 32)
                : "?";
        proximityStates.put(key, "handle=" + handle + " keys=" + keyCount);
    }

    public static void recordSuggestions(
            String locale,
            String query,
            int count,
            boolean willAutocorrect,
            boolean isSwipe
    ) {
        suggestionsQueryCount.incrementAndGet();
        lastSuggestLocale = sanitize(locale, 32);
        lastSuggestQuery = sanitize(query, MAX_QUERY_LEN);
        lastSuggestCount = count;
        lastSuggestWillAutocorrect = willAutocorrect;
        lastSuggestIsSwipe = isSwipe;
        hasSuggestions = true;
    }

    public static void recordNativeCards(int cardCount, String tier, String textsSummary) {
        lastNativeCardCount = Math.max(0, cardCount);
        lastNativeCardTier = sanitize(tier, 32);
        lastNativeCardTexts = sanitize(textsSummary, MAX_DETAIL_LEN);
        hasNativeCards = true;
    }

    public static void recordAsyncDrop() {
        asyncDropCount.incrementAndGet();
    }

    public static void recordError(String stage, Throwable error) {
        errorCount.incrementAndGet();
        lastErrorStage = sanitize(stage, 64);
        lastErrorDetail = formatThrowable(error);
    }

    public static void resetForTests() {
        startInputViewCount.set(0);
        selectionUpdatedCount.set(0);
        finishInputViewCount.set(0);
        windowHiddenCount.set(0);
        touchSeenCount.set(0);
        headerTouchSeenCount.set(0);
        touchConsumedCount.set(0);
        suggestionsQueryCount.set(0);
        asyncDropCount.set(0);
        errorCount.set(0);

        hasStartInputView = false;
        lastPackageName = "";
        lastInputType = 0;
        lastFieldEligible = false;
        lastInputViewAttached = false;

        lastBypassReason = BYPASS_NONE;
        lastBypassDetail = "";

        hasLayoutInspection = false;
        lastViewClass = "";
        lastLayoutWidth = 0;
        lastLayoutHeight = 0;
        lastSoftKeyCount = 0;
        lastLetterCount = 0;
        lastLabelSource = "";
        lastRawSubtype = "";
        lastDetectedLocale = "";

        nativeLoadAttempted = false;
        nativeT9Loaded = false;
        lastNativeDir = "";
        lastNativeLoadError = "";

        multiAutoccAttempted = false;
        multiAutoccLoaded = false;
        lastMultiAutoccError = "";

        openedDicts.clear();
        lastDictOpenError = "";
        proximityStates.clear();

        hasSuggestions = false;
        lastSuggestLocale = "";
        lastSuggestQuery = "";
        lastSuggestCount = 0;
        lastSuggestWillAutocorrect = false;
        lastSuggestIsSwipe = false;

        hasNativeCards = false;
        lastNativeCardCount = 0;
        lastNativeCardTier = "";
        lastNativeCardTexts = "";

        lastErrorStage = "";
        lastErrorDetail = "";
    }

    public static String formatSummary() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("Hooks: start=").append(startInputViewCount.get())
                .append(" sel=").append(selectionUpdatedCount.get())
                .append(" finish=").append(finishInputViewCount.get())
                .append(" hide=").append(windowHiddenCount.get())
                .append(" touch=").append(touchSeenCount.get())
                .append(" (hdr=").append(headerTouchSeenCount.get()).append(')')
                .append(" consumed=").append(touchConsumedCount.get())
                .append('\n');

        sb.append("Bypass: ").append(lastBypassReason);
        if (!lastBypassDetail.isEmpty()) {
            sb.append(" (").append(lastBypassDetail).append(')');
        }
        sb.append('\n');

        if (hasStartInputView) {
            sb.append("Editor: pkg=").append(lastPackageName.isEmpty() ? "<empty>" : lastPackageName)
                    .append(" inputType=0x").append(Integer.toHexString(lastInputType))
                    .append(" eligible=").append(lastFieldEligible)
                    .append(" inputView=").append(lastInputViewAttached)
                    .append('\n');
        } else {
            sb.append("Editor: none\n");
        }

        if (hasLayoutInspection) {
            sb.append("Layout: ").append(lastViewClass.isEmpty() ? "?" : lastViewClass)
                    .append(' ').append(lastLayoutWidth).append('x').append(lastLayoutHeight)
                    .append(" softKeys=").append(lastSoftKeyCount)
                    .append(" letters=").append(lastLetterCount)
                    .append(" src=").append(lastLabelSource.isEmpty() ? "?" : lastLabelSource)
                    .append(" subtype=").append(lastRawSubtype.isEmpty() ? "<empty>" : lastRawSubtype)
                    .append(" -> ").append(lastDetectedLocale.isEmpty() ? "<none>" : lastDetectedLocale)
                    .append('\n');
        } else {
            sb.append("Layout: none\n");
        }

        if (nativeLoadAttempted) {
            sb.append("Native: loaded=").append(nativeT9Loaded)
                    .append(" dir=").append(lastNativeDir.isEmpty() ? "<empty>" : lastNativeDir);
            if (!lastNativeLoadError.isEmpty()) {
                sb.append(" err=").append(lastNativeLoadError);
            }
            sb.append('\n');
        } else {
            sb.append("Native: not attempted\n");
        }

        if (multiAutoccAttempted) {
            sb.append("MultiAutocc: loaded=").append(multiAutoccLoaded);
            if (!lastMultiAutoccError.isEmpty()) {
                sb.append(" err=").append(lastMultiAutoccError);
            }
            sb.append('\n');
        } else {
            sb.append("MultiAutocc: not attempted\n");
        }

        sb.append("Dicts: ");
        appendMapSummary(sb, openedDicts);
        if (!lastDictOpenError.isEmpty()) {
            sb.append(" [lastErr=").append(lastDictOpenError).append(']');
        }
        sb.append('\n');

        sb.append("Proximity: ");
        appendMapSummary(sb, proximityStates);
        sb.append('\n');

        if (hasSuggestions) {
            sb.append("Suggest: queries=").append(suggestionsQueryCount.get())
                    .append(" last=[").append(lastSuggestLocale)
                    .append(" swipe=").append(lastSuggestIsSwipe)
                    .append(" q=\"").append(lastSuggestQuery).append('"')
                    .append(" count=").append(lastSuggestCount)
                    .append(" ac=").append(lastSuggestWillAutocorrect)
                    .append("] asyncDrops=").append(asyncDropCount.get())
                    .append('\n');
        } else {
            sb.append("Suggest: queries=").append(suggestionsQueryCount.get())
                    .append(" asyncDrops=").append(asyncDropCount.get())
                    .append('\n');
        }

        if (hasNativeCards) {
            sb.append("NativeCards: count=").append(lastNativeCardCount)
                    .append(" tier=").append(lastNativeCardTier.isEmpty() ? "?" : lastNativeCardTier);
            if (!lastNativeCardTexts.isEmpty()) {
                sb.append(" texts=[").append(lastNativeCardTexts).append(']');
            }
            sb.append('\n');
        } else {
            sb.append("NativeCards: none\n");
        }

        if (errorCount.get() > 0) {
            sb.append("LastError: count=").append(errorCount.get())
                    .append(" stage=").append(lastErrorStage.isEmpty() ? "?" : lastErrorStage)
                    .append(" msg=").append(lastErrorDetail);
        } else {
            sb.append("LastError: none");
        }
        return sb.toString();
    }

    private static void appendMapSummary(StringBuilder sb, ConcurrentHashMap<String, String> map) {
        if (map.isEmpty()) {
            sb.append("none");
            return;
        }
        List<String> keys = new ArrayList<>(map.keySet());
        Collections.sort(keys);
        boolean first = true;
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            String val = map.get(key);
            if (val == null) {
                continue;
            }
            if (!first) {
                sb.append(", ");
            }
            sb.append(key).append('(').append(val).append(')');
            first = false;
        }
        if (first) {
            sb.append("none");
        }
    }

    private static String formatThrowable(Throwable error) {
        if (error == null) {
            return "null";
        }
        try {
            String name = error.getClass().getSimpleName();
            if (name == null || name.isEmpty()) {
                name = error.getClass().getName();
            }
            String message = error.getMessage();
            if ((message == null || message.trim().isEmpty()) && error.getCause() != null
                    && error.getCause() != error) {
                Throwable cause = error.getCause();
                String causeMsg = cause.getMessage();
                message = cause.getClass().getSimpleName()
                        + (causeMsg != null && !causeMsg.trim().isEmpty() ? ": " + causeMsg : "");
            }
            if (message == null || message.trim().isEmpty()) {
                return sanitize(name, MAX_DETAIL_LEN);
            }
            return sanitize(name + ": " + message, MAX_DETAIL_LEN);
        } catch (Throwable ignored) {
            return "Throwable";
        }
    }

    private static String sanitize(String raw, int maxLen) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char c = raw.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') {
                sb.append(' ');
            } else if (c >= 0x20) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }
}
