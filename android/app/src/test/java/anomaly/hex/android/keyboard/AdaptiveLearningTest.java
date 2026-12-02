package anomaly.hex.android.keyboard;

import static org.junit.Assert.*;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.junit.Test;

public final class AdaptiveLearningTest {

    @Test
    public void thumbOffsetAdaptationShiftsHitTestTowardUserDrift() {
        KeyboardLayout layout = new KeyboardLayout(
                390f, false, KeyboardLayout.Layer.LETTERS, KeyboardLayout.FieldKind.TEXT,
                false, true, KeyboardLanguage.EN);
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();

        KeyboardLayout.Key h = layout.keyForChar('h');
        KeyboardLayout.Key j = layout.keyForChar('j');
        assertNotNull(h);
        assertNotNull(j);

        float hCenterX = (h.left() + h.right()) * 0.5f;
        float hCenterY = (h.top() + h.bottom()) * 0.5f;
        float hWidth = h.right() - h.left();
        float hHeight = h.bottom() - h.top();

        // A tap 2dp inside j's left edge geometrically hits 'j'.
        float boundaryTapX = j.hitLeft() + 2.0f;
        float boundaryTapY = hCenterY;
        assertEquals("j", layout.hitTest(boundaryTapX, boundaryTapY).label());
        assertEquals("j", layout.hitTestAdaptive(boundaryTapX, boundaryTapY, store).label());

        // User consistently aims for 'h' with a rightward thumb bias (corrected from 'j' -> 'h').
        for (int i = 0; i < 4; i++) {
            store.recordThumbSample('h', boundaryTapX - hCenterX, 0f, hWidth, hHeight, true);
        }
        float[] off = store.thumbOffset('h');
        assertNotNull(off);
        assertTrue("Expected positive x drift for h, got " + off[0], off[0] > 4f);

        // Now tapping the exact same boundary spot resolves directly to 'h'!
        assertEquals("h", layout.hitTestAdaptive(boundaryTapX, boundaryTapY, store).label());

        // Non-character keys (e.g. Space) always keep exact geometric hit-testing.
        KeyboardLayout.Key space = null;
        for (KeyboardLayout.Key k : layout.keys()) {
            if (k.kind() == KeyboardLayout.KeyKind.SPACE) { space = k; break; }
        }
        assertNotNull(space);
        float sx = (space.left() + space.right()) * 0.5f;
        float sy = (space.top() + space.bottom()) * 0.5f;
        assertEquals(KeyboardLayout.KeyKind.SPACE, layout.hitTestAdaptive(sx, sy, store).kind());
    }

    @Test
    public void retypeTrackerDetectsManualBackspaceAndRetypeSlips() {
        RetypeTracker tracker = new RetypeTracker();

        // 1. User types "thsi", realizes typo before space, backspaces 2 chars, retypes "is" -> "this"
        tracker.recordCharTap('t', 100f, 50f, 100f, 50f, 35f, 47f);
        tracker.recordCharTap('h', 200f, 100f, 200f, 100f, 35f, 47f);
        tracker.recordCharTap('s', 60f, 100f, 60f, 100f, 35f, 47f);
        tracker.recordCharTap('i', 280f, 50f, 280f, 50f, 35f, 47f);

        tracker.onBackspace("hello thsi", false);
        tracker.onBackspace("hello ths", false);
        tracker.recordCharTap('i', 280f, 50f, 280f, 50f, 35f, 47f);
        tracker.recordCharTap('s', 60f, 100f, 60f, 100f, 35f, 47f);

        RetypeTracker.RetypeMatch m1 = tracker.onWordCommitted("this");
        assertNotNull(m1);
        assertEquals("thsi", m1.erased());
        assertEquals("this", m1.retyped());
        assertEquals(4, m1.erasedTaps().size());

        // 2. User types "teh " (with space), backspaces into it, retypes "the"
        tracker.recordCharTap('t', 100f, 50f, 100f, 50f, 35f, 47f);
        tracker.recordCharTap('e', 80f, 50f, 80f, 50f, 35f, 47f);
        tracker.recordCharTap('h', 200f, 100f, 200f, 100f, 35f, 47f);
        assertNull(tracker.onWordCommitted("teh"));
        tracker.onBackspace("teh ", false);
        tracker.onBackspace("teh", false);
        tracker.onBackspace("te", false);
        tracker.recordCharTap('h', 200f, 100f, 200f, 100f, 35f, 47f);
        tracker.recordCharTap('e', 80f, 50f, 80f, 50f, 35f, 47f);
        RetypeTracker.RetypeMatch m2 = tracker.onWordCommitted("the");
        assertNotNull(m2);
        assertEquals("teh", m2.erased());
        assertEquals("the", m2.retyped());

        // 3. Unrelated word change ("cat" -> "dog") must NOT emit a false retype slip
        tracker.onBackspace("my cat", false);
        tracker.onBackspace("my ca", false);
        tracker.onBackspace("my c", false);
        tracker.recordCharTap('d', 100f, 100f, 100f, 100f, 35f, 47f);
        tracker.recordCharTap('o', 300f, 50f, 300f, 50f, 35f, 47f);
        tracker.recordCharTap('g', 160f, 100f, 160f, 100f, 35f, 47f);
        assertNull(tracker.onWordCommitted("dog"));

        // 4. Autocorrect undo resets tracker instead of recording a retype
        tracker.onBackspace("hello world ", true);
        tracker.recordCharTap('w', 50f, 50f, 50f, 50f, 35f, 47f);
        assertNull(tracker.onWordCommitted("word"));
    }

