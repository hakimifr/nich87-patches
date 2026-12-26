package app.voidhack.extension.applemusic.lyrics;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class LyricsKaraokeEffectsPolicyTest {
    @Test
    public void featherBoldZeroDisablesEffectAndHigherValuesIncreaseOffsetAndAlpha() {
        assertEquals(0.0f, LyricsKaraokeEffectsPolicy.featherBoldOffsetDp(0), 1e-6f);
        assertEquals(0, LyricsKaraokeEffectsPolicy.featherBoldAlpha(0));

        float midDx = LyricsKaraokeEffectsPolicy.featherBoldOffsetDp(55);
        float maxDx = LyricsKaraokeEffectsPolicy.featherBoldOffsetDp(100);
        int midAlpha = LyricsKaraokeEffectsPolicy.featherBoldAlpha(55);
        int maxAlpha = LyricsKaraokeEffectsPolicy.featherBoldAlpha(100);

        assertTrue(midDx > 0.3f && midDx < maxDx);
        assertTrue(midAlpha > 100 && midAlpha < maxAlpha && maxAlpha <= 255);
    }

    @Test
    public void glowBoostsAlphaAndClampsRadiusToHwuiLimit() {
        assertEquals(128, LyricsKaraokeEffectsPolicy.glowAlpha(128, 100));
        assertEquals(230, LyricsKaraokeEffectsPolicy.glowAlpha(128, 180));
        assertEquals(255, LyricsKaraokeEffectsPolicy.glowAlpha(128, 250));
        assertEquals(0, LyricsKaraokeEffectsPolicy.glowAlpha(0, 250));

        float stockRadius = LyricsKaraokeEffectsPolicy.glowRadiusPx(12.0f, 100);
        float boostedRadius = LyricsKaraokeEffectsPolicy.glowRadiusPx(12.0f, 180);
        float clampedRadius = LyricsKaraokeEffectsPolicy.glowRadiusPx(30.0f, 250);
        assertEquals(12.0f, stockRadius, 1e-4f);
        assertEquals(12.0f, boostedRadius, 1e-4f);
        assertEquals(25.0f, clampedRadius, 1e-4f);
    }

    @Test
    public void featherWidthScalesAndClampsCleanly() {
        assertEquals(20.0f, LyricsKaraokeEffectsPolicy.scaledFeatherWidthPx(80.0f, 10), 1e-4f);
        assertEquals(80.0f, LyricsKaraokeEffectsPolicy.scaledFeatherWidthPx(80.0f, 100), 1e-4f);
        assertEquals(240.0f, LyricsKaraokeEffectsPolicy.scaledFeatherWidthPx(80.0f, 400), 1e-4f);
    }

    @Test
    public void longWordLiftScalesNegativeTranslationProportionally() {
        assertEquals(-6.0f, LyricsKaraokeEffectsPolicy.scaledLiftPx(-6.0f, 100), 1e-4f);
        assertEquals(-10.8f, LyricsKaraokeEffectsPolicy.scaledLiftPx(-6.0f, 180), 1e-4f);
        assertEquals(-18.0f, LyricsKaraokeEffectsPolicy.scaledLiftPx(-6.0f, 300), 1e-4f);
    }

    @Test
    public void backgroundLitColorBoostsAlphaPreservingRgbAndCap() {
        assertEquals(0x78ffffff, LyricsKaraokeEffectsPolicy.lightenedBgLitColor(0x59ffffff));
        assertEquals(0x78123456, LyricsKaraokeEffectsPolicy.lightenedBgLitColor(0x59123456));
        assertEquals(0x00ffffff, LyricsKaraokeEffectsPolicy.lightenedBgLitColor(0x00ffffff));
        assertEquals(0xB0ffffff, LyricsKaraokeEffectsPolicy.lightenedBgLitColor(0xA0ffffff));
        assertEquals(0xD0ffffff, LyricsKaraokeEffectsPolicy.lightenedBgLitColor(0xD0ffffff));
    }
}
