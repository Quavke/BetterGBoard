package dev.jason.gboardpatches.patches.gboard.features.yandext9

import app.morphe.patcher.patch.ResourcePatchContext
import app.morphe.patcher.patch.resourcePatch
import dev.jason.gboardpatches.patches.gboard.shared.childElements
import dev.jason.gboardpatches.patches.gboard.shared.ensureManifestComponent
import dev.jason.gboardpatches.patches.gboard.shared.ensureManifestUsesPermission
import dev.jason.gboardpatches.patches.gboard.shared.gboardPatchesSettingsPatch
import dev.jason.gboardpatches.patches.gboard.shared.setManifestAndroidAttribute
import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD
import org.w3c.dom.Document

internal val gboardYandexT9ManifestPatch = resourcePatch(
    description = "註冊 Yandex T9 設定與字典管理 Activity、網路權限並複製內建資產目錄。",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardPatchesSettingsPatch)

    finalize {
        applyYandexT9Manifest()
        copyYandexT9AssetsCatalog()
    }
}

context(context: ResourcePatchContext)
private fun applyYandexT9Manifest() = with(context) {
    document("AndroidManifest.xml").use(::applyGboardYandexT9Manifest)
}

internal fun applyGboardYandexT9Manifest(document: Document) {
    val manifest = document.documentElement
    val application = manifest.childElements("application").singleOrNull()
        ?: error("Expected exactly one application element in AndroidManifest.xml")

    ensureManifestUsesPermission(document, manifest, INTERNET_PERMISSION)

    ensureManifestComponent(
        document,
        application,
        "activity",
        YANDEX_T9_SETUP_ACTIVITY_CLASS,
    ).apply {
        setManifestAndroidAttribute("exported", "false")
        setManifestAndroidAttribute("theme", YANDEX_T9_SETUP_ACTIVITY_THEME)
    }
}

context(context: ResourcePatchContext)
private fun copyYandexT9AssetsCatalog() = with(context) {
    val bytes = object {}.javaClass.classLoader
        .getResourceAsStream(YANDEX_T9_ASSETS_CATALOG_RESOURCE_PATH)
        ?.use { stream -> stream.readBytes() }
        ?: error(
            "Yandex T9 assets catalog resource \"$YANDEX_T9_ASSETS_CATALOG_RESOURCE_PATH\" not found",
        )
    val targetFile = this[YANDEX_T9_ASSETS_CATALOG_TARGET_PATH, false]
    targetFile.parentFile?.mkdirs()
    targetFile.outputStream().use { output -> output.write(bytes) }
}

internal const val YANDEX_T9_SETUP_ACTIVITY_CLASS =
    "dev.jason.gboardpatches.extension.yandext9.settings.YandexT9SetupActivity"
internal const val YANDEX_T9_SETUP_ACTIVITY_THEME =
    "@android:style/Theme.DeviceDefault.DayNight"
internal const val YANDEX_T9_ASSETS_CATALOG_RESOURCE_PATH =
    "yandex-t9-assets/assets-catalog.json"
internal const val YANDEX_T9_ASSETS_CATALOG_TARGET_PATH =
    "assets/yandex_t9/assets-catalog.json"
private const val INTERNET_PERMISSION = "android.permission.INTERNET"
