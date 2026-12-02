package anomaly.hex.android.keyboard;

import static org.junit.Assert.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.Test;

public final class OnDeviceAutoTunerTest {

    @Test
    public void singleUndoBlocksBadPairWithoutBlockingBetterReplacement() {
        WordDictionary dict = new WordDictionary(List.of("the", "of", "and", "to", "a", "in", "or", "is", "it", "for", "indie", "did"));
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();
        AutocorrectEngine engine = new AutocorrectEngine(
                KeyboardLanguage.EN, dict, store, true, SystemUserDictionary.Snapshot.EMPTY, true);

        // First spacebar autocorrects "indid" -> "indie" (if indie were low rank) or "ro" -> "to"
        store.recordRejectedPair("ro", "or");
        assertTrue(store.isPairBlocked("ro", "or"));
        assertFalse(store.isPairBlocked("ro", "to"));

        // Blocking "ro" -> "to" skips it rather than repeating the rejected replacement
        store.recordRejectedPair("ro", "to");
        assertNull(engine.correctOnSpace("ro"));
    }

    @Test
    public void singleUndoProtectsCapitalizedOovProperNoun() {
        WordDictionary dict = new WordDictionary(List.of("the", "astral", "bambi"));
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();
        AutocorrectEngine engine = new AutocorrectEngine(
                KeyboardLanguage.EN, dict, store, true, SystemUserDictionary.Snapshot.EMPTY, true);

        var fix = engine.correctOnSpace("Astra");
        assertNotNull(fix);
        assertEquals("Astral", fix.caseMatched());

        // One Backspace undo immediately protects capitalized OOV proper noun "Astra"
        var undone = engine.checkBackspaceUndo("Astral ");
        assertNotNull(undone);
        assertTrue(store.isKept("astra"));
        assertNull(engine.correctOnSpace("Astra"));
    }

    @Test
    public void bigramCoArticulationAndGaussianSigmaAdaptToTapHistory() {
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();
        // Interleave normal 't'->'e' taps near (0, +10) with 'r'->'e' taps shifted to (-4, +3)
        for (int i = 0; i < 20; i++) {
            store.recordThumbSample('t', 'e', 0f, 10f, 38f, 54f, false);
            store.recordThumbSample('h', 'e', 0f, 10f, 38f, 54f, false);
            store.recordThumbSample('r', 'e', -4f, 3f, 38f, 54f, false);
        }
        float[] teOff = store.thumbOffset('t', 'e');
        float[] reOff = store.thumbOffset('r', 'e');
        assertNotNull(teOff);
        assertNotNull(reOff);
        assertTrue("Expected r->e co-articulation to shift dy upward relative to t->e", reOff[1] < teOff[1] - 2.0f);
        assertTrue("Expected r->e co-articulation to shift dx leftward relative to t->e", reOff[0] < teOff[0] - 1.5f);

        float[] tightSig = store.thumbSigma('e', 38f, 54f);
        assertTrue(tightSig[0] >= 38f * 0.16f && tightSig[0] <= 38f * 0.38f);
        assertTrue(tightSig[1] >= 54f * 0.14f && tightSig[1] <= 54f * 0.36f);
    }

    @Test
    public void counterfactualReplayTightensChordWindowLowersBadHitboxBiasAndBackfillsBigrams() throws Exception {
        File tmp = File.createTempFile("hex-tuner-test-", ".ndjson");
        tmp.deleteOnExit();
        try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
            long ts = 1_700_000_000_000L;
            bw.write("{\"ts\":" + ts + ",\"ev\":\"session\",\"pkg\":\"dev.herdr.app\"}\n");
            // 60 fast inter-key CHAR taps (~80ms apart) + 30 adaptive shifts where 6 (20%) are backspaced
            for (int i = 0; i < 60; i++) {
                ts += 80;
                String k = (i % 2 == 0) ? "r" : "e";
                String rawPart = (i < 30) ? ",\"rawKey\":\"w\"" : "";
                bw.write("{\"ts\":" + ts + ",\"ev\":\"tap\",\"key\":\"" + k + "\",\"kind\":\"CHAR\",\"dx\":-3.0,\"dy\":4.0,\"w\":420.0" + rawPart + "}\n");
                if (i < 6) {
                    ts += 40;
                    bw.write("{\"ts\":" + ts + ",\"ev\":\"backspace\"}\n");
                }
            }
            // 10 two-thumb space events where 4 (40%) are immediately backspaced
            for (int i = 0; i < 10; i++) {
                ts += 150;
                bw.write("{\"ts\":" + ts + ",\"ev\":\"space\",\"raw\":\"ho\",\"fix\":\"go\",\"via\":\"two_thumb_autocorrect\"}\n");
                if (i < 4) {
                    ts += 40;
                    bw.write("{\"ts\":" + ts + ",\"ev\":\"backspace\",\"undid\":\"go\",\"restored\":\"ho\"}\n");
                }
            }
            // 20 kept autocorrects so recall gate is exercised
            for (int i = 0; i < 20; i++) {
                ts += 200;
                bw.write("{\"ts\":" + ts + ",\"ev\":\"space\",\"raw\":\"teh\",\"fix\":\"the\",\"via\":\"spacebar_autocorrect\"}\n");
            }
            // Pad to >120 events with clean taps
            for (int i = 0; i < 60; i++) {
                ts += 120;
                bw.write("{\"ts\":" + ts + ",\"ev\":\"tap\",\"key\":\"t\",\"kind\":\"CHAR\",\"dx\":-2.0,\"dy\":5.0,\"w\":420.0}\n");
            }
        }

