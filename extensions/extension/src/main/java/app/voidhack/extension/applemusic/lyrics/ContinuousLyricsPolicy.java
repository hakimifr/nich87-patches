package app.voidhack.extension.applemusic.lyrics;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

public final class ContinuousLyricsPolicy {
    static final String TTML_NS = "http://www.w3.org/ns/ttml";
    static final String APPLE_NS = OfficialLyricsTtml.APPLE_NS;
    static final String TTM_NS = OfficialLyricsTtml.TTM_NS;
    static final String BACKGROUND_ROLE = OfficialLyricsTtml.BACKGROUND_ROLE;

    static final String FOOTER_KEY_PREFIX = "vh_footer_";

    private static final int MAX_TTML_LENGTH = 1_000_000;

    private ContinuousLyricsPolicy() {}

    static final class SingerLine {
        final String agent;
        final String type;
        final boolean rtl;

        SingerLine(String agent, String type, boolean rtl) {
            this.agent = agent;
            this.type = type;
            this.rtl = rtl;
        }
    }

    static int[] standaloneAlignment(List<SingerLine> lines) {
        int[] alignments = new int[lines.size()];
        int previous = -1;
        for (int i = 0; i < lines.size(); i++) {
            SingerLine line = lines.get(i);
            int side = 1;
            if (!line.agent.isEmpty()) {
                if (previous < 0) {
                    if ("Person".equals(line.type)) side = 5;
                    if ("Other".equals(line.type)) side = 6;
                } else if (!"Group".equals(line.type)) {
                    int previousSide = alignments[previous];
                    // Native q0 recurses through neutral rows, retaining the new agent
                    // but comparing direction at the first non-neutral boundary.
                    side = line.agent.equals(lines.get(previous).agent) ? previousSide
                            : (previousSide != 5) == (lines.get(previous + 1).rtl == lines.get(previous).rtl)
                            ? 5 : 6;
                }
            }
            alignments[i] = side;
            if (side != 1) previous = i;
        }
        return alignments;
    }
    static final class RowOverlap {
        final int oldStart;
        final int newStart;
        final int count;

        RowOverlap(int oldStart, int newStart, int count) {
            this.oldStart = oldStart;
            this.newStart = newStart;
            this.count = count;
        }
    }

    static RowOverlap sharedRows(List<Long> oldRows, List<Long> newRows) {
        Map<Long, Integer> positions = new HashMap<>();
        for (int i = 0; i < oldRows.size(); i++) positions.put(oldRows.get(i), i);
        int last = -2;
        int run = 0;
        RowOverlap best = new RowOverlap(0, 0, 0);
        for (int i = 0; i < newRows.size(); i++) {
            int previous = positions.getOrDefault(newRows.get(i), -1);
            run = previous < 0 ? 0 : previous == last + 1 ? run + 1 : 1;
            if (run > best.count) best = new RowOverlap(previous - run + 1, i - run + 1, run);
            last = previous;
        }
        return best;
    }

    public enum SegmentRole {
        PREV,
        CURRENT,
        NEXT
    }

    public static final class TrackSegmentInput {
        public final long adamId;
        public final long queueId;
        public final int timelineIndex;
        public final long durationMs;
        public final String ttml;
        public final String writersText;
        public final SegmentRole role;

        public TrackSegmentInput(
                long adamId,
                long queueId,
                int timelineIndex,
                long durationMs,
                String ttml,
                String writersText,
                SegmentRole role) {
            this.adamId = adamId;
            this.queueId = queueId;
            this.timelineIndex = timelineIndex;
            this.durationMs = durationMs;
            this.ttml = ttml;
            this.writersText = writersText == null ? "" : writersText.trim();
            this.role = role;
        }
    }

    public static final class TrackSegmentSpan {
        public final SegmentRole role;
        public final long adamId;
        public final long queueId;
        public final int timelineIndex;
        public final long startOffsetMs;
        public final long durationMs;
        public final int firstLineIndex;
        public final int lastLineIndex;
        public final int footerLineIndex;
        public final boolean wordTiming;
        public final String writersText;

        public TrackSegmentSpan(
                SegmentRole role,
                long adamId,
                long queueId,
                int timelineIndex,
                long startOffsetMs,
                long durationMs,
                int firstLineIndex,
                int lastLineIndex,
                int footerLineIndex,
                boolean wordTiming,
                String writersText) {
            this.role = role;
            this.adamId = adamId;
            this.queueId = queueId;
            this.timelineIndex = timelineIndex;
            this.startOffsetMs = startOffsetMs;
            this.durationMs = durationMs;
            this.firstLineIndex = firstLineIndex;
            this.lastLineIndex = lastLineIndex;
            this.footerLineIndex = footerLineIndex;
            this.wordTiming = wordTiming;
            this.writersText = writersText == null ? "" : writersText;
        }
    }

    public static final class MergedLyrics {
        public final String ttml;
        public final boolean wordTiming;
        public final List<TrackSegmentSpan> segments;
        public final int totalLineCount;
        public final String bottomWritersText;

        public MergedLyrics(
                String ttml,
                boolean wordTiming,
                List<TrackSegmentSpan> segments,
                int totalLineCount,
                String bottomWritersText) {
            this.ttml = ttml;
            this.wordTiming = wordTiming;
            this.segments = segments == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(segments));
            this.totalLineCount = totalLineCount;
            this.bottomWritersText = bottomWritersText == null ? "" : bottomWritersText;
        }

        public TrackSegmentSpan findSegmentByRole(SegmentRole role) {
            if (role == null) return null;
            for (TrackSegmentSpan span : segments) {
                if (span.role == role) return span;
            }
            return null;
        }

