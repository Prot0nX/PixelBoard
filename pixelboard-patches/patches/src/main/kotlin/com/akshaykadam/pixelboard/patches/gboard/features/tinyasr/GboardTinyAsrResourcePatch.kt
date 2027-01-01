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
import java.io.File
import org.w3c.dom.Document
import org.w3c.dom.Element

private const val ABI_ARM64_V8A = "arm64-v8a"
private const val ABI_ARMEABI_V7A = "armeabi-v7a"
private val SUPPORTED_ABIS = listOf(ABI_ARM64_V8A, ABI_ARMEABI_V7A)
private const val NATIVE_LIB_NAME = "libtinyasr_jni.so"

private val BUNDLED_MODEL_FILES = listOf(
    "manifest.json",
    "silero_vad.onnx.gz",
    "tinypar.tpar.gz",
    "fa.tzf.gz",
)

internal val gboardTinyAsrResourcePatch = resourcePatch(
    description = "Bundle libtinyasr_jni.so (arm64-v8a / armeabi-v7a) and offline TinyASR models.",
) {
    compatibleWith(COMPATIBILITY_GBOARD)

    finalize {
        injectTinyAsrResources()
    }
}

context(context: ResourcePatchContext)
private fun injectTinyAsrResources() = with(context) {
    val loader = object {}.javaClass.classLoader
    var versionName = ""

    // 1. Read target versionName & ensure RECORD_AUDIO and INTERNET permissions in AndroidManifest.xml.
    document("AndroidManifest.xml").use { manifestDoc ->
        val manifest = manifestDoc.documentElement
        versionName = manifest.getAttributeNS(ANDROID_NS, "versionName")
            .ifBlank { manifest.getAttribute("android:versionName") }
        ensurePermission(manifestDoc, manifest, "android.permission.RECORD_AUDIO")
        ensurePermission(manifestDoc, manifest, "android.permission.INTERNET")
    }

    // 2. Inject only the matching native ABI library for the target APK (arm64-v8a vs armeabi-v7a).
    val targetAbis = resolveTargetAbis(versionName, get("lib", false))
    for (abi in targetAbis) {
        val resourcePath = "tinyasr/lib/$abi/$NATIVE_LIB_NAME"
        loader.getResourceAsStream(resourcePath)?.use { input ->
            val outFile = get("lib/$abi/$NATIVE_LIB_NAME", false)
            outFile.parentFile?.mkdirs()
            outFile.outputStream().use { output -> input.copyTo(output) }
        }
    }

    // 3. Copy bundled compressed TinyASR models + manifest into assets/tinyasr/.
    for (fileName in BUNDLED_MODEL_FILES) {
        val resourcePath = "tinyasr/models/$fileName"
        loader.getResourceAsStream(resourcePath)?.use { input ->
            val outFile = get("assets/tinyasr/$fileName", false)
            outFile.parentFile?.mkdirs()
            outFile.outputStream().use { output -> input.copyTo(output) }
        }
    }
}

internal fun resolveTargetAbis(versionName: String?, libDir: File?): List<String> {
    val lowerVersion = versionName.orEmpty().lowercase()
    if (lowerVersion.contains(ABI_ARMEABI_V7A)) {
        return listOf(ABI_ARMEABI_V7A)
    }
    if (lowerVersion.contains(ABI_ARM64_V8A)) {
        return listOf(ABI_ARM64_V8A)
    }
    if (libDir != null && libDir.isDirectory) {
        val existing = SUPPORTED_ABIS.filter { abi -> File(libDir, abi).isDirectory }
        if (existing.isNotEmpty()) {
            return existing
        }
    }
    return SUPPORTED_ABIS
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
