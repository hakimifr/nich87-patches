package app.voidhack.patches.applemusic

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction20t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val KARAOKE_EFFECTS = "Lapp/voidhack/extension/applemusic/lyrics/LyricsKaraokeEffects;"
private const val LINE_HOST = "Lapp/voidhack/extension/applemusic/lyrics/LyricsKaraokeEffects\$LineHost;"
private const val MASK_INFO = "Lapp/voidhack/extension/applemusic/lyrics/LyricsKaraokeEffects\$MaskInfo;"
private const val FLEX_LAYOUT = "Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout;"
private const val CUSTOM_TEXT = "Lcom/apple/android/music/common/views/CustomTextView;"
private const val CANVAS = "Landroid/graphics/Canvas;"

@Suppress("unused")
val lyricsKaraokeEffectsPatch = bytecodePatch(
    name = "Karaoke lyrics effects",
    description = "Adds an iOS-style boldening sweep across the karaoke feather, stronger glow and lift for long-held lead and background words, and a slightly brighter lit fill for background lyrics. Configurable in Lyrics settings.",
    default = false,
) {
    compatibleWith(appleMusicCompatibility)
    dependsOn(lyricsSettingsPatch)

    execute {
        enableLyricsFeature("karaokeEffects")
        hookFeatherWidth()
        hookBackgroundLitColor()
        hookBackgroundLongWordEmphasis()
        hookFeatherBoldPass()
        hookLongWordGlow()
        hookLongWordLift()
    }
}

