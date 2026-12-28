package app.voidhack.patches.applemusic

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val CONTINUOUS_LYRICS = "Lapp/voidhack/extension/applemusic/lyrics/ContinuousLyrics;"
private const val AUDIO_FADE_CONTROL = "Lcom/apple/android/music/playback/player/PlayerAudioFadeControl;"
private const val PLAYER_MEDIA_ITEM = "Lcom/apple/android/music/playback/model/PlayerMediaItem;"
private const val TIME_PROCESSOR = "Lcom/apple/android/music/ttml/SongInfoTimeProcessor;"
private const val TTML_PARSER_NATIVE = "Lcom/apple/android/music/ttml/javanative/TTMLParser\$TTMLParserNative;"
private const val MEDIA_API_RESPONSE = "Lcom/apple/android/music/mediaapi/repository/MediaApiResponse;"
private const val LYRICS_LINE_NATIVE = "Lcom/apple/android/music/ttml/javanative/model/LyricsLine\$LyricsLineNative;"
private const val RECYCLER_ADAPTER = "Landroidx/recyclerview/widget/RecyclerView\$f;"
private const val VIEW_DATA_BINDING = "Landroidx/databinding/ViewDataBinding;"

@Suppress("unused")
val lyricsContinuousPatch = bytecodePatch(
    name = "Continuous lyrics across tracks",
    description = "Preloads the next track's synced lyrics below the current song's songwriters footer for seamless handoffs and crossfade dual-vocal display, and keeps the previous track above for click-to-seek.",
    default = false,
) {
    compatibleWith(appleMusicCompatibility)
    dependsOn(lyricsBasePatch)

    execute {
        enableContinuousLyrics()
        wireExtensionBridges()
        hookCrossfadeAutomations()
        hookTimeProcessorClock()
        hookFragmentTrackHandoff()
        hookFragmentTimelineChanged()
        hookFragmentPlaybackPosition()
        hookTimedAdapters()
        hookSongLocalAlignment()
        skipSyntheticWordHighlights()
        guardQueuedLineUpdates()
        mutableClassDefBy(LYRICS_FRAGMENT).methods.single { it.name == "onDestroyView" }
            .addInstruction(0, "invoke-static/range {p0 .. p0}, $CONTINUOUS_LYRICS->onDestroyView(Ljava/lang/Object;)V")
    }
}

private fun BytecodePatchContext.enableContinuousLyrics() {
    val continuousClass = mutableClassDefBy(CONTINUOUS_LYRICS)
    val isEnabled = continuousClass.methods.single {
        it.name == "isEnabled" && it.parameterTypes.isEmpty() && it.returnType == "Z"
    }
    isEnabled.replaceInstruction(0, "const/4 v0, 0x1")
}