        public int findOccurrence(long adamId, long queueId) {
            int found = -1;
            boolean ambiguous = false;
            for (int i = 0; i < segments.size(); i++) {
                TrackSegmentSpan span = segments.get(i);
                if (span.adamId != adamId) continue;
                if (queueId != 0L && span.queueId != 0L) {
                    if (span.queueId == queueId) return i;
                    continue;
                }
                ambiguous |= found != -1;
                found = i;
            }
            return ambiguous ? -1 : found;
        }

        public TrackSegmentSpan findSegmentByAdamId(long adamId) {
            if (adamId <= 0L) return null;
            for (TrackSegmentSpan span : segments) {
                if (span.adamId == adamId) return span;
            }
            return null;
        }

        public TrackSegmentSpan findSegmentForLine(int lineIndex) {
            if (lineIndex < 0) return null;
            for (TrackSegmentSpan span : segments) {
                if ((lineIndex >= span.firstLineIndex && lineIndex <= span.lastLineIndex)
                        || (span.footerLineIndex >= 0 && lineIndex == span.footerLineIndex)) {
                    return span;
                }
            }
            return null;
        }

        public boolean isInterSongFooterLine(int lineIndex) {
            if (lineIndex < 0) return false;
            for (TrackSegmentSpan span : segments) {
                if (span.footerLineIndex == lineIndex) return true;
            }
            return false;
        }

        public String getFooterTextForLine(int lineIndex) {
            if (lineIndex < 0) return null;
            for (TrackSegmentSpan span : segments) {
                if (span.footerLineIndex == lineIndex) return span.writersText;
            }
            return null;
        }