private fun BytecodePatchContext.hookFeatherWidth() {
    val karaokeClass = mutableClassDefBy(InlinePronunciation.classDef.type)
    val ctor = karaokeClass.methods.single { it.name == "<init>" }

    // Capture application context from the karaoke adapter constructor.
    val ctxParamIdx = ctor.parameterTypes.indexOf("Landroid/content/Context;")
    check(ctxParamIdx >= 0) { "Missing Context parameter in ${karaokeClass.type}.<init>" }
    val ctxParamReg = 1 + ctor.parameterTypes.take(ctxParamIdx).sumOf { if (it == "J" || it == "D") 2 else 1 }
    ctor.addInstruction(
        0,
        "invoke-static/range {p$ctxParamReg .. p$ctxParamReg}, $KARAOKE_EFFECTS->captureContext(Landroid/content/Context;)V",
    )

    // Discover b0 (lyrics_karaoke_gradient_feather_width): the last float field populated from Resources.getDimension(I)F.
    val ctorInsns = ctor.instructions.toList()
    val dimenFields = mutableListOf<FieldReference>()
    for (i in ctorInsns.indices) {
        val ref = (ctorInsns[i] as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        if (ref.definingClass == "Landroid/content/res/Resources;" && ref.name == "getDimension" && ref.returnType == "F") {
            for (j in i + 1 until minOf(i + 5, ctorInsns.size)) {
                if (ctorInsns[j].opcode == Opcode.IPUT) {
                    val field = (ctorInsns[j] as ReferenceInstruction).reference as FieldReference
                    if (field.definingClass == karaokeClass.type && field.type == "F") {
                        dimenFields.add(field)
                        break
                    }
                }
            }
        }
    }
    check(dimenFields.size >= 2) {
        "Expected lift and feather-width dimension fields in ${karaokeClass.type}.<init>, found ${dimenFields.size}"
    }
    val featherWidthField = dimenFields.last()

    var hookedReads = 0
    for (method in karaokeClass.methods) {
        val impl = method.implementation ?: continue
        val insns = impl.instructions.toList()
        for (idx in insns.indices.reversed()) {
            val insn = insns[idx]
            if (insn.opcode != Opcode.IGET) continue
            if ((insn as ReferenceInstruction).reference != featherWidthField) continue
            val destReg = (insn as TwoRegisterInstruction).registerA
            method.addInstructions(
                idx + 1,
                """
                    invoke-static/range {v$destReg .. v$destReg}, $KARAOKE_EFFECTS->featherWidth(F)F
                    move-result v$destReg
                """,
            )
            hookedReads++
        }
    }
    check(hookedReads > 0) { "Could not locate feather-width reads in ${karaokeClass.type}" }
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
    val adapterField = listenerClass.instanceFields.single { it.type == karaokeAdapterType }
    val eVarField = listenerClass.instanceFields.single { it.type != CUSTOM_TEXT && it.type != karaokeAdapterType }
    val eVarType = eVarField.type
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
    // Also hook kka$g.onAnimationStart (the long-word settle listener) so elevated words spring back to stock kka.J.
    val c0Method = insns.mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
        .single { it.definingClass == karaokeAdapterType && it.parameterTypes == listOf("F", "F", "[Landroid/view/View;") }
    val stockLiftField = (insns[liftReadIndices.first()] as ReferenceInstruction).reference as FieldReference
    val cancelListenerCtor = insns.mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
        .single { it.name == "<init>" && it.parameterTypes == listOf(eVarType) }
    val addListenerMethod = insns.mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
        .single { it.name == "addListener" }
    val animatorType = "Landroid/animation/Animator;"
    val currentStartInsns = onStart.instructions.toList()
    val c0CallIndex = currentStartInsns.indexOfFirst { insn ->
        (insn as? ReferenceInstruction)?.reference.let {
            it is MethodReference && it.definingClass == c0Method.definingClass &&
                it.name == c0Method.name && it.parameterTypes == c0Method.parameterTypes
        }
    }
    check(c0CallIndex >= 1 && c0CallIndex + 1 < currentStartInsns.size) {
        "Could not locate c0 spring call in ${listenerClass.type}.onAnimationStart"
    }
    val c0Result = currentStartInsns[c0CallIndex + 1]
    check(c0Result.opcode == Opcode.MOVE_RESULT_OBJECT) {
        "Expected c0 result in ${listenerClass.type}.onAnimationStart"
    }
    val springReg = (c0Result as OneRegisterInstruction).registerA
    check(springReg == viewReg && onStart.implementation?.registerCount == 6) {
        "Unexpected register layout in ${listenerClass.type}.onAnimationStart"
    }
    val scratchReg = 3
    onStart.addInstruction(
        c0CallIndex + 2,
        "invoke-static {v$scratchReg, v$springReg}, $KARAOKE_EFFECTS->registerLiftSpring(Landroid/view/View;Landroid/animation/Animator;)V",
    )
    onStart.addInstruction(c0CallIndex, "move-object v$scratchReg, v$viewReg")

    val c0Class = mutableClassDefBy(c0Method.definingClass)
    val c0Declared = c0Class.methods.single {
        it.name == c0Method.name && it.parameterTypes == c0Method.parameterTypes && it.returnType == c0Method.returnType
    }
    val c0Impl = checkNotNull(c0Declared.implementation) {
        "Missing implementation on ${c0Method.definingClass}.${c0Method.name}"
    }
    val c0ViewsReg = c0Impl.registerCount - 1
    c0Declared.addInstruction(
        0,
        "invoke-static {v$c0ViewsReg}, $KARAOKE_EFFECTS->cancelLiftSprings([Landroid/view/View;)V",
    )

    listenerClass.addQualityHelperMethod(
        "onAnimationCancel",
        listOf(animatorType),
        "V",
        2,
        com.android.tools.smali.dexlib2.AccessFlags.PUBLIC.value,
        """
            invoke-static/range {p0 .. p0}, $KARAOKE_EFFECTS->markLongWordCancelled(Ljava/lang/Object;)V
            return-void
        """,
    )
    listenerClass.addQualityHelperMethod(
        "onAnimationEnd",
        listOf(animatorType),
        "V",
        10,
        com.android.tools.smali.dexlib2.AccessFlags.PUBLIC.value,
        """
            invoke-static/range {p0 .. p0}, $KARAOKE_EFFECTS->consumeLongWordCancelled(Ljava/lang/Object;)Z
            move-result v0
            if-eqz v0, :done
            iget-object v0, p0, $viewField
            if-eqz v0, :done
            iget-object v1, p0, $adapterField
            if-eqz v1, :done
            iget-object v5, p0, $eVarField
            if-eqz v5, :done
            iget-boolean v6, v5, $eVarType->h:Z
            if-eqz v6, :done
            invoke-static {v0}, $KARAOKE_EFFECTS->shouldDropLongWordLift(Landroid/view/View;)Z
            move-result v2
            if-eqz v2, :done
            invoke-virtual {v0}, Landroid/view/View;->getTranslationY()F
            move-result v2
            iget v3, v1, $stockLiftField
            cmpl-float v4, v2, v3
            if-gez v4, :done
            invoke-static {v0}, $KARAOKE_EFFECTS->cancelLiftSpring(Landroid/view/View;)V
            const/4 v4, 1
            new-array v4, v4, [Landroid/view/View;
            const/4 v5, 0
            aput-object v0, v4, v5
            invoke-static {v2, v3, v4}, $c0Method
            move-result-object v4
            if-eqz v4, :done
            invoke-static {v0, v4}, $KARAOKE_EFFECTS->registerLiftSpring(Landroid/view/View;Landroid/animation/Animator;)V
            iget-object v5, p0, $eVarField
            if-eqz v5, :done
            new-instance v6, ${cancelListenerCtor.definingClass}
            invoke-direct {v6, v5}, $cancelListenerCtor
            invoke-virtual {v4, v6}, $addListenerMethod
            invoke-virtual {v4}, Landroid/animation/Animator;->start()V
            :done
            return-void
        """,
    )

    var settleType: String? = null
    classDefForEach { clazz ->
        if (settleType != null) return@classDefForEach
        if (clazz.superclass != "Landroid/animation/AnimatorListenerAdapter;") return@classDefForEach
        val fields = clazz.instanceFields.toList()
        if (fields.size != 2) return@classDefForEach
        if (fields.none { it.type == CUSTOM_TEXT } || fields.none { it.type == "Landroid/animation/ValueAnimator;" }) {
            return@classDefForEach
        }
        val hasResetPivot = clazz.methods.any { method ->
            method.name == "onAnimationEnd" && method.implementation?.instructions?.any { insn ->
                ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.name == "resetPivot"
            } == true
        }
        if (hasResetPivot) settleType = clazz.type
    }
    val settleClass = mutableClassDefBy(checkNotNull(settleType) {
        "Could not locate karaoke long-word settle listener (kka\$g)."
    })
    val settleViewField = settleClass.instanceFields.single { it.type == CUSTOM_TEXT }
    settleClass.addQualityHelperMethod(
        "voidhackDropLongWordLift",
        emptyList(),
        "V",
        6,
        com.android.tools.smali.dexlib2.AccessFlags.PRIVATE.value,
        """
            iget-object v0, p0, $settleViewField
            invoke-static {v0}, $KARAOKE_EFFECTS->shouldDropLongWordLift(Landroid/view/View;)Z
            move-result v1
            if-eqz v1, :done
            invoke-virtual {v0}, Landroid/view/View;->getTranslationY()F
            move-result v1
            invoke-static {v0}, $KARAOKE_EFFECTS->stockLiftPx(Landroid/view/View;)F
            move-result v2
            cmpl-float v3, v1, v2
            if-gez v3, :done
            invoke-static {v0}, $KARAOKE_EFFECTS->cancelLiftSpring(Landroid/view/View;)V
            const/4 v3, 1
            new-array v3, v3, [Landroid/view/View;
            const/4 v4, 0
            aput-object v0, v3, v4
            move-object v4, v0
            invoke-static {v1, v2, v3}, $c0Method
            move-result-object v0
            if-eqz v0, :done
            invoke-static {v4, v0}, $KARAOKE_EFFECTS->registerLiftSpring(Landroid/view/View;Landroid/animation/Animator;)V
            invoke-virtual {v0}, Landroid/animation/Animator;->start()V
            :done
            return-void
        """,
    )
    val settleStart = settleClass.methods.single {
        it.name == "onAnimationStart" && it.parameterTypes == listOf("Landroid/animation/Animator;")
    }
    settleStart.addInstruction(
        0,
        "invoke-direct/range {p0 .. p0}, ${settleClass.type}->voidhackDropLongWordLift()V",
    )
}

private fun BytecodePatchContext.hookBackgroundLitColor() {
    val karaokeClass = mutableClassDefBy(InlinePronunciation.classDef.type)
    val ctor = karaokeClass.methods.single { it.name == "<init>" }
    val insns = ctor.instructions.toList()

    // kka.<init> calls Context.getColor(I)I 6 times: H, I, lead lit (O/Q/R), lead unlit (P/Q/R),
    // background lit (player_vibrant_35 -> X/Z/a0), background unlit (Y/Z/a0).
    val getColorMoveIndices = mutableListOf<Int>()
    for (i in 0 until insns.size - 1) {
        val ref = (insns[i] as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        if (ref.definingClass == "Landroid/content/Context;" && ref.name == "getColor" &&
            ref.parameterTypes == listOf("I") && ref.returnType == "I" &&
            insns[i + 1].opcode == Opcode.MOVE_RESULT
        ) {
            getColorMoveIndices.add(i + 1)
        }
    }
    check(getColorMoveIndices.size == 6) {
        "Expected 6 Context.getColor calls in ${karaokeClass.type}.<init>, found ${getColorMoveIndices.size}"
    }
    val bgLitMoveIdx = getColorMoveIndices[4]
    val intArrayPutsBefore = insns.subList(0, bgLitMoveIdx).count { insn ->
        insn.opcode == Opcode.IPUT_OBJECT &&
            ((insn as ReferenceInstruction).reference as FieldReference).let {
                it.definingClass == karaokeClass.type && it.type == "[I"
            }
    }
    val intArrayPutsAfter = insns.subList(bgLitMoveIdx + 1, insns.size).count { insn ->
        insn.opcode == Opcode.IPUT_OBJECT &&
            ((insn as ReferenceInstruction).reference as FieldReference).let {
                it.definingClass == karaokeClass.type && it.type == "[I"
            }
    }
    check(intArrayPutsBefore == 4 && intArrayPutsAfter == 4) {
        "Unexpected int[] color array layout around background lit color in ${karaokeClass.type}.<init> " +
            "(before=$intArrayPutsBefore, after=$intArrayPutsAfter)"
    }

    val colorReg = (insns[bgLitMoveIdx] as OneRegisterInstruction).registerA
    ctor.addInstructions(
        bgLitMoveIdx + 1,
        """
            invoke-static/range {v$colorReg .. v$colorReg}, $KARAOKE_EFFECTS->bgLitColor(I)I
            move-result v$colorReg
        """,
    )
}

private fun BytecodePatchContext.hookBackgroundLongWordEmphasis() {
    val karaokeClass = mutableClassDefBy(InlinePronunciation.classDef.type)
    val innerPrefix = karaokeClass.type.dropLast(1) + "$"
    val animateWord = karaokeClass.methods.single { method ->
        method.returnType == "V" &&
            method.parameterTypes.size == 5 &&
            method.parameterTypes[0].startsWith(innerPrefix) &&
            method.parameterTypes.subList(1, 5) == listOf("I", "I", "I", "Z") &&
            method.implementation?.instructions?.any { insn ->
                ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string == "KARAOKE_WORD_LIFT_TAG"
            } == true
    }
    val impl = checkNotNull(animateWord.implementation) {
        "Missing implementation on ${karaokeClass.type}.${animateWord.name}"
    }
    val holderType = animateWord.parameterTypes[0]
    val insns = impl.instructions.toList()

    // Discover the holder's active multi-syllable emphasis word ID field (kka$a.N: Ljava/lang/Integer;).
    val emphasisWordIdField = insns
        .filter { it.opcode == Opcode.IGET_OBJECT }
        .map { (it as ReferenceInstruction).reference as FieldReference }
        .filter { it.definingClass == holderType && it.type == "Ljava/lang/Integer;" }
        .distinct()
        .single()

    // Locate `if-nez v<z>, :skip` immediately before `const/16 v<scratch>, 1000; if-lt v<dur>, v<scratch>, :skip`.
    val gateIdx = (0 until insns.size - 2).single { i ->
        insns[i].opcode == Opcode.IF_NEZ &&
            insns[i + 1].opcode == Opcode.CONST_16 &&
            (insns[i + 1] as NarrowLiteralInstruction).narrowLiteral == 1000 &&
            insns[i + 2].opcode == Opcode.IF_LT
    }
    val zReg = (insns[gateIdx] as OneRegisterInstruction).registerA
    val scratchReg = (insns[gateIdx + 1] as OneRegisterInstruction).registerA
    val zParamReg = impl.registerCount - 1

    // Collect all accesses to emphasisWordIdField inside animateWord and the non-emphasis `if (!z)` guard.
    val fieldPutIndices = insns.indices.filter { idx ->
        insns[idx].opcode == Opcode.IPUT_OBJECT &&
            (insns[idx] as ReferenceInstruction).reference == emphasisWordIdField
    }
    val fieldGetIdx = insns.indices.single { idx ->
        insns[idx].opcode == Opcode.IGET_OBJECT &&
            (insns[idx] as ReferenceInstruction).reference == emphasisWordIdField
    }
    check(fieldPutIndices.size == 3) {
        "Expected 3 writes to $emphasisWordIdField in ${karaokeClass.type}.${animateWord.name}, found ${fieldPutIndices.size}"
    }
    val nonEmphasisGuardIdx = fieldPutIndices.mapNotNull { putIdx ->
        if (putIdx >= 2 &&
            insns[putIdx - 2].opcode == Opcode.IF_NEZ &&
            (insns[putIdx - 2] as OneRegisterInstruction).registerA == zParamReg &&
            insns[putIdx - 1].opcode == Opcode.CONST_4 &&
            (insns[putIdx - 1] as NarrowLiteralInstruction).narrowLiteral == 0
        ) {
            putIdx - 2
        } else {
            null
        }
    }.single()

    // Apply edits in strictly descending instruction index order so earlier indices stay valid.
    data class EditAction(val index: Int, val run: () -> Unit)
    val actions = mutableListOf<EditAction>()

    for (putIdx in fieldPutIndices) {
        val put = insns[putIdx] as TwoRegisterInstruction
        val valReg = put.registerA
        val objReg = put.registerB
        check(valReg < 16 && objReg < 16) {
            "Expected low registers for $emphasisWordIdField write at $putIdx (val=v$valReg, obj=v$objReg)"
        }
        actions.add(EditAction(putIdx) {
            animateWord.addInstruction(
                putIdx + 1,
                "invoke-static {v$objReg, v$valReg}, $KARAOKE_EFFECTS->setBgEmphasisWordId(Ljava/lang/Object;Ljava/lang/Integer;)V",
            )
            val afterLabel = impl.newLabelForIndex(putIdx + 2)
            val bgLabel = impl.newLabelForIndex(putIdx + 1)
            impl.addInstruction(putIdx + 1, BuilderInstruction20t(Opcode.GOTO_16, afterLabel))
            impl.addInstruction(putIdx, BuilderInstruction21t(Opcode.IF_NEZ, zParamReg, bgLabel))
        })
    }

    actions.add(EditAction(nonEmphasisGuardIdx) {
        animateWord.replaceInstruction(nonEmphasisGuardIdx, "nop")
    })

    run {
        val get = insns[fieldGetIdx] as TwoRegisterInstruction
        val destReg = get.registerA
        val objReg = get.registerB
        actions.add(EditAction(fieldGetIdx) {
            animateWord.addInstructions(
                fieldGetIdx + 1,
                """
                    invoke-static/range {v$objReg .. v$objReg}, $KARAOKE_EFFECTS->getBgEmphasisWordId(Ljava/lang/Object;)Ljava/lang/Integer;
                    move-result-object v$destReg
                """,
            )
            val keepLeadLabel = impl.newLabelForIndex(fieldGetIdx + 3)
            impl.addInstruction(fieldGetIdx + 1, BuilderInstruction21t(Opcode.IF_EQZ, zParamReg, keepLeadLabel))
        })
    }

    actions.add(EditAction(gateIdx) {
        val branch = impl.instructions[gateIdx] as BuilderInstruction21t
        impl.replaceInstruction(gateIdx, BuilderInstruction21t(Opcode.IF_EQZ, scratchReg, branch.target))
        animateWord.addInstructions(
            gateIdx,
            """
                invoke-static/range {v$zReg .. v$zReg}, $KARAOKE_EFFECTS->allowBgEmphasis(Z)Z
                move-result v$scratchReg
            """,
        )
    })

    actions.sortedByDescending { it.index }.forEach { it.run() }

    // Clear the background emphasis word ID slot at every reset site outside animateWord.
    var clearedResetSites = 0
    for (method in karaokeClass.methods) {
        if (method === animateWord) continue
        val methodImpl = method.implementation ?: continue
        val methodInsns = methodImpl.instructions.toList()
        for (idx in methodInsns.indices.reversed()) {
            val insn = methodInsns[idx]
            if (insn.opcode != Opcode.IPUT_OBJECT) continue
            if ((insn as ReferenceInstruction).reference != emphasisWordIdField) continue
            val holderReg = (insn as TwoRegisterInstruction).registerB
            method.addInstruction(
                idx + 1,
                "invoke-static/range {v$holderReg .. v$holderReg}, $KARAOKE_EFFECTS->clearBgEmphasisWordId(Ljava/lang/Object;)V",
            )
            clearedResetSites++
        }
    }
    check(clearedResetSites >= 3) {
        "Expected at least 3 reset sites for $emphasisWordIdField in ${karaokeClass.type}, found $clearedResetSites"
    }
}
