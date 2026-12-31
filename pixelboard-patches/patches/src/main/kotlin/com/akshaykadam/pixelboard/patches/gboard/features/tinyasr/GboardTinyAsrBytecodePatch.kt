/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.patches.gboard.features.tinyasr

import com.akshaykadam.pixelboard.patches.gboard.shared.addHelperMethodIfMissing
import com.akshaykadam.pixelboard.patches.gboard.shared.gboardPatchesExtensionCarrierPatch
import com.akshaykadam.pixelboard.patches.gboard.shared.isMethodReference
import com.akshaykadam.pixelboard.patches.gboard.shared.runtimeabi.RuntimeAbiCatalog
import com.akshaykadam.pixelboard.patches.gboard.shared.runtimeabi.RuntimeCallEmitter
import com.akshaykadam.pixelboard.patches.gboard.shared.runtimeabi.RuntimeCallId
import com.akshaykadam.pixelboard.patches.shared.BytecodePatchContext
import com.akshaykadam.pixelboard.patches.shared.Constants.COMPATIBILITY_GBOARD
import com.akshaykadam.pixelboard.patches.shared.ExternalLabel
import com.akshaykadam.pixelboard.patches.shared.MutableClass
import com.akshaykadam.pixelboard.patches.shared.addInstructions
import com.akshaykadam.pixelboard.patches.shared.addInstructionsWithLabels
import com.akshaykadam.pixelboard.patches.shared.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags

private const val LATIN_IME = "Lcom/android/inputmethod/latin/LatinIME;"
private const val SOFT_KEYBOARD_VIEW =
    "Lcom/google/android/libraries/inputmethod/widgets/SoftKeyboardView;"
private const val EDITOR_INFO = "Landroid/view/inputmethod/EditorInfo;"
private const val IME_INSETS = "Landroid/inputmethodservice/InputMethodService\$Insets;"
private const val MOTION_EVENT = "Landroid/view/MotionEvent;"

internal val gboardTinyAsrBytecodePatch = bytecodePatch(
    description = "Hook LatinIME lifecycle and SoftKeyboardView microphone touch dispatch for offline TinyASR voice typing.",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardPatchesExtensionCarrierPatch)

    execute {
        hookLatinImeLifecycle()
        hookSoftKeyboardViewTouch()
    }
}

private fun BytecodePatchContext.hookLatinImeLifecycle() {
    hookHierarchyMethod(
        startClass = LATIN_IME,
        name = "onStartInputView",
        parameterTypes = listOf(EDITOR_INFO, "Z"),
        returnType = "V",
        call = RuntimeCallId.TINYASR_RUNTIME_ON_IME_START_INPUT_VIEW,
        registers = "p0 .. p1",
    )
    hookHierarchyMethod(
        startClass = LATIN_IME,
        name = "onFinishInputView",
        parameterTypes = listOf("Z"),
        returnType = "V",
        call = RuntimeCallId.TINYASR_RUNTIME_ON_IME_FINISH_INPUT_VIEW,
        registers = "p0 .. p0",
    )
    hookHierarchyMethod(
        startClass = LATIN_IME,
        name = "onComputeInsets",
        parameterTypes = listOf(IME_INSETS),
        returnType = "V",
        call = RuntimeCallId.TINYASR_RUNTIME_ON_IME_COMPUTE_INSETS,
        registers = "p0 .. p0",
    )
}

private fun BytecodePatchContext.hookHierarchyMethod(
    startClass: String,
    name: String,
    parameterTypes: List<String>,
    returnType: String,
    call: RuntimeCallId,
    registers: String,
) {
    val targetMethod = generateSequence(mutableClassDefByOrNull(startClass)) { clazz ->
        clazz.superclass?.let { mutableClassDefByOrNull(it) }
    }.firstNotNullOfOrNull { clazz ->
        clazz.methods.firstOrNull {
            it.name == name && it.returnType == returnType && it.parameterTypes == parameterTypes
        }
    } ?: return

    val instructions = targetMethod.implementation?.instructions ?: return
    val ref = RuntimeAbiCatalog.abi(call).reference
    if (instructions.any { it.isMethodReference(ref) }) {
        return
    }
    targetMethod.addInstructions(0, RuntimeCallEmitter.invoke(call, registers))
}

private fun BytecodePatchContext.hookSoftKeyboardViewTouch() {
    val softKeyboardView = mutableClassDefByOrNull(SOFT_KEYBOARD_VIEW) ?: return
    val call = RuntimeCallId.TINYASR_RUNTIME_ON_KEYBOARD_VIEW_TOUCH
    val callRef = RuntimeAbiCatalog.abi(call).reference
    val existing = softKeyboardView.methods.firstOrNull {
        it.name == "dispatchTouchEvent" &&
            it.parameterTypes == listOf(MOTION_EVENT) &&
            it.returnType == "Z"
    }

    if (existing != null) {
        val impl = existing.implementation ?: return
        val instructions = impl.instructions
        if (instructions.isEmpty() || instructions.any { it.isMethodReference(callRef) }) {
            return
        }
        // Non-static method with 1 object param requires 2 param registers (p0, p1);
        // registerCount >= 3 guarantees v0 is an available local register at entry.
        if (impl.registerCount < 3) {
            return
        }
        val stockEntry = instructions.first()
        existing.addInstructionsWithLabels(
            0,
            """
                ${RuntimeCallEmitter.invoke(call, "p0 .. p1")}
                move-result v0
                if-eqz v0, :pixelboard_tinyasr_stock_touch
                const/4 v0, 0x1
                return v0
            """.trimIndent(),
            ExternalLabel("pixelboard_tinyasr_stock_touch", stockEntry),
        )
    } else {
        val superclass = softKeyboardView.superclass ?: "Landroid/widget/FrameLayout;"
        softKeyboardView.addHelperMethodIfMissing(
            name = "dispatchTouchEvent",
            parameterTypes = listOf(MOTION_EVENT),
            returnType = "Z",
            accessFlags = AccessFlags.PUBLIC.value,
            registerCount = 3,
            body = """
                ${RuntimeCallEmitter.invoke(call, "p0 .. p1")}
                move-result v0
                if-eqz v0, :pixelboard_tinyasr_super_touch
                const/4 v0, 0x1
                return v0
                :pixelboard_tinyasr_super_touch
                invoke-super {p0, p1}, $superclass->dispatchTouchEvent($MOTION_EVENT)Z
                move-result v0
                return v0
            """.trimIndent(),
        )
    }
}

private fun BytecodePatchContext.mutableClassDefByOrNull(type: String): MutableClass? =
    try {
        mutableClassDefBy(type)
    } catch (_: Throwable) {
        null
    }
