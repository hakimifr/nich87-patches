package app.voidhack.patches.applemusic

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions

import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val ATMOS_GAPLESS = "Lapp/voidhack/extension/applemusic/playback/AtmosGapless;"
private const val MEDIA_CODEC_AUDIO_RENDERER = "Lcom/google/android/exoplayer2/audio/MediaCodecAudioRenderer;"
private const val MEDIA_CODEC_INFO = "Lcom/google/android/exoplayer2/mediacodec/MediaCodecInfo;"
private const val AUDIO_SINK = "Lcom/google/android/exoplayer2/audio/AudioSink;"
private const val FORMAT = "Lcom/google/android/exoplayer2/Format;"
private const val FRAGMENTED_MP4_EXTRACTOR =
    "Lcom/google/android/exoplayer2/extractor/mp4/FragmentedMp4Extractor;"
private const val MP4_TRACK = "Lcom/google/android/exoplayer2/extractor/mp4/Track;"

@Suppress("unused")
val atmosGaplessPatch = bytecodePatch(
    name = "Atmos gapless keep codec",
    description = "Keeps the Dolby Atmos (E-AC-3 JOC) decoder and AudioTrack continuous across matching consecutive tracks, and propagates MP4 edit-list priming/padding for Atmos, AAC and ALAC.",
    default = false,
) {
    compatibleWith(appleMusicCompatibility)
    extendWith("extensions/extension.mpe")

    execute {
        hookFragmentedMp4EditLists()
        hookCanKeepCodec()
        hookOutputFormatChanged()
        hookStreamBoundaryTrimming()
    }
}

private fun BytecodePatchContext.hookFragmentedMp4EditLists() {
    val extractor = mutableClassDefBy(FRAGMENTED_MP4_EXTRACTOR)
    val modifyTrack = extractor.methods.single { method ->
        method.name == "modifyTrack" &&
            method.parameterTypes == listOf(MP4_TRACK) &&
            method.returnType == MP4_TRACK
    }
    modifyTrack.addInstructions(
        0,
        """
            invoke-static {p1}, $ATMOS_GAPLESS->modifyFragmentedTrack(Ljava/lang/Object;)Ljava/lang/Object;
            move-result-object p1
            check-cast p1, $MP4_TRACK
        """,
    )
}

private fun BytecodePatchContext.hookCanKeepCodec() {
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
    // Insert right after the `if-gt v3, v0, :return_0` maxInputSize guard, before the four
    // `encoderDelay == 0` / `encoderPadding == 0` checks, so Atmos tracks with elst priming
    // still keep the codec alive (result 3).
    val maxInputGuardIdx = insns.indexOfFirst { it.opcode == Opcode.IF_GT }
    check(maxInputGuardIdx >= 0) {
        "Could not locate maxInputSize IF_GT guard in $MEDIA_CODEC_AUDIO_RENDERER.canKeepCodec"
    }
    val insertIdx = maxInputGuardIdx + 1
    val impl = checkNotNull(canKeepCodec.implementation)
    val oldFormatReg = impl.registerCount - 2 // p3
    val newFormatReg = impl.registerCount - 1 // p4
    // Scratch register v3 (= p1, MediaCodec) is dead at insertIdx (overwritten by iget encoderDelay).
    val scratchReg = impl.registerCount - 4
    check(oldFormatReg < 16 && newFormatReg < 16 && scratchReg < 16) {
        "Unexpected register layout in $MEDIA_CODEC_AUDIO_RENDERER.canKeepCodec (count=${impl.registerCount})"
    }
    canKeepCodec.addInstructionsWithLabels(
        insertIdx,
        """
            invoke-static {v$oldFormatReg, v$newFormatReg}, $ATMOS_GAPLESS->canKeepAtmosCodec(Ljava/lang/Object;Ljava/lang/Object;)Z
            move-result v$scratchReg
            if-eqz v$scratchReg, :stock_encoder_checks
            const/4 v$scratchReg, 0x3
            return v$scratchReg
        """,
        ExternalLabel("stock_encoder_checks", canKeepCodec.getInstruction(insertIdx)),
    )
}

private fun BytecodePatchContext.hookOutputFormatChanged() {
    val renderer = mutableClassDefBy(MEDIA_CODEC_AUDIO_RENDERER)
    val onOutputFormatChanged = renderer.methods.single { method ->
        method.name == "onOutputFormatChanged" &&
            method.parameterTypes == listOf("Landroid/media/MediaCodec;", "Landroid/media/MediaFormat;") &&
            method.returnType == "V"
    }
    val insns = onOutputFormatChanged.instructions.toList()
    val configureIdx = insns.indexOfFirst { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
            ?: return@indexOfFirst false
        ref.definingClass == AUDIO_SINK && ref.name == "configure" && ref.parameterTypes.size == 7
    }
    check(configureIdx >= 0) {
        "Could not locate AudioSink.configure in $MEDIA_CODEC_AUDIO_RENDERER.onOutputFormatChanged"
    }
    val configureCall = insns[configureIdx] as? RegisterRangeInstruction
    checkNotNull(configureCall) {
        "Expected invoke-interface/range for AudioSink.configure in $MEDIA_CODEC_AUDIO_RENDERER.onOutputFormatChanged"
    }
    // invoke-interface/range {v1..v8}: v1=audioSink, v2=pcmEncoding, v3=channelCount,
    // v4=sampleRate, v5=0, v6=channelMap, v7=encoderDelay, v8=encoderPadding.
    val base = configureCall.startRegister
    val pcmReg = base + 1
    val chReg = base + 2
    val rateReg = base + 3
    val delayReg = base + 6
    val paddingReg = base + 7
    val thisReg = checkNotNull(onOutputFormatChanged.implementation).registerCount - 3
    // Discover the register holding this.inputFormat loaded right before AudioSink.configure.
    val inputFormatGet = insns.subList(0, configureIdx).last { insn ->
        insn.opcode == Opcode.IGET_OBJECT &&
            ((insn as ReferenceInstruction).reference as? com.android.tools.smali.dexlib2.iface.reference.FieldReference)
                ?.name == "inputFormat"
    } as com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
    val inputFmtReg = inputFormatGet.registerA
    check(thisReg < 16 && pcmReg < 16 && chReg < 16 && rateReg < 16 && inputFmtReg < 16) {
        "Unexpected high registers in $MEDIA_CODEC_AUDIO_RENDERER.onOutputFormatChanged"
    }
    onOutputFormatChanged.addInstructionsWithLabels(
        configureIdx,
        """
            invoke-static {v$thisReg, v$pcmReg, v$chReg, v$rateReg, v$inputFmtReg}, $ATMOS_GAPLESS->onOutputFormatChanged(Ljava/lang/Object;IIILjava/lang/Object;)Z
            move-result v0
            if-eqz v0, :use_stock_trim
            const/4 v$delayReg, 0x0
            const/4 v$paddingReg, 0x0
        """,
        ExternalLabel("use_stock_trim", onOutputFormatChanged.getInstruction(configureIdx)),
    )
}