private fun BytecodePatchContext.wireExtensionBridges() {
    val continuousClass = mutableClassDefBy(CONTINUOUS_LYRICS)

    // 1. Wire fetchLyricsApi -> ((brc) n3b.b()).D0(adamId, langs, scripts, continuation)
    val fragmentClass = classDefBy(LYRICS_FRAGMENT)
    val lyricsControllerType = fragmentClass.fields
        .map { it.type }
        .distinct()
        .single { fieldType ->
            if (!fieldType.startsWith("L") || fieldType.startsWith("Ljava/") || fieldType.startsWith("Landroid/")) {
                return@single false
            }
            val cls = classDefByOrNull(fieldType) ?: return@single false
            cls.methods.any { it.parameterTypes.isEmpty() && it.returnType == TIME_PROCESSOR }
        }
    val controllerClass = classDefBy(lyricsControllerType)
    val fetchMethod = controllerClass.methods.single { method ->
        val calls = (method.implementation?.instructions ?: emptyList())
            .mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
        calls.any {
            it.definingClass == TTML_PARSER_NATIVE &&
                it.parameterTypes == listOf("Ljava/lang/String;") &&
                it.returnType == SONG_INFO_PTR
        } &&
            calls.any { it.definingClass == MEDIA_API_RESPONSE && it.name == "getData" }
    }
    val fetchInsns = checkNotNull(fetchMethod.implementation).instructions.toList()
    val apiCallIdx = fetchInsns.indexOfFirst { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
        ref.parameterTypes.size == 4 &&
            ref.parameterTypes[0] == "Ljava/lang/String;" &&
            ref.parameterTypes[1] == "[Ljava/lang/String;" &&
            ref.parameterTypes[2] == "[Ljava/lang/String;" &&
            ref.returnType == "Ljava/lang/Object;"
    }
    check(apiCallIdx > 0) { "Could not locate MediaAPI lyrics coroutine call in $lyricsControllerType.${fetchMethod.name}" }
    val apiCallRef = (fetchInsns[apiCallIdx] as ReferenceInstruction).reference as MethodReference
    val apiInvokeOp = if (fetchInsns[apiCallIdx].opcode == Opcode.INVOKE_INTERFACE
        || fetchInsns[apiCallIdx].opcode == Opcode.INVOKE_INTERFACE_RANGE
    ) {
        "invoke-interface"
    } else {
        "invoke-virtual"
    }
    val singletonCallRef = fetchInsns.subList(0, apiCallIdx)
        .last { insn ->
            insn.opcode == Opcode.INVOKE_STATIC &&
                ((insn as ReferenceInstruction).reference as? MethodReference)?.parameterTypes?.isEmpty() == true
        }.let { (it as ReferenceInstruction).reference as MethodReference }
    val contParamType = apiCallRef.parameterTypes[3].toString()
    val contIface = "Lkotlin/coroutines/Continuation;"
    if (contParamType != contIface) {
        // R8 tightens suspend Continuation params to ContinuationImpl (dx4), which is abstract only
        // because BaseContinuationImpl.invokeSuspend is abstract. Making dx4 concrete with a
        // pass-through invokeSuspend lets fetchLyricsApi wrap our Proxy Continuation directly.
        val contImplClass = mutableClassDefBy(contParamType)
        contImplClass.accessFlags = contImplClass.accessFlags and AccessFlags.ABSTRACT.value.inv()
        if (contImplClass.methods.none {
                it.name == "invokeSuspend" &&
                    it.parameterTypes == listOf("Ljava/lang/Object;") &&
                    it.returnType == "Ljava/lang/Object;"
            }
        ) {
            val invokeSuspend = ImmutableMethod(
                contParamType,
                "invokeSuspend",
                listOf(ImmutableMethodParameter("Ljava/lang/Object;", emptySet(), null)),
                "Ljava/lang/Object;",
                AccessFlags.PUBLIC.value,
                null,
                null,
                MutableMethodImplementation(2),
            ).toMutable()
            invokeSuspend.addInstructions(0, "return-object p1")
            contImplClass.methods.add(invokeSuspend)
        }
        continuousClass.replaceStaticStub(
            name = "fetchLyricsApi",
            parameters = listOf("Ljava/lang/String;", "[Ljava/lang/String;", "[Ljava/lang/String;", "Ljava/lang/Object;"),
            returnType = "Ljava/lang/Object;",
            registers = 6,
            code = """
                invoke-static {}, $singletonCallRef
                move-result-object v0
                check-cast v0, ${apiCallRef.definingClass}
                new-instance v1, $contParamType
                check-cast p3, $contIface
                invoke-direct {v1, p3}, $contParamType-><init>($contIface)V
                $apiInvokeOp {v0, p0, p1, p2, v1}, $apiCallRef
                move-result-object v0
                return-object v0
            """,
        )
    } else {
        continuousClass.replaceStaticStub(
            name = "fetchLyricsApi",
            parameters = listOf("Ljava/lang/String;", "[Ljava/lang/String;", "[Ljava/lang/String;", "Ljava/lang/Object;"),
            returnType = "Ljava/lang/Object;",
            registers = 5,
            code = """
                invoke-static {}, $singletonCallRef
                move-result-object v0
                check-cast v0, ${apiCallRef.definingClass}
                check-cast p3, $contParamType
                $apiInvokeOp {v0, p0, p1, p2, p3}, $apiCallRef
                move-result-object v0
                return-object v0
            """,
        )
    }

    // 2. Wire RecyclerView.Adapter Observable notifications (changed / inserted / removed).
    val rvAdapterClass = classDefBy(RECYCLER_ADAPTER)
    val obsField = rvAdapterClass.fields.single { field ->
        classDefByOrNull(field.type)?.superclass == "Landroid/database/Observable;"
    }
    val obsClass = classDefBy(obsField.type)
    val changedMethod = obsClass.methods.single {
        it.parameterTypes == listOf("I", "I", "Ljava/lang/Object;") && it.returnType == "V"
    }
    val observerIfaceType = checkNotNull(changedMethod.implementation).instructions
        .mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
        .single { it.parameterTypes == listOf("I", "I", "Ljava/lang/Object;") && it.returnType == "V" }
        .definingClass

    var observerImplClass: com.android.tools.smali.dexlib2.iface.ClassDef? = null
    classDefForEach { clazz ->
        if (clazz.type.startsWith("Landroidx/recyclerview/widget/RecyclerView\$") &&
            clazz.superclass == observerIfaceType
        ) {
            observerImplClass = clazz
        }
    }
    val observerImpl = checkNotNull(observerImplClass) {
        "Could not locate RecyclerView Observer implementation of $observerIfaceType"
    }

    fun findObserverMethodForAdapterOp(opCodeLiteral: Int): String =
        observerImpl.methods.single { m ->
            if (m.parameterTypes != listOf("I", "I") || m.returnType != "V") return@single false
            val mInsns = m.implementation?.instructions?.toList() ?: return@single false
            val obtainIdx = mInsns.indexOfFirst { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.parameterTypes == listOf("I", "I", "I", "Ljava/lang/Object;")
            }
            if (obtainIdx <= 0) return@single false
            val cmdReg = (mInsns[obtainIdx] as FiveRegisterInstruction).registerD
            val cmdLoad = mInsns.subList(0, obtainIdx).lastOrNull { insn ->
                insn is NarrowLiteralInstruction && insn is OneRegisterInstruction && insn.registerA == cmdReg
            } as? NarrowLiteralInstruction
            cmdLoad?.narrowLiteral == opCodeLiteral
        }.name

    val insertObserverName = findObserverMethodForAdapterOp(1) // AdapterHelper.UpdateOp.ADD
    val removeObserverName = findObserverMethodForAdapterOp(2) // AdapterHelper.UpdateOp.REMOVE

    val insertMethod = obsClass.methods.single { m ->
        m.parameterTypes == listOf("I", "I") && m.returnType == "V" &&
            (m.implementation?.instructions ?: emptyList()).any { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.definingClass == observerIfaceType && ref.name == insertObserverName
            }
    }
    val removeMethod = obsClass.methods.single { m ->
        m.parameterTypes == listOf("I", "I") && m.returnType == "V" &&
            (m.implementation?.instructions ?: emptyList()).any { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.definingClass == observerIfaceType && ref.name == removeObserverName
            }
    }

    continuousClass.replaceStaticStub(
        name = "notifyAdapterChanged",
        parameters = listOf("Ljava/lang/Object;", "I", "I"),
        returnType = "V",
        registers = 5,
        code = """
            check-cast p0, $RECYCLER_ADAPTER
            iget-object v0, p0, $obsField
            const/4 v1, 0x0
            invoke-virtual {v0, p1, p2, v1}, ${obsClass.type}->${changedMethod.name}(IILjava/lang/Object;)V
            return-void
        """,
    )
    continuousClass.replaceStaticStub(
        name = "notifyAdapterInserted",
        parameters = listOf("Ljava/lang/Object;", "I", "I"),
        returnType = "V",
        registers = 4,
        code = """
            check-cast p0, $RECYCLER_ADAPTER
            iget-object v0, p0, $obsField
            invoke-virtual {v0, p1, p2}, ${obsClass.type}->${insertMethod.name}(II)V
            return-void
        """,
    )
    continuousClass.replaceStaticStub(
        name = "notifyAdapterRemoved",
        parameters = listOf("Ljava/lang/Object;", "I", "I"),
        returnType = "V",
        registers = 4,
        code = """
            check-cast p0, $RECYCLER_ADAPTER
            iget-object v0, p0, $obsField
            invoke-virtual {v0, p1, p2}, ${obsClass.type}->${removeMethod.name}(II)V
            return-void
        """,
    )

    // 3. Wire formatNativeWriters -> quf.j(SongInfoPtr)CharSequence
    val karaokeClass = InlinePronunciation.classDef
    val setSongMethod = karaokeClass.methods.single {
        it.parameterTypes == listOf(SONG_INFO_PTR) && it.returnType == "V"
    }
    val writersFormatterRef = checkNotNull(setSongMethod.implementation).instructions
        .filter { it.opcode == Opcode.INVOKE_STATIC }
        .map { (it as ReferenceInstruction).reference as MethodReference }
        .single { it.parameterTypes == listOf(SONG_INFO_PTR) && it.returnType == "Ljava/lang/CharSequence;" }

    continuousClass.replaceStaticStub(
        name = "formatNativeWriters",
        parameters = listOf("Ljava/lang/Object;"),
        returnType = "Ljava/lang/CharSequence;",
        registers = 2,
        code = """
            check-cast p0, $SONG_INFO_PTR
            invoke-static {p0}, $writersFormatterRef
            move-result-object v0
            return-object v0
        """,
    )
}

