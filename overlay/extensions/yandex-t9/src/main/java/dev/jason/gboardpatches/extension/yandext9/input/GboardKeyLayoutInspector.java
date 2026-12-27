package dev.jason.gboardpatches.extension.yandext9.input;

import android.content.Context;
import android.content.res.Resources;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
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
import java.util.WeakHashMap;

import dev.jason.gboardpatches.extension.yandext9.diagnostics.YandexT9Diagnostics;
import dev.jason.gboardpatches.extension.yandext9.engine.YandexT9ProtoModels;

/**
 * Inspects Gboard's un-obfuscated {@code SoftKeyboardView} and {@code SoftKeyView} view hierarchy
 * to build a coordinate geometry map and infer the active layout language without relying on any
 * obfuscated Gboard class names.
 */
public final class GboardKeyLayoutInspector {
    public static final int MIN_ALPHABETIC_LETTER_KEYS = 15;
    private static final String TAG = "YandexT9Layout";
    private static final int MAX_VIEW_TREE_DEPTH = 12;

    private static final Set<String> PLACEHOLDER_LOCALES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("zz", "und", "mul", "zxx", "root")));

    private static final String[][] SPACEBAR_LANGUAGE_HINTS = {
            {"україн", "uk"}, {"украин", "uk"}, {"ukrain", "uk"},
            {"беларус", "be"}, {"белорус", "be"}, {"belarus", "be"},
            {"қазақ", "kk"}, {"казах", "kk"}, {"kazakh", "kk"},
            {"българ", "bg"}, {"болгар", "bg"}, {"bulgar", "bg"},
            {"српск", "sr"}, {"серб", "sr"}, {"serb", "sr"},
            {"македон", "mk"}, {"macedon", "mk"},
            {"кыргыз", "ky"}, {"киргиз", "ky"}, {"kyrgyz", "ky"},
            {"татар", "tt"}, {"tatar", "tt"},
            {"русск", "ru"}, {"russian", "ru"}, {"йцукен", "ru"},
            {"english", "en"}, {"английск", "en"},
            {"deutsch", "de"}, {"german", "de"}, {"немецк", "de"},
            {"français", "fr"}, {"francais", "fr"}, {"french", "fr"}, {"француз", "fr"},
            {"español", "es"}, {"espanol", "es"}, {"spanish", "es"}, {"испанск", "es"},
            {"türkçe", "tr"}, {"turkce", "tr"}, {"turkish", "tr"}, {"турецк", "tr"},
            {"polski", "pl"}, {"polish", "pl"}, {"польск", "pl"},
            {"italiano", "it"}, {"italian", "it"}, {"итальян", "it"},
            {"português", "pt"}, {"portugues", "pt"}, {"portuguese", "pt"}, {"португал", "pt"},
            {"nederlands", "nl"}, {"dutch", "nl"}, {"нидерланд", "nl"},
            {"čeština", "cs"}, {"cestina", "cs"}, {"czech", "cs"}, {"чешск", "cs"},
            {"svenska", "sv"}, {"swedish", "sv"},
            {"română", "ro"}, {"romana", "ro"}, {"romanian", "ro"},
            {"magyar", "hu"}, {"hungarian", "hu"},
            {"suomi", "fi"}, {"finnish", "fi"},
            {"indonesia", "id"},
            {"tiếng việt", "vi"}, {"vietnamese", "vi"},
            {"ελλην", "el"}, {"greek", "el"},
            {"עברית", "he"}, {"hebrew", "he"},
            {"العربية", "ar"}, {"arabic", "ar"},
            {"فارسی", "fa"}, {"persian", "fa"},
            {"ქართული", "ka"}, {"georgian", "ka"},
            {"հայերեն", "hy"}, {"armenian", "hy"},
            {"हिन्दी", "hi"}, {"hindi", "hi"}
    };

    // Generic layout fallbacks (checked only when no explicit language name matched).
    private static final String[][] SPACEBAR_LAYOUT_HINTS = {
            {"qwertz", "de"},
            {"azerty", "fr"},
            {"qwerty", "en"}
    };

    private static final Map<Class<?>, SoftKeyViewAccess> SOFT_KEY_VIEW_CACHE =
            Collections.synchronizedMap(new WeakHashMap<Class<?>, SoftKeyViewAccess>());
    private static final Map<Class<?>, SoftKeyDefAccess> SOFT_KEY_DEF_CACHE =
            Collections.synchronizedMap(new WeakHashMap<Class<?>, SoftKeyDefAccess>());
    private static final Map<Class<?>, ActionDefAccess> ACTION_DEF_CACHE =
            Collections.synchronizedMap(new WeakHashMap<Class<?>, ActionDefAccess>());
    private static final Map<Class<?>, KeyDataAccess> KEY_DATA_CACHE =
            Collections.synchronizedMap(new WeakHashMap<Class<?>, KeyDataAccess>());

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
        // Stored outside pure-Java equality/hash so JVM tests remain unchanged.
        final LayoutAnchors anchors;

        public LayoutSnapshot(int width, int height, String locale, List<KeyInfo> keys) {
            this(width, height, locale, keys, null, null);
        }

        LayoutSnapshot(int width, int height, String locale, List<KeyInfo> keys,
                View rootView, AnchorCapture anchorCapture) {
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
            this.anchors = (anchorCapture != null && rootView != null)
                    ? anchorCapture.toAnchors(rootView, this.shifted)
                    : null;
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
        float rootScaleX = computeEffectiveScale(root, true);
        float rootScaleY = computeEffectiveScale(root, false);

        List<KeyInfo> keys = new ArrayList<>(48);
        List<Integer> letterCodePoints = new ArrayList<>(40);
        InspectStats stats = new InspectStats();
        AnchorCapture anchorCapture = new AnchorCapture();
        collectSoftKeyViews(root, rootLocation[0], rootLocation[1], rootScaleX, rootScaleY,
                rootWidth, rootHeight, 0, keys, letterCodePoints, stats, anchorCapture);

        String subtypeLocale = readCurrentSubtypeLocale(context);
        String spacebarLabel = findSpacebarLabel(keys);
        String detectedLocale = detectLocale(letterCodePoints, subtypeLocale, spacebarLabel);

        LayoutSnapshot snapshot = keys.isEmpty()
                ? null
                : new LayoutSnapshot(rootWidth, rootHeight, detectedLocale, keys, root, anchorCapture);

        YandexT9Diagnostics.recordLayoutInspection(
                softKeyboardView.getClass().getSimpleName(),
                rootWidth,
                rootHeight,
                stats.softKeyCount,
                snapshot != null ? snapshot.letterKeyCount : 0,
                stats.describeLabelSource(),
                subtypeLocale,
                detectedLocale);

        return snapshot;
    }

    /**
     * Fast ({@code < 0.05ms}) anchor validation of a cached {@link LayoutSnapshot} with zero
     * recursive view-tree walks and zero reflection. Returns {@code false} whenever the root view
     * resized/detached or either anchor key (first letter key + spacebar) changed visibility,
     * bounds, label text, or shifted case.
     */
    public static boolean isSnapshotStillValid(LayoutSnapshot cached, View softKeyboardView) {
        if (cached == null || softKeyboardView == null || cached.anchors == null) {
            return false;
        }
        LayoutAnchors anchors = cached.anchors;
        try {
            if (anchors.rootView == null || anchors.rootView.get() != softKeyboardView) {
                return false;
            }
            if (!softKeyboardView.isAttachedToWindow()
                    || softKeyboardView.getVisibility() != View.VISIBLE) {
                return false;
            }
            if (softKeyboardView.getWidth() != cached.width
                    || softKeyboardView.getHeight() != cached.height) {
                return false;
            }
            if (anchors.observedShifted != cached.shifted) {
                return false;
            }

            View letterView = anchors.firstLetterKeyView != null
                    ? anchors.firstLetterKeyView.get() : null;
            TextView letterTv = anchors.firstLetterTextView != null
                    ? anchors.firstLetterTextView.get() : null;
            if (letterView == null
                    || !letterView.isAttachedToWindow()
                    || letterView.getVisibility() != View.VISIBLE
                    || letterView.getWidth() != anchors.firstLetterWidth
                    || letterView.getHeight() != anchors.firstLetterHeight) {
                return false;
            }
            if (letterTv == null
                    || !letterTv.isAttachedToWindow()
                    || letterTv.getVisibility() != View.VISIBLE) {
                return false;
            }
            CharSequence liveLetterSeq = letterTv.getText();
            String liveLetter = liveLetterSeq != null ? liveLetterSeq.toString().trim() : "";

            String liveSpaceText = "";
            String liveSpaceDesc = "";
            if (anchors.hasSpacebarAnchor) {
                View spaceView = anchors.spacebarView != null ? anchors.spacebarView.get() : null;
                if (spaceView == null
                        || !spaceView.isAttachedToWindow()
                        || spaceView.getVisibility() != View.VISIBLE
                        || spaceView.getWidth() != anchors.spacebarWidth
                        || spaceView.getHeight() != anchors.spacebarHeight) {
                    return false;
                }
                if (anchors.hasSpacebarTextView) {
                    TextView spaceTv = anchors.spacebarTextView != null
                            ? anchors.spacebarTextView.get() : null;
                    if (spaceTv == null
                            || !spaceTv.isAttachedToWindow()
                            || spaceTv.getVisibility() != View.VISIBLE) {
                        return false;
                    }
                    CharSequence liveSpaceSeq = spaceTv.getText();
                    liveSpaceText = liveSpaceSeq != null ? liveSpaceSeq.toString().trim() : "";
                }
                CharSequence liveSpaceDescSeq = spaceView.getContentDescription();
                liveSpaceDesc = liveSpaceDescSeq != null
                        ? liveSpaceDescSeq.toString().trim() : "";
            }

            return matchesAnchorLabels(
                    anchors.firstLetterText,
                    liveLetter,
                    anchors.hasSpacebarAnchor,
                    anchors.hasSpacebarTextView,
                    anchors.spacebarText,
                    liveSpaceText,
                    anchors.spacebarContentDesc,
                    liveSpaceDesc);
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean matchesAnchorLabels(
            String cachedFirstLetter,
            String liveFirstLetter,
            boolean hasSpacebarAnchor,
            boolean hasSpacebarTextView,
            String cachedSpacebarText,
            String liveSpacebarText,
            String cachedSpacebarDesc,
            String liveSpacebarDesc) {
        if (cachedFirstLetter == null || cachedFirstLetter.isEmpty()
                || !cachedFirstLetter.equals(liveFirstLetter)) {
            return false;
        }
        if (hasSpacebarAnchor) {
            if (hasSpacebarTextView) {
                String expectedSpace = cachedSpacebarText != null ? cachedSpacebarText : "";
                String actualSpace = liveSpacebarText != null ? liveSpacebarText : "";
                if (!expectedSpace.equals(actualSpace)) {
                    return false;
                }
            }
            String expectedDesc = cachedSpacebarDesc != null ? cachedSpacebarDesc : "";
            String actualDesc = liveSpacebarDesc != null ? liveSpacebarDesc : "";
            if (!expectedDesc.equals(actualDesc)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Pure-Java locale inference combining observed key alphabet code points with Android's
     * current IME subtype language tag.
     */
    public static String detectLocale(Collection<Integer> letterCodePoints,
            String imeSubtypeLocaleTag) {
        return detectLocale(letterCodePoints, imeSubtypeLocaleTag, null);
    }

    /**
     * Pure-Java locale inference combining observed key alphabet code points, spacebar language
     * hint label, and Android's current IME subtype language tag (filtering placeholder tags like
     * {@code "zz"} / {@code "und"}).
     */
    public static String detectLocale(Collection<Integer> letterCodePoints,
            String imeSubtypeLocaleTag, String spacebarLabel) {
        String subtypeBase = normalizePrimaryLanguage(imeSubtypeLocaleTag);
        if (letterCodePoints == null || letterCodePoints.isEmpty()) {
            String spaceHint = inferLocaleFromSpacebarLabel(spacebarLabel);
            if (spaceHint != null) {
                return spaceHint;
            }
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
            String spaceHint = inferLocaleFromSpacebarLabel(spacebarLabel, true, false);
            if (spaceHint != null) {
                return spaceHint;
            }
            if (subtypeBase != null && CYRILLIC_LOCALES.contains(subtypeBase)) {
                return subtypeBase;
            }
            return "ru";
        }

        if (latinCount >= 6) {
            String spaceHint = inferLocaleFromSpacebarLabel(spacebarLabel, false, true);
            if (spaceHint != null) {
                return spaceHint;
            }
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
            String spaceHint = inferLocaleFromSpacebarLabel(spacebarLabel);
            if ("fa".equals(spaceHint) || "ur".equals(spaceHint)) {
                return spaceHint;
            }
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

        String spaceHint = inferLocaleFromSpacebarLabel(spacebarLabel);
        if (spaceHint != null) {
            return spaceHint;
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
        if (primary.isEmpty() || PLACEHOLDER_LOCALES.contains(primary)) {
            return null;
        }
        if ("iw".equals(primary)) {
            return "he";
        }
        if ("in".equals(primary)) {
            return "id";
        }
        if ("ji".equals(primary)) {
            return "yi";
        }
        return primary;
    }

    static String inferLocaleFromSpacebarLabel(String spacebarLabel) {
        return inferLocaleFromSpacebarLabel(spacebarLabel, false, false);
    }

    static String inferLocaleFromSpacebarLabel(String spacebarLabel,
            boolean requireCyrillic, boolean requireLatin) {
        if (spacebarLabel == null) {
            return null;
        }
        String lower = spacebarLabel.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return null;
        }
        // Pick the earliest matching explicit language name in the spacebar label so bilingual
        // labels like "Русский • Українська" or "Deutsch • English" always prefer primary first.
        String explicit = findEarliestSpacebarHint(
                lower, SPACEBAR_LANGUAGE_HINTS, requireCyrillic, requireLatin);
        if (explicit != null) {
            return explicit;
        }
        return findEarliestSpacebarHint(
                lower, SPACEBAR_LAYOUT_HINTS, requireCyrillic, requireLatin);
    }

    private static String findEarliestSpacebarHint(String lower, String[][] hints,
            boolean requireCyrillic, boolean requireLatin) {
        int bestPos = Integer.MAX_VALUE;
        String bestLocale = null;
        for (String[] pair : hints) {
            String locale = pair[1];
            if (requireCyrillic && !CYRILLIC_LOCALES.contains(locale)) {
                continue;
            }
            if (requireLatin && NON_LATIN_LOCALES.contains(locale)) {
                continue;
            }
            int pos = lower.indexOf(pair[0]);
            if (pos >= 0 && pos < bestPos) {
                bestPos = pos;
                bestLocale = locale;
            }
        }
        return bestLocale;
    }

    private static String findSpacebarLabel(List<KeyInfo> keys) {
        if (keys == null) {
            return null;
        }
        for (KeyInfo key : keys) {
            if (key != null && key.kind == KeyKind.SPACE
                    && key.primaryText != null && !key.primaryText.trim().isEmpty()) {
                return key.primaryText;
            }
        }
        return null;
    }

    private static void collectSoftKeyViews(View current, int rootX, int rootY,
            float rootScaleX, float rootScaleY, int rootWidth, int rootHeight, int depth,
            List<KeyInfo> outKeys, List<Integer> outLetterCodePoints, InspectStats stats,
            AnchorCapture anchorCapture) {
        if (current == null || depth > MAX_VIEW_TREE_DEPTH
                || current.getVisibility() != View.VISIBLE
                || current.getWidth() <= 0 || current.getHeight() <= 0) {
            return;
        }

        if (isSoftKeyView(current)) {
            stats.softKeyCount++;
            KeyInfo info = inspectSoftKeyView(
                    current, rootX, rootY, rootScaleX, rootScaleY, rootWidth, rootHeight,
                    stats, anchorCapture);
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
                collectSoftKeyViews(group.getChildAt(i), rootX, rootY, rootScaleX, rootScaleY,
                        rootWidth, rootHeight, depth + 1, outKeys, outLetterCodePoints,
                        stats, anchorCapture);
            }
        }
    }

    private static float computeEffectiveScale(View root, boolean horizontal) {
        float scale = 1f;
        View current = root;
        int hops = 0;
        while (current != null && hops < 16) {
            float s = Math.abs(horizontal ? current.getScaleX() : current.getScaleY());
            if (s > 0.01f) {
                scale *= s;
            }
            Object parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
            hops++;
        }
        return scale > 0.01f ? scale : 1f;
    }

    static int normalizeWindowDelta(int deltaPx, float scale) {
        float safeScale = scale > 0.01f ? scale : 1f;
        return Math.round(deltaPx / safeScale);
    }

    private static boolean isSoftKeyView(View view) {
        String className = view.getClass().getName();
        return className.endsWith(".SoftKeyView") || "SoftKeyView".equals(className);
    }

    private static KeyInfo inspectSoftKeyView(View keyView, int rootX, int rootY,
            float rootScaleX, float rootScaleY, int rootWidth, int rootHeight,
            InspectStats stats, AnchorCapture anchorCapture) {
        int[] loc = new int[2];
        keyView.getLocationInWindow(loc);
        int x = normalizeWindowDelta(loc[0] - rootX, rootScaleX);
        int y = normalizeWindowDelta(loc[1] - rootY, rootScaleY);
        int w = keyView.getWidth();
        int h = keyView.getHeight();
        if (w <= 0 || h <= 0) {
            return null;
        }

        List<LabelCandidate> tvLabels = new ArrayList<>(4);
        collectVisibleTextViews(keyView, 0, tvLabels);
        LabelCandidate tvPrimary = pickPrimaryLabel(tvLabels);
        String tvPrimaryText = tvPrimary != null ? tvPrimary.text : "";

        SoftKeyDefInfo defInfo = extractSoftKeyDefFromView(keyView);

        CharSequence contentDescSeq = keyView.getContentDescription();
        String contentDescRaw = contentDescSeq != null ? contentDescSeq.toString().trim() : "";
        String contentDescLower = contentDescRaw.toLowerCase(Locale.ROOT);
        if (contentDescLower.isEmpty() && defInfo != null
                && defInfo.defContentDesc != null && !defInfo.defContentDesc.isEmpty()) {
            contentDescLower = defInfo.defContentDesc.toLowerCase(Locale.ROOT);
        }
        String idName = resolveResourceEntryName(keyView);
        boolean isControlId = matchesAny(idName, "space", "del", "backspace", "shift", "enter", "action");

        // Multi-source single-letter extraction: (a) TextView -> (b) SoftKeyDef -> (c) ContentDesc.
        String letterText = null;
        if (!isControlId) {
            if (isSingleLetter(tvPrimaryText)) {
                letterText = tvPrimaryText;
                stats.textViewLetters++;
            } else {
                String defLetter = defInfo != null ? defInfo.pickPrimaryLetter() : null;
                if (isSingleLetter(defLetter)) {
                    letterText = defLetter;
                    stats.softKeyDefLetters++;
                } else if (isSingleLetter(contentDescRaw)) {
                    letterText = contentDescRaw;
                    stats.contentDescLetters++;
                }
            }
        }

        if (letterText != null) {
            int rawCp = letterText.codePointAt(0);
            int lowerCp = Character.toLowerCase(rawCp);
            boolean isUpper = Character.isUpperCase(rawCp);
            int[] moreKeys = extractSecondaryChars(tvLabels, tvPrimary, defInfo, lowerCp);
            if (anchorCapture != null && anchorCapture.firstLetterKeyView == null
                    && tvPrimary != null && tvPrimary.view != null
                    && isSingleLetter(tvPrimaryText)) {
                anchorCapture.firstLetterKeyView = keyView;
                anchorCapture.firstLetterTextView = tvPrimary.view;
                anchorCapture.firstLetterText = tvPrimary.text;
                anchorCapture.firstLetterWidth = w;
                anchorCapture.firstLetterHeight = h;
            }
            return new KeyInfo(x, y, w, h, KeyKind.LETTER, letterText, lowerCp, moreKeys, isUpper);
        }

        String primaryText = tvPrimaryText;
        if (primaryText.isEmpty() && defInfo != null) {
            primaryText = defInfo.pickPrimaryDisplayLabel();
        }
        String pressPayload = defInfo != null ? defInfo.pressPayload : null;

        KeyKind kind = classifyControlKey(
                primaryText, pressPayload, contentDescLower, idName, y, w, rootWidth, rootHeight);
        if (kind == KeyKind.SPACE && primaryText.isEmpty() && !contentDescRaw.isEmpty()
                && inferLocaleFromSpacebarLabel(contentDescRaw) != null) {
            primaryText = contentDescRaw;
        }
        if (kind == KeyKind.SPACE && anchorCapture != null && anchorCapture.spacebarView == null) {
            anchorCapture.spacebarView = keyView;
            anchorCapture.spacebarTextView = tvPrimary != null ? tvPrimary.view : null;
            anchorCapture.spacebarText = tvPrimary != null ? tvPrimary.text : "";
            anchorCapture.spacebarContentDesc = contentDescRaw;
            anchorCapture.spacebarWidth = w;
            anchorCapture.spacebarHeight = h;
        }
        return new KeyInfo(x, y, w, h, kind, primaryText, 0, null, false);
    }

    static KeyKind classifyControlKey(String primaryText, String pressPayload,
            String contentDesc, String idName, int y, int width, int rootWidth, int rootHeight) {
        if (containsAnyToken(contentDesc, BACKSPACE_TOKENS)
                || matchesAny(idName, "del", "backspace")
                || "⌫".equals(primaryText) || "\u232b".equals(primaryText)) {
            return KeyKind.BACKSPACE;
        }
        if (containsAnyToken(contentDesc, SPACE_TOKENS)
                || matchesAny(idName, "space")
                || " ".equals(pressPayload)) {
            return KeyKind.SPACE;
        }
        if (containsAnyToken(contentDesc, SHIFT_TOKENS)
                || matchesAny(idName, "shift")
                || "⇧".equals(primaryText) || "⇪".equals(primaryText)) {
            return KeyKind.SHIFT;
        }
        if (containsAnyToken(contentDesc, ENTER_TOKENS)
                || matchesAny(idName, "enter", "action")
                || "\n".equals(pressPayload)
                || "↵".equals(primaryText) || "⏎".equals(primaryText)) {
            return KeyKind.ENTER;
        }
        if (rootWidth > 0 && rootHeight > 0
                && width >= Math.round(rootWidth * 0.25f)
                && y >= Math.round(rootHeight * 0.65f)) {
            return KeyKind.SPACE;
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
                    out.add(new LabelCandidate(trimmed, textView.getTextSize(), textView));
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
            LabelCandidate primary, SoftKeyDefInfo defInfo, int primaryLowerCp) {
        List<Integer> secondary = new ArrayList<>(2);
        if (labels != null) {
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
        }
        if (defInfo != null && defInfo.labels != null) {
            for (String label : defInfo.labels) {
                if (label != null && label.codePointCount(0, label.length()) == 1) {
                    int cp = Character.toLowerCase(label.codePointAt(0));
                    if (Character.isLetter(cp) && cp != primaryLowerCp && !secondary.contains(cp)) {
                        secondary.add(Integer.valueOf(cp));
                    }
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
        } catch (Resources.NotFoundException notFound) {
            return "";
        } catch (Throwable t) {
            safeLogWarn("resolveResourceEntryName failed", t);
            YandexT9Diagnostics.recordError("layout.resName", t);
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
        } catch (Throwable t) {
            safeLogWarn("readCurrentSubtypeLocale failed", t);
            YandexT9Diagnostics.recordError("layout.subtype", t);
            return null;
        }
    }

    private static void safeLogWarn(String message, Throwable error) {
        try {
            Log.w(TAG, message, error);
        } catch (Throwable ignored) {
            // Pure-JVM test environments stub android.util.Log.
        }
    }

    // ---- Structural SoftKeyView -> SoftKeyDef -> ActionDef reflection (zero obfuscated names) ----

    private static SoftKeyDefInfo extractSoftKeyDefFromView(View softKeyView) {
        if (softKeyView == null) {
            return null;
        }
        try {
            SoftKeyViewAccess access = getSoftKeyViewAccess(softKeyView.getClass());
            return access.extract(softKeyView);
        } catch (Throwable t) {
            safeLogWarn("extractSoftKeyDefFromView failed", t);
            YandexT9Diagnostics.recordError("layout.softKeyDef", t);
            return null;
        }
    }

    /**
     * Pure-JVM testable structural extractor for a Gboard {@code SoftKeyDef} instance.
     * Discovers labels ({@code List<CharSequence>} / {@code CharSequence[]}) and {@code PRESS}
     * {@code ActionDef} payload strings purely by field/type structure with zero hardcoded
     * obfuscated member names.
     */
    static SoftKeyDefInfo extractSoftKeyDefInfo(Object softKeyDef) {
        if (softKeyDef == null) {
            return null;
        }
        try {
            SoftKeyDefAccess access = getSoftKeyDefAccess(softKeyDef.getClass());
            return access.extract(softKeyDef);
        } catch (Throwable t) {
            safeLogWarn("extractSoftKeyDefInfo failed", t);
            YandexT9Diagnostics.recordError("layout.softKeyDefInfo", t);
            return null;
        }
    }

    private static SoftKeyViewAccess getSoftKeyViewAccess(Class<?> viewClass) {
        synchronized (SOFT_KEY_VIEW_CACHE) {
            SoftKeyViewAccess cached = SOFT_KEY_VIEW_CACHE.get(viewClass);
            if (cached != null) {
                return cached;
            }
            SoftKeyViewAccess created = SoftKeyViewAccess.resolve(viewClass);
            SOFT_KEY_VIEW_CACHE.put(viewClass, created);
            return created;
        }
    }

    private static SoftKeyDefAccess getSoftKeyDefAccess(Class<?> defClass) {
        synchronized (SOFT_KEY_DEF_CACHE) {
            SoftKeyDefAccess cached = SOFT_KEY_DEF_CACHE.get(defClass);
            if (cached != null) {
                return cached;
            }
            SoftKeyDefAccess created = SoftKeyDefAccess.resolve(defClass);
            SOFT_KEY_DEF_CACHE.put(defClass, created);
            return created;
        }
    }

    private static ActionDefAccess getActionDefAccess(Class<?> actionClass) {
        synchronized (ACTION_DEF_CACHE) {
            ActionDefAccess cached = ACTION_DEF_CACHE.get(actionClass);
            if (cached != null) {
                return cached;
            }
            ActionDefAccess created = ActionDefAccess.resolve(actionClass);
            ACTION_DEF_CACHE.put(actionClass, created);
            return created;
        }
    }

    private static KeyDataAccess getKeyDataAccess(Class<?> entryClass) {
        synchronized (KEY_DATA_CACHE) {
            KeyDataAccess cached = KEY_DATA_CACHE.get(entryClass);
            if (cached != null) {
                return cached;
            }
            KeyDataAccess created = KeyDataAccess.resolve(entryClass);
            KEY_DATA_CACHE.put(entryClass, created);
            return created;
        }
    }

    private static boolean isExternalAppClass(Class<?> type) {
        if (type == null || type.isPrimitive() || type.isArray() || type.isEnum()) {
            return false;
        }
        String name = type.getName();
        return !name.startsWith("java.")
                && !name.startsWith("javax.")
                && !name.startsWith("android.")
                && !name.startsWith("androidx.");
    }

    private static boolean isObjectSequenceType(Class<?> type) {
        if (List.class.isAssignableFrom(type)) {
            return true;
        }
        return type.isArray() && !type.getComponentType().isPrimitive();
    }

    private static Object[] toElementArray(Object raw) {
        if (raw instanceof List<?>) {
            List<?> list = (List<?>) raw;
            return list.isEmpty() ? null : list.toArray();
        }
        if (raw instanceof Object[]) {
            Object[] arr = (Object[]) raw;
            return arr.length == 0 ? null : arr;
        }
        return null;
    }

    private static boolean hasObjectSequenceField(Class<?> type) {
        Class<?> current = type;
        while (current != null && current != Object.class) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (isObjectSequenceType(field.getType())) {
                    return true;
                }
            }
            current = current.getSuperclass();
        }
        return false;
    }

    private static Object findEnumConstantByName(Class<?> enumClass, String name) {
        if (enumClass == null || !enumClass.isEnum()) {
            return null;
        }
        Object[] constants = enumClass.getEnumConstants();
        if (constants == null) {
            return null;
        }
        for (Object constant : constants) {
            if (constant instanceof Enum<?> && name.equals(((Enum<?>) constant).name())) {
                return constant;
            }
        }
        return null;
    }

    static final class SoftKeyDefInfo {
        final String pressPayload;
        final List<String> labels;
        final String defContentDesc;

        SoftKeyDefInfo(String pressPayload, List<String> labels, String defContentDesc) {
            this.pressPayload = pressPayload;
            this.labels = labels == null ? Collections.<String>emptyList() : labels;
            this.defContentDesc = defContentDesc == null ? "" : defContentDesc;
        }

        boolean hasAnyData() {
            return (pressPayload != null && !pressPayload.isEmpty())
                    || !labels.isEmpty()
                    || !defContentDesc.isEmpty();
        }

        String pickPrimaryLetter() {
            if (pressPayload != null) {
                String trimmed = pressPayload.trim();
                if (isSingleLetter(trimmed)) {
                    int pressLower = Character.toLowerCase(trimmed.codePointAt(0));
                    if (!Character.isUpperCase(trimmed.codePointAt(0))) {
                        for (String label : labels) {
                            if (isSingleLetter(label)) {
                                int labelCp = label.codePointAt(0);
                                if (Character.isUpperCase(labelCp)
                                        && Character.toLowerCase(labelCp) == pressLower) {
                                    return label;
                                }
                            }
                        }
                    }
                    return trimmed;
                }
            }
            for (String label : labels) {
                if (isSingleLetter(label)) {
                    return label;
                }
            }
            return null;
        }

        String pickPrimaryDisplayLabel() {
            if (!labels.isEmpty()) {
                return labels.get(0);
            }
            if (pressPayload != null) {
                String trimmed = pressPayload.trim();
                if (!trimmed.isEmpty()) {
                    return trimmed;
                }
            }
            return "";
        }
    }

    private static final class SoftKeyViewAccess {
        private final Field primaryDefField;
        private final Field[] fallbackDefFields;
        private volatile Field resolvedFallbackField;

        private SoftKeyViewAccess(Field primaryDefField, Field[] fallbackDefFields) {
            this.primaryDefField = primaryDefField;
            this.fallbackDefFields = fallbackDefFields;
        }

        static SoftKeyViewAccess resolve(Class<?> viewClass) {
            Field primary = null;
            List<Field> fallbacks = new ArrayList<>();
            Class<?> current = viewClass;
            while (current != null && current != View.class && current != Object.class) {
                for (Field field : current.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Class<?> fieldType = field.getType();
                    String typeName = fieldType.getName();
                    if (typeName.endsWith(".SoftKeyDef")
                            || "SoftKeyDef".equals(fieldType.getSimpleName())) {
                        field.setAccessible(true);
                        primary = field;
                        break;
                    }
                    if (isExternalAppClass(fieldType) && hasObjectSequenceField(fieldType)) {
                        field.setAccessible(true);
                        fallbacks.add(field);
                    }
                }
                if (primary != null) {
                    break;
                }
                current = current.getSuperclass();
            }
            return new SoftKeyViewAccess(primary, fallbacks.toArray(new Field[0]));
        }

        SoftKeyDefInfo extract(View softKeyView) throws IllegalAccessException {
            if (primaryDefField != null) {
                Object def = primaryDefField.get(softKeyView);
                return def != null ? extractSoftKeyDefInfo(def) : null;
            }
            Field cached = resolvedFallbackField;
            if (cached != null) {
                Object def = cached.get(softKeyView);
                return def != null ? extractSoftKeyDefInfo(def) : null;
            }
            for (Field candidate : fallbackDefFields) {
                Object def = candidate.get(softKeyView);
                if (def == null) {
                    continue;
                }
                SoftKeyDefInfo info = extractSoftKeyDefInfo(def);
                if (info != null && info.hasAnyData()) {
                    resolvedFallbackField = candidate;
                    return info;
                }
            }
            return null;
        }
    }

    private static final class SoftKeyDefAccess {
        private final Field[] collectionFields;
        private final Field[] stringFields;
        private volatile Field cachedActionDefsField;
        private volatile Field cachedLabelsField;

        private SoftKeyDefAccess(Field[] collectionFields, Field[] stringFields) {
            this.collectionFields = collectionFields;
            this.stringFields = stringFields;
        }

        static SoftKeyDefAccess resolve(Class<?> defClass) {
            List<Field> collections = new ArrayList<>();
            List<Field> strings = new ArrayList<>();
            Class<?> current = defClass;
            while (current != null && current != Object.class) {
                for (Field field : current.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Class<?> type = field.getType();
                    if (isObjectSequenceType(type)) {
                        field.setAccessible(true);
                        collections.add(field);
                    } else if (CharSequence.class.isAssignableFrom(type)) {
                        field.setAccessible(true);
                        strings.add(field);
                    }
                }
                current = current.getSuperclass();
            }
            return new SoftKeyDefAccess(
                    collections.toArray(new Field[0]),
                    strings.toArray(new Field[0]));
        }

        SoftKeyDefInfo extract(Object softKeyDef) throws IllegalAccessException {
            String pressPayload = extractPressPayload(softKeyDef);
            List<String> labels = extractLabels(softKeyDef);
            String desc = extractContentDesc(softKeyDef);
            if (pressPayload == null && labels.isEmpty() && desc.isEmpty()) {
                return null;
            }
            return new SoftKeyDefInfo(pressPayload, labels, desc);
        }

        private String extractPressPayload(Object softKeyDef) throws IllegalAccessException {
            Field actionField = cachedActionDefsField;
            if (actionField != null) {
                return scanActionsForPressPayload(toElementArray(actionField.get(softKeyDef)));
            }
            Field knownLabels = cachedLabelsField;
            for (Field field : collectionFields) {
                if (field == knownLabels) {
                    continue;
                }
                Object[] elements = toElementArray(field.get(softKeyDef));
                if (elements == null) {
                    continue;
                }
                Object first = firstNonNull(elements);
                if (first == null || first instanceof CharSequence
                        || first instanceof Number || first instanceof Boolean) {
                    continue;
                }
                ActionDefAccess actionAccess = getActionDefAccess(first.getClass());
                if (actionAccess.isValid()) {
                    cachedActionDefsField = field;
                    return scanActionsForPressPayload(elements);
                }
            }
            return null;
        }

        private String scanActionsForPressPayload(Object[] actions) throws IllegalAccessException {
            if (actions == null) {
                return null;
            }
            for (Object action : actions) {
                if (action == null) {
                    continue;
                }
                ActionDefAccess actionAccess = getActionDefAccess(action.getClass());
                if (!actionAccess.isValid() || !actionAccess.isPressAction(action)) {
                    continue;
                }
                String payload = actionAccess.extractFirstPayload(action);
                if (payload != null && !payload.isEmpty()) {
                    return payload;
                }
            }
            return null;
        }

        private List<String> extractLabels(Object softKeyDef) throws IllegalAccessException {
            Field labelField = cachedLabelsField;
            if (labelField != null) {
                return collectNonEmptyLabels(toElementArray(labelField.get(softKeyDef)));
            }
            Field knownActions = cachedActionDefsField;
            for (Field field : collectionFields) {
                if (field == knownActions) {
                    continue;
                }
                Object[] elements = toElementArray(field.get(softKeyDef));
                if (elements == null) {
                    continue;
                }
                Object first = firstNonNull(elements);
                if (first instanceof CharSequence) {
                    cachedLabelsField = field;
                    return collectNonEmptyLabels(elements);
                }
            }
            return Collections.emptyList();
        }

        private List<String> collectNonEmptyLabels(Object[] elements) {
            if (elements == null) {
                return Collections.emptyList();
            }
            List<String> out = new ArrayList<>(elements.length);
            for (Object item : elements) {
                if (item instanceof CharSequence) {
                    String trimmed = item.toString().trim();
                    if (!trimmed.isEmpty()) {
                        out.add(trimmed);
                    }
                }
            }
            return out;
        }

        private String extractContentDesc(Object softKeyDef) throws IllegalAccessException {
            for (Field field : stringFields) {
                Object val = field.get(softKeyDef);
                if (val instanceof CharSequence) {
                    String trimmed = val.toString().trim();
                    if (!trimmed.isEmpty()) {
                        return trimmed;
                    }
                }
            }
            return "";
        }

        private static Object firstNonNull(Object[] elements) {
            for (Object item : elements) {
                if (item != null) {
                    return item;
                }
            }
            return null;
        }
    }

    private static final class ActionDefAccess {
        private final Field actionTypeField;
        private final Object pressEnumValue;
        private final Field[] entryCollectionFields;
        private volatile Field cachedKeyDatasField;

        private ActionDefAccess(Field actionTypeField, Object pressEnumValue,
                Field[] entryCollectionFields) {
            this.actionTypeField = actionTypeField;
            this.pressEnumValue = pressEnumValue;
            this.entryCollectionFields = entryCollectionFields;
        }

        static ActionDefAccess resolve(Class<?> actionClass) {
            Field typeField = null;
            Object pressEnum = null;
            List<Field> entryFields = new ArrayList<>();
            Class<?> current = actionClass;
            while (current != null && current != Object.class) {
                for (Field field : current.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Class<?> ft = field.getType();
                    if (typeField == null && ft.isEnum()) {
                        Object press = findEnumConstantByName(ft, "PRESS");
                        if (press != null) {
                            field.setAccessible(true);
                            typeField = field;
                            pressEnum = press;
                            continue;
                        }
                    }
                    if (isObjectSequenceType(ft)
                            && !(ft.isArray() && CharSequence.class.isAssignableFrom(ft.getComponentType()))) {
                        field.setAccessible(true);
                        entryFields.add(field);
                    }
                }
                current = current.getSuperclass();
            }
            return new ActionDefAccess(typeField, pressEnum, entryFields.toArray(new Field[0]));
        }

        boolean isValid() {
            return actionTypeField != null && pressEnumValue != null
                    && entryCollectionFields.length > 0;
        }

        boolean isPressAction(Object action) throws IllegalAccessException {
            return actionTypeField != null && actionTypeField.get(action) == pressEnumValue;
        }

        String extractFirstPayload(Object action) throws IllegalAccessException {
            Field dataField = cachedKeyDatasField;
            if (dataField != null) {
                return extractPayloadFromEntries(toElementArray(dataField.get(action)));
            }
            for (Field field : entryCollectionFields) {
                Object[] entries = toElementArray(field.get(action));
                if (entries == null) {
                    continue;
                }
                Object first = SoftKeyDefAccess.firstNonNull(entries);
                if (first == null || first instanceof CharSequence
                        || first instanceof Number || first instanceof Boolean
                        || first instanceof Enum<?>) {
                    continue;
                }
                KeyDataAccess keyDataAccess = getKeyDataAccess(first.getClass());
                if (keyDataAccess.isValid()) {
                    cachedKeyDatasField = field;
                    return extractPayloadFromEntries(entries);
                }
            }
            return null;
        }

        private String extractPayloadFromEntries(Object[] entries) throws IllegalAccessException {
            if (entries == null) {
                return null;
            }
            for (Object entry : entries) {
                if (entry == null) {
                    continue;
                }
                KeyDataAccess keyDataAccess = getKeyDataAccess(entry.getClass());
                if (!keyDataAccess.isValid()) {
                    continue;
                }
                String payload = keyDataAccess.extractPayload(entry);
                if (payload != null && !payload.isEmpty()) {
                    return payload;
                }
            }
            return null;
        }
    }

    private static final class KeyDataAccess {
        private final Field[] payloadFields;

        private KeyDataAccess(Field[] payloadFields) {
            this.payloadFields = payloadFields;
        }

        static KeyDataAccess resolve(Class<?> entryClass) {
            List<Field> objectFields = new ArrayList<>();
            List<Field> charSeqFields = new ArrayList<>();
            Class<?> current = entryClass;
            while (current != null && current != Object.class) {
                for (Field field : current.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Class<?> ft = field.getType();
                    if (ft == Object.class) {
                        field.setAccessible(true);
                        objectFields.add(field);
                    } else if (CharSequence.class.isAssignableFrom(ft)) {
                        field.setAccessible(true);
                        charSeqFields.add(field);
                    }
                }
                current = current.getSuperclass();
            }
            List<Field> ordered = new ArrayList<>(objectFields.size() + charSeqFields.size());
            ordered.addAll(objectFields);
            ordered.addAll(charSeqFields);
            return new KeyDataAccess(ordered.toArray(new Field[0]));
        }

        boolean isValid() {
            return payloadFields.length > 0;
        }

        String extractPayload(Object entry) throws IllegalAccessException {
            for (Field field : payloadFields) {
                Object val = field.get(entry);
                if (val instanceof CharSequence) {
                    String str = val.toString();
                    if (!str.isEmpty()) {
                        return str;
                    }
                } else if (val instanceof Character) {
                    return val.toString();
                }
            }
            return null;
        }
    }

    private static final class InspectStats {
        int softKeyCount;
        int textViewLetters;
        int softKeyDefLetters;
        int contentDescLetters;

        String describeLabelSource() {
            int sources = (textViewLetters > 0 ? 1 : 0)
                    + (softKeyDefLetters > 0 ? 1 : 0)
                    + (contentDescLetters > 0 ? 1 : 0);
            if (sources == 0) {
                return "None";
            }
            if (sources > 1) {
                return "Mixed";
            }
            if (textViewLetters > 0) {
                return "TextView";
            }
            if (softKeyDefLetters > 0) {
                return "SoftKeyDef";
            }
            return "ContentDesc";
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
            int pos = haystack.indexOf(token);
            while (pos >= 0) {
                if (pos == 0 || !Character.isLetter(haystack.charAt(pos - 1))) {
                    return true;
                }
                pos = haystack.indexOf(token, pos + 1);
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
        final TextView view;

        LabelCandidate(String text, float textSizePx, TextView view) {
            this.text = text;
            this.textSizePx = textSizePx;
            this.view = view;
        }
    }

    private static final class AnchorCapture {
        View firstLetterKeyView;
        TextView firstLetterTextView;
        String firstLetterText = "";
        int firstLetterWidth;
        int firstLetterHeight;

        View spacebarView;
        TextView spacebarTextView;
        String spacebarText = "";
        String spacebarContentDesc = "";
        int spacebarWidth;
        int spacebarHeight;

        LayoutAnchors toAnchors(View rootView, boolean observedShifted) {
            if (rootView == null || firstLetterKeyView == null || firstLetterTextView == null
                    || firstLetterText == null || firstLetterText.isEmpty()) {
                return null;
            }
            return new LayoutAnchors(
                    rootView,
                    firstLetterKeyView,
                    firstLetterTextView,
                    firstLetterText,
                    firstLetterWidth,
                    firstLetterHeight,
                    spacebarView,
                    spacebarTextView,
                    spacebarText,
                    spacebarContentDesc,
                    spacebarWidth,
                    spacebarHeight,
                    observedShifted);
        }
    }

    static final class LayoutAnchors {
        final WeakReference<View> rootView;
        final WeakReference<View> firstLetterKeyView;
        final WeakReference<TextView> firstLetterTextView;
        final String firstLetterText;
        final int firstLetterWidth;
        final int firstLetterHeight;
        final boolean hasSpacebarAnchor;
        final boolean hasSpacebarTextView;
        final WeakReference<View> spacebarView;
        final WeakReference<TextView> spacebarTextView;
        final String spacebarText;
        final String spacebarContentDesc;
        final int spacebarWidth;
        final int spacebarHeight;
        final boolean observedShifted;

        LayoutAnchors(
                View rootView,
                View firstLetterKeyView,
                TextView firstLetterTextView,
                String firstLetterText,
                int firstLetterWidth,
                int firstLetterHeight,
                View spacebarView,
                TextView spacebarTextView,
                String spacebarText,
                String spacebarContentDesc,
                int spacebarWidth,
                int spacebarHeight,
                boolean observedShifted) {
            this.rootView = new WeakReference<>(rootView);
            this.firstLetterKeyView = new WeakReference<>(firstLetterKeyView);
            this.firstLetterTextView = new WeakReference<>(firstLetterTextView);
            this.firstLetterText = firstLetterText != null ? firstLetterText : "";
            this.firstLetterWidth = firstLetterWidth;
            this.firstLetterHeight = firstLetterHeight;
            this.hasSpacebarAnchor = spacebarView != null;
            this.hasSpacebarTextView = spacebarTextView != null;
            this.spacebarView = spacebarView != null ? new WeakReference<>(spacebarView) : null;
            this.spacebarTextView = spacebarTextView != null
                    ? new WeakReference<>(spacebarTextView) : null;
            this.spacebarText = spacebarText != null ? spacebarText : "";
            this.spacebarContentDesc = spacebarContentDesc != null ? spacebarContentDesc : "";
            this.spacebarWidth = spacebarWidth;
            this.spacebarHeight = spacebarHeight;
            this.observedShifted = observedShifted;
        }
    }
}
