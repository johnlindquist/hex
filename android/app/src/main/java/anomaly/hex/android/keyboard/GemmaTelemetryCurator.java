package anomaly.hex.android.keyboard;

import android.content.Context;
import android.os.BatteryManager;
import com.google.ai.edge.litertlm.*;
import java.io.File;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Idle on-device Gemma 4 E2B telemetry curator.
 * Runs at most once every 24 hours while charging (and only when gemma-4-E2B-it.litertlm is installed)
 * to classify recent unresolved autocorrect undos and manual retypes into:
 *   - "keep": valid English word, slang, brand, or proper noun -> whitelisted in keep_words + personal vocab
 *   - "fix":  unambiguous typo -> directly promoted into learned_pairs (after deterministic isSlip validation)
 *   - "ignore": real-word slip, prefix truncation, or ambiguous -> skipped
 * Unloads the LiteRT-LM engine immediately after the single batched prompt finishes.
 */
final class GemmaTelemetryCurator {
    static final String MODEL_FILE = "gemma-4-E2B-it.litertlm";
    static final long MIN_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    static final int MIN_CANDIDATES = 3;
    static final int MAX_CANDIDATES = 24;

    private static final String SYSTEM_PROMPT =
            "You curate mobile keyboard logs. Classify each item strictly as JSON array of objects:\n"
            + "- {\"word\":\"<exact word>\",\"action\":\"keep\"} if word is a valid English word, slang, tech term, brand, or proper noun.\n"
            + "- {\"word\":\"<exact word>\",\"action\":\"fix\",\"to\":\"<intended>\"} ONLY if word is NOT a valid word and is a clear typo of intended.\n"
            + "- {\"word\":\"<exact word>\",\"action\":\"ignore\"} for real-word slips (out->our, love->live), truncations (benchma->benchmark), or ambiguous cases.\n"
            + "Reply with ONLY the JSON array, no prose.";

    record CandidateItem(String word, String observedTarget, String kind, String prevWord) {}
    record Outcome(boolean ran, int candidates, int keptAdded, int fixesAdded) {}

    private GemmaTelemetryCurator() {}