private fun BytecodePatchContext.hookCrossfadeAutomations() {
    val fadeClass = mutableClassDefBy(AUDIO_FADE_CONTROL)
    val setAutomations = fadeClass.methods.single { method ->
        method.name == "setAutomations" &&
            method.returnType == "V" &&
            method.parameterTypes.count { it == PLAYER_MEDIA_ITEM } == 2 &&
            "F" in method.parameterTypes
    }
    var regOffset = 1 // p0 is `this`
    var secondTrackOffsetParam = -1
    var fadeOutParam = -1
    var fadeInParam = -1
    for (paramType in setAutomations.parameterTypes) {
        if (paramType == "F" && secondTrackOffsetParam == -1) {
            secondTrackOffsetParam = regOffset
        } else if (paramType == PLAYER_MEDIA_ITEM) {
            if (fadeOutParam == -1) fadeOutParam = regOffset else fadeInParam = regOffset
        }
        regOffset += if (paramType == "J" || paramType == "D") 2 else 1
    }
    check(secondTrackOffsetParam > 0 && fadeOutParam > 0 && fadeInParam > 0) {
        "Unexpected parameter layout in $AUDIO_FADE_CONTROL.setAutomations"
    }
    setAutomations.addInstructions(
        0,
        """
            move-object/from16 v0, p$fadeOutParam
            move-object/from16 v1, p$fadeInParam
            move/from16 v2, p$secondTrackOffsetParam
            invoke-static {v0, v1, v2}, $CONTINUOUS_LYRICS->onCrossfadePlanned(Ljava/lang/Object;Ljava/lang/Object;F)V
        """,
    )
}

