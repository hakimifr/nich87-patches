package app.voidhack.extension.applemusic.playback;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AtmosGaplessPolicyTest {
    private static boolean allow(
            String mime, int channels, int rate, int pcm,
            String nextMime, int nextChannels, int nextRate, int nextPcm,
            boolean sameCsd) {
        return AtmosGaplessPolicy.canKeepAtmosCodec(
                mime, channels, rate, pcm,
                nextMime, nextChannels, nextRate, nextPcm,
                sameCsd);
    }

    @Test
    public void matchingAtmosAndDolbyFormatsCanKeepCodecWithoutFlush() {
        assertTrue(allow(
                "audio/eac3-joc", 6, 48000, -1,
                "audio/eac3-joc", 6, 48000, -1,
                true));
        assertTrue(allow(
                "audio/eac3", 6, 48000, -1,
                "audio/eac3", 6, 48000, -1,
                true));
    }

    @Test
    public void nonAtmosOrMismatchedFormatsFallBackToNormalHandling() {
        assertFalse(allow(
                "audio/mp4a-latm", 2, 48000, 2,
                "audio/mp4a-latm", 2, 48000, 2,
                true));
        assertFalse(allow(
                "audio/eac3-joc", 6, 48000, 2,
                "audio/eac3", 6, 48000, 2,
                true));
        assertFalse(allow(
                "audio/eac3-joc", 6, 48000, 2,
                "audio/eac3-joc", 2, 48000, 2,
                true));
        assertFalse(allow(
                "audio/eac3-joc", 6, 48000, 2,
                "audio/eac3-joc", 6, 44100, 2,
                true));
        assertFalse(allow(
                "audio/eac3-joc", 6, 48000, 2,
                "audio/eac3-joc", 6, 48000, 4,
                true));
        assertFalse(allow(
                "audio/eac3-joc", 6, 48000, 2,
                "audio/eac3-joc", 6, 48000, 2,
                false));
    }

    @Test
    public void propagatesEditListsForStereoAndDolbyAudioTracksOnly() {
        assertTrue(AtmosGaplessPolicy.isEditListAudioMime("audio/eac3-joc"));
        assertTrue(AtmosGaplessPolicy.isEditListAudioMime("audio/eac3"));
        assertTrue(AtmosGaplessPolicy.isEditListAudioMime("audio/mp4a-latm"));
        assertTrue(AtmosGaplessPolicy.isEditListAudioMime("audio/alac"));
        assertFalse(AtmosGaplessPolicy.isEditListAudioMime("audio/ac3"));
        assertFalse(AtmosGaplessPolicy.isEditListAudioMime(null));
    }

    @Test
    public void extractsEditListPrimingAndPlayableFrames() {
        AtmosGaplessPolicy.EditListGapless single = AtmosGaplessPolicy.extractEditListGapless(
                new long[]{11_112_000L}, new long[]{256L}, 48_000L, 48_000L, 48_000);
        assertEquals(256, single.startTrimFrames);
        assertEquals(11_112_000L, single.playableFrames);

        AtmosGaplessPolicy.EditListGapless openEnded = AtmosGaplessPolicy.extractEditListGapless(
                new long[]{0L}, new long[]{1792L}, 48_000L, 48_000L, 48_000);
        assertEquals(1792, openEnded.startTrimFrames);
        assertEquals(-1L, openEnded.playableFrames);

        AtmosGaplessPolicy.EditListGapless offsetEdit = AtmosGaplessPolicy.extractEditListGapless(
                new long[]{100L, 10_000L}, new long[]{-1L, 512L}, 48_000L, 1_000L, 48_000);
        assertEquals(512, offsetEdit.startTrimFrames);
        assertEquals(480_000L, offsetEdit.playableFrames);

        AtmosGaplessPolicy.EditListGapless missing = AtmosGaplessPolicy.extractEditListGapless(
                null, null, 48_000L, 48_000L, 48_000);
        assertEquals(0, missing.startTrimFrames);
        assertEquals(-1L, missing.playableFrames);
    }

    @Test
    public void detectsTrackBoundaryOutputBufferAcrossAllObservedTransitions() {
        // Baptized In Fear -> Open Hearts (delta = +1350 us)
        assertFalse(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                232_119_980L, 232_151_980L, 232_224_000L, 232_225_350L, 32_000L, 0L));
        assertTrue(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                232_151_980L, 232_153_330L, 232_224_000L, 232_225_350L, 32_000L, 0L));

        // 12.32s unseeked transition (delta = +8060 us)
        assertFalse(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                12_215_980L, 12_247_980L, 12_320_000L, 12_328_060L, 32_000L, 0L));
        assertTrue(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                12_247_980L, 12_256_040L, 12_320_000L, 12_328_060L, 32_000L, 0L));

        // Negative delta (-11230 us, lastInputPtsUs > streamOffsetUs)
        assertFalse(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                224_087_980L, 224_119_980L, 224_192_000L, 224_180_770L, 32_000L, 0L));
        assertTrue(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                224_119_980L, 224_108_750L, 224_192_000L, 224_180_770L, 32_000L, 0L));

        // Delta = +31210 us (790 us below 32000 us)
        assertFalse(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                301_527_980L, 301_559_980L, 301_632_000L, 301_663_210L, 32_000L, 0L));
        assertTrue(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                301_559_980L, 301_591_190L, 301_632_000L, 301_663_210L, 32_000L, 0L));

        // Exact 32000 us multiple fallback using calibrated lag.
        assertFalse(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                99_895_980L, 99_927_980L, 100_000_000L, 100_032_000L, 32_000L, 72_020L));
        assertTrue(AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                99_927_980L, 99_959_980L, 100_000_000L, 100_032_000L, 32_000L, 72_020L));
    }

    @Test
    public void computesExactBoundarySpliceAtTrackStartAcrossAllObservedTransitions() {
        // 1471 + 1601 = 3072
        AtmosGaplessPolicy.BoundarySplice a = AtmosGaplessPolicy.computeBoundarySpliceAtTrackStart(
                232_224_000L, 232_225_350L, 1536, 48_000, 1601, 72_020L);
        assertEquals(1471, a.endTrimFrames);
        assertEquals(1601, a.startTrimFrames);
        assertEquals(3072, a.totalTrimFrames);
        assertEquals(1536, a.skipBeforeCutFrames);

        // 1149 + 1923 = 3072
        AtmosGaplessPolicy.BoundarySplice b = AtmosGaplessPolicy.computeBoundarySpliceAtTrackStart(
                12_320_000L, 12_328_060L, 1536, 48_000, 1923, 72_020L);
        assertEquals(1149, b.endTrimFrames);
        assertEquals(1923, b.startTrimFrames);
        assertEquals(3072, b.totalTrimFrames);
        assertEquals(1536, b.skipBeforeCutFrames);

        // Overshoot > 1 frame, continuous 2-frame overlap -> 1159 + 1913 = 3072
        AtmosGaplessPolicy.BoundarySplice c = AtmosGaplessPolicy.computeBoundarySpliceAtTrackStart(
                224_192_000L, 224_180_770L, 1536, 48_000, 1913, 72_020L);
        assertEquals(1159, c.endTrimFrames);
        assertEquals(1913, c.startTrimFrames);
        assertEquals(3072, c.totalTrimFrames);
        assertEquals(1536, c.skipBeforeCutFrames);

        // 38 + 3034 = 3072
        AtmosGaplessPolicy.BoundarySplice d = AtmosGaplessPolicy.computeBoundarySpliceAtTrackStart(
                301_632_000L, 301_663_210L, 1536, 48_000, 3034, 72_020L);
        assertEquals(38, d.endTrimFrames);
        assertEquals(3034, d.startTrimFrames);
        assertEquals(3072, d.totalTrimFrames);
        assertEquals(1536, d.skipBeforeCutFrames);

        // Low-lag decoder (< 40 ms): starts cutting immediately at T2_buf0.
        AtmosGaplessPolicy.BoundarySplice lowLag = AtmosGaplessPolicy.computeBoundarySpliceAtTrackStart(
                100_000_000L, 100_032_000L, 1536, 48_000, 1601, 8_020L);
        assertEquals(0, lowLag.endTrimFrames);
        assertEquals(1601, lowLag.totalTrimFrames);
        assertEquals(0, lowLag.skipBeforeCutFrames);
    }
}
