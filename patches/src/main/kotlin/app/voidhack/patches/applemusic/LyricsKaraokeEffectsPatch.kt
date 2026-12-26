package app.voidhack.patches.applemusic

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val KARAOKE_EFFECTS = "Lapp/voidhack/extension/applemusic/lyrics/LyricsKaraokeEffects;"
private const val LINE_HOST = "Lapp/voidhack/extension/applemusic/lyrics/LyricsKaraokeEffects\$LineHost;"
private const val MASK_INFO = "Lapp/voidhack/extension/applemusic/lyrics/LyricsKaraokeEffects\$MaskInfo;"
private const val FLEX_LAYOUT = "Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout;"
private const val CUSTOM_TEXT = "Lcom/apple/android/music/common/views/CustomTextView;"
private const val CANVAS = "Landroid/graphics/Canvas;"

@Suppress("unused")
val lyricsKaraokeEffectsPatch = bytecodePatch(
    name = "Karaoke lyrics effects",
    description = "Adds an iOS-style boldening sweep across the karaoke feather and stronger glow and lift for long-held words. Configurable in Lyrics settings.",
    default = false,
) {
    compatibleWith(appleMusicCompatibility)
    dependsOn(lyricsSettingsPatch)

    execute {
        enableLyricsFeature("karaokeEffects")
        hookFeatherBoldPass()
        hookLongWordGlow()
        hookLongWordLift()
    }
}

private fun BytecodePatchContext.hookFeatherBoldPass() {
    val layout = mutableClassDefBy(FLEX_LAYOUT)
    val superClass = checkNotNull(layout.superclass) { "Missing superclass on $FLEX_LAYOUT" }
    val getAllMasks = layout.methods.single {
        it.name == "getAllMasks" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/util/List;"
    }
    val draw = layout.methods.single {
        it.name == "dispatchDraw" && it.parameterTypes == listOf(CANVAS) && it.returnType == "V"
    }

    // Locate the inner mask class (FullWidthAlphaGradientFlexboxLayout$a) via its DST_IN paint & Rect/int[]/float[] fields.
    val maskType = draw.instructions
        .filter { it.opcode == Opcode.IGET_OBJECT }
        .map { (it as ReferenceInstruction).reference as FieldReference }
        .first { it.definingClass.startsWith(FLEX_LAYOUT.dropLast(1) + "$") && it.type == "Landroid/graphics/Rect;" }
        .definingClass
    val maskClass = mutableClassDefBy(maskType)
    val rectField = maskClass.instanceFields.single { it.type == "Landroid/graphics/Rect;" }
    val colorsField = maskClass.instanceFields.single { it.type == "[I" }
    val stopsField = maskClass.instanceFields.single { it.type == "[F" }

    maskClass.interfaces.add(MASK_INFO)
    maskClass.addBridge("voidhackMaskRect", emptyList(), "Landroid/graphics/Rect;", 2, """
        iget-object v0, p0, $rectField
        return-object v0
    """)
    maskClass.addBridge("voidhackMaskColors", emptyList(), "[I", 2, """
        iget-object v0, p0, $colorsField
        return-object v0
    """)
    maskClass.addBridge("voidhackMaskStops", emptyList(), "[F", 2, """
        iget-object v0, p0, $stopsField
        return-object v0
    """)

    layout.interfaces.add(LINE_HOST)
    layout.addBridge("voidhackSuperDispatchDraw", listOf(CANVAS), "V", 2, """
        invoke-super {p0, p1}, $superClass->dispatchDraw($CANVAS)V
        return-void
    """)
    layout.addBridge("voidhackMasks", emptyList(), "Ljava/util/List;", 2, """
        invoke-virtual {p0}, $getAllMasks
        move-result-object v0
        return-object v0
    """)

    val restoreIdx = draw.instructions.indexOfFirst { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
        ref?.definingClass == CANVAS && ref.name == "restoreToCount" && ref.parameterTypes == listOf("I")
    }
    check(restoreIdx > 0) { "Could not locate Canvas.restoreToCount in $FLEX_LAYOUT.dispatchDraw" }
    draw.addInstruction(
        restoreIdx + 1,
        "invoke-static/range {p0 .. p1}, $KARAOKE_EFFECTS->drawFeatherBoldPass($LINE_HOST$CANVAS)V",
    )
}