private fun BytecodePatchContext.hookStreamBoundaryTrimming() {
    val renderer = mutableClassDefBy(MEDIA_CODEC_AUDIO_RENDERER)

    // 1. Track stream boundaries in onStreamChanged(Format[], long).
    val onStreamChanged = renderer.methods.single { method ->
        method.name == "onStreamChanged" &&
            method.parameterTypes == listOf("[$FORMAT", "J") &&
            method.returnType == "V"
    }
    onStreamChanged.addInstruction(
        0,
        "invoke-static/range {p0 .. p3}, $ATMOS_GAPLESS->onStreamChanged(Ljava/lang/Object;[Ljava/lang/Object;J)V",
    )

    // 2. Clear per-renderer state on seeks and teardown.
    val onPositionReset = renderer.methods.single { method ->
        method.name == "onPositionReset" &&
            method.parameterTypes == listOf("J", "Z") &&
            method.returnType == "V"
    }
    onPositionReset.addInstruction(
        0,
        "invoke-static/range {p0 .. p0}, $ATMOS_GAPLESS->onPositionReset(Ljava/lang/Object;)V",
    )
    val onDisabled = renderer.methods.single { method ->
        method.name == "onDisabled" &&
            method.parameterTypes.isEmpty() &&
            method.returnType == "V"
    }
    onDisabled.addInstruction(
        0,
        "invoke-static/range {p0 .. p0}, $ATMOS_GAPLESS->onDisabled(Ljava/lang/Object;)V",
    )

    // 3. Trim decoded PCM right before audioSink.handleBuffer(ByteBuffer, long) in processOutputBuffer.
    val processOutputBuffer = renderer.methods.single { method ->
        method.name == "processOutputBuffer" &&
            method.parameterTypes == listOf(
                "J", "J", "Landroid/media/MediaCodec;", "Ljava/nio/ByteBuffer;",
                "I", "I", "J", "Z", "Z", FORMAT,
            ) &&
            method.returnType == "Z"
    }
    val insns = processOutputBuffer.instructions.toList()
    val handleBufferIdx = insns.indexOfFirst { insn ->
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
            ?: return@indexOfFirst false
        ref.definingClass == AUDIO_SINK && ref.name == "handleBuffer"
    }
    check(handleBufferIdx >= 1) {
        "Could not locate AudioSink.handleBuffer in $MEDIA_CODEC_AUDIO_RENDERER.processOutputBuffer"
    }
    // Insert at handleBufferIdx (AFTER `iget-object v1, v0, audioSink`, which is the branch
    // target of `if-eqz isDecodeOnly`), using dead register v4 so v1 (audioSink) stays intact.
    check(insns[handleBufferIdx - 1].opcode == Opcode.IGET_OBJECT) {
        "Expected IGET_OBJECT audioSink right before handleBuffer in processOutputBuffer"
    }
    // Locate `releaseOutputBuffer` right after `handleBuffer` so fully-trimmed buffers skip handleBuffer cleanly.
    val releaseIdx = (handleBufferIdx + 1 until insns.size).first { idx ->
        val ref = (insns[idx] as? ReferenceInstruction)?.reference as? MethodReference
            ?: return@first false
        ref.definingClass == "Landroid/media/MediaCodec;" && ref.name == "releaseOutputBuffer"
    }
    // Parameters in processOutputBuffer (registers=14, ins=14):
    // v0=this, v1=audioSink, v4=unused high half of elapsedRealtimeUs, v5=mediaCodec,
    // v6=byteBuffer, v7=outputIndex, v9..v10=ptsUs, v12=isLast, v13=outputFormat.
    val impl = checkNotNull(processOutputBuffer.implementation)
    check(impl.registerCount == 14) {
        "Unexpected registerCount=${impl.registerCount} in $MEDIA_CODEC_AUDIO_RENDERER.processOutputBuffer"
    }
    processOutputBuffer.addInstructionsWithLabels(
        handleBufferIdx,
        """
            invoke-static {v0, v12, v13}, $ATMOS_GAPLESS->prepareOutputBuffer(Ljava/lang/Object;ZLjava/lang/Object;)V
            invoke-static {v0, v6, v7, v9, v10}, $ATMOS_GAPLESS->trimOutputBuffer(Ljava/lang/Object;Ljava/nio/ByteBuffer;IJ)Z
            move-result v4
            if-nez v4, :release_trimmed
        """,
        ExternalLabel("release_trimmed", processOutputBuffer.getInstruction(releaseIdx)),
    )
}
