package dev.jason.gboardpatches.patches.gboard.features.yandext9

import dev.jason.gboardpatches.patches.gboard.shared.ANDROID_NS
import dev.jason.gboardpatches.patches.gboard.shared.generated.GboardTargetAdmission
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeAbiCatalog
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallId
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

class GboardYandexT9PatchContractTest {
    @Test
    fun yandexT9PatchSourcesContainZeroHardcodedObfuscatedIdentifiers() {
        val featureDir = repositoryRoot().resolve(
            "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/yandext9",
        )
        val productionFiles = Files.walk(featureDir).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                .sorted()
                .toList()
        }
        assertTrue("Expected Yandex T9 patch sources under $featureDir", productionFiles.isNotEmpty())

        productionFiles.forEach { file ->
            val contents = Files.readString(file, StandardCharsets.UTF_8)
            assertFalse(
                "Hardcoded obfuscated class descriptor found in $file",
                OBFUSCATED_CLASS_DESCRIPTOR.containsMatchIn(contents),
            )
        }

        val lifecycleSource = Files.readString(
            featureDir.resolve("GboardYandexT9LifecyclePatch.kt"),
            StandardCharsets.UTF_8,
        )
        listOf(
            "GboardVersionBindings.calculatorInputView",
            "GboardVersionBindings.calculatorInputStart",
            "GboardVersionBindings.calculatorSelection",
            "GboardVersionBindings.editingApOnfinishinputview",
            "GboardVersionBindings.calculatorHidden",
            "GboardVersionBindings.clipboardSelectAllTouch",
            "GboardVersionBindings.swipeDismissHeaderDispatch",
        ).forEach { bindingReference ->
            assertTrue(
                "Expected $bindingReference in GboardYandexT9LifecyclePatch.kt",
                lifecycleSource.contains(bindingReference),
            )
        }

