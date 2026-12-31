/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.patches.gboard.features.tinyasr

import com.akshaykadam.pixelboard.patches.gboard.shared.ANDROID_NS
import com.akshaykadam.pixelboard.patches.gboard.shared.childElements
import com.akshaykadam.pixelboard.patches.shared.Constants.COMPATIBILITY_GBOARD
import com.akshaykadam.pixelboard.patches.shared.ResourcePatchContext
import com.akshaykadam.pixelboard.patches.shared.resourcePatch
import org.w3c.dom.Document
import org.w3c.dom.Element

private const val NATIVE_LIB_RESOURCE = "tinyasr/lib/arm64-v8a/libtinyasr_jni.so"
private const val NATIVE_LIB_APK_PATH = "lib/arm64-v8a/libtinyasr_jni.so"

private val BUNDLED_MODEL_FILES = listOf(
    "manifest.json",
    "silero_vad.onnx.gz",
    "tinypar.tpar.gz",
    "fa.tzf.gz",
)

internal val gboardTinyAsrResourcePatch = resourcePatch(
    description = "Bundle libtinyasr_jni.so (arm64-v8a) and default offline TinyASR Persian + VAD + paragraph models.",
) {
    compatibleWith(COMPATIBILITY_GBOARD)

    finalize {
        injectTinyAsrResources()
    }
}

context(context: ResourcePatchContext)
private fun injectTinyAsrResources() = with(context) {
    val loader = object {}.javaClass.classLoader

    // 1. Copy arm64-v8a JNI library into patched APK.
    loader.getResourceAsStream(NATIVE_LIB_RESOURCE)?.use { input ->
        val outFile = get(NATIVE_LIB_APK_PATH, false)
        outFile.parentFile?.mkdirs()
        outFile.outputStream().use { output -> input.copyTo(output) }
    }

    // 2. Copy bundled compressed TinyASR models + manifest into assets/tinyasr/.
    for (fileName in BUNDLED_MODEL_FILES) {
        val resourcePath = "tinyasr/models/$fileName"
        loader.getResourceAsStream(resourcePath)?.use { input ->
            val outFile = get("assets/tinyasr/$fileName", false)
            outFile.parentFile?.mkdirs()
            outFile.outputStream().use { output -> input.copyTo(output) }
        }
    }

    // 3. Ensure RECORD_AUDIO and INTERNET permissions are declared in AndroidManifest.xml.
    document("AndroidManifest.xml").use { manifestDoc ->
        val manifest = manifestDoc.documentElement
        ensurePermission(manifestDoc, manifest, "android.permission.RECORD_AUDIO")
        ensurePermission(manifestDoc, manifest, "android.permission.INTERNET")
    }
}

private fun ensurePermission(document: Document, manifest: Element, permissionName: String) {
    val alreadyPresent = manifest.childElements("uses-permission").any { element ->
        element.getAttributeNS(ANDROID_NS, "name") == permissionName ||
            element.getAttribute("android:name") == permissionName
    }
    if (alreadyPresent) {
        return
    }
    val elem = document.createElement("uses-permission")
    elem.setAttributeNS(ANDROID_NS, "android:name", permissionName)
    manifest.appendChild(elem)
}
