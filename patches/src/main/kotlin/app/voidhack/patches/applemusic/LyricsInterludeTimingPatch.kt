package app.voidhack.patches.applemusic

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val TIMING_HOOK = "Lapp/voidhack/extension/applemusic/lyrics/LyricsInterludeTiming;"
private const val TIME_PROCESSOR = "Lcom/apple/android/music/ttml/SongInfoTimeProcessor;"
private const val HANDLER = "Landroid/os/Handler;"
private const val RUNNABLE = "Ljava/lang/Runnable;"

@Suppress("unused")
val lyricsInterludeTimingPatch = bytecodePatch(
    name = "Fix early interlude line cutoff",
    description = "Waits for the preceding lyric line to finish before showing interlude dots instead of cutting it off early with the reading-lead offset.",
    default = false,
) {
    compatibleWith(appleMusicCompatibility)
    extendWith("extensions/extension.mpe")

    execute {
        val fragment = mutableClassDefBy(LYRICS_FRAGMENT)

        // 1. Discover the lyrics controller field (S0 / f6c) and its SongInfoTimeProcessor getter (a()).
        var controllerField: FieldReference? = null
        var getProcessorMethod: MethodReference? = null
        var getSuggestedOffsetMethod: MethodReference? = null
        for (method in fragment.methods) {
            val insns = method.implementation?.instructions?.toList() ?: continue
            val idx = insns.indexOfFirst { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.name == "suggestLineOffset" && ref.parameterTypes == listOf("I") && ref.returnType == "V"
            }
            if (idx < 0) continue
            val prevCall = insns.take(idx).asReversed().firstNotNullOf { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.takeIf { it.parameterTypes.isEmpty() && it.returnType == TIME_PROCESSOR }
            }
            val field = insns.take(idx).asReversed().firstNotNullOf { insn ->
                if (insn.opcode != Opcode.IGET_OBJECT) return@firstNotNullOf null
                val f = (insn as ReferenceInstruction).reference as FieldReference
                f.takeIf { it.definingClass == LYRICS_FRAGMENT && it.type == prevCall.definingClass }
            }
            controllerField = field
            getProcessorMethod = prevCall
            break
        }
        val ctrlField = checkNotNull(controllerField) { "Could not locate SongInfoTimeProcessor controller field in $LYRICS_FRAGMENT" }
        val getProc = checkNotNull(getProcessorMethod) { "Could not locate SongInfoTimeProcessor getter on ${ctrlField.type}" }

        // Find getSuggestedLineOffset()I on SongInfoTimeProcessor / its native superclass.
        val procClass = classDefBy(TIME_PROCESSOR)
        val procSuper = classDefBy(checkNotNull(procClass.superclass))
        getSuggestedOffsetMethod = (procClass.methods + procSuper.methods).single {
            it.name == "getSuggestedLineOffset" && it.parameterTypes.isEmpty() && it.returnType == "I"
        }

        // 2. Discover the line-event AnimatorFinishedListener (com.apple.android.music.player.fragment.j).
        var listenerType: String? = null
        classDefForEach { clazz ->
            if (listenerType != null) return@classDefForEach
            if (!clazz.type.startsWith("Lcom/apple/android/music/player/fragment/")) return@classDefForEach
            val fields = clazz.instanceFields.toList()
            if (fields.size != 4) return@classDefForEach
            if (fields.count { it.type == "Ljava/lang/Long;" } != 2) return@classDefForEach
            if (fields.none { it.type == "Ljava/util/ArrayList;" }) return@classDefForEach
            val callbackField = fields.singleOrNull { it.type.startsWith(LYRICS_FRAGMENT.dropLast(1) + "$") }
                ?: return@classDefForEach
            val hasPost = clazz.methods.any { method ->
                method.parameterTypes.isEmpty() && method.returnType == "V" &&
                    method.implementation?.instructions?.any { insn ->
                        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                        ref?.definingClass == HANDLER && ref.name == "post" && ref.parameterTypes == listOf(RUNNABLE)
                    } == true
            }
            if (hasPost && classDefBy(callbackField.type).instanceFields.any { it.type == LYRICS_FRAGMENT }) {
                listenerType = clazz.type
            }
        }
        val jClass = mutableClassDefBy(checkNotNull(listenerType) {
            "Could not locate lyrics line-event listener (fragment.j)"
        })
        val linesField = jClass.instanceFields.single { it.type == "Ljava/util/ArrayList;" }
        val callbackField = jClass.instanceFields.single { it.type.startsWith(LYRICS_FRAGMENT.dropLast(1) + "$") }
        val callbackFragField = classDefBy(callbackField.type).instanceFields.single { it.type == LYRICS_FRAGMENT }

        // 3. Replace Handler.post(Runnable) in j.a() with our helper that delays empty-line interlude events.
        jClass.addQualityHelperMethod(
            "voidhackPostLineUpdate",
            listOf(HANDLER, RUNNABLE),
            "V",
            8,
            AccessFlags.PRIVATE.value,
            """
                iget-object v0, p0, $callbackField
                iget-object v0, v0, $callbackFragField
                move-object v1, p1
                move-object v2, p2
                iget-object v3, p0, $linesField
                invoke-virtual {v3}, Ljava/util/ArrayList;->isEmpty()Z
                move-result v3
                const/4 v4, 0
                iget-object v5, v0, $ctrlField
                if-eqz v5, :post
                invoke-virtual {v5}, $getProc
                move-result-object v5
                if-eqz v5, :post
                invoke-virtual {v5}, $getSuggestedOffsetMethod
                move-result v4
                :post
                invoke-static/range {v0 .. v4}, $TIMING_HOOK->postLineUpdate(Ljava/lang/Object;${HANDLER}${RUNNABLE}ZI)V
                return-void
            """,
        )

        val onFinished = jClass.methods.single { method ->
            method.parameterTypes.isEmpty() && method.returnType == "V" &&
                method.implementation?.instructions?.any { insn ->
                    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                    ref?.definingClass == HANDLER && ref.name == "post" && ref.parameterTypes == listOf(RUNNABLE)
                } == true
        }
        val postIdx = onFinished.instructions.indexOfFirst { insn ->
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
            ref?.definingClass == HANDLER && ref.name == "post" && ref.parameterTypes == listOf(RUNNABLE)
        }
        check(postIdx >= 0) { "Missing Handler.post(Runnable) in ${jClass.type}.${onFinished.name}" }
        val postCall = onFinished.instructions[postIdx] as FiveRegisterInstruction
        onFinished.replaceInstruction(
            postIdx,
            "invoke-direct {p0, v${postCall.registerC}, v${postCall.registerD}}, ${jClass.type}->voidhackPostLineUpdate(${HANDLER}${RUNNABLE})V",
        )

        // 4. Cancel any pending delayed interlude transition on pause or view teardown.
        for (name in listOf("onPause", "onDestroyView")) {
            fragment.methods.single { it.name == name && it.parameterTypes.isEmpty() }
                .addInstruction(0, "invoke-static/range {p0 .. p0}, $TIMING_HOOK->cancelPending(Ljava/lang/Object;)V")
        }
    }
}