private fun BytecodePatchContext.hookTimeProcessorClock() {
    val processorClass = mutableClassDefBy(TIME_PROCESSOR)
    val processEvents = processorClass.methods.single { method ->
        method.name == "processEvents" &&
            method.returnType == "J" &&
            method.parameterTypes.take(2) == listOf(SONG_INFO_PTR, "J")
    }
    var paramRegs = 1 // p0
    for (t in processEvents.parameterTypes) {
        paramRegs += if (t == "J" || t == "D") 2 else 1
    }
    val origName = processEvents.name
    val origAccess = processEvents.accessFlags
    val wrappedName = "voidhackOrigProcessEvents"
    val paramSig = processEvents.parameterTypes.joinToString("")
    processEvents.name = wrappedName
    processEvents.accessFlags = AccessFlags.PRIVATE.value or AccessFlags.FINAL.value

    val wrapper = ImmutableMethod(
        processorClass.type,
        origName,
        processEvents.parameters,
        "J",
        origAccess,
        null,
        null,
        MutableMethodImplementation(paramRegs + 4),
    ).toMutable()
    val lastParam = paramRegs - 1
    wrapper.addInstructions(
        0,
        """
            invoke-static/range {p1 .. p1}, $CONTINUOUS_LYRICS->getClockOffsetMs(Ljava/lang/Object;)J
            move-result-wide v0
            add-long p2, p2, v0
            invoke-direct/range {p0 .. p$lastParam}, $TIME_PROCESSOR->$wrappedName($paramSig)J
            move-result-wide v2
            invoke-static {v2, v3, v0, v1}, $CONTINUOUS_LYRICS->unshiftDeadlineMs(JJ)J
            move-result-wide v0
            return-wide v0
        """,
    )
    processorClass.methods.add(wrapper)
}

private fun BytecodePatchContext.hookFragmentTrackHandoff() {
    val fragment = mutableClassDefBy(LYRICS_FRAGMENT)
    val trackChanged = fragment.methods.single { method ->
        method.parameterTypes.size == 3 && method.returnType == "V" &&
            (method.implementation?.instructions ?: emptyList()).any { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.definingClass == LYRICS_VM && ref.name == "getCurrentLyricsAdamId"
            }
    }
    val insns = trackChanged.instructions.toList()
    val b2Idx = insns.indexOfFirst { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
        ref.definingClass == LYRICS_FRAGMENT &&
            ref.parameterTypes == listOf(SONG_INFO_PTR, "Z") &&
            ref.returnType == "V"
    }
    check(b2Idx > 0) { "Could not locate B2(SongInfoPtr, Z)V in $LYRICS_FRAGMENT.${trackChanged.name}" }

    val g1InvokeIdx = (b2Idx + 1 until insns.size).first { idx ->
        val ref = (insns[idx] as? ReferenceInstruction)?.reference as? MethodReference ?: return@first false
        ref.name == "invoke" && ref.parameterTypes.isEmpty()
    }
    val afterG1Idx = g1InvokeIdx + 1

    val b2Call = insns[b2Idx] as FiveRegisterInstruction
    val b2Ref = (insns[b2Idx] as ReferenceInstruction).reference as MethodReference
    val thisReg = b2Call.registerC
    val nullReg = b2Call.registerD
    val z3Reg = b2Call.registerE
    check(nullReg < 16 && nullReg != thisReg && nullReg != z3Reg) {
        "Unexpected B2 registers (this=v$thisReg, null=v$nullReg, z3=v$z3Reg) in $LYRICS_FRAGMENT.${trackChanged.name}"
    }

    // Replace B2(null, z3) in place so both z3=true and z3=false paths land on our hook.
    val skipTarget = trackChanged.getInstruction(afterG1Idx)
    trackChanged.replaceInstruction(
        b2Idx,
        "invoke-static/range {p0 .. p0}, $CONTINUOUS_LYRICS->onTrackChangedInFragment(Ljava/lang/Object;)Z",
    )
    trackChanged.addInstructionsWithLabels(
        b2Idx + 1,
        """
            move-result v$nullReg
            if-nez v$nullReg, :voidhack_skip_reset
            const/4 v$nullReg, 0x0
            invoke-virtual {v$thisReg, v$nullReg, v$z3Reg}, $b2Ref
        """,
        ExternalLabel("voidhack_skip_reset", skipTarget),
    )
}

private fun BytecodePatchContext.hookFragmentTimelineChanged() {
    val fragment = mutableClassDefBy(LYRICS_FRAGMENT)
    val superClass = classDefBy(checkNotNull(fragment.superclass))
    val superOneArgMethods = superClass.methods
        .filter { it.parameterTypes.size == 1 && it.returnType == "V" }
        .map { it.name to it.parameterTypes[0] }
        .toSet()

    val timelineMethod = fragment.methods.single { method ->
        method.parameterTypes.size == 1 &&
            method.returnType == "V" &&
            (method.name to method.parameterTypes[0]) in superOneArgMethods &&
            method.implementation?.instructions?.size == 1 &&
            method.implementation?.instructions?.first()?.opcode == Opcode.RETURN_VOID
    }
    timelineMethod.addInstruction(
        0,
        "invoke-static/range {p0 .. p1}, $CONTINUOUS_LYRICS->onTimelineChanged(Ljava/lang/Object;Ljava/lang/Object;)V",
    )
}