    static boolean isCharging(Context ctx) {
        if (ctx == null) return false;
        try {
            BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
            return bm != null && bm.isCharging();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Filters raw undo & retype cases down to unresolved OOV/unlearned candidates worthy of
     * semantic classification by Gemma 4 (skips words already in the dictionary, kept, or learned).
     */
    static List<CandidateItem> selectCandidates(
            List<CandidateItem> rawItems, WordDictionary dict, PersonalAutocorrectStore store) {
        if (rawItems == null || rawItems.isEmpty()) return List.of();
        LinkedHashMap<String, CandidateItem> dedup = new LinkedHashMap<>();
        for (CandidateItem item : rawItems) {
            if (item == null || item.word() == null) continue;
            String w = item.word().trim();
            String lower = w.toLowerCase(Locale.ROOT);
            if (lower.length() < 3 || lower.length() > 22 || !isPlainLetters(lower)) continue;
            if (dict != null && dict.contains(lower)) continue;
            if (store != null && (store.isKept(lower) || store.lookupLearned(lower) != null)) continue;
            dedup.putIfAbsent(lower, new CandidateItem(w, item.observedTarget(), item.kind(), item.prevWord()));
            if (dedup.size() >= MAX_CANDIDATES) break;
        }
        return new ArrayList<>(dedup.values());
    }

    static String buildPrompt(List<CandidateItem> items) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("Classify these keyboard events:\n");
        for (CandidateItem item : items) {
            sb.append("- word=\"").append(item.word()).append('"');
            if ("undo".equals(item.kind()) && item.observedTarget() != null && !item.observedTarget().isEmpty()) {
                sb.append(" (user undid autocorrect to \"").append(item.observedTarget()).append("\")");
            } else if ("retype".equals(item.kind()) && item.observedTarget() != null && !item.observedTarget().isEmpty()) {
                sb.append(" (user erased and retyped \"").append(item.observedTarget()).append("\")");
            }
            if (item.prevWord() != null && !item.prevWord().isEmpty()) {
                sb.append(" after \"").append(item.prevWord()).append('"');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * Fail-closed parser and applier: rejects hallucinated words not in {@code items},
     * never overrides dictionary words, and requires {@link PersonalAutocorrectStore#isSlip}
     * before promoting any typo fix.
     */
    static Outcome parseAndApply(
            String rawReply, List<CandidateItem> items, WordDictionary dict, PersonalAutocorrectStore store) {
        if (rawReply == null || rawReply.isBlank() || items == null || items.isEmpty() || store == null) {
            return new Outcome(true, items == null ? 0 : items.size(), 0, 0);
        }
        Map<String, CandidateItem> allowed = new HashMap<>();
        for (CandidateItem it : items) {
            allowed.put(it.word().toLowerCase(Locale.ROOT), it);
        }
        String jsonSlice = extractJsonArray(rawReply);
        if (jsonSlice == null) {
            return new Outcome(true, items.size(), 0, 0);
        }
        int keptAdded = 0;
        int fixesAdded = 0;
        try {
            JSONArray arr = new JSONArray(jsonSlice);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String word = obj.optString("word", "").trim();
                String lower = word.toLowerCase(Locale.ROOT);
                CandidateItem orig = allowed.get(lower);
                if (orig == null) continue; // Reject hallucinated words
                if (dict != null && dict.contains(lower)) continue; // Never override known dictionary words

                String action = obj.optString("action", "").trim().toLowerCase(Locale.ROOT);
                if ("keep".equals(action)) {
                    if (!store.isKept(lower)) {
                        store.recordRejected(orig.word(), true);
                        store.recordTypedWord(orig.word());
                        keptAdded++;
                    }
                } else if ("fix".equals(action)) {
                    String to = obj.optString("to", "").trim();
                    if (to.isEmpty() || to.equalsIgnoreCase(lower)) continue;
                    // Deterministic guardrail: must be a genuine slip (not prefix truncation or unrelated rewrite)
                    if (!PersonalAutocorrectStore.isSlip(lower, to)) continue;
                    if (store.promoteLearnedDirect(lower, to)) {
                        fixesAdded++;
                    }
                }
            }
        } catch (Exception ignored) {
            // Malformed JSON fails closed with zero mutations beyond already-validated entries
        }
        return new Outcome(true, items.size(), keptAdded, fixesAdded);
    }

    /**
     * Runs one batched Gemma 4 E2B curation pass if charging, cooldown has elapsed, the local
     * model file is present, and enough unresolved candidates exist. Always closes the engine.
     */
    static Outcome curateIfEligible(
            Context ctx,
            List<CandidateItem> rawItems,
            WordDictionary dict,
            PersonalAutocorrectStore store,
            TypingTelemetryLog log,
            long nowMs) {
        if (ctx == null || store == null) return new Outcome(false, 0, 0, 0);
        long last = store.lastGemmaCuratedMs();
        if (last > 0 && nowMs - last < MIN_INTERVAL_MS) return new Outcome(false, 0, 0, 0);
        if (!isCharging(ctx)) return new Outcome(false, 0, 0, 0);

        Context appCtx = ctx.getApplicationContext();
        File model = new File(appCtx.getNoBackupFilesDir(), MODEL_FILE);
        if (!model.isFile()) return new Outcome(false, 0, 0, 0);

        List<CandidateItem> selected = selectCandidates(rawItems, dict, store);
        if (selected.size() < MIN_CANDIDATES) return new Outcome(false, selected.size(), 0, 0);

        String prompt = buildPrompt(selected);
        String reply;
        try {
            Engine.Companion.setNativeMinLogSeverity(LogSeverity.INFINITY);
            EngineConfig cfg = new EngineConfig(
                    model.getAbsolutePath(),
                    new Backend.CPU(4, null),
                    null, null, 2048, null,
                    appCtx.getCacheDir().getAbsolutePath());
            try (Engine engine = new Engine(cfg)) {
                engine.initialize();
                ConversationConfig cc = new ConversationConfig(
                        Contents.Companion.of(SYSTEM_PROMPT),
                        Collections.emptyList(), Collections.emptyList(),
                        new SamplerConfig(1, 1.0, 0.0, 23), false);
                try (Conversation cv = engine.createConversation(cc)) {
                    Message msg = cv.sendMessage(
                            prompt, Collections.emptyMap(), null, null, null,
                            512, new ThinkingConfig(false), null);
                    StringBuilder sb = new StringBuilder();
                    for (Content x : msg.getContents().getContents()) {
                        if (x instanceof Content.Text t) sb.append(t.getText());
                    }
                    reply = sb.toString();
                }
            }
        } catch (Throwable ignored) {
            return new Outcome(false, selected.size(), 0, 0);
        }

        Outcome out = parseAndApply(reply, selected, dict, store);
        store.setLastGemmaCuratedMs(nowMs);
        if (log != null) {
            log.logCurate(out.candidates(), out.keptAdded(), out.fixesAdded());
        }
        return out;
    }

    private static String extractJsonArray(String raw) {
        int start = raw.indexOf('[');
        int end = raw.lastIndexOf(']');
        if (start < 0 || end <= start) return null;
        return raw.substring(start, end + 1);
    }

    private static boolean isPlainLetters(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 'a' || c > 'z') return false;
        }
        return true;
    }
}
