package dev.jason.gboardpatches.patches.gboard.features.yandext9

import app.morphe.patcher.patch.bytecodePatch
import dev.jason.gboardpatches.patches.gboard.shared.mergeBundledExtension

internal val gboardYandexT9ExtensionPatch = bytecodePatch(
    description = "將 Yandex T9 專屬 runtime extension 併入 target APK。",
) {
    execute {
        mergeBundledExtension(this, YANDEX_T9_EXTENSION_ARCHIVE)
    }
}

private const val YANDEX_T9_EXTENSION_ARCHIVE = "extensions/gboard-yandex-t9.rve"