private fun BytecodePatchContext.hookFragmentPlaybackPosition() {
    val prefix = LYRICS_FRAGMENT.dropLast(1) + "$"
    var hookedSites = 0

    classDefForEach { clazz ->
        if (clazz.type != LYRICS_FRAGMENT && !clazz.type.startsWith(prefix)) return@classDefForEach
        val hasPlaybackPos = clazz.methods.any { m ->
            (m.implementation?.instructions ?: emptyList()).any { insn ->
                insn.opcode == Opcode.SGET_OBJECT &&
                    ((insn as ReferenceInstruction).reference as? FieldReference)?.name == "PLAYBACK_POSITION"
            }
        }
        if (!hasPlaybackPos) return@classDefForEach

        val mutable = mutableClassDefBy(clazz.type)
        for (method in mutable.methods) {
            val insns = method.instructions.toList()
            val sgetIndices = insns.indices.filter { idx ->
                insns[idx].opcode == Opcode.SGET_OBJECT &&
                    ((insns[idx] as ReferenceInstruction).reference as? FieldReference)?.name == "PLAYBACK_POSITION"
            }.reversed()

            for (sgetIdx in sgetIndices) {
                val valueOfIdx = (sgetIdx + 1 until minOf(sgetIdx + 10, insns.size)).firstOrNull { idx ->
                    val ref = (insns[idx] as? ReferenceInstruction)?.reference as? MethodReference
                    ref?.definingClass == "Ljava/lang/Long;" && ref.name == "valueOf" && ref.parameterTypes == listOf("J")
                } ?: continue

                val valueOfInsn = insns[valueOfIdx] as FiveRegisterInstruction
                val longLoReg = valueOfInsn.registerC
                val longHiReg = valueOfInsn.registerD

                val notifyCallIdx = (valueOfIdx + 1 until minOf(valueOfIdx + 16, insns.size)).firstOrNull { idx ->
                    val ref = (insns[idx] as? ReferenceInstruction)?.reference as? MethodReference
                    insns[idx].opcode == Opcode.INVOKE_VIRTUAL &&
                        ref?.parameterTypes?.size == 3 &&
                        (ref.parameterTypes[2] == "[Landroid/util/Pair;" || ref.parameterTypes[2] == "Landroid/util/Pair;")
                } ?: continue
                val adapterReg = (insns[notifyCallIdx] as FiveRegisterInstruction).registerC

                if (adapterReg < 16 && longLoReg < 16 && longHiReg < 16) {
                    method.addInstructions(
                        valueOfIdx,
                        """
                            invoke-static {v$adapterReg, v$longLoReg, v$longHiReg}, $CONTINUOUS_LYRICS->shiftPlaybackPosition(Ljava/lang/Object;J)J
                            move-result-wide v$longLoReg
                        """,
                    )
                    hookedSites++
                }
            }
        }
    }
    check(hookedSites >= 2) {
        "Expected at least 2 PLAYBACK_POSITION sites in $LYRICS_FRAGMENT, hooked $hookedSites"
    }
}