        val extensionRoot = repositoryRoot().resolve(
            "extensions/yandex-t9/src/main/java",
        )
        if (Files.isDirectory(extensionRoot)) {
            Files.walk(extensionRoot).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".java") }
                    .forEach { file ->
                        val contents = Files.readString(file, StandardCharsets.UTF_8)
                        assertFalse(
                            "Hardcoded obfuscated class descriptor found in $file",
                            QUOTED_OBFUSCATED_CLASS_DESCRIPTOR.containsMatchIn(contents),
                        )
                    }
            }
        }
    }

    @Test
    fun runtimeAbiAndAdmissionContainTheCompleteYandexT9Lifecycle() {
        assertEquals(
            setOf("yandex_t9.lifecycle"),
            GboardTargetAdmission.admittedContributionIdsByFeature["yandex_t9"],
        )

        val expectedDescriptors = mapOf(
            RuntimeCallId.YANDEX_T9_RUNTIME_ON_INPUT_VIEW_STARTED to
                "(Ljava/lang/Object;Landroid/view/View;Landroid/view/inputmethod/EditorInfo;Z)V",
            RuntimeCallId.YANDEX_T9_RUNTIME_ON_SELECTION_UPDATED to
                "(Ljava/lang/Object;Landroid/view/View;II)V",
            RuntimeCallId.YANDEX_T9_RUNTIME_ON_FINISH_INPUT_VIEW to "()V",
            RuntimeCallId.YANDEX_T9_RUNTIME_ON_INPUT_WINDOW_HIDDEN to "()V",
            RuntimeCallId.YANDEX_T9_RUNTIME_INTERCEPT_SOFT_KEYBOARD_TOUCH to
                "(Landroid/view/View;Landroid/view/MotionEvent;)Z",
            RuntimeCallId.YANDEX_T9_RUNTIME_INTERCEPT_HEADER_TOUCH to
                "(Landroid/view/View;Landroid/view/MotionEvent;)Z",
        )

        expectedDescriptors.forEach { (callId, expectedDescriptor) ->
            val abi = RuntimeAbiCatalog.abi(callId)
            assertEquals(
                "Unexpected owner for $callId",
                "Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;",
                abi.owner,
            )
            assertEquals("Unexpected descriptor for $callId", expectedDescriptor, abi.descriptor)
            assertTrue("Expected static ABI for $callId", abi.isStatic)
        }
    }

    @Test
    fun hostAndViewCompatibilityAreCheckedAtBuildTime() {
        val hierarchy = mapOf(
            "Linput/View;" to "Lintermediate/View;",
            "Lintermediate/View;" to "Landroid/widget/FrameLayout;",
            "Ltouch/View;" to "Landroid/view/ViewGroup;",
            "Lwrong/View;" to "Ljava/lang/Object;",
        )

        assertTrue(isYandexT9HostCompatible("Linput/View;") { type -> hierarchy[type] })
        assertFalse(isYandexT9HostCompatible("Ltouch/View;") { type -> hierarchy[type] })
        assertFalse(isYandexT9HostCompatible("Lwrong/View;") { type -> hierarchy[type] })
        assertFalse(isYandexT9HostCompatible("Lmissing/View;") { type -> hierarchy[type] })

        assertTrue(isYandexT9ViewCompatible("Linput/View;") { type -> hierarchy[type] })
        assertTrue(isYandexT9ViewCompatible("Ltouch/View;") { type -> hierarchy[type] })
        assertFalse(isYandexT9ViewCompatible("Lwrong/View;") { type -> hierarchy[type] })
    }

    @Test
    fun manifestRegistersSetupActivityAndNetworkPermissionIdempotently() {
        val manifest = parseManifest(MINIMAL_MANIFEST)

        applyGboardYandexT9Manifest(manifest)
        applyGboardYandexT9Manifest(manifest)

        val permissions = elements(manifest, "uses-permission")
            .mapNotNull { androidAttribute(it, "name") }
        assertEquals(listOf("android.permission.INTERNET"), permissions)

        val activities = elements(manifest, "activity").filter {
            androidAttribute(it, "name") == YANDEX_T9_SETUP_ACTIVITY_CLASS
        }
        assertEquals(1, activities.size)
        val activity = activities.single()
        assertEquals("false", androidAttribute(activity, "exported"))
        assertEquals(YANDEX_T9_SETUP_ACTIVITY_THEME, androidAttribute(activity, "theme"))
        assertEquals("@android:style/Theme.DeviceDefault", androidAttribute(activity, "theme"))
    }

    @Test
    fun bundledAssetsCatalogResourceIsPackagedOnClasspath() {
        val resource = checkNotNull(
            javaClass.classLoader.getResource(YANDEX_T9_ASSETS_CATALOG_RESOURCE_PATH),
        ) { "Missing $YANDEX_T9_ASSETS_CATALOG_RESOURCE_PATH on classpath" }
        val contents = resource.readText(StandardCharsets.UTF_8)
        assertTrue(contents.contains("\"schema_version\""))
        assertTrue(contents.contains("\"languages\""))
    }

    private fun elements(document: Document, tag: String): List<Element> {
        val nodes = document.getElementsByTagName("*")
        return (0 until nodes.length)
            .map { index -> nodes.item(index) }
            .filterIsInstance<Element>()
            .filter { (it.localName ?: it.tagName.substringAfter(':')) == tag }
    }

    private fun androidAttribute(element: Element, localName: String): String? =
        element.getAttributeNS(ANDROID_NS, localName).takeIf { it.isNotBlank() }
            ?: element.getAttribute("android:$localName").takeIf { it.isNotBlank() }

    private fun parseManifest(xml: String): Document = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(StandardCharsets.UTF_8)))

    private fun repositoryRoot(): Path {
        var current = Path.of("").toAbsolutePath().normalize()
        while (!Files.isRegularFile(current.resolve("settings.gradle.kts"))) {
            current = current.parent ?: error("Repository root not found")
        }
        return current
    }

    private companion object {
        val OBFUSCATED_CLASS_DESCRIPTOR = Regex("""\bL[a-z][a-z0-9]{0,3};""")
        val QUOTED_OBFUSCATED_CLASS_DESCRIPTOR = Regex("""["']L[a-z][a-z0-9]{0,3};["']""")
        const val MINIMAL_MANIFEST =
            "<manifest xmlns:android=\"$ANDROID_NS\" " +
                "package=\"com.google.android.inputmethod.latin\"><application /></manifest>"
    }
}