        WordDictionary dict = new WordDictionary(List.of("the", "to", "go", "of", "and", "in", "for"));
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();
        store.setTuningParams(TypingTuningParams.DEFAULTS.withTwoThumbChordMs(50L).withHitboxLmBias(0.24f));

        OnDeviceAutoTuner.Result res = OnDeviceAutoTuner.runReplay(tmp, dict, store, 1_700_000_999_000L);
        assertTrue(res.ran());
        assertTrue("Expected twoThumbChordMs to tighten from 50ms", res.after().twoThumbChordMs() < 50L);
        assertTrue("Expected hitboxLmBias to decrease on 20% shift backspace rate", res.after().hitboxLmBias() < 0.24f);
        assertTrue("Expected bigram co-articulation offsets to backfill from clean taps", store.bigramOffsetCount() > 0);
        assertEquals(res.after(), TypingTuningParams.deserialize(res.after().serialize()));
    }

    @Test
    public void gemmaCuratorSelectsOnlyUnresolvedOovCandidates() {
        WordDictionary dict = new WordDictionary(List.of("the", "branding", "benchmark"));
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();
        store.recordRejected("herdr", true);
        store.promoteLearnedDirect("teh", "the");

        List<GemmaTelemetryCurator.CandidateItem> raw = List.of(
                new GemmaTelemetryCurator.CandidateItem("the", "teh", "undo", ""),
                new GemmaTelemetryCurator.CandidateItem("herdr", "herd", "undo", ""),
                new GemmaTelemetryCurator.CandidateItem("teh", "the", "retype", ""),
                new GemmaTelemetryCurator.CandidateItem("Bambu", "Bambi", "undo", "my"),
                new GemmaTelemetryCurator.CandidateItem("bambu", "Bambi", "undo", "my"),
                new GemmaTelemetryCurator.CandidateItem("brandkng", "branding", "retype", "for"));
        List<GemmaTelemetryCurator.CandidateItem> selected = GemmaTelemetryCurator.selectCandidates(raw, dict, store);
        assertEquals(2, selected.size());
        assertEquals("Bambu", selected.get(0).word());
        assertEquals("brandkng", selected.get(1).word());
    }

    @Test
    public void gemmaCuratorAppliesValidatedKeepAndFixAndRejectsHallucinationsAndTruncations() {
        WordDictionary dict = new WordDictionary(List.of("the", "branding", "benchmark", "love", "live"));
        PersonalAutocorrectStore store = PersonalAutocorrectStore.inMemory();

        List<GemmaTelemetryCurator.CandidateItem> items = List.of(
                new GemmaTelemetryCurator.CandidateItem("Bambu", "Bambi", "undo", "my"),
                new GemmaTelemetryCurator.CandidateItem("brandkng", "branding", "retype", "our"),
                new GemmaTelemetryCurator.CandidateItem("benchma", "benchmark", "retype", "run"),
                new GemmaTelemetryCurator.CandidateItem("xyzzy", "dog", "retype", "a"));

        String fencedReply = "```json\n[\n"
                + "  {\"word\": \"Bambu\", \"action\": \"keep\"},\n"
                + "  {\"word\": \"brandkng\", \"action\": \"fix\", \"to\": \"branding\"},\n"
                + "  {\"word\": \"benchma\", \"action\": \"fix\", \"to\": \"benchmark\"},\n"
                + "  {\"word\": \"xyzzy\", \"action\": \"fix\", \"to\": \"dog\"},\n"
                + "  {\"word\": \"hallucinated\", \"action\": \"keep\"}\n"
                + "]\n```";

        GemmaTelemetryCurator.Outcome out = GemmaTelemetryCurator.parseAndApply(fencedReply, items, dict, store);
        assertTrue(out.ran());
        assertEquals(1, out.keptAdded());
        assertEquals(1, out.fixesAdded());
        assertTrue(store.isKept("bambu"));
        assertEquals("branding", store.lookupLearned("brandkng"));
        assertNull("Prefix truncation must not be promoted", store.lookupLearned("benchma"));
        assertNull("Unrelated rewrite must be rejected by isSlip", store.lookupLearned("xyzzy"));
        assertFalse("Hallucinated word not in batch must be rejected", store.isKept("hallucinated"));
    }
}
