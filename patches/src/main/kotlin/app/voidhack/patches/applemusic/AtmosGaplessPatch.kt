package app.voidhack.patches.applemusic

import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val ATMOS_GAPLESS = "Lapp/voidhack/extension/applemusic/playback/AtmosGapless;"
private const val MEDIA_CODEC_AUDIO_RENDERER = "Lcom/google/android/exoplayer2/audio/MediaCodecAudioRenderer;"
private const val MEDIA_CODEC_INFO = "Lcom/google/android/exoplayer2/mediacodec/MediaCodecInfo;"
private const val FORMAT = "Lcom/google/android/exoplayer2/Format;"

@Suppress("unused")
val atmosGaplessPatch = bytecodePatch(
    name = "Atmos gapless keep codec",
    description = "Keeps the Dolby Atmos (E-AC-3 JOC) decoder and AudioTrack continuous across matching consecutive tracks instead of draining, flushing, or recreating the codec.",
    default = false,
) {
    compatibleWith(appleMusicCompatibility)
    extendWith("extensions/extension.mpe")

    execute {
        val renderer = mutableClassDefBy(MEDIA_CODEC_AUDIO_RENDERER)
        val canKeepCodec = renderer.methods.single { method ->
            method.name == "canKeepCodec" &&
                method.parameterTypes == listOf(
                    "Landroid/media/MediaCodec;",
                    MEDIA_CODEC_INFO,
                    FORMAT,
                    FORMAT,
                ) &&
                method.returnType == "I"
        }
        val insns = canKeepCodec.instructions.toList()
        val callIndex = insns.indexOfFirst { insn ->
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ?: return@indexOfFirst false
            (insn.opcode == Opcode.INVOKE_VIRTUAL || insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                ref.definingClass == MEDIA_CODEC_INFO &&
                ref.name == "isSeamlessAdaptationSupported" &&
                ref.parameterTypes == listOf(FORMAT, FORMAT, "Z") &&
                ref.returnType == "Z"
        }
        check(callIndex >= 0) {
            "Could not locate MediaCodecInfo.isSeamlessAdaptationSupported(Format, Format, boolean) " +
                "in $MEDIA_CODEC_AUDIO_RENDERER.canKeepCodec"
        }
        val call = insns[callIndex] as? FiveRegisterInstruction
        checkNotNull(call) {
            "Unexpected isSeamlessAdaptationSupported instruction in $MEDIA_CODEC_AUDIO_RENDERER.canKeepCodec"
        }
        check(call.opcode == Opcode.INVOKE_VIRTUAL && call.registerCount == 4) {
            "Unexpected isSeamlessAdaptationSupported register form in " +
                "$MEDIA_CODEC_AUDIO_RENDERER.canKeepCodec: ${call.opcode} / ${call.registerCount}"
        }
        canKeepCodec.replaceInstruction(
            callIndex,
            "invoke-static {v${call.registerC}, v${call.registerD}, v${call.registerE}, v${call.registerF}}, " +
                "$ATMOS_GAPLESS->isSeamlessAdaptationSupported(" +
                "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Z)Z",
        )
    }
}
