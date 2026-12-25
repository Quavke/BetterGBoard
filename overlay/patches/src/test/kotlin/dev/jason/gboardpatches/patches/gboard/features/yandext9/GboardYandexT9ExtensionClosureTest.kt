package dev.jason.gboardpatches.patches.gboard.features.yandext9

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GboardYandexT9ExtensionClosureTest {
    @Test
    fun sharedExtensionExcludesYandexT9RuntimeAndFeatureExtensionOwnsIt() {
        val artifacts = requireNotNull(
            System.getProperty("gboard.runtimeAbiOutputDirectories"),
        ).split(File.pathSeparator)
            .map(::File)
            .flatMap { directory ->
                directory.walkTopDown()
                    .filter { file -> file.isFile && file.extension == "rve" }
                    .toList()
            }
        val shared = artifacts.single { it.name == "gboard-patches.rve" }
        val yandexT9 = artifacts.single { it.name == "gboard-yandex-t9.rve" }
        val runtimeDescriptor =
            "Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;"
        val sharedText = shared.readBytes().toString(Charsets.ISO_8859_1)
        val yandexT9Text = yandexT9.readBytes().toString(Charsets.ISO_8859_1)

        assertFalse(sharedText.contains(runtimeDescriptor))
        assertTrue(yandexT9Text.contains(runtimeDescriptor))
    }
}
