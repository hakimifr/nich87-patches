package app.voidhack.extension.applemusic.playback;

import org.junit.Test;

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
    public void matchingAtmosFormatsCanKeepCodecWithoutFlush() {
        assertTrue(allow(
                "audio/eac3-joc", 6, 48000, 2,
                "audio/eac3-joc", 6, 48000, 2,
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
}