private fun BytecodePatchContext.hookTimedAdapters() {
    val holderType = lyricsViewHolderType()
    val karaoke = InlinePronunciation.classDef
    val timedBase = classDefBy(checkNotNull(karaoke.superclass))
    val lineIndexMethod = timedBase.methods.single {
        it.parameterTypes == listOf("I", "Z") && it.returnType == "I"
    }

    val timedAdapters = mutableListOf<String>()
    classDefForEach { clazz ->
        if (clazz.superclass == timedBase.type && clazz.methods.any { method ->
            method.parameterTypes == listOf("I") && method.returnType == "J" &&
                method.implementation?.instructions?.any {
                    val call = (it as? ReferenceInstruction)?.reference as? MethodReference
                    call?.definingClass == LYRICS_LINE_NATIVE && call.name == "getLineId"
                } == true
        }) {
            timedAdapters.add(clazz.type)
        }
    }
    check(timedAdapters.size == 2 && karaoke.type in timedAdapters) {
        "Expected both timed lyrics adapters, found $timedAdapters"
    }

    for (type in timedAdapters) {
        val adapter = mutableClassDefBy(type)
        val songPtrField = adapter.fields.single { it.type == SONG_INFO_PTR }
        val getItemId = adapter.methods.single { it.parameterTypes == listOf("I") && it.returnType == "J" }
        val viewTypeRef = getItemId.instructions
            .mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
            .distinct()
            .single { it.definingClass == type && it.parameterTypes == listOf("I") && it.returnType == "I" }
        val getViewType = adapter.methods.single {
            it.name == viewTypeRef.name && it.parameterTypes == listOf("I") && it.returnType == "I"
        }
        val bindMethod = adapter.methods.single {
            it.parameterTypes == listOf(holderType, "I") && it.returnType == "V"
        }
        val lyricRowType = if (type == karaoke.type) 3 else 0

        // 1. Rename-and-wrap f(I)I (getItemViewType) -> return 1 for inter-song footer lines.
        val origViewTypeName = getViewType.name
        val origViewTypeAccess = getViewType.accessFlags
        val wrappedViewTypeName = "voidhackOrigViewType"
        getViewType.name = wrappedViewTypeName
        getViewType.accessFlags = AccessFlags.PRIVATE.value or AccessFlags.FINAL.value
        val viewTypeWrapper = ImmutableMethod(
            adapter.type,
            origViewTypeName,
            getViewType.parameters,
            "I",
            origViewTypeAccess,
            null,
            null,
            MutableMethodImplementation(5),
        ).toMutable()
        viewTypeWrapper.addInstructions(
            0,
            """
                invoke-direct {p0, p1}, ${adapter.type}->$wrappedViewTypeName(I)I
                move-result v0
                const/4 v1, $lyricRowType
                if-ne v0, v1, :done
                const/4 v1, 0x1
                invoke-virtual {p0, p1, v1}, ${timedBase.type}->${lineIndexMethod.name}(IZ)I
                move-result v1
                iget-object v2, p0, $songPtrField
                invoke-static {v2, v1}, $CONTINUOUS_LYRICS->isInterSongFooter(Ljava/lang/Object;I)Z
                move-result v1
                if-eqz v1, :done
                const/4 v0, 0x1
                :done
                return v0
            """,
        )
        adapter.methods.add(viewTypeWrapper)

        // 2. Rename-and-wrap e(I)J (getItemId) -> stable IDs across merged songs & footers.
        val origItemIdName = getItemId.name
        val origItemIdAccess = getItemId.accessFlags
        val wrappedItemIdName = "voidhackOrigItemId"
        getItemId.name = wrappedItemIdName
        getItemId.accessFlags = AccessFlags.PRIVATE.value or AccessFlags.FINAL.value
        val itemIdWrapper = ImmutableMethod(
            adapter.type,
            origItemIdName,
            getItemId.parameters,
            "J",
            origItemIdAccess,
            null,
            null,
            MutableMethodImplementation(7),
        ).toMutable()
        itemIdWrapper.addInstructions(
            0,
            """
                iget-object v0, p0, $songPtrField
                if-eqz v0, :fallback
                invoke-virtual {p0, p1}, ${adapter.type}->$origViewTypeName(I)I
                move-result v1
                const/4 v2, 0x1
                if-eq v1, v2, :check_merged
                const/4 v2, $lyricRowType
                if-ne v1, v2, :fallback
                :check_merged
                const/4 v2, 0x1
                invoke-virtual {p0, p1, v2}, ${timedBase.type}->${lineIndexMethod.name}(IZ)I
                move-result v2
                invoke-static {v0, p1, v1, v2}, $CONTINUOUS_LYRICS->getStableItemId(Ljava/lang/Object;III)J
                move-result-wide v2
                const-wide/high16 v0, -0x8000000000000000L
                cmp-long v4, v2, v0
                if-eqz v4, :fallback
                return-wide v2
                :fallback
                invoke-direct {p0, p1}, ${adapter.type}->$wrappedItemIdName(I)J
                move-result-wide v0
                return-wide v0
            """,
        )
        adapter.methods.add(itemIdWrapper)

        // 3. Hook k(ViewHolder, I)V (onBindViewHolder) in the viewType == 1 writers branch.
        val helperBindFooter = ImmutableMethod(
            adapter.type,
            "voidhackBindWritersFooter",
            listOf(
                ImmutableMethodParameter("Ljava/lang/Object;", emptySet(), null),
                ImmutableMethodParameter("I", emptySet(), null),
            ),
            "Z",
            AccessFlags.PRIVATE.value or AccessFlags.FINAL.value,
            null,
            null,
            MutableMethodImplementation(6),
        ).toMutable()
        helperBindFooter.addInstructions(
            0,
            """
                const/4 v0, 0x1
                invoke-virtual {p0, p2, v0}, ${timedBase.type}->${lineIndexMethod.name}(IZ)I
                move-result v0
                iget-object v1, p0, $songPtrField
                invoke-static {v1, v0}, $CONTINUOUS_LYRICS->isInterSongFooter(Ljava/lang/Object;I)Z
                move-result v2
                invoke-static {v1, p1, v0, v2}, $CONTINUOUS_LYRICS->bindWritersFooter(Ljava/lang/Object;Ljava/lang/Object;IZ)Z
                move-result v0
                return v0
            """,
        )
        adapter.methods.add(helperBindFooter)

        val bindInsns = bindMethod.instructions.toList()
        val writersField = adapter.fields.single { it.type == "Ljava/lang/CharSequence;" }
        val writersReadIdx = bindInsns.indexOfFirst { insn ->
            insn.opcode == Opcode.IGET_OBJECT &&
                (insn as ReferenceInstruction).reference == writersField &&
                bindInsns.getOrNull(bindInsns.indexOf(insn) + 1)?.let { next ->
                    val ref = (next as? ReferenceInstruction)?.reference as? MethodReference
                    ref?.parameterTypes == listOf("Ljava/lang/CharSequence;") &&
                        ref.returnType == "V" &&
                        classDefByOrNull(ref.definingClass)?.superclass == VIEW_DATA_BINDING
                } == true
        }
        check(writersReadIdx >= 0) {
            "Could not locate writers binding in ${adapter.type}.${bindMethod.name}"
        }
        val writersRead = bindInsns[writersReadIdx] as TwoRegisterInstruction
        val writersCall = bindInsns[writersReadIdx + 1] as FiveRegisterInstruction
        val thisReg = writersRead.registerB
        val writersReg = writersRead.registerA
        val k7cReg = writersCall.registerC
        val returnVoidIdx = (writersReadIdx + 2 until bindInsns.size).first { idx ->
            bindInsns[idx].opcode == Opcode.RETURN_VOID
        }
        bindMethod.addInstructionsWithLabels(
            writersReadIdx,
            """
                move/from16 v$writersReg, p2
                invoke-direct {v$thisReg, v$k7cReg, v$writersReg}, ${adapter.type}->voidhackBindWritersFooter(Ljava/lang/Object;I)Z
                move-result v$writersReg
                if-nez v$writersReg, :voidhack_footer_done
            """,
            ExternalLabel("voidhack_footer_done", bindMethod.getInstruction(returnVoidIdx)),
        )

        // 4. Hook click listener (jka.onClick & gvf.onClick) -> guard hyf.G0 with ContinuousLyrics.onLineClicked.
        val clickListenerField = adapter.fields.single { field ->
            classDefByOrNull(field.type)?.interfaces?.contains("Landroid/view/View\$OnClickListener;") == true
        }
        val clickListenerClass = mutableClassDefBy(clickListenerField.type)
        val onClick = clickListenerClass.methods.single {
            it.name == "onClick" && it.parameterTypes == listOf("Landroid/view/View;") && it.returnType == "V"
        }
        val clickInsns = onClick.instructions.toList()
        val g0Idx = clickInsns.indexOfFirst { insn ->
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
            ref.parameterTypes == listOf("J", "Z") && ref.returnType == "V"
        }
        check(g0Idx > 1) {
            "Could not locate hyf.G0(JZ)V in ${clickListenerClass.type}.onClick"
        }
        val g0Call = clickInsns[g0Idx] as FiveRegisterInstruction
        val hyfReg = g0Call.registerC
        val beginLoReg = g0Call.registerD
        val beginHiReg = g0Call.registerE
        val trueReg = g0Call.registerF

        val adapterLoadIdx = clickInsns.subList(0, g0Idx).indexOfFirst { insn ->
            insn.opcode == Opcode.IGET_OBJECT &&
                ((insn as ReferenceInstruction).reference as? FieldReference)?.type == adapter.type
        }
        val adapterReg = (clickInsns[adapterLoadIdx] as TwoRegisterInstruction).registerA

        val lineIdxCallIdx = clickInsns.subList(0, g0Idx).indexOfFirst { insn ->
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
            ref?.name == lineIndexMethod.name && ref.parameterTypes == listOf("I", "Z") && ref.returnType == "I"
        }
        val lineIdxReg = (clickInsns[lineIdxCallIdx + 1] as OneRegisterInstruction).registerA

        // Insert right before `const/4 v$trueReg, 0x1` if present immediately before G0, so v$trueReg is dead!
        val insertIdx = if (clickInsns[g0Idx - 1].opcode == Opcode.CONST_4 &&
            (clickInsns[g0Idx - 1] as OneRegisterInstruction).registerA == trueReg
        ) {
            g0Idx - 1
        } else {
            g0Idx
        }
        val endReturnIdx = clickInsns.indexOfLast { it.opcode == Opcode.RETURN_VOID }
        val restoreTrue = if (insertIdx == g0Idx) "const/4 v$trueReg, 0x1" else ""
        onClick.addInstructionsWithLabels(
            insertIdx,
            """
                invoke-static {}, $CONTINUOUS_LYRICS->consumeClickedLineIndex()I
                move-result v$trueReg
                invoke-static {v$adapterReg, v$hyfReg, v$trueReg, v$beginLoReg, v$beginHiReg}, $CONTINUOUS_LYRICS->onLineClicked(Ljava/lang/Object;Ljava/lang/Object;IJ)Z
                move-result v$trueReg
                if-nez v$trueReg, :voidhack_click_handled
                $restoreTrue
            """,
            ExternalLabel("voidhack_click_handled", onClick.getInstruction(endReturnIdx)),
        )
        onClick.addInstruction(
            lineIdxCallIdx + 2,
            "invoke-static {v$lineIdxReg}, $CONTINUOUS_LYRICS->rememberClickedLineIndex(I)V",
        )
    }
}

