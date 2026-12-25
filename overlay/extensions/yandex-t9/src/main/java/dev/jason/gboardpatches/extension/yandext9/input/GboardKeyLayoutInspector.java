package dev.jason.gboardpatches.extension.yandext9.input;

import android.content.Context;
import android.content.res.Resources;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Inspects Gboard's un-obfuscated {@code SoftKeyboardView} and {@code SoftKeyView} view hierarchy
 * to build a coordinate geometry map and infer the active layout language without relying on any
 * obfuscated Gboard class names.
 */
public final class GboardKeyLayoutInspector {
    public static final int MIN_ALPHABETIC_LETTER_KEYS = 15;
    private static final int MAX_VIEW_TREE_DEPTH = 12;

    private static final Set<String> CYRILLIC_LOCALES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "ru", "uk", "be", "kk", "bg", "sr", "mk", "ky", "tt", "ba", "tg", "mn",
                    "uz", "ce", "cv", "os", "sah", "udm", "kv", "mhr", "mrj", "myv", "mdf",
                    "krc", "av", "lez", "kum", "inh", "kbd", "ady", "ab")));

    private static final Set<String> NON_LATIN_LOCALES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "ru", "uk", "be", "kk", "bg", "sr", "mk", "ky", "tt", "ba", "tg", "mn",
                    "el", "he", "ar", "fa", "ur", "ka", "hy", "hi", "bn", "ta", "te", "ml",
                    "kn", "gu", "pa", "mr", "ne", "si", "th", "lo", "my", "km", "ja", "ko",
                    "zh", "am", "ti")));

    private static final String[] SPACE_TOKENS = {
            "space", "пробел", "пробіл", "бос орын", "leerzeichen", "espace", "espacio",
            "boşluk", "spazio", "espaço", "spatie", "spacja", "mezera", "空白", "スペース", "스페이스"
    };

    private static final String[] BACKSPACE_TOKENS = {
            "delete", "backspace", "удалить", "стереть", "видалити", "өшіру", "löschen",
            "supprimer", "borrar", "sil", "elimina", "apagar", "verwijderen", "usuń",
            "smazat", "削除", "삭제"
    };

    private static final String[] SHIFT_TOKENS = {
            "shift", "caps", "регистр", "заглавн", "верхн", "umschalt", "majuscul",
            "mayúscul", "büyük harf", "maiuscol"
    };

    private static final String[] ENTER_TOKENS = {
            "enter", "done", "search", "send", "next", "return", "go", "ввод", "готово",
            "поиск", "отправить", "далее", "перейти", "найти", "выполнить", "suchen",
            "fertig", "senden", "rechercher", "envoyer", "buscar", "enviar", "ara", "gönder"
    };

    private GboardKeyLayoutInspector() {
    }

    public enum KeyKind {
        LETTER,
        SPACE,
        BACKSPACE,
        SHIFT,
        ENTER,
        OTHER
    }

    public static final class KeyInfo {
        public final int x;
        public final int y;
        public final int width;
        public final int height;
        public final KeyKind kind;
        public final String primaryText;
        public final int charCode;
        public final int[] moreKeys;
        public final boolean uppercase;

        public KeyInfo(int x, int y, int width, int height, KeyKind kind,
                String primaryText, int charCode, int[] moreKeys, boolean uppercase) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.kind = kind == null ? KeyKind.OTHER : kind;
            this.primaryText = primaryText == null ? "" : primaryText;
            this.charCode = charCode;
            this.moreKeys = moreKeys == null ? new int[0] : moreKeys.clone();
            this.uppercase = uppercase;
        }

        public boolean contains(float px, float py) {
            return px >= x && px <= (x + width) && py >= y && py <= (y + height);
        }

        public float centerX() {
            return x + (width * 0.5f);
        }

        public float centerY() {
            return y + (height * 0.5f);
        }

        public YandexT9ProtoModels.KeyRect toProtoKeyRect() {
            return new YandexT9ProtoModels.KeyRect(
                    x, y, width, height, charCode, moreKeys.clone());
        }
    }

    public static final class LayoutSnapshot {
        public final int width;
        public final int height;
        public final String locale;
        public final String layoutId;
        public final int mostCommonKeyWidth;
        public final int mostCommonKeyHeight;
        public final int letterKeyCount;
        public final boolean shifted;
        public final int keysHash;
        public final List<KeyInfo> keys;
        public final List<YandexT9ProtoModels.KeyRect> protoKeyRects;

        public LayoutSnapshot(int width, int height, String locale, List<KeyInfo> keys) {
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
            this.locale = (locale == null || locale.isEmpty()) ? "en" : locale;
            List<KeyInfo> safeKeys = keys == null
                    ? Collections.<KeyInfo>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(keys));
            this.keys = safeKeys;

            List<YandexT9ProtoModels.KeyRect> rects = new ArrayList<>();
            List<Integer> letterWidths = new ArrayList<>();
            List<Integer> letterHeights = new ArrayList<>();
            int letters = 0;
            int uppercaseLetters = 0;
            int hash = this.locale.hashCode();
            hash = 31 * hash + this.width;
            hash = 31 * hash + this.height;

            for (KeyInfo key : safeKeys) {
                if (key.kind == KeyKind.LETTER && key.charCode > 0) {
                    letters++;
                    if (key.uppercase) {
                        uppercaseLetters++;
                    }
                    letterWidths.add(key.width);
                    letterHeights.add(key.height);
                    rects.add(key.toProtoKeyRect());
                    hash = 31 * hash + key.x;
                    hash = 31 * hash + key.y;
                    hash = 31 * hash + key.width;
                    hash = 31 * hash + key.height;
                    hash = 31 * hash + key.charCode;
                }
            }

            this.letterKeyCount = letters;
            this.shifted = letters > 0 && (uppercaseLetters * 2 >= letters);
            this.mostCommonKeyWidth = computeModeOrMedian(letterWidths, Math.max(1, this.width / 10));
            this.mostCommonKeyHeight = computeModeOrMedian(letterHeights, Math.max(1, this.height / 4));
            this.protoKeyRects = Collections.unmodifiableList(rects);
            this.keysHash = hash;
            this.layoutId = this.locale + "_" + this.width + "x" + this.height + "_" + letters;
        }

        public boolean isAlphabeticKeyboard() {
            return letterKeyCount >= MIN_ALPHABETIC_LETTER_KEYS;
        }

        public KeyInfo findKeyAt(float px, float py) {
            for (KeyInfo key : keys) {
                if (key.contains(px, py)) {
                    return key;
                }
            }
            float maxDist = Math.max(mostCommonKeyWidth, mostCommonKeyHeight) * 0.45f;
            float maxDistSq = maxDist * maxDist;
            KeyInfo nearest = null;
            float bestDistSq = maxDistSq;
            for (KeyInfo key : keys) {
                float distSq = distanceSqToRect(px, py, key);
                if (distSq <= bestDistSq) {
                    bestDistSq = distSq;
                    nearest = key;
                }
            }
            return nearest;
        }

        public KeyInfo findLetterKeyAt(float px, float py) {
            for (KeyInfo key : keys) {
                if (key.kind == KeyKind.LETTER && key.contains(px, py)) {
                    return key;
                }
            }
            float tolerance = Math.max(4f, mostCommonKeyWidth * 0.18f);
            float maxDistSq = tolerance * tolerance;
            KeyInfo nearest = null;
            float bestDistSq = maxDistSq;
            for (KeyInfo key : keys) {
                if (key.kind != KeyKind.LETTER) {
                    continue;
                }
                float distSq = distanceSqToRect(px, py, key);
                if (distSq <= bestDistSq) {
                    bestDistSq = distSq;
                    nearest = key;
                }
            }
            return nearest;
        }

        private static float distanceSqToRect(float px, float py, KeyInfo key) {
            float dx = 0f;
            if (px < key.x) {
                dx = key.x - px;
            } else if (px > key.x + key.width) {
                dx = px - (key.x + key.width);
            }
            float dy = 0f;
            if (py < key.y) {
                dy = key.y - py;
            } else if (py > key.y + key.height) {
                dy = py - (key.y + key.height);
            }
            return (dx * dx) + (dy * dy);
        }
    }

    /**
     * Extracts all visible {@code SoftKeyView} bounds and labels from {@code softKeyboardView}.
     * Returns {@code null} if the view is not laid out or cannot be inspected safely.
     */
    public static LayoutSnapshot inspect(View softKeyboardView, Context context) {
        if (!(softKeyboardView instanceof ViewGroup)) {
            return null;
        }
        ViewGroup root = (ViewGroup) softKeyboardView;
        int rootWidth = root.getWidth();
        int rootHeight = root.getHeight();
        if (rootWidth <= 0 || rootHeight <= 0) {
            return null;
        }

        int[] rootLocation = new int[2];
        root.getLocationInWindow(rootLocation);

        List<KeyInfo> keys = new ArrayList<>(48);
        List<Integer> letterCodePoints = new ArrayList<>(40);
        collectSoftKeyViews(root, rootLocation[0], rootLocation[1], rootWidth, rootHeight,
                0, keys, letterCodePoints);

        if (keys.isEmpty()) {
            return null;
        }

        String subtypeLocale = readCurrentSubtypeLocale(context);
        String detectedLocale = detectLocale(letterCodePoints, subtypeLocale);
        return new LayoutSnapshot(rootWidth, rootHeight, detectedLocale, keys);
    }

    /**
     * Pure-Java locale inference combining observed key alphabet code points with Android's
     * current IME subtype language tag.
     */
    public static String detectLocale(Collection<Integer> letterCodePoints,
            String imeSubtypeLocaleTag) {
        String subtypeBase = normalizePrimaryLanguage(imeSubtypeLocaleTag);
        if (letterCodePoints == null || letterCodePoints.isEmpty()) {
            return subtypeBase != null ? subtypeBase : "en";
        }

        int cyrillicCount = 0;
        int latinCount = 0;
        int greekCount = 0;
        int hebrewCount = 0;
        int arabicCount = 0;
        int georgianCount = 0;
        int armenianCount = 0;
        int devanagariCount = 0;

        boolean hasUkSpecific = false;
        boolean hasBeSpecific = false;
        boolean hasKkSpecific = false;
        boolean hasGermanDiacritic = false;
        boolean hasTurkishDiacritic = false;
        boolean hasSpanishN = false;
        boolean hasFrenchDiacritic = false;
        boolean hasPolishDiacritic = false;

        for (Integer boxed : letterCodePoints) {
            if (boxed == null) {
                continue;
            }
            int cp = Character.toLowerCase(boxed.intValue());
            if (cp >= 0x0400 && cp <= 0x052F) {
                cyrillicCount++;
                if (cp == 0x0456 || cp == 0x0457 || cp == 0x0454 || cp == 0x0491) {
                    // і, ї, є, ґ
                    hasUkSpecific = true;
                } else if (cp == 0x045E) {
                    // ў
                    hasBeSpecific = true;
                } else if (cp == 0x04D9 || cp == 0x0493 || cp == 0x049B || cp == 0x04A3
                        || cp == 0x04E9 || cp == 0x04B1 || cp == 0x04AF || cp == 0x04BB) {
                    // ә, ғ, қ, ң, ө, ұ, ү, һ
                    hasKkSpecific = true;
                }
            } else if ((cp >= 'a' && cp <= 'z') || (cp >= 0x00C0 && cp <= 0x024F)
                    || (cp >= 0x1E00 && cp <= 0x1EFF)) {
                latinCount++;
                if (cp == 0x00E4 || cp == 0x00F6 || cp == 0x00FC || cp == 0x00DF) {
                    // ä, ö, ü, ß
                    hasGermanDiacritic = true;
                }
                if (cp == 0x011F || cp == 0x015F || cp == 0x0131) {
                    // ğ, ş, ı
                    hasTurkishDiacritic = true;
                }
                if (cp == 0x00F1) {
                    // ñ
                    hasSpanishN = true;
                }
                if (cp == 0x00E9 || cp == 0x00E8 || cp == 0x00E0 || cp == 0x00E7) {
                    // é, è, à, ç
                    hasFrenchDiacritic = true;
                }
                if (cp == 0x0142 || cp == 0x0105 || cp == 0x0119 || cp == 0x017A || cp == 0x017C) {
                    // ł, ą, ę, ź, ż
                    hasPolishDiacritic = true;
                }
            } else if (cp >= 0x0370 && cp <= 0x03FF) {
                greekCount++;
            } else if (cp >= 0x0590 && cp <= 0x05FF) {
                hebrewCount++;
            } else if (cp >= 0x0600 && cp <= 0x06FF) {
                arabicCount++;
            } else if (cp >= 0x10A0 && cp <= 0x10FF) {
                georgianCount++;
            } else if (cp >= 0x0530 && cp <= 0x058F) {
                armenianCount++;
            } else if (cp >= 0x0900 && cp <= 0x097F) {
                devanagariCount++;
            }
        }

        if (cyrillicCount >= latinCount && cyrillicCount >= 6) {
            if (hasKkSpecific) {
                return "kk";
            }
            if (hasBeSpecific) {
                return "be";
            }
            if (hasUkSpecific) {
                return "uk";
            }
            if (subtypeBase != null && CYRILLIC_LOCALES.contains(subtypeBase)) {
                return subtypeBase;
            }
            return "ru";
        }

        if (latinCount >= 6) {
            if (subtypeBase != null && !NON_LATIN_LOCALES.contains(subtypeBase)) {
                return subtypeBase;
            }
            if (hasTurkishDiacritic) {
                return "tr";
            }
            if (hasGermanDiacritic) {
                return "de";
            }
            if (hasSpanishN) {
                return "es";
            }
            if (hasPolishDiacritic) {
                return "pl";
            }
            if (hasFrenchDiacritic) {
                return "fr";
            }
            return "en";
        }

        if (greekCount >= 6) {
            return "el";
        }
        if (hebrewCount >= 6) {
            return "he";
        }
        if (arabicCount >= 6) {
            return subtypeBase != null && ("fa".equals(subtypeBase) || "ur".equals(subtypeBase))
                    ? subtypeBase : "ar";
        }
        if (georgianCount >= 6) {
            return "ka";
        }
        if (armenianCount >= 6) {
            return "hy";
        }
        if (devanagariCount >= 6) {
            return "hi";
        }

        return subtypeBase != null ? subtypeBase : "en";
    }

    static String normalizePrimaryLanguage(String localeTag) {
        if (localeTag == null) {
            return null;
        }
        String trimmed = localeTag.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String normalized = trimmed.replace('_', '-');
        int sep = normalized.indexOf('-');
        String primary = (sep > 0 ? normalized.substring(0, sep) : normalized)
                .toLowerCase(Locale.ROOT);
        if ("iw".equals(primary)) {
            return "he";
        }
        if ("in".equals(primary)) {
            return "id";
        }
        if ("ji".equals(primary)) {
            return "yi";
        }
        return primary.isEmpty() ? null : primary;
    }

    private static void collectSoftKeyViews(View current, int rootX, int rootY,
            int rootWidth, int rootHeight, int depth,
            List<KeyInfo> outKeys, List<Integer> outLetterCodePoints) {
        if (current == null || depth > MAX_VIEW_TREE_DEPTH
                || current.getVisibility() != View.VISIBLE
                || current.getWidth() <= 0 || current.getHeight() <= 0) {
            return;
        }

        if (isSoftKeyView(current)) {
            KeyInfo info = inspectSoftKeyView(current, rootX, rootY, rootWidth, rootHeight);
            if (info != null) {
                outKeys.add(info);
                if (info.kind == KeyKind.LETTER && info.charCode > 0) {
                    outLetterCodePoints.add(Integer.valueOf(info.charCode));
                }
            }
            return;
        }

        if (current instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) current;
            int childCount = group.getChildCount();
            for (int i = 0; i < childCount; i++) {
                collectSoftKeyViews(group.getChildAt(i), rootX, rootY, rootWidth, rootHeight,
                        depth + 1, outKeys, outLetterCodePoints);
            }
        }
    }

    private static boolean isSoftKeyView(View view) {
        String className = view.getClass().getName();
        return className.endsWith(".SoftKeyView") || "SoftKeyView".equals(className);
    }

    private static KeyInfo inspectSoftKeyView(View keyView, int rootX, int rootY,
            int rootWidth, int rootHeight) {
        int[] loc = new int[2];
        keyView.getLocationInWindow(loc);
        int x = loc[0] - rootX;
        int y = loc[1] - rootY;
        int w = keyView.getWidth();
        int h = keyView.getHeight();
        if (w <= 0 || h <= 0) {
            return null;
        }

        List<LabelCandidate> labels = new ArrayList<>(4);
        collectVisibleTextViews(keyView, 0, labels);

        LabelCandidate primaryLabel = pickPrimaryLabel(labels);
        String primaryText = primaryLabel != null ? primaryLabel.text : "";

        CharSequence contentDescSeq = keyView.getContentDescription();
        String contentDesc = contentDescSeq != null
                ? contentDescSeq.toString().trim().toLowerCase(Locale.ROOT) : "";
        String idName = resolveResourceEntryName(keyView);

        // Single-letter labels take precedence unless explicitly marked as a control key.
        if (!primaryText.isEmpty() && primaryText.codePointCount(0, primaryText.length()) == 1) {
            int rawCp = primaryText.codePointAt(0);
            if (Character.isLetter(rawCp) && !matchesAny(idName, "space", "del", "shift", "enter")) {
                int lowerCp = Character.toLowerCase(rawCp);
                boolean isUpper = Character.isUpperCase(rawCp);
                int[] moreKeys = extractSecondaryChars(labels, primaryLabel, lowerCp);
                return new KeyInfo(x, y, w, h, KeyKind.LETTER, primaryText, lowerCp, moreKeys, isUpper);
            }
        }

        KeyKind kind = classifyControlKey(primaryText, contentDesc, idName, y, w, rootWidth, rootHeight);
        return new KeyInfo(x, y, w, h, kind, primaryText, 0, null, false);
    }

    private static KeyKind classifyControlKey(String primaryText, String contentDesc,
            String idName, int y, int width, int rootWidth, int rootHeight) {
        if (containsAnyToken(contentDesc, BACKSPACE_TOKENS)
                || matchesAny(idName, "del", "backspace")
                || "⌫".equals(primaryText) || "\u232b".equals(primaryText)) {
            return KeyKind.BACKSPACE;
        }
        if (containsAnyToken(contentDesc, SPACE_TOKENS)
                || matchesAny(idName, "space")
                || (width >= Math.round(rootWidth * 0.25f) && y >= Math.round(rootHeight * 0.65f))) {
            return KeyKind.SPACE;
        }
        if (containsAnyToken(contentDesc, SHIFT_TOKENS)
                || matchesAny(idName, "shift")
                || "⇧".equals(primaryText) || "⇪".equals(primaryText)) {
            return KeyKind.SHIFT;
        }
        if (containsAnyToken(contentDesc, ENTER_TOKENS)
                || matchesAny(idName, "enter", "action")
                || "↵".equals(primaryText) || "⏎".equals(primaryText)) {
            return KeyKind.ENTER;
        }
        return KeyKind.OTHER;
    }

    private static void collectVisibleTextViews(View view, int depth, List<LabelCandidate> out) {
        if (view == null || depth > 6 || view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (view instanceof TextView) {
            TextView textView = (TextView) view;
            CharSequence seq = textView.getText();
            if (seq != null) {
                String trimmed = seq.toString().trim();
                if (!trimmed.isEmpty()) {
                    out.add(new LabelCandidate(trimmed, textView.getTextSize()));
                }
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            int count = group.getChildCount();
            for (int i = 0; i < count; i++) {
                collectVisibleTextViews(group.getChildAt(i), depth + 1, out);
            }
        }
    }

    private static LabelCandidate pickPrimaryLabel(List<LabelCandidate> labels) {
        LabelCandidate best = null;
        for (LabelCandidate candidate : labels) {
            if (best == null) {
                best = candidate;
                continue;
            }
            boolean candSingleLetter = isSingleLetter(candidate.text);
            boolean bestSingleLetter = isSingleLetter(best.text);
            if (candidate.textSizePx > best.textSizePx + 1.0f) {
                best = candidate;
            } else if (Math.abs(candidate.textSizePx - best.textSizePx) <= 1.0f) {
                if (candSingleLetter && !bestSingleLetter) {
                    best = candidate;
                } else if (candSingleLetter == bestSingleLetter
                        && candidate.text.length() < best.text.length()) {
                    best = candidate;
                }
            }
        }
        return best;
    }

    private static int[] extractSecondaryChars(List<LabelCandidate> labels,
            LabelCandidate primary, int primaryLowerCp) {
        if (labels.size() <= 1) {
            return new int[0];
        }
        List<Integer> secondary = new ArrayList<>(2);
        for (LabelCandidate candidate : labels) {
            if (candidate == primary) {
                continue;
            }
            if (candidate.text.codePointCount(0, candidate.text.length()) == 1) {
                int cp = Character.toLowerCase(candidate.text.codePointAt(0));
                if (Character.isLetter(cp) && cp != primaryLowerCp && !secondary.contains(cp)) {
                    secondary.add(Integer.valueOf(cp));
                }
            }
        }
        if (secondary.isEmpty()) {
            return new int[0];
        }
        int[] result = new int[secondary.size()];
        for (int i = 0; i < secondary.size(); i++) {
            result[i] = secondary.get(i).intValue();
        }
        return result;
    }

    private static boolean isSingleLetter(String text) {
        return text != null
                && !text.isEmpty()
                && text.codePointCount(0, text.length()) == 1
                && Character.isLetter(text.codePointAt(0));
    }

    private static String resolveResourceEntryName(View view) {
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
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String readCurrentSubtypeLocale(Context context) {
        if (context == null) {
            return null;
        }
        try {
            Object service = context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (!(service instanceof InputMethodManager)) {
                return null;
            }
            InputMethodManager imm = (InputMethodManager) service;
            InputMethodSubtype subtype = imm.getCurrentInputMethodSubtype();
            if (subtype == null) {
                return null;
            }
            String tag = subtype.getLanguageTag();
            if (tag != null && !tag.isEmpty()) {
                return tag;
            }
            String legacy = subtype.getLocale();
            return (legacy != null && !legacy.isEmpty()) ? legacy : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean containsAnyToken(String haystack, String[] tokens) {
        if (haystack == null || haystack.isEmpty()) {
            return false;
        }
        for (String token : tokens) {
            if (haystack.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAny(String haystack, String... tokens) {
        if (haystack == null || haystack.isEmpty()) {
            return false;
        }
        for (String token : tokens) {
            if (haystack.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static int computeModeOrMedian(List<Integer> values, int fallback) {
        if (values == null || values.isEmpty()) {
            return Math.max(1, fallback);
        }
        Map<Integer, Integer> counts = new HashMap<>();
        int bestVal = values.get(0).intValue();
        int bestCount = 0;
        for (Integer v : values) {
            int val = v.intValue();
            if (val <= 0) {
                continue;
            }
            // Bucket within 2px to tolerate rounding jitter across key rows.
            int bucket = (val / 2) * 2;
            int nextCount = counts.getOrDefault(Integer.valueOf(bucket), Integer.valueOf(0)).intValue() + 1;
            counts.put(Integer.valueOf(bucket), Integer.valueOf(nextCount));
            if (nextCount > bestCount) {
                bestCount = nextCount;
                bestVal = val;
            }
        }
        return Math.max(1, bestVal);
    }

    private static final class LabelCandidate {
        final String text;
        final float textSizePx;

        LabelCandidate(String text, float textSizePx) {
            this.text = text;
            this.textSizePx = textSizePx;
        }
    }
}
