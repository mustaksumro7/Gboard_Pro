package com.smartworldarafath.gboardpro.patches.gboard.features.accessibility

import com.smartworldarafath.gboardpro.patches.gboard.shared.GboardMethodTarget
import com.smartworldarafath.gboardpro.patches.gboard.shared.findMutableMethodOrNull
import com.smartworldarafath.gboardpro.patches.gboard.shared.gboardPatchesExtensionCarrierPatch
import com.smartworldarafath.gboardpro.patches.gboard.shared.isMethodReference
import com.smartworldarafath.gboardpro.patches.gboard.shared.runtimeabi.RuntimeAbiCatalog
import com.smartworldarafath.gboardpro.patches.gboard.shared.runtimeabi.RuntimeCallEmitter
import com.smartworldarafath.gboardpro.patches.gboard.shared.runtimeabi.RuntimeCallId
import com.smartworldarafath.gboardpro.patches.shared.Constants.COMPATIBILITY_GBOARD
import com.smartworldarafath.gboardpro.patches.shared.addInstructions
import com.smartworldarafath.gboardpro.patches.shared.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode

private val accessPointsPanelInflateTargets = listOf(
    GboardMethodTarget(
        classType = "Lcom/google/android/libraries/inputmethod/accesspoint/widget/AccessPointsPanelV2;",
        name = "onFinishInflate",
        parameterTypes = emptyList(),
        returnType = "V",
    ),
    GboardMethodTarget(
        classType = "Lcom/google/android/libraries/inputmethod/accesspoint/widget/AccessPointsPanel;",
        name = "onFinishInflate",
        parameterTypes = emptyList(),
        returnType = "V",
    ),
)

private val accessPointsPanelVisibilityTargets = listOf(
    GboardMethodTarget(
        classType = "Lcom/google/android/libraries/inputmethod/accesspoint/widget/AccessPointsPanelV2;",
        name = "onVisibilityChanged",
        parameterTypes = listOf("Landroid/view/View;", "I"),
        returnType = "V",
    ),
    GboardMethodTarget(
        classType = "Lcom/google/android/libraries/inputmethod/accesspoint/widget/AccessPointsPanel;",
        name = "onVisibilityChanged",
        parameterTypes = listOf("Landroid/view/View;", "I"),
        returnType = "V",
    ),
    GboardMethodTarget(
        classType = "Lcom/google/android/libraries/inputmethod/accesspoint/widget/AccessPointsPanelViewPage;",
        name = "onVisibilityChanged",
        parameterTypes = listOf("Landroid/view/View;", "I"),
        returnType = "V",
    ),
)

