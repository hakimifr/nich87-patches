package app.voidhack.extension.applemusic.quality;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SoundCheckTargetPolicyTest {
    private static final String AAC = "audio/mp4a-latm";
    private static final String BINAURAL = "audio-stereo-256-binaural";

    @Test
    public void raisesBinauralAacToTheSelectedTargetAndClampsAtMaxBoost() {
        assertEquals(1.2589f, gain(true, AAC, "mp4a.40.2", BINAURAL, Float.NaN, -16f), 0.001f);
        assertEquals(1.5849f, gain(true, AAC, "mp4a.40.2", BINAURAL, -18f, -14f), 0.001f);
        assertEquals(1.0f, gain(true, AAC, "mp4a.40.2", BINAURAL, -18f, -18f), 0.001f);
        assertEquals(SoundCheckTargetPolicy.MAX_GAIN,
                gain(true, AAC, "mp4a.40.2", BINAURAL, -24f, -10f), 0.0001f);
        assertEquals(0.630957f,
                gain(true, AAC, "mp4a.40.2", BINAURAL, -12f, -16f), 0.001f);
    }

    @Test
    public void appliesTargetToStereoAacAndAlacWhileLeavingDolbyUntouched() {
        assertEquals(1.2589f, gain(true, AAC, "mp4a.40.2", "audio-stereo-256", -18f, -16f), 0.001f);
        assertEquals(1.2589f, gain(true, "audio/alac", "alac", "audio-alac-stereo", -18f, -16f), 0.001f);
        assertEquals(1.0f, gain(false, AAC, "mp4a.40.2", BINAURAL, -18f, -16f), 0.0f);
        assertEquals(1.0f, gain(true, AAC, "mp4a.40.2", "audio-stereo-256", Float.NaN, -16f), 0.0f);
        assertEquals(1.0f, gain(true, "audio/eac3-joc", "ec+3", "audio-atmos-ec3", -18f, -16f), 0.0f);
        assertEquals(1.0f, gain(true, "audio/eac3", "ec-3", BINAURAL, -18f, -16f), 0.0f);
        assertTrue(SoundCheckTargetPolicy.isDolbyMime("audio/eac3-joc", "ec+3"));
        assertFalse(SoundCheckTargetPolicy.isDolbyMime(AAC, "mp4a.40.2"));
    }

    @Test
    public void scales16BitPcmInPlaceWithoutMovingBufferBounds() {
        ByteBuffer buffer = ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putShort((short) 1000).putShort((short) -1000)
                .putShort((short) 32767).putShort((short) -32768);
        buffer.position(0).limit(8);
        assertTrue(SoundCheckTargetPolicy.scalePcm(buffer, AudioQualityModels.ENCODING_PCM_16BIT, 1.2f));
        assertEquals(0, buffer.position());
        assertEquals(8, buffer.limit());
        ByteBuffer view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(1200, view.getShort(0));
        assertEquals(-1200, view.getShort(2));
        assertEquals(32767, view.getShort(4));
        assertEquals(-32768, view.getShort(6));
    }

    @Test
    public void scales24BitAndFloatPcmWithClippingAndPaddedBuffers() {
        ByteBuffer pcm24 = ByteBuffer.allocateDirect(12).order(ByteOrder.LITTLE_ENDIAN);
        put24(pcm24, 100000);
        put24(pcm24, -100000);
        put24(pcm24, 5000000);
        put24(pcm24, -5000000);
        pcm24.position(0).limit(12);
        assertTrue(SoundCheckTargetPolicy.scalePcm(pcm24, AudioQualityModels.ENCODING_PCM_24BIT_PACKED, 2.0f));
        ByteBuffer view24 = pcm24.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(200000, get24(view24, 0));
        assertEquals(-200000, get24(view24, 3));
        assertEquals(8388607, get24(view24, 6));
        assertEquals(-8388608, get24(view24, 9));

        ByteBuffer floatPcm = ByteBuffer.allocateDirect(12).order(ByteOrder.LITTLE_ENDIAN);
        floatPcm.putFloat(0.25f).putFloat(-0.75f).putFloat(0.9f);
        floatPcm.position(0).limit(12);
        assertTrue(SoundCheckTargetPolicy.scalePcm(floatPcm, AudioQualityModels.ENCODING_PCM_FLOAT, 2.0f));
        ByteBuffer viewFloat = floatPcm.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0.5f, viewFloat.getFloat(0), 0.0001f);
        assertEquals(-1.0f, viewFloat.getFloat(4), 0.0001f);
        assertEquals(1.0f, viewFloat.getFloat(8), 0.0001f);
    }

    @Test
    public void skipsUnityGainAndUnsupportedEncoding() {
        ByteBuffer buffer = ByteBuffer.allocateDirect(4).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putShort((short) 1234).putShort((short) 0);
        buffer.position(0).limit(4);
        assertFalse(SoundCheckTargetPolicy.scalePcm(buffer, AudioQualityModels.ENCODING_PCM_16BIT, 1.0f));
        assertFalse(SoundCheckTargetPolicy.scalePcm(buffer, AudioQualityModels.ENCODING_PCM_8BIT, 2.0f));
        assertEquals(1234, buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).getShort(0));
    }

    private static float gain(boolean enabled, String mime, String codecs, String group, float loudness, float target) {
        return SoundCheckTargetPolicy.gain(enabled, mime, codecs, group, loudness, target);
    }

    private static void put24(ByteBuffer buffer, int value) {
        buffer.put((byte) (value & 0xFF));
        buffer.put((byte) ((value >>> 8) & 0xFF));
        buffer.put((byte) ((value >>> 16) & 0xFF));
    }

    private static int get24(ByteBuffer buffer, int offset) {
        return (buffer.get(offset) & 0xFF)
                | ((buffer.get(offset + 1) & 0xFF) << 8)
                | (buffer.get(offset + 2) << 16);
    }
}
