package com.akshaykadam.pixelboard.patches.gboard.features.tinyasr

import com.akshaykadam.pixelboard.patches.gboard.shared.runtimeabi.RuntimeCallId
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertTrue
import org.junit.Test

class GboardTinyAsrPatchSourceTest {
    @Test
    fun tinyAsrPatchesAreWiredIntoSettingsPatchAndSupportFullAndSlimProfiles() {
        val root = Path.of("src/main/kotlin/com/akshaykadam/pixelboard/patches/gboard")
        val settingsPatch = Files.readString(
            root.resolve("shared/GboardPatchesSettingsPatch.kt"),
            StandardCharsets.UTF_8,
        )
        val bytecodePatch = Files.readString(
            root.resolve("features/tinyasr/GboardTinyAsrBytecodePatch.kt"),
            StandardCharsets.UTF_8,
        )
        val resourcePatch = Files.readString(
            root.resolve("features/tinyasr/GboardTinyAsrResourcePatch.kt"),
            StandardCharsets.UTF_8,
        )
        val patchesBuildGradle = Files.readString(
            Path.of("build.gradle.kts"),
            StandardCharsets.UTF_8,
        )

        assertTrue(settingsPatch.contains("gboardTinyAsrBytecodePatch"))
        assertTrue(settingsPatch.contains("gboardTinyAsrResourcePatch"))

        assertTrue(bytecodePatch.contains(RuntimeCallId.TINYASR_RUNTIME_ON_IME_START_INPUT_VIEW.name))
        assertTrue(bytecodePatch.contains(RuntimeCallId.TINYASR_RUNTIME_ON_IME_FINISH_INPUT_VIEW.name))
        assertTrue(bytecodePatch.contains(RuntimeCallId.TINYASR_RUNTIME_ON_IME_COMPUTE_INSETS.name))
        assertTrue(bytecodePatch.contains(RuntimeCallId.TINYASR_RUNTIME_ON_KEYBOARD_VIEW_TOUCH.name))

        assertTrue(resourcePatch.contains("lib/arm64-v8a/libtinyasr_jni.so"))
        assertTrue(resourcePatch.contains("fa.tzf.gz"))
        assertTrue(resourcePatch.contains("silero_vad.onnx.gz"))
        assertTrue(resourcePatch.contains("tinypar.tpar.gz"))
        assertTrue(resourcePatch.contains("android.permission.RECORD_AUDIO"))

        assertTrue(patchesBuildGradle.contains("tinyasrProfile"))
        assertTrue(patchesBuildGradle.contains("exclude(\"tinyasr/models/fa.tzf.gz\")"))
    }
}