private fun BytecodePatchContext.skipSyntheticWordHighlights() {
    val method = mutableClassDefBy(LYRICS_VM).methods.single {
        it.name == "notifyWordHighlight" && it.parameterTypes == listOf("I", "I", "I", "Z") && it.returnType == "V"
    }
    check(checkNotNull(method.implementation).registerCount > 5)
    method.addInstructions(0, """
        invoke-static/range {p0 .. p1}, $CONTINUOUS_LYRICS->isSyntheticWordHighlight(Ljava/lang/Object;I)Z
        move-result v0
        if-eqz v0, :voidhack_native_word
        return-void
        :voidhack_native_word
        nop
    """)
}

private fun BytecodePatchContext.guardQueuedLineUpdates() {
    val callbackType = "Lcom/apple/android/music/player/fragment/j;"
    val runnableType = "Lcom/apple/android/music/player/fragment/j\$a;"
    val lineListenerType = LYRICS_FRAGMENT.removeSuffix(";") + "\$f;"
    val callback = mutableClassDefBy(callbackType)
    val ctor = callback.methods.single {
        it.name == "<init>" && it.parameterTypes ==
            listOf(lineListenerType, "Ljava/util/ArrayList;", "Ljava/lang/Long;", "Ljava/lang/Long;")
    }
    val exit = ctor.instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
    check(exit > 0) { "Missing lyric line dispatcher constructor exit" }
    ctor.addInstruction(exit,
        "invoke-static/range {p0 .. p1}, $CONTINUOUS_LYRICS->rememberLineDispatch(Ljava/lang/Object;Ljava/lang/Object;)V")

    val runnable = mutableClassDefBy(runnableType)
    val owner = runnable.fields.single { it.type == callbackType }
    val method = runnable.methods.single { it.name == "run" && it.parameterTypes.isEmpty() }
    check(method.instructions.any { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
        ref?.parameterTypes == listOf("Ljava/util/List;", "I", "[Landroid/util/Pair;")
    }) { "Missing lyric line dispatch in $runnableType" }
    method.addInstructions(0, """
        iget-object v0, p0, $owner
        invoke-static {v0}, $CONTINUOUS_LYRICS->isCurrentLineDispatch(Ljava/lang/Object;)Z
        move-result v0
        if-nez v0, :voidhack_current_dispatch
        return-void
        :voidhack_current_dispatch
        nop
    """)
}
private fun BytecodePatchContext.hookSongLocalAlignment() {
    val karaoke = mutableClassDefBy(InlinePronunciation.classDef.type)
    val rows = karaoke.fields.single { it.name == "d0" && it.type == "Landroid/util/SparseArray;" }
    val persons = karaoke.fields.single { it.name == "e0" && it.type == "I" }
    val holder = lyricsViewHolderType()
    val flex = "Lcom/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout;"
    val wordVector = "Lcom/apple/android/music/ttml/javanative/model/LyricsWordVector;"
    val bindings = listOf(
        Triple(listOf(holder, "I"), 2, true),
        Triple(listOf(holder, "I", "Ljava/util/List;"), 2, true),
        Triple(listOf("I", flex), 1, false),
        Triple(listOf("I", "Le7c;"), 1, false),
        Triple(listOf("Landroid/content/res/Resources;", "I"), 2, false),
        Triple(listOf(wordVector, "Landroid/util/ArrayMap;", flex, "I", "I", "Z", "Z"), 5, false),
    )
    val bound = bindings.map { (params, lineParam, position) ->
        val method = karaoke.methods.single {
            it.parameterTypes == params
        }
        Triple(method, lineParam, position)
    } + Triple(karaoke.methods.single { it.name == "h0" && it.parameterTypes == listOf("I") }, 1, true)

    val hasDuet = karaoke.methods.single {
        it.parameterTypes.isEmpty() && it.returnType == "Z" &&
            it.instructions.any { insn -> (insn as? ReferenceInstruction)?.reference == rows }
    }
    for (method in bound.map { it.first } + hasDuet) {
        method.instructions.withIndex().filter { (_, insn) ->
            insn.opcode in setOf(Opcode.IGET_OBJECT, Opcode.IGET) &&
                (insn as? ReferenceInstruction)?.reference in setOf(rows, persons)
        }.asReversed().forEach { (index, insn) ->
            val reg = (insn as TwoRegisterInstruction).registerA
            val read = if ((insn as ReferenceInstruction).reference == rows) {
                "scopedDuetRows(Landroid/util/SparseArray;)Landroid/util/SparseArray;" to "move-result-object"
            } else {
                "scopedPersonCount(I)I" to "move-result"
            }
            method.addInstructions(index + 1, """
                invoke-static {v$reg}, $CONTINUOUS_LYRICS->${read.first}
                ${read.second} v$reg
            """)
        }
    }

    for ((method, line, position) in bound) {
        val name = method.name
        val orig = "voidhackAlignment_$name"
        val flags = method.accessFlags
        method.name = orig
        method.accessFlags = AccessFlags.PRIVATE.value or AccessFlags.FINAL.value
        val result = method.returnType
        val parameterCount = method.parameterTypes.size
        val impl = MutableMethodImplementation(parameterCount + 5)
        val wrapper = ImmutableMethod(
            karaoke.type, name, method.parameters, result, flags, null, null, impl,
        ).toMutable()
        val moveResult = when {
            result == "V" -> ""
            result.startsWith("L") -> "move-result-object v1"
            else -> "move-result v1"
        }
        val returnResult = when {
            result == "V" -> "return-void"
            result.startsWith("L") -> "return-object v1"
            else -> "return v1"
        }
        wrapper.addInstructions(0, """
            move-object/from16 v0, p0
            move/from16 v1, p$line
            const/4 v2, ${if (position) 1 else 0}
            invoke-static {v0, v1, v2}, $CONTINUOUS_LYRICS->enterAlignment(Ljava/lang/Object;IZ)Ljava/lang/Object;
            move-result-object v0
            invoke-direct/range {p0 .. p$parameterCount}, ${karaoke.type}->$orig(${method.parameterTypes.joinToString("")})$result
            $moveResult
            invoke-static {v0}, $CONTINUOUS_LYRICS->leaveAlignment(Ljava/lang/Object;)V
            $returnResult
            move-exception v2
            invoke-static {v0}, $CONTINUOUS_LYRICS->leaveAlignment(Ljava/lang/Object;)V
            throw v2
        """)
        val code = checkNotNull(wrapper.implementation)
        val cleanup = code.instructions.size - 3
        code.addCatch(code.newLabelForIndex(5), code.newLabelForIndex(cleanup - 2), code.newLabelForIndex(cleanup))
        karaoke.methods.add(wrapper)
    }
}

private fun MutableClass.replaceStaticStub(
    name: String,
    parameters: List<String>,
    returnType: String,
    registers: Int,
    code: String,
) {
    val existing = methods.single {
        it.name == name && it.parameterTypes == parameters && it.returnType == returnType
    }
    methods.remove(existing)
    val replacement = ImmutableMethod(
        type,
        name,
        parameters.map { ImmutableMethodParameter(it, emptySet(), null) },
        returnType,
        existing.accessFlags,
        null,
        null,
        MutableMethodImplementation(registers),
    ).toMutable()
    replacement.addInstructions(0, code)
    methods.add(replacement)
}