internal val gboardFeaturesMenuAccessibilityPatch = bytecodePatch(
    description = "Fix accessibility focus and window state events when opening features menu.",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardPatchesExtensionCarrierPatch)

    execute {
        val inflateCall = RuntimeCallId.FEATURES_MENU_ACCESSIBILITY_ON_INFLATE
        val inflateRef = RuntimeAbiCatalog.abi(inflateCall).reference
        accessPointsPanelInflateTargets.forEach { target ->
            val method = findMutableMethodOrNull(target) ?: return@forEach
            val implementation = method.implementation ?: return@forEach
            val instructions = implementation.instructions
            if (instructions.any { it.isMethodReference(inflateRef) }) {
                return@forEach
            }
            val returnIndex = instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
            if (returnIndex == -1) return@forEach
            method.addInstructions(
                returnIndex,
                RuntimeCallEmitter.invoke(inflateCall, "p0"),
            )
        }

        val visibilityCall = RuntimeCallId.FEATURES_MENU_ACCESSIBILITY_ON_VISIBILITY_CHANGED
        val visibilityRef = RuntimeAbiCatalog.abi(visibilityCall).reference
        accessPointsPanelVisibilityTargets.forEach { target ->
            val method = findMutableMethodOrNull(target) ?: return@forEach
            val implementation = method.implementation ?: return@forEach
            val instructions = implementation.instructions
            if (instructions.any { it.isMethodReference(visibilityRef) }) {
                return@forEach
            }
            val returnIndex = instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
            if (returnIndex == -1) return@forEach
            method.addInstructions(
                returnIndex,
                RuntimeCallEmitter.invoke(visibilityCall, "p0"),
            )
        }

        val imsStartCall = RuntimeCallId.QR_SCANNER_ON_IMS_START_INPUT_VIEW
        val imsStartRef = RuntimeAbiCatalog.abi(imsStartCall).reference
        imsStartInputViewTargets.forEach { target ->
            val method = findMutableMethodOrNull(target) ?: return@forEach
            val implementation = method.implementation ?: return@forEach
            if (implementation.instructions.any { it.isMethodReference(imsStartRef) }) {
                return@forEach
            }
            method.addInstructions(
                0,
                RuntimeCallEmitter.invoke(imsStartCall, "p0 .. p1"),
            )
        }

        val imsShownCall = RuntimeCallId.QR_SCANNER_ON_IMS_WINDOW_SHOWN
        val imsShownRef = RuntimeAbiCatalog.abi(imsShownCall).reference
        imsWindowShownTargets.forEach { target ->
            val method = findMutableMethodOrNull(target) ?: return@forEach
            val implementation = method.implementation ?: return@forEach
            if (implementation.instructions.any { it.isMethodReference(imsShownRef) }) {
                return@forEach
            }
            method.addInstructions(
                0,
                RuntimeCallEmitter.invoke(imsShownCall, "p0 .. p0"),
            )
        }

        val imsFinishCall = RuntimeCallId.QR_SCANNER_ON_IMS_FINISH_INPUT_VIEW
        val imsFinishRef = RuntimeAbiCatalog.abi(imsFinishCall).reference
        imsFinishInputViewTargets.forEach { target ->
            val method = findMutableMethodOrNull(target) ?: return@forEach
            val implementation = method.implementation ?: return@forEach
            if (implementation.instructions.any { it.isMethodReference(imsFinishRef) }) {
                return@forEach
            }
            method.addInstructions(
                0,
                RuntimeCallEmitter.invoke(imsFinishCall, "p0 .. p0"),
            )
        }

        val imsHiddenCall = RuntimeCallId.QR_SCANNER_ON_IMS_WINDOW_HIDDEN
        val imsHiddenRef = RuntimeAbiCatalog.abi(imsHiddenCall).reference
        imsWindowHiddenTargets.forEach { target ->
            val method = findMutableMethodOrNull(target) ?: return@forEach
            val implementation = method.implementation ?: return@forEach
            if (implementation.instructions.any { it.isMethodReference(imsHiddenRef) }) {
                return@forEach
            }
            method.addInstructions(
                0,
                RuntimeCallEmitter.invoke(imsHiddenCall, "p0 .. p0"),
            )
        }

        val topBarCall = RuntimeCallId.QR_SCANNER_ENSURE_TOP_BAR_BUTTON
        val topBarRef = RuntimeAbiCatalog.abi(topBarCall).reference
        accessPointsBarTargets.forEach { target ->
            val method = findMutableMethodOrNull(target) ?: return@forEach
            val implementation = method.implementation ?: return@forEach
            val instructions = implementation.instructions
            if (instructions.any { it.isMethodReference(topBarRef) }) {
                return@forEach
            }
            val returnIndex = instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
            if (returnIndex == -1) return@forEach
            method.addInstructions(
                returnIndex,
                RuntimeCallEmitter.invoke(topBarCall, "p0 .. p0"),
            )
        }
    }
}

private val imsStartInputViewTargets = listOf(
    GboardMethodTarget(
        classType = "Lpbb;",
        name = "onStartInputView",
        parameterTypes = listOf("Landroid/view/inputmethod/EditorInfo;", "Z"),
        returnType = "V",
    ),
    GboardMethodTarget(
        classType = "Lcom/android/inputmethod/latin/LatinIME;",
        name = "onStartInputView",
        parameterTypes = listOf("Landroid/view/inputmethod/EditorInfo;", "Z"),
        returnType = "V",
    ),
)

private val imsWindowShownTargets = listOf(
    GboardMethodTarget(
        classType = "Lpbb;",
        name = "onWindowShown",
        parameterTypes = emptyList(),
        returnType = "V",
    ),
    GboardMethodTarget(
        classType = "Lcom/android/inputmethod/latin/LatinIME;",
        name = "onWindowShown",
        parameterTypes = emptyList(),
        returnType = "V",
    ),
)

private val imsFinishInputViewTargets = listOf(
    GboardMethodTarget(
        classType = "Lpbb;",
        name = "onFinishInputView",
        parameterTypes = listOf("Z"),
        returnType = "V",
    ),
    GboardMethodTarget(
        classType = "Lcom/android/inputmethod/latin/LatinIME;",
        name = "onFinishInputView",
        parameterTypes = listOf("Z"),
        returnType = "V",
    ),
)

private val imsWindowHiddenTargets = listOf(
    GboardMethodTarget(
        classType = "Lpbb;",
        name = "onWindowHidden",
        parameterTypes = emptyList(),
        returnType = "V",
    ),
    GboardMethodTarget(
        classType = "Lcom/android/inputmethod/latin/LatinIME;",
        name = "onWindowHidden",
        parameterTypes = emptyList(),
        returnType = "V",
    ),
)

private val accessPointsBarTargets = listOf(
    GboardMethodTarget(
        classType = "Lcom/google/android/libraries/inputmethod/accesspoint/widget/AccessPointsBar;",
        name = "onFinishInflate",
        parameterTypes = emptyList(),
        returnType = "V",
    ),
    GboardMethodTarget(
        classType = "Lcom/google/android/libraries/inputmethod/accesspoint/widget/AccessPointsBar;",
        name = "onVisibilityChanged",
        parameterTypes = listOf("Landroid/view/View;", "I"),
        returnType = "V",
    ),
)