        public long toOriginalTimeMs(int lineIndex, long unifiedTimeMs) {
            TrackSegmentSpan span = findSegmentForLine(lineIndex);
            if (span == null) return Math.max(0L, unifiedTimeMs);
            return Math.max(0L, unifiedTimeMs - span.startOffsetMs);
        }
    }

    static boolean rendererReady(MergedLyrics layout, int currentIndex,
            boolean toWord, Set<Integer> held, java.util.Collection<?> lit) {
        TrackSegmentSpan current = layout.segments.get(currentIndex);
        for (Object value : lit) {
            if (!(value instanceof Integer)) continue;
            int line = (Integer) value;
            if (line >= current.firstLineIndex && line <= current.lastLineIndex) return true;
        }
        return !toWord && Collections.disjoint(held, lit);
    }

    static boolean isSyntheticWordLine(MergedLyrics layout, int line) {
        TrackSegmentSpan segment = layout.findSegmentForLine(line);
        return segment != null && (line == segment.footerLineIndex || !segment.wordTiming);
    }

    static long unshiftDeadline(long deadline, long offset) {
        return deadline <= 0L ? deadline : Math.max(0L, deadline - offset);
    }

    public static long computeNextTrackStartOffsetMs(
            long currentStartOffsetMs, long currentDurationMs, long crossfadeSecondTrackOffsetMs) {
        if (crossfadeSecondTrackOffsetMs > 0L && crossfadeSecondTrackOffsetMs <= currentDurationMs) {
            return currentStartOffsetMs + crossfadeSecondTrackOffsetMs;
        }
        return currentStartOffsetMs + Math.max(0L, currentDurationMs);
    }

    public static List<TrackSegmentInput> capRollingWindow(
            TrackSegmentInput prev, TrackSegmentInput current, TrackSegmentInput next) {
        List<TrackSegmentInput> out = new ArrayList<>(3);
        if (isUsableNeighbor(prev) && !sameQueueEntry(prev, current)) {
            out.add(prev);
        }
        if (current != null && hasNonEmptyTtml(current.ttml)) {
            out.add(current);
        }
        if (isUsableNeighbor(next) && !sameQueueEntry(next, current)) {
            out.add(next);
        }
        return Collections.unmodifiableList(out);
    }

    private static boolean sameQueueEntry(TrackSegmentInput a, TrackSegmentInput b) {
        return b != null && a.adamId == b.adamId
                && (a.queueId == 0L || b.queueId == 0L || a.queueId == b.queueId);
    }

    private static boolean isUsableNeighbor(TrackSegmentInput input) {
        return input != null && input.adamId > 0L && hasNonEmptyTtml(input.ttml);
    }

    private static boolean hasNonEmptyTtml(String ttml) {
        return ttml != null && !ttml.trim().isEmpty();
    }

    public static MergedLyrics mergeTracks(
            List<TrackSegmentInput> inputs, long prevToCurrentOffsetMs, long currentToNextOffsetMs) {
        if (inputs == null || inputs.isEmpty()) return null;

        List<ParsedSegment> parsed = new ArrayList<>(inputs.size());
        ParsedSegment prevSeg = null;
        ParsedSegment currentSeg = null;
        for (TrackSegmentInput input : inputs) {
            if (input == null || !hasNonEmptyTtml(input.ttml)) continue;
            Document doc = parseSafe(input.ttml);
            if (doc == null) continue;
            Element root = doc.getDocumentElement();
            Element body = child(root, "body");
            if (body == null) continue;
            List<Element> paragraphs = collectParagraphs(body);
            if (paragraphs.isEmpty()) continue;

            boolean segWordTiming = isSegmentWordTimed(root, body, paragraphs);
            String writers = resolveWritersText(input.writersText, doc);
            ParsedSegment seg = new ParsedSegment(input, doc, root, body, paragraphs, segWordTiming, writers);
            seg.maxEndMs = computeMaxParagraphEndMs(paragraphs);
            seg.maxBeginMs = computeMaxParagraphBeginMs(paragraphs);
            parsed.add(seg);
            if (input.role == SegmentRole.PREV && prevSeg == null) {
                prevSeg = seg;
            } else if (input.role == SegmentRole.CURRENT && currentSeg == null) {
                currentSeg = seg;
            }
        }

        if (currentSeg == null) return null;

        long runningOffset = 0L;
        for (int i = 0; i < parsed.size(); i++) {
            ParsedSegment seg = parsed.get(i);
            if (seg.input.role == SegmentRole.PREV) {
                seg.startOffsetMs = 0L;
                runningOffset = prevToCurrentOffsetMs > 0L
                        ? prevToCurrentOffsetMs
                        : effectiveDurationMs(seg);
            } else if (seg.input.role == SegmentRole.CURRENT) {
                seg.startOffsetMs = prevSeg != null ? runningOffset : 0L;
                long step = currentToNextOffsetMs > 0L
                        ? currentToNextOffsetMs
                        : effectiveDurationMs(seg);
                runningOffset = seg.startOffsetMs + step;
            } else {
                seg.startOffsetMs = runningOffset;
                runningOffset = seg.startOffsetMs + effectiveDurationMs(seg);
            }
        }

        boolean wordTiming = false;
        for (ParsedSegment seg : parsed) {
            if (seg.wordTiming) {
                wordTiming = true;
                break;
            }
        }

        Document outDoc = newDocument();
        if (outDoc == null) return null;

        Element outRoot = outDoc.createElementNS(TTML_NS, "tt");
        outRoot.setAttributeNS(XMLConstants.XMLNS_ATTRIBUTE_NS_URI, "xmlns:ttm", TTM_NS);
        outRoot.setAttributeNS(XMLConstants.XMLNS_ATTRIBUTE_NS_URI, "xmlns:itunes", APPLE_NS);
        outRoot.setAttributeNS(APPLE_NS, "itunes:timing", wordTiming ? "Word" : "Line");
        String currentLang = getXmlLang(currentSeg.root);
        if (!currentLang.isEmpty()) {
            outRoot.setAttributeNS(XMLConstants.XML_NS_URI, "xml:lang", currentLang);
        }
        outDoc.appendChild(outRoot);

        Element outHead = appendElement(outRoot, TTML_NS, "head");
        Element outMetadata = appendElement(outHead, TTML_NS, "metadata");
        Element outBody = appendElement(outRoot, TTML_NS, "body");

        // Normalized agent id -> agent type ("person" or "other")
        Map<String, String> usedAgents = new LinkedHashMap<>();

        List<TrackSegmentSpan> spans = new ArrayList<>(parsed.size());
        int flatLineIndex = 0;

        for (int segIdx = 0; segIdx < parsed.size(); segIdx++) {
            ParsedSegment seg = parsed.get(segIdx);
            AgentNormalizer normalizer = new AgentNormalizer(seg.root, usedAgents);
            String keyPrefix = "s" + segIdx + "_";

            int firstLineIndex = flatLineIndex;
            int fallbackCounter = 1;
            Set<String> usedRawKeys = new HashSet<>();
            for (Element p : seg.paragraphs) {
                String existing = lineKey(p);
                if (!existing.isEmpty()) usedRawKeys.add(existing);
            }

            List<Element> divs = collectDirectDivs(seg.body);
            if (divs.isEmpty()) {
                Element wrapperDiv = appendElement(outBody, TTML_NS, "div");
                for (Element srcP : seg.paragraphs) {
                    Element importedP = (Element) outDoc.importNode(srcP, true);
                    fallbackCounter = processParagraph(
                            outDoc, importedP, seg, keyPrefix, normalizer, wordTiming, usedRawKeys, fallbackCounter);
                    wrapperDiv.appendChild(importedP);
                    flatLineIndex++;
                }
            } else {
                for (Element srcDiv : divs) {
                    Element importedDiv = (Element) outDoc.importNode(srcDiv, true);
                    shiftElementTimestamps(importedDiv, seg.startOffsetMs);
                    normalizeElementAgent(importedDiv, normalizer);

                    List<Element> divParagraphs = collectParagraphs(importedDiv);
                    for (Element p : divParagraphs) {
                        fallbackCounter = processParagraph(
                                outDoc, p, seg, keyPrefix, normalizer, wordTiming, usedRawKeys, fallbackCounter);
                        flatLineIndex++;
                    }
                    outBody.appendChild(importedDiv);
                }
            }

            int lastLineIndex = flatLineIndex - 1;
            int footerLineIndex = -1;
            if (segIdx < parsed.size() - 1) {
                String footerKey = FOOTER_KEY_PREFIX + segIdx;
                seg.footerKey = footerKey;
                // Anchor the footer at this segment's last lyric begin, never at a far-future sentinel.
                // kka.O / fvf.O choose the first line with begin > playbackPosition as an interlude anchor;
                // a 99:59:58 sentinel hijacks that scan and inserts a bogus interlude row during gaps.
                long footerAtMs = seg.startOffsetMs + Math.max(0L, seg.maxBeginMs);
                String footerBegin = formatTimestampMs(footerAtMs);
                String footerEnd = formatTimestampMs(footerAtMs + 1L);
                Element footerDiv = appendElement(outBody, TTML_NS, "div");
                Element footerP = appendElement(footerDiv, TTML_NS, "p");
                footerP.setAttribute("begin", footerBegin);
                footerP.setAttribute("end", footerEnd);
                footerP.setAttributeNS(APPLE_NS, "itunes:key", footerKey);
                if (wordTiming) {
                    Element footerSpan = appendElement(footerP, TTML_NS, "span");
                    footerSpan.setAttribute("begin", footerBegin);
                    footerSpan.setAttribute("end", footerEnd);
                    footerSpan.setTextContent(" ");
                } else {
                    footerP.setTextContent(" ");
                }
                footerLineIndex = flatLineIndex;
                flatLineIndex++;
            }

            spans.add(new TrackSegmentSpan(
                    seg.input.role,
                    seg.input.adamId,
                    seg.input.queueId,
                    seg.input.timelineIndex,
                    seg.startOffsetMs,
                    seg.input.durationMs,
                    firstLineIndex,
                    lastLineIndex,
                    footerLineIndex,
                    seg.wordTiming,
                    seg.writersText));
        }

        // Emit normalized <ttm:agent> declarations in deterministic order: person agents first, then other.
        emitNormalizedAgents(outDoc, outMetadata, usedAgents);

        // Merge <translations>, <transliterations>, and copy last segment's <songwriters>.
        Element outAppleMeta = outDoc.createElementNS(APPLE_NS, "iTunesMetadata");
        boolean hasAppleMeta = false;

        Element mergedTranslations = mergeAuxTracks(outDoc, parsed, "translations", "translation", false);
        if (mergedTranslations != null) {
            outAppleMeta.appendChild(mergedTranslations);
            hasAppleMeta = true;
        }

        Element mergedTransliterations = mergeAuxTracks(outDoc, parsed, "transliterations", "transliteration", wordTiming);
        if (mergedTransliterations != null) {
            outAppleMeta.appendChild(mergedTransliterations);
            hasAppleMeta = true;
        }

        ParsedSegment lastSeg = parsed.get(parsed.size() - 1);
        Element lastSongwriters = findSongwritersElement(lastSeg.doc);
        if (lastSongwriters != null) {
            Element outSongwriters = outDoc.createElementNS(APPLE_NS, "songwriters");
            boolean copiedAny = false;
            for (Node n = lastSongwriters.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n instanceof Element && "songwriter".equals(n.getLocalName())) {
                    String name = n.getTextContent();
                    if (name != null && !name.trim().isEmpty()) {
                        Element sw = outDoc.createElementNS(APPLE_NS, "songwriter");
                        sw.setTextContent(name.trim());
                        outSongwriters.appendChild(sw);
                        copiedAny = true;
                    }
                }
            }
            if (copiedAny) {
                outAppleMeta.appendChild(outSongwriters);
                hasAppleMeta = true;
            }
        }

        if (hasAppleMeta) {
            outMetadata.appendChild(outAppleMeta);
        }

        String serialized = serializeSafe(outDoc, Math.max(2048, parsed.size() * 2048));
        if (serialized == null) return null;

        TrackSegmentSpan lastSpan = spans.get(spans.size() - 1);
        return new MergedLyrics(serialized, wordTiming, spans, flatLineIndex, lastSpan.writersText);
    }

    public static String extractWritersList(Document doc) {
        Element songwriters = findSongwritersElement(doc);
        if (songwriters == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Node n = songwriters.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && "songwriter".equals(n.getLocalName())) {
                String text = n.getTextContent();
                if (text == null) continue;
                String trimmed = text.trim();
                if (trimmed.isEmpty()) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(trimmed);
            }
        }
        return sb.toString();
    }

    public static long parseTimestampMs(String value) {
        if (value == null) return -1L;
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return -1L;
        try {
            String[] parts = trimmed.split(":", -1);
            if (parts.length > 3) return -1L;
            double secondsTotal;
            if (parts.length == 1 && trimmed.endsWith("ms")) {
                String num = trimmed.substring(0, trimmed.length() - 2).trim();
                if (num.isEmpty()) return -1L;
                secondsTotal = Double.parseDouble(num) / 1000.0;
            } else {
                secondsTotal = 0.0;
                for (int i = 0; i < parts.length; i++) {
                    String part = parts[i].trim();
                    if (part.isEmpty()) return -1L;
                    if (i == parts.length - 1 && part.endsWith("s")) {
                        part = part.substring(0, part.length() - 1).trim();
                        if (part.isEmpty()) return -1L;
                    }
                    double val = Double.parseDouble(part);
                    if (Double.isNaN(val) || Double.isInfinite(val) || val < 0.0) return -1L;
                    secondsTotal = secondsTotal * 60.0 + val;
                }
            }
            if (Double.isNaN(secondsTotal) || Double.isInfinite(secondsTotal)
                    || secondsTotal < 0.0 || secondsTotal > Long.MAX_VALUE / 1000.0) {
                return -1L;
            }
            return Math.round(secondsTotal * 1000.0);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    public static String formatTimestampMs(long totalMs) {
        long clamped = Math.max(0L, totalMs);
        long hours = clamped / 3_600_000L;
        long rem = clamped % 3_600_000L;
        long minutes = rem / 60_000L;
        rem %= 60_000L;
        long seconds = rem / 1_000L;
        long millis = rem % 1_000L;
        if (hours > 0L) {
            return String.format(Locale.ROOT, "%d:%02d:%02d.%03d", hours, minutes, seconds, millis);
        }
        return String.format(Locale.ROOT, "%02d:%02d.%03d", minutes, seconds, millis);
    }

    private static int processParagraph(
            Document outDoc,
            Element p,
            ParsedSegment seg,
            String keyPrefix,
            AgentNormalizer normalizer,
            boolean outputWordTiming,
            Set<String> usedRawKeys,
            int fallbackCounter) {
        String rawKey = lineKey(p);
        if (rawKey.isEmpty()) {
            do {
                rawKey = "L" + fallbackCounter++;
            } while (!usedRawKeys.add(rawKey));
        }
        String prefixedKey = keyPrefix + rawKey;
        removeAttributeByLocalName(p, "key");
        p.setAttributeNS(APPLE_NS, "itunes:key", prefixedKey);

        shiftSubtreeTimestamps(p, seg.startOffsetMs);
        normalizeSubtreeAgents(p, normalizer);

        if (outputWordTiming && !hasTimedLeadSpan(p)) {
            wrapParagraphLeadInTimedSpan(outDoc, p);
        }

        seg.keyMap.put(rawKey, prefixedKey);
        seg.emittedLines.add(new EmittedLineInfo(
                rawKey, prefixedKey, p.getAttribute("begin"), p.getAttribute("end")));
        return fallbackCounter;
    }

    private static void wrapParagraphLeadInTimedSpan(Document outDoc, Element p) {
        String begin = p.getAttribute("begin");
        String end = p.getAttribute("end");
        if (begin.isEmpty() || end.isEmpty()) return;

        List<Element> backingVocals = new ArrayList<>();
        StringBuilder leadText = new StringBuilder();
        for (Node n = p.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && BACKGROUND_ROLE.equals(getRole((Element) n))) {
                backingVocals.add((Element) n);
            } else {
                OfficialLyricsTtml.collectLyrics(n, leadText, null);
            }
        }

        while (p.getFirstChild() != null) {
            p.removeChild(p.getFirstChild());
        }

        appendTimedTextSpans(outDoc, p, TTML_NS, leadText.toString(), begin, end);

        for (Element bg : backingVocals) {
            p.appendChild(bg);
        }
    }

    private static void appendTimedTextSpans(
            Document outDoc, Element parent, String ns, String text, String begin, String end) {
        long beginMs = parseTimestampMs(begin);
        long endMs = parseTimestampMs(end);
        List<String> chunks = splitTimedTextChunks(text);
        if (beginMs < 0L || endMs <= beginMs || chunks.size() <= 1) {
            Element span = outDoc.createElementNS(ns, "span");
            span.setAttribute("begin", begin);
            span.setAttribute("end", end);
            span.setTextContent(text);
            parent.appendChild(span);
            return;
        }

        int totalChars = 0;
        for (String chunk : chunks) {
            totalChars += Math.max(1, chunk.length());
        }
        long cursor = beginMs;
        long totalMs = endMs - beginMs;
        for (int i = 0; i < chunks.size(); i++) {
            String chunk = chunks.get(i);
            long spanEnd;
            if (i == chunks.size() - 1) {
                spanEnd = endMs;
            } else {
                long step = Math.max(1L, totalMs * Math.max(1, chunk.length()) / totalChars);
                spanEnd = Math.min(endMs, cursor + step);
                if (spanEnd <= cursor) spanEnd = Math.min(endMs, cursor + 1L);
            }
            long spanBegin = Math.min(cursor, Math.max(beginMs, spanEnd - 1L));
            Element span = outDoc.createElementNS(ns, "span");
            span.setAttribute("begin", formatTimestampMs(spanBegin));
            span.setAttribute("end", formatTimestampMs(spanEnd));
            span.setTextContent(chunk);
            parent.appendChild(span);
            cursor = spanEnd;
        }
    }

    private static List<String> splitTimedTextChunks(String text) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isEmpty()) return chunks;
        int n = text.length();
        int i = 0;
        while (i < n) {
            int start = i;
            while (i < n && Character.isWhitespace(text.charAt(i))) i++;
            while (i < n && !Character.isWhitespace(text.charAt(i))) i++;
            while (i < n && Character.isWhitespace(text.charAt(i))) i++;
            if (i > start) chunks.add(text.substring(start, i));
        }
        if (chunks.size() == 1 && n > 10) {
            // Space-less scripts (CJK) still need multiple word views in the word adapter;
            // a single singleLine TextView would clip past the line width.
            String only = chunks.get(0);
            boolean hasWhitespace = false;
            for (int c = 0; c < only.length(); c++) {
                if (Character.isWhitespace(only.charAt(c))) {
                    hasWhitespace = true;
                    break;
                }
            }
            if (!hasWhitespace) {
                chunks.clear();
                int step = 4;
                for (int pos = 0; pos < only.length(); ) {
                    int next = Math.min(only.length(), pos + step);
                    if (next < only.length() && Character.isHighSurrogate(only.charAt(next - 1))) {
                        next++;
                    }
                    chunks.add(only.substring(pos, next));
                    pos = next;
                }
            }
        }
        return chunks;
    }

    private static Element mergeAuxTracks(
            Document outDoc,
            List<ParsedSegment> parsed,
            String containerName,
            String trackName,
            boolean outputWordTiming) {
        // Discover all distinct tracks in order of first appearance across segments.
        Map<String, AuxTrackMeta> discovered = new LinkedHashMap<>();
        List<Map<String, Element>> perSegmentTracks = new ArrayList<>(parsed.size());

        for (ParsedSegment seg : parsed) {
            Map<String, Element> segMap = new HashMap<>();
            Element container = findAppleMetaChild(seg.doc, containerName);
            if (container != null) {
                for (Node n = container.getFirstChild(); n != null; n = n.getNextSibling()) {
                    if (!(n instanceof Element) || !trackName.equals(n.getLocalName())) continue;
                    Element trackEl = (Element) n;
                    String lang = getXmlLang(trackEl);
                    String type = trackEl.getAttribute("type");
                    String trackId = type + "|" + lang;
                    segMap.put(trackId, trackEl);
                    if (!discovered.containsKey(trackId)) {
                        discovered.put(trackId, new AuxTrackMeta(
                                lang, type, trackEl.getAttribute("automaticallyCreated")));
                    }
                }
            }
            perSegmentTracks.add(segMap);
        }

        if (discovered.isEmpty()) return null;

        Element outContainer = outDoc.createElementNS(APPLE_NS, containerName);
        for (Map.Entry<String, AuxTrackMeta> entry : discovered.entrySet()) {
            String trackId = entry.getKey();
            AuxTrackMeta meta = entry.getValue();
            Element outTrack = outDoc.createElementNS(APPLE_NS, trackName);
            if (!meta.type.isEmpty()) {
                outTrack.setAttribute("type", meta.type);
            }
            if (!meta.lang.isEmpty()) {
                outTrack.setAttributeNS(XMLConstants.XML_NS_URI, "xml:lang", meta.lang);
            }
            if (!meta.automaticallyCreated.isEmpty()) {
                outTrack.setAttribute("automaticallyCreated", meta.automaticallyCreated);
            }

            for (int segIdx = 0; segIdx < parsed.size(); segIdx++) {
                ParsedSegment seg = parsed.get(segIdx);
                Element srcTrack = perSegmentTracks.get(segIdx).get(trackId);
                Map<String, Element> srcTexts = indexTrackTexts(srcTrack);

                for (EmittedLineInfo line : seg.emittedLines) {
                    Element srcText = srcTexts.get(line.rawKey);
                    if (srcText != null) {
                        Element imported = (Element) outDoc.importNode(srcText, true);
                        imported.setAttribute("for", line.prefixedKey);
                        shiftSubtreeTimestamps(imported, seg.startOffsetMs);
                        if (outputWordTiming && !hasTimedLeadSpan(imported)
                                && !line.begin.isEmpty() && !line.end.isEmpty()) {
                            String txt = imported.getTextContent();
                            if (txt != null && !txt.isEmpty()) {
                                wrapTextInTimedSpan(outDoc, imported, line.begin, line.end);
                            }
                        }
                        outTrack.appendChild(imported);
                    } else {
                        Element emptyText = outDoc.createElementNS(APPLE_NS, "text");
                        emptyText.setAttribute("for", line.prefixedKey);
                        outTrack.appendChild(emptyText);
                    }
                }

                if (seg.footerKey != null) {
                    Element sentinelText = outDoc.createElementNS(APPLE_NS, "text");
                    sentinelText.setAttribute("for", seg.footerKey);
                    outTrack.appendChild(sentinelText);
                }
            }

            outContainer.appendChild(outTrack);
        }

        return outContainer;
    }

    private static void wrapTextInTimedSpan(Document outDoc, Element textEl, String begin, String end) {
        List<Element> backingVocals = new ArrayList<>();
        StringBuilder leadText = new StringBuilder();
        for (Node n = textEl.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && BACKGROUND_ROLE.equals(getRole((Element) n))) {
                backingVocals.add((Element) n);
            } else {
                OfficialLyricsTtml.collectLyrics(n, leadText, null);
            }
        }
        while (textEl.getFirstChild() != null) {
            textEl.removeChild(textEl.getFirstChild());
        }
        appendTimedTextSpans(outDoc, textEl, APPLE_NS, leadText.toString(), begin, end);
        for (Element bg : backingVocals) {
            textEl.appendChild(bg);
        }
    }

    private static Map<String, Element> indexTrackTexts(Element trackEl) {
        Map<String, Element> map = new HashMap<>();
        if (trackEl == null) return map;
        for (Node n = trackEl.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && "text".equals(n.getLocalName())) {
                Element el = (Element) n;
                String forKey = el.getAttribute("for");
                if (!forKey.isEmpty()) {
                    map.put(forKey, el);
                }
            }
        }
        return map;
    }

    private static void emitNormalizedAgents(
            Document outDoc, Element outMetadata, Map<String, String> usedAgents) {
        List<String> personIds = new ArrayList<>();
        List<String> otherIds = new ArrayList<>();
        for (Map.Entry<String, String> entry : usedAgents.entrySet()) {
            if ("other".equalsIgnoreCase(entry.getValue())) {
                otherIds.add(entry.getKey());
            } else {
                personIds.add(entry.getKey());
            }
        }
        sortAgentIds(personIds);
        sortAgentIds(otherIds);

        for (String id : personIds) {
            Element agent = outDoc.createElementNS(TTM_NS, "ttm:agent");
            agent.setAttribute("type", "person");
            agent.setAttributeNS(XMLConstants.XML_NS_URI, "xml:id", id);
            outMetadata.appendChild(agent);
        }
        for (String id : otherIds) {
            Element agent = outDoc.createElementNS(TTM_NS, "ttm:agent");
            agent.setAttribute("type", "other");
            agent.setAttributeNS(XMLConstants.XML_NS_URI, "xml:id", id);
            outMetadata.appendChild(agent);
        }
    }

    private static void sortAgentIds(List<String> ids) {
        ids.sort((a, b) -> {
            int numA = parseAgentNumber(a);
            int numB = parseAgentNumber(b);
            if (numA != numB) return Integer.compare(numA, numB);
            return a.compareTo(b);
        });
    }

    private static int parseAgentNumber(String id) {
        if (id != null && id.length() > 1 && id.charAt(0) == 'v') {
            try {
                return Integer.parseInt(id.substring(1));
            } catch (NumberFormatException ignored) {
                return Integer.MAX_VALUE;
            }
        }
        return Integer.MAX_VALUE;
    }

    private static void shiftSubtreeTimestamps(Element element, long offsetMs) {
        shiftElementTimestamps(element, offsetMs);
        for (Node n = element.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element) {
                shiftSubtreeTimestamps((Element) n, offsetMs);
            }
        }
    }

    private static void shiftElementTimestamps(Element element, long offsetMs) {
        if (element.hasAttribute("begin")) {
            long ms = parseTimestampMs(element.getAttribute("begin"));
            if (ms >= 0L) {
                element.setAttribute("begin", formatTimestampMs(ms + offsetMs));
            }
        }
        if (element.hasAttribute("end")) {
            long ms = parseTimestampMs(element.getAttribute("end"));
            if (ms >= 0L) {
                element.setAttribute("end", formatTimestampMs(ms + offsetMs));
            }
        }
    }

    private static void normalizeSubtreeAgents(Element element, AgentNormalizer normalizer) {
        normalizeElementAgent(element, normalizer);
        for (Node n = element.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element) {
                normalizeSubtreeAgents((Element) n, normalizer);
            }
        }
    }

    private static void normalizeElementAgent(Element element, AgentNormalizer normalizer) {
        String rawAgent = getAgentAttr(element);
        if (rawAgent.isEmpty()) return;
        String mapped = normalizer.map(rawAgent);
        removeAttributeByLocalName(element, "agent");
        element.setAttributeNS(TTM_NS, "ttm:agent", mapped);
    }

    private static boolean isSegmentWordTimed(Element root, Element body, List<Element> paragraphs) {
        String timing = root.getAttributeNS(APPLE_NS, "timing");
        if (timing.isEmpty()) {
            timing = getAttrByLocalName(root, "timing");
        }
        if (!timing.isEmpty()) return "Word".equalsIgnoreCase(timing);
        for (Element p : paragraphs) {
            if (hasTimedLeadSpan(p)) return true;
        }
        return false;
    }

    private static boolean hasTimedLeadSpan(Element element) {
        for (Node n = element.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element)) continue;
            Element el = (Element) n;
            if (BACKGROUND_ROLE.equals(getRole(el))) continue;
            if ("span".equals(el.getLocalName()) && el.hasAttribute("begin") && el.hasAttribute("end")) {
                return true;
            }
            if (hasTimedLeadSpan(el)) return true;
        }
        return false;
    }

    private static String resolveWritersText(String override, Document doc) {
        if (override != null && !override.trim().isEmpty()) {
            return override.trim();
        }
        String list = extractWritersList(doc);
        return list.isEmpty() ? "" : "Written by: " + list;
    }

    private static long effectiveDurationMs(ParsedSegment seg) {
        if (seg == null) return 0L;
        long dur = Math.max(0L, seg.input.durationMs);
        if (dur > 0L) return dur;
        return Math.max(0L, seg.maxEndMs);
    }

    private static long computeMaxParagraphEndMs(List<Element> paragraphs) {
        long max = 0L;
        for (Element p : paragraphs) {
            max = Math.max(max, computeMaxEndMs(p));
        }
        return max;
    }

    private static long computeMaxEndMs(Element el) {
        long max = 0L;
        if (el.hasAttribute("begin")) {
            long ms = parseTimestampMs(el.getAttribute("begin"));
            if (ms > max) max = ms;
        }
        if (el.hasAttribute("end")) {
            long ms = parseTimestampMs(el.getAttribute("end"));
            if (ms > max) max = ms;
        }
        for (Node n = el.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element) {
                max = Math.max(max, computeMaxEndMs((Element) n));
            }
        }
        return max;
    }

    private static long computeMaxParagraphBeginMs(List<Element> paragraphs) {
        long max = 0L;
        for (Element p : paragraphs) {
            long ms = -1L;
            if (p.hasAttribute("begin")) {
                ms = parseTimestampMs(p.getAttribute("begin"));
            }
            if (ms < 0L) ms = computeMaxBeginMs(p);
            if (ms > max) max = ms;
        }
        return max;
    }

    private static long computeMaxBeginMs(Element el) {
        long max = 0L;
        if (el.hasAttribute("begin")) {
            long ms = parseTimestampMs(el.getAttribute("begin"));
            if (ms > max) max = ms;
        }
        for (Node n = el.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element) {
                max = Math.max(max, computeMaxBeginMs((Element) n));
            }
        }
        return max;
    }

    private static Element findSongwritersElement(Document doc) {
        return findAppleMetaChild(doc, "songwriters");
    }

    private static Element findAppleMetaChild(Document doc, String childName) {
        if (doc == null) return null;
        Element root = doc.getDocumentElement();
        Element head = child(root, "head");
        Element metadata = child(head, "metadata");
        Element appleMeta = child(metadata, "iTunesMetadata");
        return child(appleMeta, childName);
    }

    private static List<Element> collectDirectDivs(Element body) {
        List<Element> divs = new ArrayList<>();
        for (Node n = body.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && "div".equals(n.getLocalName())) {
                divs.add((Element) n);
            }
        }
        return divs;
    }

    private static List<Element> collectParagraphs(Element container) {
        List<Element> out = new ArrayList<>();
        NodeList nodes = container.getElementsByTagNameNS("*", "p");
        for (int i = 0; i < nodes.getLength(); i++) {
            Node item = nodes.item(i);
            if (item instanceof Element) {
                out.add((Element) item);
            }
        }
        return out;
    }

    private static Document parseSafe(String ttml) {
        if (ttml == null || ttml.isEmpty() || ttml.length() > MAX_TTML_LENGTH) return null;
        if (ttml.toUpperCase(Locale.ROOT).contains("<!DOCTYPE")) return null;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            Document doc = builder.parse(new InputSource(new StringReader(ttml)));
            Element root = doc.getDocumentElement();
            return root != null && "tt".equals(root.getLocalName()) ? doc : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Document newDocument() {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            return factory.newDocumentBuilder().newDocument();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String serializeSafe(Document doc, int capacity) {
        try {
            StringWriter writer = new StringWriter(capacity);
            TransformerFactory.newInstance().newTransformer()
                    .transform(new DOMSource(doc), new StreamResult(writer));
            return writer.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Element appendElement(Element parent, String ns, String name) {
        Element el = parent.getOwnerDocument().createElementNS(ns, name);
        parent.appendChild(el);
        return el;
    }

    private static Element child(Element parent, String localName) {
        if (parent == null) return null;
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && localName.equals(n.getLocalName())) {
                return (Element) n;
            }
        }
        return null;
    }

    private static String lineKey(Element paragraph) {
        String key = paragraph.getAttributeNS(APPLE_NS, "key");
        if (!key.isEmpty()) return key;
        return getAttrByLocalName(paragraph, "key");
    }

    private static String getAgentAttr(Element element) {
        String val = element.getAttributeNS(TTM_NS, "agent");
        if (!val.isEmpty()) return val;
        return getAttrByLocalName(element, "agent");
    }

    private static String getRole(Element element) {
        String val = element.getAttributeNS(TTM_NS, "role");
        if (!val.isEmpty()) return val;
        return getAttrByLocalName(element, "role");
    }

    private static String getXmlLang(Element element) {
        String val = element.getAttributeNS(XMLConstants.XML_NS_URI, "lang");
        if (!val.isEmpty()) return val;
        return getAttrByLocalName(element, "lang");
    }

    private static String getXmlId(Element element) {
        String val = element.getAttributeNS(XMLConstants.XML_NS_URI, "id");
        if (!val.isEmpty()) return val;
        return getAttrByLocalName(element, "id");
    }

    private static String getAttrByLocalName(Element element, String localName) {
        NamedNodeMap attrs = element.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Node attr = attrs.item(i);
            if (localName.equals(attr.getLocalName())) {
                String val = attr.getNodeValue();
                return val == null ? "" : val;
            }
        }
        return "";
    }

    private static void removeAttributeByLocalName(Element element, String localName) {
        NamedNodeMap attrs = element.getAttributes();
        List<Node> toRemove = null;
        for (int i = 0; i < attrs.getLength(); i++) {
            Node attr = attrs.item(i);
            if (localName.equals(attr.getLocalName())) {
                if (toRemove == null) toRemove = new ArrayList<>(1);
                toRemove.add(attr);
            }
        }
        if (toRemove != null) {
            for (Node attr : toRemove) {
                if (attr.getNamespaceURI() != null) {
                    element.removeAttributeNS(attr.getNamespaceURI(), attr.getLocalName());
                } else {
                    element.removeAttribute(attr.getNodeName());
                }
            }
        }
    }

    private static final class AgentNormalizer {
        private final Map<String, String> declaredTypes = new HashMap<>();
        private final Map<String, String> localMap = new HashMap<>();
        private final Map<String, String> globalUsedAgents;
        private int nextPerson = 1;
        private int nextOther = 1000;

        AgentNormalizer(Element root, Map<String, String> globalUsedAgents) {
            this.globalUsedAgents = globalUsedAgents;
            Element head = child(root, "head");
            Element metadata = child(head, "metadata");
            if (metadata != null) {
                for (Node n = metadata.getFirstChild(); n != null; n = n.getNextSibling()) {
                    if (n instanceof Element && "agent".equals(n.getLocalName())) {
                        Element el = (Element) n;
                        String id = getXmlId(el);
                        if (!id.isEmpty()) {
                            String type = el.getAttribute("type");
                            declaredTypes.put(id, "other".equalsIgnoreCase(type) ? "other" : "person");
                        }
                    }
                }
            }
        }

        String map(String rawId) {
            String existing = localMap.get(rawId);
            if (existing != null) return existing;

            String type = declaredTypes.get(rawId);
            if (type == null) {
                int num = parseAgentNumber(rawId);
                type = (num >= 1000 && num < Integer.MAX_VALUE) ? "other" : "person";
            }

            String normalized = "other".equals(type)
                    ? "v" + (nextOther++)
                    : "v" + (nextPerson++);
            localMap.put(rawId, normalized);
            globalUsedAgents.putIfAbsent(normalized, type);
            return normalized;
        }
    }

    private static final class EmittedLineInfo {
        final String rawKey;
        final String prefixedKey;
        final String begin;
        final String end;

        EmittedLineInfo(String rawKey, String prefixedKey, String begin, String end) {
            this.rawKey = rawKey;
            this.prefixedKey = prefixedKey;
            this.begin = begin == null ? "" : begin;
            this.end = end == null ? "" : end;
        }
    }

    private static final class AuxTrackMeta {
        final String lang;
        final String type;
        final String automaticallyCreated;

        AuxTrackMeta(String lang, String type, String automaticallyCreated) {
            this.lang = lang == null ? "" : lang;
            this.type = type == null ? "" : type;
            this.automaticallyCreated = automaticallyCreated == null ? "" : automaticallyCreated;
        }
    }

    private static final class ParsedSegment {
        final TrackSegmentInput input;
        final Document doc;
        final Element root;
        final Element body;
        final List<Element> paragraphs;
        final boolean wordTiming;
        final String writersText;
        final Map<String, String> keyMap = new HashMap<>();
        final List<EmittedLineInfo> emittedLines = new ArrayList<>();
        long startOffsetMs;
        long maxEndMs;
        long maxBeginMs;
        String footerKey;

        ParsedSegment(
                TrackSegmentInput input,
                Document doc,
                Element root,
                Element body,
                List<Element> paragraphs,
                boolean wordTiming,
                String writersText) {
            this.input = input;
            this.doc = doc;
            this.root = root;
            this.body = body;
            this.paragraphs = paragraphs;
            this.wordTiming = wordTiming;
            this.writersText = writersText;
        }
    }
}