package app.voidhack.extension.applemusic.lyrics;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.StringReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import app.voidhack.extension.applemusic.lyrics.ContinuousLyricsPolicy.MergedLyrics;
import app.voidhack.extension.applemusic.lyrics.ContinuousLyricsPolicy.SegmentRole;
import app.voidhack.extension.applemusic.lyrics.ContinuousLyricsPolicy.TrackSegmentInput;
import app.voidhack.extension.applemusic.lyrics.ContinuousLyricsPolicy.TrackSegmentSpan;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ContinuousLyricsPolicyTest {
    private static final String TTML_NS = "http://www.w3.org/ns/ttml";
    private static final String APPLE_NS = "http://music.apple.com/lyric-ttml-internal";
    private static final String TTM_NS = "http://www.w3.org/ns/ttml#metadata";

    @Test
    public void parsesAndFormatsTimestampsAcrossAllFormats() {
        assertEquals(0L, ContinuousLyricsPolicy.parseTimestampMs("0"));
        assertEquals(45_000L, ContinuousLyricsPolicy.parseTimestampMs("45"));
        assertEquals(45_100L, ContinuousLyricsPolicy.parseTimestampMs("45.1"));
        assertEquals(45_120L, ContinuousLyricsPolicy.parseTimestampMs("45.12"));
        assertEquals(45_123L, ContinuousLyricsPolicy.parseTimestampMs("45.123"));
        assertEquals(123_450L, ContinuousLyricsPolicy.parseTimestampMs("123.45s"));
        assertEquals(12_345L, ContinuousLyricsPolicy.parseTimestampMs("12345ms"));
        assertEquals(123_456L, ContinuousLyricsPolicy.parseTimestampMs("02:03.456"));
        assertEquals(3_723_456L, ContinuousLyricsPolicy.parseTimestampMs("1:02:03.456"));
        assertEquals(-1L, ContinuousLyricsPolicy.parseTimestampMs(null));
        assertEquals(-1L, ContinuousLyricsPolicy.parseTimestampMs(""));
        assertEquals(-1L, ContinuousLyricsPolicy.parseTimestampMs("-1.000"));
        assertEquals(-1L, ContinuousLyricsPolicy.parseTimestampMs("1:2:3:4"));
        assertEquals(-1L, ContinuousLyricsPolicy.parseTimestampMs("not-a-time"));

        assertEquals("00:00.000", ContinuousLyricsPolicy.formatTimestampMs(-50L));
        assertEquals("00:45.123", ContinuousLyricsPolicy.formatTimestampMs(45_123L));
        assertEquals("02:03.456", ContinuousLyricsPolicy.formatTimestampMs(123_456L));
        assertEquals("1:02:03.456", ContinuousLyricsPolicy.formatTimestampMs(3_723_456L));
    }

    @Test
    public void mergesTwoTracksWithGaplessAndCrossfadeOverlap() throws Exception {
        String songA = lineTtml("en", "Alice, Bob",
                "<div begin=\"00:01.000\" end=\"00:10.000\">"
                        + "<p begin=\"00:01.000\" end=\"00:04.000\" itunes:key=\"L1\" ttm:agent=\"v1\">Song A line 1</p>"
                        + "<p begin=\"00:06.000\" end=\"00:10.000\" itunes:key=\"L2\" ttm:agent=\"v1\">Song A line 2</p>"
                        + "</div>");
        String songB = lineTtml("en", "Charlie",
                "<div begin=\"00:01.000\" end=\"00:08.000\">"
                        + "<p begin=\"00:01.000\" end=\"00:04.000\" itunes:key=\"L1\" ttm:agent=\"v1\">Song B line 1</p>"
                        + "<p begin=\"00:04.500\" end=\"00:08.000\" itunes:key=\"L2\" ttm:agent=\"v1\">Song B line 2</p>"
                        + "</div>");

        TrackSegmentInput cur = new TrackSegmentInput(101L, 1L, 0, 10_000L, songA, null, SegmentRole.CURRENT);
        TrackSegmentInput next = new TrackSegmentInput(102L, 2L, 1, 8_000L, songB, null, SegmentRole.NEXT);

        // Gapless merge: Song B starts at 10_000ms.
        long gaplessOffset = ContinuousLyricsPolicy.computeNextTrackStartOffsetMs(0L, 10_000L, 0L);
        assertEquals(10_000L, gaplessOffset);
        MergedLyrics gapless = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(cur, next), 0L, gaplessOffset);
        assertNotNull(gapless);
        assertFalse(gapless.wordTiming);
        assertEquals(5, gapless.totalLineCount); // 2 + 1 footer + 2
        assertEquals("Written by: Charlie", gapless.bottomWritersText);

        TrackSegmentSpan spanA = gapless.findSegmentByRole(SegmentRole.CURRENT);
        TrackSegmentSpan spanB = gapless.findSegmentByRole(SegmentRole.NEXT);
        assertNotNull(spanA);
        assertNotNull(spanB);
        assertEquals(0L, spanA.startOffsetMs);
        assertEquals(0, spanA.firstLineIndex);
        assertEquals(1, spanA.lastLineIndex);
        assertEquals(2, spanA.footerLineIndex);
        assertEquals("Written by: Alice, Bob", spanA.writersText);

        assertEquals(10_000L, spanB.startOffsetMs);
        assertEquals(3, spanB.firstLineIndex);
        assertEquals(4, spanB.lastLineIndex);
        assertEquals(-1, spanB.footerLineIndex);
        assertEquals("Written by: Charlie", spanB.writersText);

        Document gaplessDoc = parse(gapless.ttml);
        NodeList gaplessPs = gaplessDoc.getElementsByTagNameNS(TTML_NS, "p");
        assertEquals(5, gaplessPs.getLength());
        assertEquals("00:11.000", ((Element) gaplessPs.item(3)).getAttribute("begin"));
        // Footer is anchored at the segment's last lyric begin (6_000ms), never a far-future sentinel.
        assertEquals("00:06.000", ((Element) gaplessPs.item(2)).getAttribute("begin"));
        assertEquals("vh_footer_0", ((Element) gaplessPs.item(2)).getAttributeNS(APPLE_NS, "key"));
        // Stock bottom footer songwriters come from the last segment (Song B).
        assertEquals("Charlie", ContinuousLyricsPolicy.extractWritersList(gaplessDoc));

        // 5s crossfade overlap: Song B starts at 5_000ms while Song A's tail runs 6_000..10_000ms!
        long crossfadeOffset = ContinuousLyricsPolicy.computeNextTrackStartOffsetMs(0L, 10_000L, 5_000L);
        assertEquals(5_000L, crossfadeOffset);
        MergedLyrics crossfade = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(cur, next), 0L, crossfadeOffset);
        assertNotNull(crossfade);
        assertEquals(5_000L, crossfade.findSegmentByRole(SegmentRole.NEXT).startOffsetMs);

        Document cfDoc = parse(crossfade.ttml);
        NodeList cfPs = cfDoc.getElementsByTagNameNS(TTML_NS, "p");
        Element songATail = (Element) cfPs.item(1);
        Element songBHead = (Element) cfPs.item(3);
        long tailEnd = ContinuousLyricsPolicy.parseTimestampMs(songATail.getAttribute("end"));
        long headBegin = ContinuousLyricsPolicy.parseTimestampMs(songBHead.getAttribute("begin"));
        assertEquals(10_000L, tailEnd);
        assertEquals(6_000L, headBegin);
        assertTrue("Song B head should overlap Song A tail", headBegin < tailEnd);
    }

    @Test
    public void zeroDurationFallsBackToParagraphEndInsteadOfOverlapping() throws Exception {
        String songA = lineTtml("en", "A",
                "<div><p begin=\"00:01.000\" end=\"00:04.000\" itunes:key=\"L1\">A1</p>"
                        + "<p begin=\"00:06.000\" end=\"00:10.000\" itunes:key=\"L2\">A2</p></div>");
        String songB = lineTtml("en", "B",
                "<div><p begin=\"00:01.000\" end=\"00:03.000\" itunes:key=\"L1\">B1</p></div>");
        TrackSegmentInput cur = new TrackSegmentInput(1L, 1L, 0, 0L, songA, null, SegmentRole.CURRENT);
        TrackSegmentInput next = new TrackSegmentInput(2L, 2L, 1, 0L, songB, null, SegmentRole.NEXT);

        long offset = ContinuousLyricsPolicy.computeNextTrackStartOffsetMs(0L, cur.durationMs, 0L);
        assertEquals(0L, offset);
        MergedLyrics merged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(cur, next), 0L, offset);
        assertNotNull(merged);
        assertEquals(10_000L, merged.findSegmentByRole(SegmentRole.NEXT).startOffsetMs);
    }

    @Test
    public void mergesThreeTracksAndCapRollingWindowEnforcesBounds() throws Exception {
        String prevTtml = lineTtml("en", "Prev Writer",
                "<div><p begin=\"00:01.000\" end=\"00:05.000\" itunes:key=\"L1\">Prev 1</p></div>");
        String curTtml = lineTtml("en", "Cur Writer",
                "<div><p begin=\"00:02.000\" end=\"00:06.000\" itunes:key=\"L1\">Cur 1</p>"
                        + "<p begin=\"00:07.000\" end=\"00:10.000\" itunes:key=\"L2\">Cur 2</p></div>");
        String nextTtml = lineTtml("en", "Next Writer",
                "<div><p begin=\"00:01.500\" end=\"00:04.500\" itunes:key=\"L1\">Next 1</p></div>");

        TrackSegmentInput prev = new TrackSegmentInput(10L, 1L, 0, 20_000L, prevTtml, null, SegmentRole.PREV);
        TrackSegmentInput cur = new TrackSegmentInput(20L, 2L, 1, 30_000L, curTtml, null, SegmentRole.CURRENT);
        TrackSegmentInput next = new TrackSegmentInput(30L, 3L, 2, 25_000L, nextTtml, null, SegmentRole.NEXT);

        List<TrackSegmentInput> window = ContinuousLyricsPolicy.capRollingWindow(prev, cur, next);
        assertEquals(3, window.size());
        assertEquals(SegmentRole.PREV, window.get(0).role);
        assertEquals(SegmentRole.CURRENT, window.get(1).role);
        assertEquals(SegmentRole.NEXT, window.get(2).role);

        // Neighbor with adamId <= 0 or empty TTML is dropped.
        TrackSegmentInput invalidPrev = new TrackSegmentInput(0L, 1L, 0, 20_000L, prevTtml, null, SegmentRole.PREV);
        TrackSegmentInput emptyNext = new TrackSegmentInput(30L, 3L, 2, 25_000L, "   ", null, SegmentRole.NEXT);
        List<TrackSegmentInput> capped = ContinuousLyricsPolicy.capRollingWindow(invalidPrev, cur, emptyNext);
        assertEquals(1, capped.size());
        assertEquals(SegmentRole.CURRENT, capped.get(0).role);

        MergedLyrics merged = ContinuousLyricsPolicy.mergeTracks(window, 18_000L, 28_000L);
        assertNotNull(merged);
        // 1 (prev) + 1 (footer0) + 2 (cur) + 1 (footer1) + 1 (next) = 6
        assertEquals(6, merged.totalLineCount);

        TrackSegmentSpan pSpan = merged.findSegmentByRole(SegmentRole.PREV);
        TrackSegmentSpan cSpan = merged.findSegmentByRole(SegmentRole.CURRENT);
        TrackSegmentSpan nSpan = merged.findSegmentByRole(SegmentRole.NEXT);
        assertEquals(0L, pSpan.startOffsetMs);
        assertEquals(18_000L, cSpan.startOffsetMs);
        assertEquals(46_000L, nSpan.startOffsetMs);

        assertEquals(0, pSpan.firstLineIndex);
        assertEquals(0, pSpan.lastLineIndex);
        assertEquals(1, pSpan.footerLineIndex);

        assertEquals(2, cSpan.firstLineIndex);
        assertEquals(3, cSpan.lastLineIndex);
        assertEquals(4, cSpan.footerLineIndex);

        assertEquals(5, nSpan.firstLineIndex);
        assertEquals(5, nSpan.lastLineIndex);
        assertEquals(-1, nSpan.footerLineIndex);

        Document doc = parse(merged.ttml);
        NodeList ps = doc.getElementsByTagNameNS(TTML_NS, "p");
        assertEquals("00:01.000", ((Element) ps.item(0)).getAttribute("begin"));
        assertEquals("00:20.000", ((Element) ps.item(2)).getAttribute("begin"));
        assertEquals("00:47.500", ((Element) ps.item(5)).getAttribute("begin"));
    }

    @Test
    public void normalizesSoloPlusSoloWithoutFalseDuetAndPreservesDuetAndOtherAgents() throws Exception {
        String soloA = "<tt xmlns=\"" + TTML_NS + "\" xmlns:ttm=\"" + TTM_NS + "\" xmlns:itunes=\"" + APPLE_NS
                + "\" itunes:timing=\"Line\">"
                + "<head><metadata><ttm:agent type=\"person\" xml:id=\"singerA\"/></metadata></head>"
                + "<body><div><p begin=\"1.0\" end=\"3.0\" itunes:key=\"L1\" ttm:agent=\"singerA\">Solo A</p></div></body></tt>";
        String soloB = "<tt xmlns=\"" + TTML_NS + "\" xmlns:ttm=\"" + TTM_NS + "\" xmlns:itunes=\"" + APPLE_NS
                + "\" itunes:timing=\"Line\">"
                + "<head><metadata><ttm:agent type=\"person\" xml:id=\"singerB\"/></metadata></head>"
                + "<body><div><p begin=\"1.0\" end=\"3.0\" itunes:key=\"L1\" ttm:agent=\"singerB\">Solo B</p></div></body></tt>";

        MergedLyrics soloMerged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(
                new TrackSegmentInput(1L, 1L, 0, 5_000L, soloA, null, SegmentRole.CURRENT),
                new TrackSegmentInput(2L, 2L, 1, 5_000L, soloB, null, SegmentRole.NEXT)), 0L, 5_000L);
        assertNotNull(soloMerged);
        Document soloDoc = parse(soloMerged.ttml);
        NodeList soloAgents = soloDoc.getElementsByTagNameNS(TTM_NS, "agent");
        assertEquals("Two solo songs should share v1 only", 1, soloAgents.getLength());
        assertEquals("v1", ((Element) soloAgents.item(0)).getAttributeNS(XMLConstants.XML_NS_URI, "id"));
        assertEquals("person", ((Element) soloAgents.item(0)).getAttribute("type"));

        String duetB = "<tt xmlns=\"" + TTML_NS + "\" xmlns:ttm=\"" + TTM_NS + "\" xmlns:itunes=\"" + APPLE_NS
                + "\" itunes:timing=\"Line\">"
                + "<head><metadata>"
                + "<ttm:agent type=\"person\" xml:id=\"lead\"/>"
                + "<ttm:agent type=\"person\" xml:id=\"guest\"/>"
                + "<ttm:agent type=\"other\" xml:id=\"choir\"/>"
                + "</metadata></head>"
                + "<body><div>"
                + "<p begin=\"1.0\" end=\"2.0\" itunes:key=\"L1\" ttm:agent=\"lead\">Lead</p>"
                + "<p begin=\"2.0\" end=\"3.0\" itunes:key=\"L2\" ttm:agent=\"guest\">Guest</p>"
                + "<p begin=\"3.0\" end=\"4.0\" itunes:key=\"L3\" ttm:agent=\"choir\">All</p>"
                + "</div></body></tt>";

        MergedLyrics duetMerged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(
                new TrackSegmentInput(1L, 1L, 0, 5_000L, soloA, null, SegmentRole.CURRENT),
                new TrackSegmentInput(2L, 2L, 1, 5_000L, duetB, null, SegmentRole.NEXT)), 0L, 5_000L);
        assertNotNull(duetMerged);
        Document duetDoc = parse(duetMerged.ttml);
        NodeList duetAgents = duetDoc.getElementsByTagNameNS(TTM_NS, "agent");
        assertEquals(3, duetAgents.getLength());
        assertEquals("v1", ((Element) duetAgents.item(0)).getAttributeNS(XMLConstants.XML_NS_URI, "id"));
        assertEquals("person", ((Element) duetAgents.item(0)).getAttribute("type"));
        assertEquals("v2", ((Element) duetAgents.item(1)).getAttributeNS(XMLConstants.XML_NS_URI, "id"));
        assertEquals("person", ((Element) duetAgents.item(1)).getAttribute("type"));
        assertEquals("v1000", ((Element) duetAgents.item(2)).getAttributeNS(XMLConstants.XML_NS_URI, "id"));
        assertEquals("other", ((Element) duetAgents.item(2)).getAttribute("type"));

        NodeList ps = duetDoc.getElementsByTagNameNS(TTML_NS, "p");
        assertEquals("v1", ((Element) ps.item(0)).getAttributeNS(TTM_NS, "agent"));
        assertEquals("v1", ((Element) ps.item(2)).getAttributeNS(TTM_NS, "agent"));
        assertEquals("v2", ((Element) ps.item(3)).getAttributeNS(TTM_NS, "agent"));
        assertEquals("v1000", ((Element) ps.item(4)).getAttributeNS(TTM_NS, "agent"));
    }

    @Test
    public void upgradesLineTimedSegmentWhenMergedWithWordTimedSegment() throws Exception {
        String wordSong = "<tt xmlns=\"" + TTML_NS + "\" xmlns:itunes=\"" + APPLE_NS + "\" itunes:timing=\"Word\">"
                + "<body><div><p begin=\"00:01.000\" end=\"00:03.000\" itunes:key=\"L1\">"
                + "<span begin=\"00:01.000\" end=\"00:02.000\">Hello </span>"
                + "<span begin=\"00:02.000\" end=\"00:03.000\">world</span>"
                + "</p></div></body></tt>";
        String lineSong = "<tt xmlns=\"" + TTML_NS + "\" xmlns:itunes=\"" + APPLE_NS + "\" itunes:timing=\"Line\">"
                + "<body><div><p begin=\"00:02.000\" end=\"00:05.000\" itunes:key=\"L1\">Plain line</p></div></body></tt>";

        MergedLyrics merged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(
                new TrackSegmentInput(1L, 1L, 0, 10_000L, wordSong, null, SegmentRole.CURRENT),
                new TrackSegmentInput(2L, 2L, 1, 10_000L, lineSong, null, SegmentRole.NEXT)), 0L, 10_000L);
        assertNotNull(merged);
        assertTrue(merged.wordTiming);

        Document doc = parse(merged.ttml);
        assertEquals("Word", doc.getDocumentElement().getAttributeNS(APPLE_NS, "timing"));
        assertTrue(merged.findSegmentByRole(SegmentRole.CURRENT).wordTiming);
        assertFalse(merged.findSegmentByRole(SegmentRole.NEXT).wordTiming);

        NodeList ps = doc.getElementsByTagNameNS(TTML_NS, "p");
        assertEquals(3, ps.getLength());

        // Footer <p> has a timed <span> anchored at the last lyric begin when wordTiming is true.
        Element footerP = (Element) ps.item(1);
        NodeList footerSpans = footerP.getElementsByTagNameNS(TTML_NS, "span");
        assertEquals(1, footerSpans.getLength());
        assertEquals("00:01.000", ((Element) footerSpans.item(0)).getAttribute("begin"));

        // Line-timed <p> from Song B is split into shifted word spans so word-mode rendering
        // lays the line out in flex items instead of one clipped singleLine view.
        Element wrappedP = (Element) ps.item(2);
        NodeList wrappedSpans = wrappedP.getElementsByTagNameNS(TTML_NS, "span");
        assertEquals(2, wrappedSpans.getLength());
        StringBuilder wrappedText = new StringBuilder();
        for (int i = 0; i < wrappedSpans.getLength(); i++) {
            wrappedText.append(((Element) wrappedSpans.item(i)).getTextContent());
        }
        assertEquals("Plain line", wrappedText.toString());
        Element firstWrappedSpan = (Element) wrappedSpans.item(0);
        Element lastWrappedSpan = (Element) wrappedSpans.item(1);
        assertEquals("00:12.000", firstWrappedSpan.getAttribute("begin"));
        assertEquals("00:13.800", lastWrappedSpan.getAttribute("begin"));
        assertEquals("00:15.000", lastWrappedSpan.getAttribute("end"));
    }

    @Test
    public void preservesPerSegmentTimingWhenLineSegmentPrecedesWordSegment() throws Exception {
        String lineSong = "<tt xmlns=\"" + TTML_NS + "\" xmlns:itunes=\"" + APPLE_NS + "\" itunes:timing=\"Line\">"
                + "<body><div><p begin=\"00:01.000\" end=\"00:04.000\" itunes:key=\"L1\">Line one</p>"
                + "<p begin=\"00:05.000\" end=\"00:08.000\" itunes:key=\"L2\">Line two</p></div></body></tt>";
        String wordSong = "<tt xmlns=\"" + TTML_NS + "\" xmlns:itunes=\"" + APPLE_NS + "\" itunes:timing=\"Word\">"
                + "<body><div><p begin=\"00:01.000\" end=\"00:03.000\" itunes:key=\"L1\">"
                + "<span begin=\"00:01.000\" end=\"00:02.000\">Word </span>"
                + "<span begin=\"00:02.000\" end=\"00:03.000\">song</span>"
                + "</p></div></body></tt>";

        MergedLyrics merged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(
                new TrackSegmentInput(1L, 1L, 0, 10_000L, lineSong, null, SegmentRole.CURRENT),
                new TrackSegmentInput(2L, 2L, 1, 10_000L, wordSong, null, SegmentRole.NEXT)), 0L, 10_000L);
        assertNotNull(merged);
        assertTrue("Merged doc upgrades to Word when any segment is word-timed", merged.wordTiming);
        assertFalse(merged.findSegmentByRole(SegmentRole.CURRENT).wordTiming);
        assertTrue(merged.findSegmentByRole(SegmentRole.NEXT).wordTiming);

        Document doc = parse(merged.ttml);
        assertEquals("Word", doc.getDocumentElement().getAttributeNS(APPLE_NS, "timing"));

        NodeList ps = doc.getElementsByTagNameNS(TTML_NS, "p");
        assertEquals("2 line + 1 footer + 1 word = 4", 4, ps.getLength());
        Element lineP = (Element) ps.item(0);
        NodeList lineSpans = lineP.getElementsByTagNameNS(TTML_NS, "span");
        assertEquals(2, lineSpans.getLength());
        assertEquals("Line one", lineP.getTextContent());
        assertEquals("00:01.000", ((Element) lineSpans.item(0)).getAttribute("begin"));
        assertEquals("00:04.000", ((Element) lineSpans.item(1)).getAttribute("end"));

        Element wordP = (Element) ps.item(3);
        NodeList wordSpans = wordP.getElementsByTagNameNS(TTML_NS, "span");
        assertEquals("Word-timed line must keep its two timed spans", 2, wordSpans.getLength());
        assertEquals("00:11.000", ((Element) wordSpans.item(0)).getAttribute("begin"));
        assertEquals("00:13.000", ((Element) wordSpans.item(1)).getAttribute("end"));
    }

    @Test
    public void rootLineTimingIgnoresTimedBackgroundSpans() throws Exception {
        String lineWithBackground = "<tt xmlns=\"" + TTML_NS + "\" xmlns:ttm=\"" + TTM_NS
                + "\" xmlns:itunes=\"" + APPLE_NS + "\" itunes:timing=\"Line\">"
                + "<body><div><p begin=\"00:01.000\" end=\"00:04.000\" itunes:key=\"L1\">"
                + "Lead line <span ttm:role=\"x-bg\" begin=\"00:03.000\" end=\"00:04.000\">(echo)</span>"
                + "</p></div></body></tt>";
        String wordSong = "<tt xmlns=\"" + TTML_NS + "\" xmlns:itunes=\"" + APPLE_NS + "\" itunes:timing=\"Word\">"
                + "<body><div><p begin=\"00:01.000\" end=\"00:03.000\" itunes:key=\"L1\">"
                + "<span begin=\"00:01.000\" end=\"00:03.000\">Word</span>"
                + "</p></div></body></tt>";

        MergedLyrics merged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(
                new TrackSegmentInput(1L, 1L, 0, 10_000L, lineWithBackground, null, SegmentRole.CURRENT),
                new TrackSegmentInput(2L, 2L, 1, 10_000L, wordSong, null, SegmentRole.NEXT)), 0L, 10_000L);
        assertNotNull(merged);
        assertFalse(merged.findSegmentByRole(SegmentRole.CURRENT).wordTiming);
        assertTrue(merged.findSegmentByRole(SegmentRole.NEXT).wordTiming);
    }

    @Test
    public void prefixesKeysAndMergesTransliterationsIncludingSentinelEntry() throws Exception {
        String songA = "<tt xmlns=\"" + TTML_NS + "\" xmlns:itunes=\"" + APPLE_NS
                + "\" itunes:timing=\"Word\" xml:lang=\"ja\">"
                + "<head><metadata><iTunesMetadata xmlns=\"" + APPLE_NS + "\">"
                + "<transliterations><transliteration xml:lang=\"ja-Latn\">"
                + "<text for=\"L1\"><span begin=\"00:01.000\" end=\"00:03.000\">hoshi</span></text>"
                + "</transliteration></transliterations>"
                + "</iTunesMetadata></metadata></head>"
                + "<body><div><p begin=\"00:01.000\" end=\"00:03.000\" itunes:key=\"L1\">"
                + "<span begin=\"00:01.000\" end=\"00:03.000\">星</span>"
                + "</p></div></body></tt>";

        String songB = "<tt xmlns=\"" + TTML_NS + "\" xmlns:itunes=\"" + APPLE_NS
                + "\" itunes:timing=\"Word\" xml:lang=\"ja\">"
                + "<head><metadata><iTunesMetadata xmlns=\"" + APPLE_NS + "\">"
                + "<transliterations><transliteration xml:lang=\"ja-Latn\">"
                + "<text for=\"L1\"><span begin=\"00:02.000\" end=\"00:04.000\">sora</span></text>"
                + "</transliteration></transliterations>"
                + "</iTunesMetadata></metadata></head>"
                + "<body><div><p begin=\"00:02.000\" end=\"00:04.000\" itunes:key=\"L1\">"
                + "<span begin=\"00:02.000\" end=\"00:04.000\">空</span>"
                + "</p></div></body></tt>";

        MergedLyrics merged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(
                new TrackSegmentInput(1L, 1L, 0, 10_000L, songA, null, SegmentRole.CURRENT),
                new TrackSegmentInput(2L, 2L, 1, 10_000L, songB, null, SegmentRole.NEXT)), 0L, 10_000L);
        assertNotNull(merged);

        Document doc = parse(merged.ttml);
        NodeList ps = doc.getElementsByTagNameNS(TTML_NS, "p");
        assertEquals("s0_L1", ((Element) ps.item(0)).getAttributeNS(APPLE_NS, "key"));
        assertEquals("vh_footer_0", ((Element) ps.item(1)).getAttributeNS(APPLE_NS, "key"));
        assertEquals("s1_L1", ((Element) ps.item(2)).getAttributeNS(APPLE_NS, "key"));

        NodeList texts = doc.getElementsByTagNameNS(APPLE_NS, "text");
        assertEquals(3, texts.getLength());

        Element t0 = (Element) texts.item(0);
        assertEquals("s0_L1", t0.getAttribute("for"));
        assertEquals("hoshi", t0.getTextContent());
        assertEquals("00:01.000", ((Element) t0.getElementsByTagNameNS("*", "span").item(0)).getAttribute("begin"));

        Element tFooter = (Element) texts.item(1);
        assertEquals("vh_footer_0", tFooter.getAttribute("for"));
        assertEquals("", tFooter.getTextContent());

        Element t1 = (Element) texts.item(2);
        assertEquals("s1_L1", t1.getAttribute("for"));
        assertEquals("sora", t1.getTextContent());
        assertEquals("00:12.000", ((Element) t1.getElementsByTagNameNS("*", "span").item(0)).getAttribute("begin"));
        assertEquals("00:14.000", ((Element) t1.getElementsByTagNameNS("*", "span").item(0)).getAttribute("end"));
    }

    @Test
    public void helperMethodsResolveSegmentsFootersAndOriginalTime() {
        String prevTtml = lineTtml("en", "Writer P",
                "<div><p begin=\"00:01.000\" end=\"00:04.000\" itunes:key=\"L1\">P1</p></div>");
        String curTtml = lineTtml("en", "Writer C",
                "<div><p begin=\"00:01.000\" end=\"00:04.000\" itunes:key=\"L1\">C1</p>"
                        + "<p begin=\"00:05.000\" end=\"00:08.000\" itunes:key=\"L2\">C2</p></div>");
        String nextTtml = lineTtml("en", "Writer N",
                "<div><p begin=\"00:01.000\" end=\"00:04.000\" itunes:key=\"L1\">N1</p></div>");

        MergedLyrics merged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(
                new TrackSegmentInput(100L, 1L, 0, 10_000L, prevTtml, null, SegmentRole.PREV),
                new TrackSegmentInput(200L, 2L, 1, 15_000L, curTtml, "Custom Current Credits", SegmentRole.CURRENT),
                new TrackSegmentInput(300L, 3L, 2, 12_000L, nextTtml, null, SegmentRole.NEXT)),
                10_000L, 15_000L);
        assertNotNull(merged);

        // Line layout: 0=P1, 1=footer0, 2=C1, 3=C2, 4=footer1, 5=N1
        assertEquals(SegmentRole.PREV, merged.findSegmentForLine(0).role);
        assertEquals(SegmentRole.PREV, merged.findSegmentForLine(1).role);
        assertEquals(SegmentRole.CURRENT, merged.findSegmentForLine(2).role);
        assertEquals(SegmentRole.CURRENT, merged.findSegmentForLine(3).role);
        assertEquals(SegmentRole.CURRENT, merged.findSegmentForLine(4).role);
        assertEquals(SegmentRole.NEXT, merged.findSegmentForLine(5).role);
        assertNull(merged.findSegmentForLine(-1));
        assertNull(merged.findSegmentForLine(6));

        assertEquals(200L, merged.findSegmentByAdamId(200L).adamId);
        assertNull(merged.findSegmentByAdamId(999L));

        assertFalse(merged.isInterSongFooterLine(0));
        assertTrue(merged.isInterSongFooterLine(1));
        assertFalse(merged.isInterSongFooterLine(2));
        assertTrue(merged.isInterSongFooterLine(4));
        assertFalse(merged.isInterSongFooterLine(5));

        assertEquals("Written by: Writer P", merged.getFooterTextForLine(1));
        assertEquals("Custom Current Credits", merged.getFooterTextForLine(4));
        assertNull(merged.getFooterTextForLine(0));
        assertNull(merged.getFooterTextForLine(5));

        assertEquals(3_500L, merged.toOriginalTimeMs(0, 3_500L));
        assertEquals(2_500L, merged.toOriginalTimeMs(2, 12_500L));
        assertEquals(0L, merged.toOriginalTimeMs(2, 5_000L)); // clamped >= 0
        assertEquals(4_000L, merged.toOriginalTimeMs(5, 29_000L)); // offset 25_000
    }

    @Test
    public void rejectsDoctypeAndGracefullySkipsUnparseableNeighbors() {
        String doctypeTtml = "<!DOCTYPE tt SYSTEM \"file:///does-not-exist.dtd\">"
                + lineTtml("en", "Bad", "<div><p begin=\"00:01.000\" end=\"00:02.000\">Bad</p></div>");
        String goodTtml = lineTtml("en", "Good", "<div><p begin=\"00:01.000\" end=\"00:02.000\">Good</p></div>");

        // Unparseable CURRENT returns null.
        assertNull(ContinuousLyricsPolicy.mergeTracks(Collections.singletonList(
                new TrackSegmentInput(1L, 1L, 0, 5_000L, doctypeTtml, null, SegmentRole.CURRENT)), 0L, 0L));

        // Unparseable PREV is skipped and CURRENT starts at 0.
        MergedLyrics merged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(
                new TrackSegmentInput(1L, 1L, 0, 5_000L, doctypeTtml, null, SegmentRole.PREV),
                new TrackSegmentInput(2L, 2L, 1, 5_000L, goodTtml, null, SegmentRole.CURRENT)), 5_000L, 5_000L);
        assertNotNull(merged);
        assertEquals(1, merged.segments.size());
        assertEquals(0L, merged.findSegmentByRole(SegmentRole.CURRENT).startOffsetMs);
    }

    @Test
    public void mapsBothCrossfadeClocksToTheSameMoment() {
        long c = ContinuousLyricsPolicy.computeNextTrackStartOffsetMs(100000, 20000, 16000);
        assertEquals(118500, c + 2500);
        assertEquals(118500, 100000 + 18500);
        assertEquals(18500, c + 2500 - 100000);
        assertEquals(5000, ContinuousLyricsPolicy.unshiftDeadline(121000, c));
        assertEquals(-1, ContinuousLyricsPolicy.unshiftDeadline(-1, c));
    }

    @Test
    public void resolvesRepeatedTracksByQueueOccurrence() {
        String ttml = lineTtml("en", "Writer", "<div><p begin=\"1\" end=\"2\">Line</p></div>");
        TrackSegmentInput prev = new TrackSegmentInput(19, 1, 0, 10000, ttml, null, SegmentRole.PREV);
        TrackSegmentInput cur = new TrackSegmentInput(20, 2, 1, 10000, ttml, null, SegmentRole.CURRENT);
        TrackSegmentInput next = new TrackSegmentInput(19, 3, 2, 10000, ttml, null, SegmentRole.NEXT);
        MergedLyrics window = ContinuousLyricsPolicy.mergeTracks(
                ContinuousLyricsPolicy.capRollingWindow(prev, cur, next), 10000, 8000);
        assertEquals(0, window.findOccurrence(19, 1));
        assertEquals(2, window.findOccurrence(19, 3));
        assertEquals(-1, window.findOccurrence(19, 0));
        assertEquals(-1, window.findOccurrence(19, 4));
        assertEquals(18500, window.segments.get(2).startOffsetMs + 500);
    }

    @Test
    public void keepsStableMiddleRowsWhenTrimmingAndAppending() {
        ContinuousLyricsPolicy.RowOverlap overlap = ContinuousLyricsPolicy.sharedRows(
                Arrays.asList(101L, 102L, 201L, 202L, -2L, 301L, 302L),
                Arrays.asList(201L, 202L, -2L, 301L, 302L, 401L, 402L));
        assertEquals(2, overlap.oldStart);
        assertEquals(0, overlap.newStart);
        assertEquals(5, overlap.count);
    }

    @Test
    public void doesNotTreatEqualSizedWindowsAsIdentical() {
        ContinuousLyricsPolicy.RowOverlap overlap = ContinuousLyricsPolicy.sharedRows(
                Arrays.asList(101L, 102L, 201L, 202L),
                Arrays.asList(101L, 102L, 301L, 302L));
        assertEquals(0, overlap.oldStart);
        assertEquals(0, overlap.newStart);
        assertEquals(2, overlap.count);
    }

    @Test
    public void computesSingerSidesFromTrackStartAndSkipsNeutralRows() {
        var a = new ContinuousLyricsPolicy.SingerLine("a", "Person", false);
        var b = new ContinuousLyricsPolicy.SingerLine("b", "Person", false);
        var rtl = new ContinuousLyricsPolicy.SingerLine("b", "Person", true);
        var neutral = new ContinuousLyricsPolicy.SingerLine("", "", false);
        var other = new ContinuousLyricsPolicy.SingerLine("x", "Other", false);
        org.junit.Assert.assertArrayEquals(new int[]{5, 6, 1, 6},
                ContinuousLyricsPolicy.standaloneAlignment(Arrays.asList(a, b, neutral, b)));
        org.junit.Assert.assertArrayEquals(new int[]{5, 5},
                ContinuousLyricsPolicy.standaloneAlignment(Arrays.asList(a, rtl)));
        org.junit.Assert.assertArrayEquals(new int[]{1, 5, 6},
                ContinuousLyricsPolicy.standaloneAlignment(Arrays.asList(neutral, a, b)));
        org.junit.Assert.assertArrayEquals(new int[]{6},
                ContinuousLyricsPolicy.standaloneAlignment(Collections.singletonList(other)));
    }
    @Test
    public void changesRenderersOnLyricEventsRatherThanMetadata() {
        String ttml = lineTtml("en", "Writer", "<div><p begin=\"1\" end=\"3\">Test</p></div>");
        TrackSegmentInput previous = new TrackSegmentInput(1, 1, 0, 5000, ttml, null, SegmentRole.PREV);
        TrackSegmentInput current = new TrackSegmentInput(2, 2, 1, 5000, ttml, null, SegmentRole.CURRENT);
        MergedLyrics layout = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(previous, current), 4000, 0);
        var outgoing = Collections.singleton(0);
        assertFalse(ContinuousLyricsPolicy.rendererReady(layout, 1, true, outgoing, Collections.emptyList()));
        assertFalse(ContinuousLyricsPolicy.rendererReady(layout, 1, true, outgoing, Arrays.asList(0, 1)));
        assertTrue(ContinuousLyricsPolicy.rendererReady(layout, 1, true, outgoing, Arrays.asList(0, 2)));
        assertFalse(ContinuousLyricsPolicy.rendererReady(layout, 1, false, outgoing, Arrays.asList(0, 1)));
        assertTrue(ContinuousLyricsPolicy.rendererReady(layout, 1, false, outgoing, Arrays.asList(0, 2)));
        assertTrue(ContinuousLyricsPolicy.rendererReady(layout, 1, false, outgoing, Collections.singletonList(2)));
    }

    @Test
    public void onlyRealWordTimingGeneratesKaraokeHighlights() {
        String line = lineTtml("en", "Writer", "<div><p begin=\"1\" end=\"3\">Line text</p></div>");
        String word = line.replace("timing=\"Line\"", "timing=\"Word\"")
                .replace("Line text", "<span begin=\"1\" end=\"3\">Word</span>");
        MergedLyrics merged = ContinuousLyricsPolicy.mergeTracks(Arrays.asList(
                new TrackSegmentInput(1, 1, 0, 5000, word, null, SegmentRole.CURRENT),
                new TrackSegmentInput(2, 2, 1, 5000, line, null, SegmentRole.NEXT)), 0, 4000);
        assertNotNull(merged);
        assertFalse(ContinuousLyricsPolicy.isSyntheticWordLine(merged, 0));
        assertTrue(ContinuousLyricsPolicy.isSyntheticWordLine(merged, 1));
        assertTrue(ContinuousLyricsPolicy.isSyntheticWordLine(merged, 2));
    }

    private static String lineTtml(String lang, String writersCsv, String bodyInner) {
        StringBuilder sw = new StringBuilder();
        if (writersCsv != null && !writersCsv.isEmpty()) {
            sw.append("<songwriters>");
            for (String w : writersCsv.split(",")) {
                sw.append("<songwriter>").append(w.trim()).append("</songwriter>");
            }
            sw.append("</songwriters>");
        }
        return "<tt xmlns=\"" + TTML_NS + "\" xmlns:ttm=\"" + TTM_NS + "\" xmlns:itunes=\"" + APPLE_NS
                + "\" itunes:timing=\"Line\" xml:lang=\"" + lang + "\">"
                + "<head><metadata>"
                + "<ttm:agent type=\"person\" xml:id=\"v1\"/>"
                + "<iTunesMetadata xmlns=\"" + APPLE_NS + "\">" + sw + "</iTunesMetadata>"
                + "</metadata></head>"
                + "<body>" + bodyInner + "</body></tt>";
    }

    private static Document parse(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }
}