    @Test
    public void typoFixExtractorHandlesSpacebarMissSplitSentences() {
        List<TypoFixExtractor.FixPair> pairs = TypoFixExtractor.extract(
                "Bow do you want to sknthkd?",
                "How do you want to do this?",
                null);
        assertTrue("Expected bow -> how to be extracted despite split word count: " + pairs,
                pairs.stream().anyMatch(p -> p.from().equals("bow") && p.to().equals("how")));
    }

    @Test
    public void personalSlipWeightsLearnFromFirstObservationAndTwoLetterWords() {
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();
        store.recordWordSlips("sk", "do");
        assertEquals(1, store.slipCount('s', 'd'));
        assertEquals(1, store.slipCount('k', 'o'));

        int baseCost = SpatialKeyboardDecoder.spatialSameLengthCost("tbks", "this", 2, null);
        store.recordWordSlips("tbks", "this");
        int adaptedCost = SpatialKeyboardDecoder.spatialSameLengthCost("tbks", "this", 2, store);
        assertTrue("Personal slip should meaningfully reduce cost after 1st observation: base="
                + baseCost + " adapted=" + adaptedCost, adaptedCost <= baseCost - 6);
    }

    @Test
    public void telemetryLogsRetypeAndRawKeyAdaptation() throws Exception {
        File tmp = Files.createTempFile("hex-telem-retype", ".ndjson").toFile();
        tmp.deleteOnExit();
        TypingTelemetryLog log = TypingTelemetryLog.forFile(tmp);
        log.logTap("h", "CHAR", 218f, 100f, 200f, 100f, "j", "LETTERS", 390f);
        log.logRetype("thsi", "this");
        log.flushSync();
        String content = new String(Files.readAllBytes(tmp.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(content.contains("\"rawKey\":\"j\""));
        assertTrue(content.contains("\"ev\":\"retype\""));
        assertTrue(content.contains("\"from\":\"thsi\""));
        assertTrue(content.contains("\"to\":\"this\""));
    }

    @Test
    public void verticalThumbOffsetAdaptsPastEightDpForTopRowDrift() {
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();
        // Simulate real +16dp vertical drift on top-row 'o' (keyHeight=47dp)
        for (int i = 0; i < 20; i++) {
            store.recordThumbSample('o', -5.5f, 16.0f, 35f, 47f, false);
        }
        float[] off = store.thumbOffset('o');
        assertNotNull(off);
        assertTrue("Expected dy to adapt past 8dp clamp toward 13dp, got " + off[1], off[1] > 10.5f && off[1] <= 13.01f);
    }

    @Test
    public void ambiguousRealWordsAndShortTokensAreNotPromotedOrBlacklisted() {
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();
        // Picking We'll / it's / thanksgiving from strip must not create unconditional rewrites
        for (int i = 0; i < 3; i++) {
            store.recordAccepted("well", "We'll");
            store.recordAccepted("its", "it's");
            store.recordAccepted("thanks", "thanksgiving");
        }
        assertNull(store.lookupLearned("well"));
        assertNull(store.lookupLearned("its"));
        assertNull(store.lookupLearned("thanks"));

        // 1-letter "i" is never blacklisted in keepWords
        store.recordRejected("i", true);
        assertFalse(store.isKept("i"));

        // Vowel-less fat-thumb typo "tbks" requires 3 undo backspaces, not 2, before keepWords
        store.recordRejected("tbks", false);
        store.recordRejected("tbks", false);
        assertFalse(store.isKept("tbks"));
    }

    @Test
    public void supplementalDevAndEverydayWordsAreNotAutocorrectedAway() throws Exception {
        WordDictionary dict = WordDictionary.load(new java.io.ByteArrayInputStream(
                "literate\ndec\nsub\ning\nmagic\nbanker\nthe\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        AutocorrectEngine engine = new AutocorrectEngine(
                KeyboardLanguage.EN, dict, PersonalAutocorrectStore.inMemory(), true,
                SystemUserDictionary.Snapshot.EMPTY, true);
        assertNull(engine.correctOnSpace("iterate"));
        assertNull(engine.correctOnSpace("dev"));
        assertNull(engine.correctOnSpace("usb"));
        assertNull(engine.correctOnSpace("subbing"));
        assertNull(engine.correctOnSpace("herdr"));
        assertNull(engine.correctOnSpace("Anker"));
        assertNull(engine.correctOnSpace("Matic"));
    }

    @Test
    public void continuousCoordinateScoringPrefersCloserBorderTap() {
        KeyboardLayout layout = new KeyboardLayout(
                390f, false, KeyboardLayout.Layer.LETTERS, KeyboardLayout.FieldKind.TEXT,
                false, true, KeyboardLanguage.EN);
        KeyboardLayout.Key k = layout.keyForChar('k');
        KeyboardLayout.Key o = layout.keyForChar('o');
        assertNotNull(k);
        assertNotNull(o);
        float kcx = (k.left() + k.right()) * 0.5f, kcy = (k.top() + k.bottom()) * 0.5f;
        float kw = k.right() - k.left(), kh = k.bottom() - k.top();

        // Tap right on the top border of 'k' near 'o' vs dead-center of 'k'
        RetypeTracker.TapSample borderTap = new RetypeTracker.TapSample('k', kcx, k.top() + 1f, kcx, kcy, kw, kh);
        RetypeTracker.TapSample centerTap = new RetypeTracker.TapSample('k', kcx, kcy, kcx, kcy, kw, kh);
        int borderCost = SpatialKeyboardDecoder.coordinateCharCost(borderTap, 'o', layout, null);
        int centerCost = SpatialKeyboardDecoder.coordinateCharCost(centerTap, 'o', layout, null);
        assertTrue("Border tap near 'o' should cost much less than dead-center 'k': border="
                + borderCost + " center=" + centerCost, borderCost > 0 && borderCost + 5 < centerCost);
    }

    @Test
    public void nextLetterWeightsBiasBorderlineTapTowardLikelyContinuation() {
        WordDictionary dict = new WordDictionary(List.of("the", "they", "them", "then", "there", "these", "this"));
        float[] weights = dict.nextLetterWeights("th");
        assertNotNull(weights);
        assertTrue("Expected 'e' to have strong weight after 'th'", weights['e' - 'a'] > 0.8f);
        assertEquals(0f, weights['r' - 'a'], 0.001f);

        KeyboardLayout layout = new KeyboardLayout(
                390f, false, KeyboardLayout.Layer.LETTERS, KeyboardLayout.FieldKind.TEXT,
                false, true, KeyboardLanguage.EN);
        KeyboardLayout.Key e = layout.keyForChar('e');
        KeyboardLayout.Key r = layout.keyForChar('r');
        assertNotNull(e);
        assertNotNull(r);
        // Tap 1dp inside 'r' right next to 'e'
        float tx = r.hitLeft() + 1.0f;
        float ty = (r.top() + r.bottom()) * 0.5f;
        assertEquals("r", layout.hitTest(tx, ty).label());
        assertEquals("e", layout.hitTestAdaptive(tx, ty, null, weights).label());
    }

    @Test
    public void aospGrazeCollapseAndTerminalSpaceNeighborFixesWork() {
        WordDictionary dict = new WordDictionary(List.of("music", "quality", "assets", "animations", "the", "that"));
        List<WordDictionary.Candidate> c1 = SpatialKeyboardDecoder.decode(dict, "musicn", 3);
        assertFalse(c1.isEmpty());
        assertEquals("music", c1.get(0).word());

        List<WordDictionary.Candidate> c2 = SpatialKeyboardDecoder.decode(dict, "qualitym", 3);
        assertFalse(c2.isEmpty());
        assertEquals("quality", c2.get(0).word());

        List<WordDictionary.Candidate> c3 = SpatialKeyboardDecoder.decode(dict, "assssts", 3);
        assertFalse(c3.isEmpty());
        assertEquals("assets", c3.get(0).word());

        List<WordDictionary.Candidate> c4 = SpatialKeyboardDecoder.decode(dict, "animatios", 3);
        assertFalse(c4.isEmpty());
        assertEquals("animations", c4.get(0).word());
    }

    @Test
    public void terminalSpacebarGrazeAndCompoundSlipFixesWork() {
        WordDictionary dict = new WordDictionary(List.of(
                "if", "for", "way", "the", "watching", "recent", "thoughts", "faster", "to", "try", "create", "a"));
        assertEquals("if", SpatialKeyboardDecoder.decode(dict, "ifn", 3).get(0).word());
        assertEquals("for", SpatialKeyboardDecoder.decode(dict, "forn", 3).get(0).word());
        assertEquals("way", SpatialKeyboardDecoder.decode(dict, "wayb", 3).get(0).word());
        assertEquals("the", SpatialKeyboardDecoder.decode(dict, "theb", 3).get(0).word());
        assertEquals("watching", SpatialKeyboardDecoder.decode(dict, "wstchingn", 3).get(0).word());
        assertEquals("recent", SpatialKeyboardDecoder.decode(dict, "rexentn", 3).get(0).word());

        assertEquals("to try", SpatialKeyboardDecoder.splitSpacebarMissForAutocorrect(dict, "tontryb", null));
        assertEquals("create a", SpatialKeyboardDecoder.splitSpacebarMissForAutocorrect(dict, "createbab", null));
    }

    @Test
    public void strictSpacebarSplitterRefusesSpeculativeSplitsOnUnknownWords() {
        WordDictionary dict = new WordDictionary(List.of("grab", "los", "us", "agent", "the", "to", "a"));
        assertNull(SpatialKeyboardDecoder.splitSpacebarMissForAutocorrect(dict, "granola", null));
        assertNull(SpatialKeyboardDecoder.splitSpacebarMissForAutocorrect(dict, "subagent", null));
    }

    @Test
    public void twoLetterRoResolvesToToAndUsSpellingsRankAheadOfUk() throws Exception {
        String fakeList = "the\nof\nand\nto\na\nin\nis\nit\nfor\nor\nbehaviour\nbehavior\nfavourite\n";
        WordDictionary dict = WordDictionary.load(
                new java.io.ByteArrayInputStream(fakeList.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals("to", dict.bestTwoLetterFix("ro"));
        assertEquals("to", dict.bestTwoLetterFix("ot"));
        assertEquals("of", dict.bestTwoLetterFix("fo"));
        assertEquals("is", dict.bestTwoLetterFix("si"));
        assertTrue(dict.contains("favorite"));
        assertTrue(dict.rankOf("favorite") < dict.rankOf("favourite"));
        assertTrue(dict.rankOf("behavior") < dict.rankOf("behaviour"));
    }

    @Test
    public void spatialAutocorrectPrefersExactTwoWordSplitsOverObscureSingleWords() {
        // Build a frequency list where common words are at low rank and obscure words are past rank 3000
        java.util.List<String> words = new java.util.ArrayList<>();
        words.addAll(List.of("the", "of", "and", "to", "a", "in", "for", "up", "did", "set"));
        for (int i = 0; i < 3500; i++) words.add("filler" + i);
        words.addAll(List.of("goethe", "indie", "pubs", "finest"));
        WordDictionary dict = new WordDictionary(words);
        AutocorrectEngine engine = new AutocorrectEngine(
                KeyboardLanguage.EN, dict, PersonalAutocorrectStore.inMemory(), true,
                SystemUserDictionary.Snapshot.EMPTY, true);

        assertEquals("for the", engine.correctOnSpace("forthe").caseMatched());
        assertEquals("I did", engine.correctOnSpace("Indid").caseMatched());
        assertEquals("up a", engine.correctOnSpace("upba").caseMatched());
        assertEquals("to set", engine.correctOnSpace("tonset").caseMatched());
    }
}
