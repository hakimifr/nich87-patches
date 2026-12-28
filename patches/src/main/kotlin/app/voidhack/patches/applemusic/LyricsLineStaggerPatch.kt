package app.voidhack.patches.applemusic

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val STAGGER_HOOK = "Lapp/voidhack/extension/applemusic/lyrics/LyricsLineStagger;"
private const val RECYCLER_VIEW = "Landroidx/recyclerview/widget/RecyclerView;"
private const val VIEW = "Landroid/view/View;"
private const val VIEW_PROP_ANIMATOR = "Landroid/view/ViewPropertyAnimator;"

@Suppress("unused")
val lyricsLineStaggerPatch = bytecodePatch(
    name = "Staggered lyrics animation",
    description = "Makes synced lyrics lines cascade into place with a stronger stagger and subtle bounce. Can be turned off in Lyrics settings.",
    default = false,
) {
    compatibleWith(appleMusicCompatibility)
    dependsOn(lyricsSettingsPatch)

    execute {
        enableLyricsFeature("lineStagger")

        val holderType = lyricsViewHolderType()
        val fragment = mutableClassDefBy(LYRICS_FRAGMENT)

        // 1. Discover the lyrics ItemAnimator subclass (PlayerLyricsViewFragment$y) and its base (ty9).
        val setItemAnimatorCall = fragment.methods.firstNotNullOf { method ->
            val insns = method.implementation?.instructions?.toList() ?: return@firstNotNullOf null
            val idx = insns.indexOfFirst { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.definingClass == RECYCLER_VIEW && ref.name == "setItemAnimator"
            }
            if (idx < 0) null else insns to idx
        }
        val (createInsns, setAnimatorIdx) = setItemAnimatorCall
        val itemAnimatorField = createInsns.take(setAnimatorIdx).asReversed()
            .filter { it.opcode == Opcode.IGET_OBJECT }
            .map { (it as ReferenceInstruction).reference as FieldReference }
            .first { it.definingClass == LYRICS_FRAGMENT }
        val animatorSubClass = classDefBy(itemAnimatorField.type)
        val animatorBaseType = checkNotNull(animatorSubClass.superclass) {
            "Missing superclass on lyrics ItemAnimator ${animatorSubClass.type}"
        }
        val animatorBaseClass = classDefBy(animatorBaseType)
        val anchorField = animatorBaseClass.instanceFields.single { it.type == "I" }

        // 2. Discover the move runner (ty9$a) and its move-listener (wy9) from setStartDelay + setDuration + new-instance.
        var moveRunnerType: String? = null
        var holderPosMethod: MethodReference? = null
        var moveListenerType: String? = null
        classDefForEach { clazz ->
            if (moveRunnerType != null) return@classDefForEach
            if (!clazz.interfaces.contains("Ljava/lang/Runnable;")) return@classDefForEach
            if (clazz.instanceFields.none { it.type == animatorBaseType }) return@classDefForEach
            val run = clazz.methods.singleOrNull { it.name == "run" && it.parameterTypes.isEmpty() && it.returnType == "V" }
                ?: return@classDefForEach
            val insns = run.implementation?.instructions?.toList() ?: return@classDefForEach
            val hasStartDelay = insns.any { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.definingClass == VIEW_PROP_ANIMATOR && ref.name == "setStartDelay" && ref.parameterTypes == listOf("J")
            }
            if (!hasStartDelay) return@classDefForEach

            moveRunnerType = clazz.type
            holderPosMethod = insns.mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
                .first { it.definingClass == holderType && it.parameterTypes.isEmpty() && it.returnType == "I" }
            val setListenerIdx = insns.indexOfFirst { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref?.definingClass == VIEW_PROP_ANIMATOR && ref.name == "setListener"
            }
            check(setListenerIdx > 0) { "Missing ViewPropertyAnimator.setListener in ${clazz.type}.run" }
            moveListenerType = insns.take(setListenerIdx).asReversed()
                .first { it.opcode == Opcode.NEW_INSTANCE }
                .let { ((it as ReferenceInstruction).reference as TypeReference).type }
        }
        val listenerType = checkNotNull(moveListenerType) {
            "Could not locate lyrics move animation listener for $animatorBaseType"
        }
        val posMethod = checkNotNull(holderPosMethod) {
            "Could not locate ViewHolder adapter position method in $moveRunnerType"
        }

        // 3. Resolve fields on the move listener (wy9) and hook right before its constructor returns.
        val listenerClass = mutableClassDefBy(listenerType)
        val viewField = listenerClass.instanceFields.single { it.type == VIEW }
        val animatorField = listenerClass.instanceFields.single { it.type == VIEW_PROP_ANIMATOR }
        val holderField = listenerClass.instanceFields.single { it.type == holderType }
        val ownerField = listenerClass.instanceFields.single { it.type == animatorBaseType }

        val onCancel = listenerClass.methods.single {
            it.name == "onAnimationCancel" && it.parameterTypes == listOf("Landroid/animation/Animator;")
        }
        val cancelInsns = onCancel.instructions.toList()
        val setTransYIdx = cancelInsns.indexOfFirst { insn ->
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
            ref?.definingClass == VIEW && ref.name == "setTranslationY"
        }
        check(setTransYIdx > 0) { "Missing setTranslationY in $listenerType.onAnimationCancel" }
        val deltaYField = cancelInsns.take(setTransYIdx).asReversed()
            .filter { it.opcode == Opcode.IGET }
            .map { (it as ReferenceInstruction).reference as FieldReference }
            .first { it.definingClass == listenerType && it.type == "I" }

        listenerClass.addQualityHelperMethod(
            "voidhackApplyStagger",
            emptyList(),
            "V",
            6,
            AccessFlags.PRIVATE.value,
            """
                iget-object v0, p0, $viewField
                iget-object v1, p0, $animatorField
                iget-object v2, p0, $holderField
                invoke-virtual {v2}, $posMethod
                move-result v2
                iget-object v3, p0, $ownerField
                iget v3, v3, $anchorField
                iget v4, p0, $deltaYField
                invoke-static/range {v0 .. v4}, $STAGGER_HOOK->applyMove(${VIEW}${VIEW_PROP_ANIMATOR}III)V
                return-void
            """,
        )

        val ctor = listenerClass.methods.single { it.name == "<init>" }
        val returnIdx = ctor.instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
        check(returnIdx > 0) { "Missing return-void in $listenerType.<init>" }
        ctor.addInstruction(
            returnIdx,
            "invoke-direct/range {p0 .. p0}, $listenerType->voidhackApplyStagger()V",
        )
    }
}
