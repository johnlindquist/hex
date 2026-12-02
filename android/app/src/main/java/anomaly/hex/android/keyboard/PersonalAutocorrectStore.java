package anomaly.hex.android.keyboard;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.*;

/**
 * On-device learning from user-accepted replacements and rejections/undos (iOS TypingLearning parity).
 * Promotes a typo->replacement pair only after MIN_LEARN_COUNT (2) consistent observations,
 * ignores prefix completions, drops contradictory/reversed pairs, and caps at 2,000 entries.
 */
public final class PersonalAutocorrectStore {
    public static final int MIN_LEARN_COUNT = 2;
    public static final int MIN_PERSONAL_WORD_COUNT = 2;
    private static final int MAX_ENTRIES = 2000;
    private static final int MAX_PERSONAL_WORDS = 3000;
    private static final int MAX_BIGRAMS = 2000;
    private static final int MAX_BLOCKED_PAIRS = 1000;
    private static final int MAX_BIGRAM_OFFSETS = 250;
    private static final float DEFAULT_VAR_X = 72.25f; // 8.5 dp^2
    private static final float DEFAULT_VAR_Y = 81.00f; // 9.0 dp^2
    private static final String PREFS = "hex_autocorrect_learn";
    private static final String KEY_LEARNED = "learned_pairs";
    private static final String KEY_PENDING = "pending_pairs";
    private static final String KEY_KEEP = "keep_words";
    private static final String KEY_REJECTS = "reject_counts";
    private static final String KEY_BLOCKED_PAIRS = "blocked_pairs";
    private static final String KEY_WORD_COUNTS = "word_counts";
    private static final String KEY_BIGRAMS = "bigram_counts";
    private static final String KEY_CHAR_SLIPS = "char_slips";
    private static final String KEY_THUMB_OFFSETS = "thumb_offsets";
    private static final String KEY_BIGRAM_OFFSETS = "bigram_offsets";
    private static final String KEY_TUNING_PARAMS = "tuning_params";
    private static final String KEY_LAST_GEMMA_CURATE_MS = "last_gemma_curate_ms";

    private record PendingFix(String replacement, int count) {}
    public record WordUsage(String canonical, int count) {}
    public record ThumbOffset(float dx, float dy, float varX, float varY, int count) {
        public ThumbOffset(float dx, float dy, int count) {
            this(dx, dy, DEFAULT_VAR_X, DEFAULT_VAR_Y, count);
        }
    }
    public record BigramOffset(float dx, float dy, int count) {}

    private final SharedPreferences prefs;
    private final LinkedHashMap<String, String> learned = new LinkedHashMap<>();
    private final LinkedHashMap<String, PendingFix> pending = new LinkedHashMap<>();
    private final LinkedHashSet<String> keepWords = new LinkedHashSet<>();
    private final HashMap<String, Integer> rejectCounts = new HashMap<>();
    private final LinkedHashSet<String> blockedPairs = new LinkedHashSet<>();
    private final LinkedHashMap<String, WordUsage> wordCounts = new LinkedHashMap<>();
    private final LinkedHashMap<String, Integer> bigramCounts = new LinkedHashMap<>();
    private final HashMap<String, Integer> charSlips = new HashMap<>();
    private final HashMap<Character, ThumbOffset> thumbOffsets = new HashMap<>();
    private final LinkedHashMap<String, BigramOffset> bigramOffsets = new LinkedHashMap<>();
    private volatile TypingTuningParams tuningParams = TypingTuningParams.DEFAULTS;
    private volatile long lastGemmaCuratedMs = 0L;

