package dev.jason.gboardpatches.patches.gboard.features.yandext9

import app.morphe.patcher.patch.resourcePatch
import dev.jason.gboardpatches.patches.gboard.features.featureflags.applyFeatureMarker
import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD

internal val gboardYandexT9FeatureMarkerPatch = resourcePatch(
    description = "標記 Yandex T9 feature 已被打入 target APK，供共用 settings UI 過濾。",
) {
    compatibleWith(COMPATIBILITY_GBOARD)

    finalize {
        applyFeatureMarker(YANDEX_T9_FEATURE_MARKER_NAME)
    }
}

internal const val YANDEX_T9_FEATURE_MARKER_NAME =
    "dev.jason.gboardpatches.feature.yandex_t9"