private fun BytecodePatchContext.hookLongWordGlow() {
    var targetType: String? = null
    classDefForEach { clazz ->
        if (targetType != null) return@classDefForEach
        val fields = clazz.instanceFields.toList()
        if (fields.size != 3) return@classDefForEach
        if (fields.none { it.type == CUSTOM_TEXT } || fields.none { it.type == "F" } || fields.none { it.type == "[F" }) {
            return@classDefForEach
        }
        val hasShadow = clazz.methods.any { method ->
            method.name == "invoke" && method.parameterTypes.size == 4 &&
                method.implementation?.instructions?.any { insn ->
                    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                    ref?.name == "setShadowLayer" && ref.parameterTypes == listOf("F", "F", "F", "I")
                } == true
        }
        if (hasShadow) targetType = clazz.type
    }
    val glowClass = mutableClassDefBy(checkNotNull(targetType) {
        "Could not locate karaoke long-word glow lambda."
    })
    val invokeMethod = glowClass.methods.single { it.name == "invoke" && it.parameterTypes.size == 4 }
    val shadowIdx = invokeMethod.instructions.indexOfFirst { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
        ref?.name == "setShadowLayer" && ref.parameterTypes == listOf("F", "F", "F", "I")
    }
    check(shadowIdx >= 0) { "Missing setShadowLayer call in ${glowClass.type}.invoke" }
    val call = invokeMethod.instructions[shadowIdx] as FiveRegisterInstruction
    invokeMethod.replaceInstruction(
        shadowIdx,
        "invoke-static {v${call.registerC}, v${call.registerD}, v${call.registerE}, v${call.registerF}, v${call.registerG}}, " +
            "$KARAOKE_EFFECTS->applyLongWordShadow(Landroid/widget/TextView;FFFI)V",
    )
}

private fun BytecodePatchContext.hookLongWordLift() {
    val karaokeAdapterType = InlinePronunciation.classDef.type
    var listenerType: String? = null
    classDefForEach { clazz ->
        if (listenerType != null) return@classDefForEach
        if (clazz.superclass != "Landroid/animation/AnimatorListenerAdapter;") return@classDefForEach
        val fields = clazz.instanceFields.toList()
        if (fields.size != 3) return@classDefForEach
        if (fields.none { it.type == CUSTOM_TEXT } || fields.none { it.type == karaokeAdapterType }) {
            return@classDefForEach
        }
        val hasStart = clazz.methods.any { method ->
            method.name == "onAnimationStart" && method.parameterTypes == listOf("Landroid/animation/Animator;") &&
                method.implementation?.instructions?.any { insn ->
                    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                    ref?.name == "getTranslationY" && ref.parameterTypes.isEmpty() && ref.returnType == "F"
                } == true
        }
        if (hasStart) listenerType = clazz.type
    }
    val listenerClass = mutableClassDefBy(checkNotNull(listenerType) {
        "Could not locate karaoke long-word lift listener."
    })
    val onStart = listenerClass.methods.single {
        it.name == "onAnimationStart" && it.parameterTypes == listOf("Landroid/animation/Animator;")
    }
    val viewField = listenerClass.instanceFields.single { it.type == CUSTOM_TEXT }
    val insns = onStart.instructions.toList()
    val viewRead = insns.first { insn ->
        insn.opcode == Opcode.IGET_OBJECT && (insn as ReferenceInstruction).reference == viewField
    } as TwoRegisterInstruction
    val viewReg = viewRead.registerA

    val liftReadIndices = insns.indices.filter { idx ->
        val insn = insns[idx]
        if (insn.opcode != Opcode.IGET) return@filter false
        val ref = (insn as ReferenceInstruction).reference as FieldReference
        ref.definingClass == karaokeAdapterType && ref.type == "F"
    }
    check(liftReadIndices.isNotEmpty()) { "Could not locate lift dimension reads in ${listenerClass.type}.onAnimationStart" }

    for (idx in liftReadIndices.asReversed()) {
        val destReg = (insns[idx] as TwoRegisterInstruction).registerA
        onStart.addInstructions(
            idx + 1,
            """
                invoke-static {v$viewReg, v$destReg}, $KARAOKE_EFFECTS->longWordLift(Landroid/view/View;F)F
                move-result v$destReg
            """,
        )
    }
}