    public PersonalAutocorrectStore(Context ctx) {
        this(ctx == null ? null : ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE));
    }

    PersonalAutocorrectStore(SharedPreferences prefs) {
        this.prefs = prefs;
        load();
    }

    /** In-memory store for unit tests. */
    public static PersonalAutocorrectStore inMemory() { return new PersonalAutocorrectStore((SharedPreferences) null); }

    public synchronized String lookupLearned(String lowerWord) {
        if (lowerWord == null || keepWords.contains(lowerWord)) return null;
        return learned.get(lowerWord);
    }

    /** Returns a learned fix or a 1st-observation pending fix for suggest-only strip display. */
    public synchronized String lookupSuggestion(String lowerWord) {
        if (lowerWord == null || keepWords.contains(lowerWord)) return null;
        String exact = learned.get(lowerWord);
        if (exact != null) return exact;
        PendingFix p = pending.get(lowerWord);
        return p != null ? p.replacement() : null;
    }

    public synchronized boolean isKept(String lowerWord) {
        return lowerWord != null && keepWords.contains(lowerWord);
    }

    /** Records every word the user types so the keyboard adapts to their vocabulary and frequencies over time. */
    public synchronized void recordTypedWord(String word) {
        if (word == null) return;
        String w = word.trim().replace('’', '\'');
        if (w.length() < 2 || w.length() > 24) return;
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c == '\'' && i > 0 && i + 1 < w.length()))) {
                return;
            }
        }
        String lower = w.toLowerCase(Locale.ROOT);
        WordUsage prev = wordCounts.remove(lower);
        int nextCount = prev == null ? 1 : Math.min(100000, prev.count() + 1);
        String canon;
        if (prev == null) {
            canon = w;
        } else if (hasInternalUpper(w)) {
            canon = w; // Preserve camelCase / PascalCase / acronyms like "PostgreSQL", "TypeScript", "FastAPI"
        } else if (hasInternalUpper(prev.canonical())) {
            canon = prev.canonical();
        } else if (w.equals(lower)) {
            canon = lower; // Seen lowercase mid-sentence -> not a mandatory proper noun
        } else {
            canon = prev.canonical();
        }
        wordCounts.put(lower, new WordUsage(canon, nextCount));
        while (wordCounts.size() > MAX_PERSONAL_WORDS) {
            wordCounts.remove(wordCounts.keySet().iterator().next());
        }
        save();
    }

    public synchronized int wordCount(String lowerWord) {
        if (lowerWord == null) return 0;
        WordUsage u = wordCounts.get(lowerWord);
        return u == null ? 0 : u.count();
    }

    public synchronized boolean isPersonalWord(String lowerWord) {
        return lowerWord != null && (keepWords.contains(lowerWord) || wordCount(lowerWord) >= MIN_PERSONAL_WORD_COUNT);
    }

    public synchronized String personalCanonical(String lowerWord) {
        if (lowerWord == null) return null;
        WordUsage u = wordCounts.get(lowerWord);
        return u != null ? u.canonical() : null;
    }

    /** Returns a snapshot of learned personal words (count >= 2) mapped from lower -> canonical spelling. */
    public synchronized Map<String, String> personalVocabularySnapshot() {
        if (wordCounts.isEmpty()) return Map.of();
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (var e : wordCounts.entrySet()) {
            if (e.getValue().count() >= MIN_PERSONAL_WORD_COUNT) {
                out.put(e.getKey(), e.getValue().canonical());
            }
        }
        return out;
    }

    /** Records a personal word-to-word bigram so contextual disambiguation improves with usage. */
    public synchronized void recordBigram(String prevWord, String word) {
        if (prevWord == null || word == null) return;
        String a = prevWord.trim().toLowerCase(Locale.ROOT);
        String b = word.trim().toLowerCase(Locale.ROOT);
        if (a.length() < 2 || b.length() < 2 || a.length() > 24 || b.length() > 24) return;
        String key = a + "\t" + b;
        Integer prev = bigramCounts.remove(key);
        bigramCounts.put(key, prev == null ? 1 : Math.min(10000, prev + 1));
        while (bigramCounts.size() > MAX_BIGRAMS) {
            bigramCounts.remove(bigramCounts.keySet().iterator().next());
        }
        save();
    }

    public synchronized int bigramCount(String prevLower, String wordLower) {
        if (prevLower == null || wordLower == null || prevLower.isEmpty() || wordLower.isEmpty()) return 0;
        Integer c = bigramCounts.get(prevLower + "\t" + wordLower);
        return c == null ? 0 : c;
    }

    /** Records adjacent QWERTY key slips observed when a user accepts a fat-thumb correction. */
    public synchronized void recordWordSlips(String typed, String intended) {
        if (typed == null || intended == null) return;
        String a = typed.trim().toLowerCase(Locale.ROOT);
        String b = intended.trim().toLowerCase(Locale.ROOT);
        if (a.length() != b.length() || a.length() < 2 || a.equals(b)) return;
        boolean changed = false;
        int slips = 0;
        for (int i = 0; i < a.length(); i++) {
            char ca = a.charAt(i), cb = b.charAt(i);
            if (ca == cb) continue;
            if (!WordDictionary.isAdjacentKey(ca, cb)) return; // Not a clean adjacent-key slip
            slips++;
            if (slips > 4) return;
        }
        for (int i = 0; i < a.length(); i++) {
            char ca = a.charAt(i), cb = b.charAt(i);
            if (ca == cb) continue;
            String key = ca + ":" + cb;
            charSlips.put(key, Math.min(1000, charSlips.getOrDefault(key, 0) + 1));
            changed = true;
        }
        if (changed) save();
    }

    public synchronized int slipCount(char typed, char intended) {
        Integer c = charSlips.get(typed + ":" + intended);
        return c == null ? 0 : c;
    }

    /**
     * Updates the per-key thumb landing offset EMA (in dp relative to the geometric key center).
     * Corrections (where we know the tap aimed at {@code intendedKey}) learn faster than clean taps.
     */
    public TypingTuningParams tuningParams() {
        return tuningParams;
    }

    public synchronized void setTuningParams(TypingTuningParams params) {
        if (params == null) return;
        this.tuningParams = params;
        save();
    }

    public long lastGemmaCuratedMs() {
        return lastGemmaCuratedMs;
    }

    public synchronized void setLastGemmaCuratedMs(long ms) {
        this.lastGemmaCuratedMs = Math.max(0L, ms);
        save();
    }

    /**
     * Directly promotes a verified typo -> replacement pair (e.g. from the on-device Gemma 4
     * idle telemetry curator) without requiring a second manual sighting, while still enforcing
     * prefix-completion, ambiguous-word, and oscillation guards.
     */
    public synchronized boolean promoteLearnedDirect(String typed, String replacement) {
        if (typed == null || replacement == null) return false;
        String key = typed.trim().toLowerCase(Locale.ROOT);
        String val = replacement.trim();
        String valLower = val.toLowerCase(Locale.ROOT);
        if (key.length() < 2 || val.isEmpty() || key.equals(valLower)) return false;
        if (valLower.startsWith(key) || AMBIGUOUS_REAL_WORDS.contains(key)) return false;
        if (key.equalsIgnoreCase(learned.get(valLower))) return false;
        if (isPairBlocked(key, valLower)) return false;
        keepWords.remove(key);
        rejectCounts.remove(key);
        pending.remove(key);
        learned.remove(key);
        learned.put(key, val);
        while (learned.size() > MAX_ENTRIES) learned.remove(learned.keySet().iterator().next());
        recordWordSlips(key, valLower);
        save();
        return true;
    }

    public synchronized void recordThumbSample(
            char intendedKey, float dxDp, float dyDp, float keyWidthDp, float keyHeightDp, boolean fromCorrection) {
        recordThumbSample((char) 0, intendedKey, dxDp, dyDp, keyWidthDp, keyHeightDp, fromCorrection);
    }

    /**
     * Updates the per-key 2D Gaussian (mean dx/dy + exponential moving variance) and optional
     * bigram co-articulation offset (prevKey -> intendedKey) in dp relative to the key center.
     * Corrections (where we know the tap aimed at {@code intendedKey}) learn faster than clean taps.
     */
    public synchronized void recordThumbSample(
            char prevKey, char intendedKey, float dxDp, float dyDp, float keyWidthDp, float keyHeightDp, boolean fromCorrection) {
        char k = Character.toLowerCase(intendedKey);
        if (k < 'a' || k > 'z' || keyWidthDp <= 0f || keyHeightDp <= 0f) return;
        if (Math.abs(dxDp) > keyWidthDp * 1.15f || Math.abs(dyDp) > keyHeightDp * 1.05f) return;

        float sampleMaxX = keyWidthDp * 0.65f;
        float sampleMaxY = keyHeightDp * 0.70f;
        float sx = Math.max(-sampleMaxX, Math.min(sampleMaxX, dxDp));
        float sy = Math.max(-sampleMaxY, Math.min(sampleMaxY, dyDp));

        float maxX = Math.min(12.0f, keyWidthDp * 0.38f);
        float maxY = Math.min(13.0f, keyHeightDp * 0.32f);

        ThumbOffset prev = thumbOffsets.get(k);
        float alpha = fromCorrection ? 0.24f : 0.10f;
        float nextDx, nextDy, nextVarX, nextVarY;
        int nextCount;
        if (prev == null) {
            nextDx = sx * (fromCorrection ? 0.6f : 0.4f);
            nextDy = sy * (fromCorrection ? 0.6f : 0.4f);
            nextVarX = DEFAULT_VAR_X;
            nextVarY = DEFAULT_VAR_Y;
            nextCount = fromCorrection ? 2 : 1;
        } else {
            float diffX = sx - prev.dx();
            float diffY = sy - prev.dy();
            nextDx = prev.dx() + alpha * diffX;
            nextDy = prev.dy() + alpha * diffY;
            float vAlpha = fromCorrection ? 0.12f : 0.06f;
            nextVarX = Math.max(16f, Math.min(256f, prev.varX() + vAlpha * (diffX * diffX - prev.varX())));
            nextVarY = Math.max(16f, Math.min(324f, prev.varY() + vAlpha * (diffY * diffY - prev.varY())));
            nextCount = Math.min(10000, prev.count() + (fromCorrection ? 2 : 1));
        }
        nextDx = Math.max(-maxX, Math.min(maxX, nextDx));
        nextDy = Math.max(-maxY, Math.min(maxY, nextDy));
        thumbOffsets.put(k, new ThumbOffset(nextDx, nextDy, nextVarX, nextVarY, nextCount));

        // Co-articulation delta: learn how landing on `k` shifts relative to `k`'s mean when preceded by `prevKey`.
        char pk = Character.toLowerCase(prevKey);
        if (pk >= 'a' && pk <= 'z') {
            String bKey = pk + "" + k;
            float relX = Math.max(-9.0f, Math.min(9.0f, sx - nextDx));
            float relY = Math.max(-9.0f, Math.min(9.0f, sy - nextDy));
            BigramOffset prevBo = bigramOffsets.remove(bKey);
            float bAlpha = fromCorrection ? 0.22f : 0.12f;
            BigramOffset nextBo;
            if (prevBo == null) {
                nextBo = new BigramOffset(relX * 0.4f, relY * 0.4f, fromCorrection ? 2 : 1);
            } else {
                float bdx = Math.max(-9.0f, Math.min(9.0f, prevBo.dx() + bAlpha * (relX - prevBo.dx())));
                float bdy = Math.max(-9.0f, Math.min(9.0f, prevBo.dy() + bAlpha * (relY - prevBo.dy())));
                nextBo = new BigramOffset(bdx, bdy, Math.min(5000, prevBo.count() + (fromCorrection ? 2 : 1)));
            }
            bigramOffsets.put(bKey, nextBo);
            while (bigramOffsets.size() > MAX_BIGRAM_OFFSETS) {
                bigramOffsets.remove(bigramOffsets.keySet().iterator().next());
            }
        }
        save();
    }

    /** Returns the ramp-in-scaled (dx, dy) offset in dp for a letter key, or null if untrained. */
    public synchronized float[] thumbOffset(char key) {
        return thumbOffset((char) 0, key);
    }

    /** Returns the combined per-key + bigram co-articulation (dx, dy) offset in dp, or null if untrained. */
    public synchronized float[] thumbOffset(char prevKey, char key) {
        char k = Character.toLowerCase(key);
        ThumbOffset o = thumbOffsets.get(k);
        if (o == null || o.count() <= 0) return null;
        float scale = Math.min(1.0f, o.count() / 4.0f);
        float dx = o.dx() * scale;
        float dy = o.dy() * scale;
        char pk = Character.toLowerCase(prevKey);
        if (pk >= 'a' && pk <= 'z') {
            BigramOffset bo = bigramOffsets.get(pk + "" + k);
            if (bo != null && bo.count() >= 3) {
                float bScale = Math.min(1.0f, (bo.count() - 2) / 12.0f);
                dx += bo.dx() * bScale;
                dy += bo.dy() * bScale;
            }
        }
        return new float[] { dx, dy };
    }

    /**
     * Returns learned per-key Gaussian standard deviations (sigmaX, sigmaY) in dp, smoothly blended
     * from geometric key size prior so Mahalanobis scoring adapts to narrow vs wide touch spread.
     */
    public synchronized float[] thumbSigma(char key, float keyWidthDp, float keyHeightDp) {
        float priorX = Math.max(6.0f, keyWidthDp * 0.25f);
        float priorY = Math.max(6.5f, keyHeightDp * 0.22f);
        char k = Character.toLowerCase(key);
        ThumbOffset o = thumbOffsets.get(k);
        if (o == null || o.count() < 5) return new float[] { priorX, priorY };
        float w = Math.min(1.0f, (o.count() - 4) / 20.0f);
        float sx = (float) Math.sqrt(Math.max(16f, o.varX()));
        float sy = (float) Math.sqrt(Math.max(16f, o.varY()));
        float outX = priorX * (1f - w) + sx * w;
        float outY = priorY * (1f - w) + sy * w;
        outX = Math.max(keyWidthDp * 0.16f, Math.min(keyWidthDp * 0.38f, outX));
        outY = Math.max(keyHeightDp * 0.14f, Math.min(keyHeightDp * 0.36f, outY));
        return new float[] { outX, outY };
    }

    public synchronized int thumbOffsetKeyCount() {
        return thumbOffsets.size();
    }

    public synchronized int bigramOffsetCount() {
        return bigramOffsets.size();
    }

    private static boolean hasInternalUpper(String w) {
        for (int i = 1; i < w.length(); i++) {
            char c = w.charAt(i);
            if (c >= 'A' && c <= 'Z') return true;
        }
        return false;
    }

    /**
     * Decides whether {@code typed} was plausibly a slip of {@code intended} (iOS TypingLearning.isSlip parity),
     * preventing unrelated word changes ("Sunda" -> "Saturday", "cat" -> "dog") from teaching false fixes.
     * Allows: same word with apostrophe/case ("Im" -> "I'm"), or both >= 2 letters starting alike
     * with weighted QWERTY edit cost <= max(1.0, intended.length / 4.0) where adjacent keys,
     * accent differences, transpositions, and doubled letters cost 0.5.
     */
    public static boolean isSlip(String typed, String intended) {
        if (typed == null || intended == null) return false;
        String aRaw = typed.trim().toLowerCase(Locale.ROOT).replace('’', '\'');
        String bRaw = intended.trim().toLowerCase(Locale.ROOT).replace('’', '\'');
        if (aRaw.isEmpty() || bRaw.isEmpty()) return false;
        if (aRaw.equals(bRaw)) return !typed.trim().equals(intended.trim());
        String aNoApos = aRaw.replace("'", "");
        String bNoApos = bRaw.replace("'", "");
        if (aNoApos.equals(bNoApos)) return true; // e.g. "Im" -> "I'm", "dont" -> "don't"
        // Allow 2-word spacebar-miss retypes (e.g. "upba" -> "up a", "tontryb" -> "to try", "forthe" -> "for the")
        int sp = bNoApos.indexOf(' ');
        if (sp > 0 && sp == bNoApos.lastIndexOf(' ') && sp + 1 < bNoApos.length() && aNoApos.indexOf(' ') < 0) {
            String joined = bNoApos.substring(0, sp) + bNoApos.substring(sp + 1);
            if (aNoApos.equals(joined)) return true;
            if (aNoApos.length() >= joined.length() && aNoApos.length() <= joined.length() + 2
                    && slipCost(aNoApos, joined) <= 2.0) {
                return true;
            }
        }
        if (aNoApos.length() < 2 || bNoApos.length() < 2) return false;
        char a0 = aNoApos.charAt(0), b0 = bNoApos.charAt(0);
        char a1 = aNoApos.charAt(1), b1 = bNoApos.charAt(1);
        if (!(nearKey(a0, b0) || a0 == b1 || a1 == b0)) return false;
        double limit = Math.max(1.0, bNoApos.length() / 4.0);
        return slipCost(aNoApos, bNoApos) <= limit;
    }

    private static boolean nearKey(char x, char y) {
        if (x == y) return true;
        if (baseChar(x) == baseChar(y)) return true;
        return WordDictionary.keyDistanceSq(x, y) <= 2.56f;
    }

    private static char baseChar(char c) {
        String s = java.text.Normalizer.normalize(String.valueOf(c), java.text.Normalizer.Form.NFD);
        return s.isEmpty() ? c : s.charAt(0);
    }

    private static double slipCost(String a, String b) {
        int la = a.length(), lb = b.length();
        double[][] d = new double[la + 1][lb + 1];
        for (int i = 1; i <= la; i++) d[i][0] = d[i - 1][0] + (i > 1 && a.charAt(i - 1) == a.charAt(i - 2) ? 0.5 : 1.0);
        for (int j = 1; j <= lb; j++) d[0][j] = d[0][j - 1] + (j > 1 && b.charAt(j - 1) == b.charAt(j - 2) ? 0.5 : 1.0);
        for (int i = 1; i <= la; i++) {
            for (int j = 1; j <= lb; j++) {
                char ca = a.charAt(i - 1), cb = b.charAt(j - 1);
                double sub = ca == cb ? 0.0 : (nearKey(ca, cb) ? 0.5 : 1.0);
                double delStep = i > 1 && ca == a.charAt(i - 2) ? 0.5 : 1.0;
                double insStep = j > 1 && cb == b.charAt(j - 2) ? 0.5 : 1.0;
                double cost = Math.min(d[i - 1][j - 1] + sub, Math.min(d[i - 1][j] + delStep, d[i][j - 1] + insStep));
                if (i > 1 && j > 1 && ca == b.charAt(j - 2) && a.charAt(i - 2) == cb) {
                    cost = Math.min(cost, d[i - 2][j - 2] + 0.5);
                }
                d[i][j] = cost;
            }
        }
        return d[la][lb];
    }

    /**
     * Records a word erased and retyped in its place (iOS TypingJournal.didFinish parity):
     * teaches only when the erased word was plausibly a slip of the replacement, never a change of mind.
     */
    public synchronized void recordRetyped(String erased, String replacement) {
        if (!isSlip(erased, replacement)) return;
        recordAccepted(erased, replacement);
    }

    /** Common valid words that must never be promoted into unconditional auto-replacements. */
    private static final Set<String> AMBIGUOUS_REAL_WORDS = Set.of(
            "ill", "id", "were", "wed", "well", "its", "lets", "hell", "shell",
            "he", "she", "we", "in", "is", "it", "on", "or", "as", "at", "to",
            "of", "so", "do", "go", "no", "up", "by", "my", "me", "us", "an", "am"
    );

    private static boolean hasVowel(String w) {
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y') return true;
        }
        return false;
    }

    /**
     * Records a user-accepted replacement (deliberate suggestion pick).
     * Requires MIN_LEARN_COUNT (2) consistent observations; ignores prefix completions and
     * drops contradictory or reversed pairs.
     */
    public synchronized void recordAccepted(String typed, String replacement) {
        if (typed == null || replacement == null) return;
        String key = typed.trim().toLowerCase(Locale.ROOT);
        String val = replacement.trim();
        String valLower = val.toLowerCase(Locale.ROOT);
        if (key.length() < 2 || val.isEmpty() || key.equals(valLower)) return;
        // Ignore prefix completions (e.g. typing "repla" -> picking "replace" is a completion, not a typo).
        if (valLower.startsWith(key)) return;
        // Never turn ambiguous real English words ("well", "were", "its", "ill") into unconditional rewrites.
        if (AMBIGUOUS_REAL_WORDS.contains(key)) return;
        // If user previously fixed the reverse direction (valLower -> key), drop both to avoid oscillation.
        if (key.equalsIgnoreCase(learned.get(valLower))) {
            learned.remove(valLower);
            pending.remove(valLower);
            pending.remove(key);
            save();
            return;
        }
        keepWords.remove(key);
        rejectCounts.remove(key);
        recordWordSlips(key, valLower);

        String existing = learned.get(key);
        if (existing != null) {
            if (!existing.equalsIgnoreCase(val)) {
                // Contradictory replacement: demote from auto-replace and restart pending count.
                learned.remove(key);
                pending.put(key, new PendingFix(val, 1));
            } else if (val.equals(valLower)) {
                // Prefer lowercase spelling when seen mid-sentence.
                learned.put(key, valLower);
            }
            save();
            return;
        }

        PendingFix prev = pending.get(key);
        if (prev != null && prev.replacement.equalsIgnoreCase(val)) {
            int nextCount = prev.count + 1;
            String bestSpelling = val.equals(valLower) ? valLower : prev.replacement;
            if (nextCount >= MIN_LEARN_COUNT) {
                pending.remove(key);
                learned.remove(key);
                learned.put(key, bestSpelling);
                while (learned.size() > MAX_ENTRIES) learned.remove(learned.keySet().iterator().next());
            } else {
                pending.put(key, new PendingFix(bestSpelling, nextCount));
            }
        } else {
            pending.remove(key);
            pending.put(key, new PendingFix(val, 1));
            while (pending.size() > MAX_ENTRIES) pending.remove(pending.keySet().iterator().next());
        }
        save();
    }

    /**
     * Records a specific autocorrect replacement that the user undid (e.g. "ro" -> "or",
     * "granola" -> "grab los") so that exact bad swap is never repeated, while still allowing
     * better replacements (e.g. "ro" -> "to") to work and be learned.
     */
    public synchronized void recordRejectedPair(String typed, String rejectedReplacement) {
        if (typed == null || rejectedReplacement == null) return;
        String k = typed.trim().toLowerCase(Locale.ROOT);
        String v = rejectedReplacement.trim().toLowerCase(Locale.ROOT);
        if (k.length() < 2 || v.isEmpty() || k.equals(v)) return;
        String pair = k + "\t" + v;
        blockedPairs.remove(pair);
        blockedPairs.add(pair);
        while (blockedPairs.size() > MAX_BLOCKED_PAIRS) {
            blockedPairs.remove(blockedPairs.iterator().next());
        }
        if (v.equalsIgnoreCase(learned.get(k))) {
            learned.remove(k);
        }
        PendingFix pf = pending.get(k);
        if (pf != null && pf.replacement.equalsIgnoreCase(v)) {
            pending.remove(k);
        }
        save();
    }

    public synchronized boolean isPairBlocked(String typedLower, String candidateLower) {
        if (typedLower == null || candidateLower == null) return false;
        return blockedPairs.contains(typedLower.toLowerCase(Locale.ROOT) + "\t" + candidateLower.toLowerCase(Locale.ROOT));
    }

    /** User rejected an autocorrection (1 explicit Slot 0 verbatim tap, 1 undo on a capitalized proper noun, or 2+ Backspace undos -> keep). */
    public synchronized void recordRejected(String typed, boolean explicitVerbatim) {
        if (typed == null) return;
        String raw = typed.trim();
        String key = raw.toLowerCase(Locale.ROOT);
        if (key.isEmpty()) return;
        learned.remove(key);
        // Never blacklist 1-letter tokens like "i" from autocorrecting to "I".
        if (key.length() < 2) {
            save();
            return;
        }
        // Protect capitalized OOV proper nouns ("Astra", "Bambu", "Herdr") on the very first undo.
        boolean titleCasedProperNoun = !explicitVerbatim
                && raw.length() >= 3
                && Character.isUpperCase(raw.charAt(0))
                && raw.substring(1).equals(key.substring(1))
                && hasVowel(key);
        int threshold = titleCasedProperNoun ? 1 : ((!explicitVerbatim && !hasVowel(key)) ? 3 : 2);
        int count = rejectCounts.getOrDefault(key, 0) + (explicitVerbatim ? threshold : 1);
        if (count >= threshold) {
            keepWords.remove(key);
            keepWords.add(key);
            while (keepWords.size() > MAX_ENTRIES) keepWords.remove(keepWords.iterator().next());
            rejectCounts.remove(key);
        } else {
            rejectCounts.put(key, count);
        }
        save();
    }

    private void load() {
        if (prefs == null) return;
        String pairs = prefs.getString(KEY_LEARNED, "");
        if (pairs != null && !pairs.isEmpty()) {
            for (String line : pairs.split("\n")) {
                int tab = line.indexOf('\t');
                if (tab > 0 && tab + 1 < line.length()) {
                    learned.put(line.substring(0, tab), line.substring(tab + 1));
                }
            }
        }
        String pend = prefs.getString(KEY_PENDING, "");
        if (pend != null && !pend.isEmpty()) {
            for (String line : pend.split("\n")) {
                String[] parts = line.split("\t", 3);
                if (parts.length == 3) {
                    try { pending.put(parts[0], new PendingFix(parts[1], Integer.parseInt(parts[2]))); }
                    catch (NumberFormatException ignored) {}
                }
            }
        }
        String kept = prefs.getString(KEY_KEEP, "");
        if (kept != null && !kept.isEmpty()) {
            for (String w : kept.split("\n")) if (!w.isEmpty()) keepWords.add(w);
        }
        String rej = prefs.getString(KEY_REJECTS, "");
        if (rej != null && !rej.isEmpty()) {
            for (String line : rej.split("\n")) {
                int tab = line.indexOf('\t');
                if (tab > 0 && tab + 1 < line.length()) {
                    try { rejectCounts.put(line.substring(0, tab), Integer.parseInt(line.substring(tab + 1))); }
                    catch (NumberFormatException ignored) {}
                }
            }
        }
        String wc = prefs.getString(KEY_WORD_COUNTS, "");
        if (wc != null && !wc.isEmpty()) {
            for (String line : wc.split("\n")) {
                String[] parts = line.split("\t", 3);
                if (parts.length == 3) {
                    try { wordCounts.put(parts[0], new WordUsage(parts[1], Integer.parseInt(parts[2]))); }
                    catch (NumberFormatException ignored) {}
                }
            }
        }
        String bg = prefs.getString(KEY_BIGRAMS, "");
        if (bg != null && !bg.isEmpty()) {
            for (String line : bg.split("\n")) {
                String[] parts = line.split("\t", 3);
                if (parts.length == 3) {
                    try { bigramCounts.put(parts[0] + "\t" + parts[1], Integer.parseInt(parts[2])); }
                    catch (NumberFormatException ignored) {}
                }
            }
        }
        String sl = prefs.getString(KEY_CHAR_SLIPS, "");
        if (sl != null && !sl.isEmpty()) {
            for (String line : sl.split("\n")) {
                int tab = line.indexOf('\t');
                if (tab > 0 && tab + 1 < line.length()) {
                    try { charSlips.put(line.substring(0, tab), Integer.parseInt(line.substring(tab + 1))); }
                    catch (NumberFormatException ignored) {}
                }
            }
        }
        String bp = prefs.getString(KEY_BLOCKED_PAIRS, "");
        if (bp != null && !bp.isEmpty()) {
            for (String line : bp.split("\n")) {
                if (line.indexOf('\t') > 0) blockedPairs.add(line);
            }
        }
        String to = prefs.getString(KEY_THUMB_OFFSETS, "");
        if (to != null && !to.isEmpty()) {
            for (String line : to.split("\n")) {
                String[] parts = line.split("\t", 6);
                if (parts.length >= 4 && parts[0].length() == 1) {
                    try {
                        float dx = Float.parseFloat(parts[1]);
                        float dy = Float.parseFloat(parts[2]);
                        int cnt = Integer.parseInt(parts[3]);
                        float vx = parts.length >= 6 ? Float.parseFloat(parts[4]) : DEFAULT_VAR_X;
                        float vy = parts.length >= 6 ? Float.parseFloat(parts[5]) : DEFAULT_VAR_Y;
                        thumbOffsets.put(parts[0].charAt(0), new ThumbOffset(dx, dy, vx, vy, cnt));
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        String bo = prefs.getString(KEY_BIGRAM_OFFSETS, "");
        if (bo != null && !bo.isEmpty()) {
            for (String line : bo.split("\n")) {
                String[] parts = line.split("\t", 4);
                if (parts.length == 4 && parts[0].length() == 2) {
                    try {
                        bigramOffsets.put(parts[0], new BigramOffset(
                                Float.parseFloat(parts[1]), Float.parseFloat(parts[2]), Integer.parseInt(parts[3])));
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        tuningParams = TypingTuningParams.deserialize(prefs.getString(KEY_TUNING_PARAMS, ""));
        lastGemmaCuratedMs = Math.max(0L, prefs.getLong(KEY_LAST_GEMMA_CURATE_MS, 0L));
        if (sanitizeLoadedData()) save();
    }

    /** Prunes stale prefix completions, ambiguous real-word overrides, and 1-char keep entries on load. */
    private boolean sanitizeLoadedData() {
        boolean changed = false;
        Iterator<Map.Entry<String, String>> it = learned.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> e = it.next();
            String k = e.getKey(), v = e.getValue().toLowerCase(Locale.ROOT);
            if (k.length() < 2 || v.startsWith(k) || AMBIGUOUS_REAL_WORDS.contains(k)) {
                it.remove();
                changed = true;
            }
        }
        Iterator<Map.Entry<String, PendingFix>> pit = pending.entrySet().iterator();
        while (pit.hasNext()) {
            Map.Entry<String, PendingFix> e = pit.next();
            String k = e.getKey(), v = e.getValue().replacement().toLowerCase(Locale.ROOT);
            if (k.length() < 2 || v.startsWith(k) || AMBIGUOUS_REAL_WORDS.contains(k)) {
                pit.remove();
                changed = true;
            }
        }
        Iterator<String> kit = keepWords.iterator();
        while (kit.hasNext()) {
            if (kit.next().length() < 2) {
                kit.remove();
                changed = true;
            }
        }
        return changed;
    }

    private void save() {
        if (prefs == null) return;
        StringBuilder sbLearned = new StringBuilder();
        for (var e : learned.entrySet()) sbLearned.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        StringBuilder sbPending = new StringBuilder();
        for (var e : pending.entrySet()) sbPending.append(e.getKey()).append('\t').append(e.getValue().replacement).append('\t').append(e.getValue().count).append('\n');
        StringBuilder sbKeep = new StringBuilder();
        for (String w : keepWords) sbKeep.append(w).append('\n');
        StringBuilder sbRej = new StringBuilder();
        for (var e : rejectCounts.entrySet()) sbRej.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        StringBuilder sbWc = new StringBuilder();
        for (var e : wordCounts.entrySet()) sbWc.append(e.getKey()).append('\t').append(e.getValue().canonical()).append('\t').append(e.getValue().count()).append('\n');
        StringBuilder sbBg = new StringBuilder();
        for (var e : bigramCounts.entrySet()) sbBg.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        StringBuilder sbSl = new StringBuilder();
        for (var e : charSlips.entrySet()) sbSl.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        StringBuilder sbBp = new StringBuilder();
        for (String bp : blockedPairs) sbBp.append(bp).append('\n');
        StringBuilder sbTo = new StringBuilder();
        for (var e : thumbOffsets.entrySet()) {
            ThumbOffset o = e.getValue();
            sbTo.append(e.getKey()).append('\t')
                    .append(String.format(Locale.ROOT, "%.2f", o.dx())).append('\t')
                    .append(String.format(Locale.ROOT, "%.2f", o.dy())).append('\t')
                    .append(o.count()).append('\t')
                    .append(String.format(Locale.ROOT, "%.1f", o.varX())).append('\t')
                    .append(String.format(Locale.ROOT, "%.1f", o.varY())).append('\n');
        }
        StringBuilder sbBo = new StringBuilder();
        for (var e : bigramOffsets.entrySet()) {
            BigramOffset bo = e.getValue();
            sbBo.append(e.getKey()).append('\t')
                    .append(String.format(Locale.ROOT, "%.2f", bo.dx())).append('\t')
                    .append(String.format(Locale.ROOT, "%.2f", bo.dy())).append('\t')
                    .append(bo.count()).append('\n');
        }
        prefs.edit()
                .putString(KEY_LEARNED, sbLearned.toString())
                .putString(KEY_PENDING, sbPending.toString())
                .putString(KEY_KEEP, sbKeep.toString())
                .putString(KEY_REJECTS, sbRej.toString())
                .putString(KEY_BLOCKED_PAIRS, sbBp.toString())
                .putString(KEY_WORD_COUNTS, sbWc.toString())
                .putString(KEY_BIGRAMS, sbBg.toString())
                .putString(KEY_CHAR_SLIPS, sbSl.toString())
                .putString(KEY_THUMB_OFFSETS, sbTo.toString())
                .putString(KEY_BIGRAM_OFFSETS, sbBo.toString())
                .putString(KEY_TUNING_PARAMS, tuningParams.serialize())
                .putLong(KEY_LAST_GEMMA_CURATE_MS, lastGemmaCuratedMs)
                .apply();
    }
}
