package anomaly.hex.android.keyboard;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Pure-Java on-device counterfactual replay optimizer.
 * Runs at most once every 12 hours on a low-priority background thread when the keyboard hides,
 * replaying recent local telemetry (undos, retypes, kept autocorrects, two-thumb rollovers,
 * and adaptive hitbox shifts) to tune {@link TypingTuningParams} without external ML or cloud calls.
 */
public final class OnDeviceAutoTuner {
    static final long MIN_INTERVAL_MS = 12L * 60L * 60L * 1000L;
    private static final int MAX_TAIL_LINES = 6000;
    private static final int MIN_EVENTS_TO_TUNE = 120;
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    public record Result(
            boolean ran,
            int eventsRead,
            int keptCount,
            int undoCount,
            int retypeCount,
            int scoreBefore,
            int scoreAfter,
            TypingTuningParams before,
            TypingTuningParams after) {}

    private record WordCase(String raw, String expected, String prevWord) {}

    private OnDeviceAutoTuner() {}

    /**
     * Triggers an asynchronous background replay if at least {@link #MIN_INTERVAL_MS} has elapsed
     * since the last tuning run (or if Gemma idle curation is eligible while charging) and no run is in flight.
     */
    public static void maybeRunAsync(
            File telemetryFile, WordDictionary dict, PersonalAutocorrectStore store, TypingTelemetryLog log) {
        maybeRunAsync(null, telemetryFile, dict, store, log);
    }

    public static void maybeRunAsync(
            Context ctx, File telemetryFile, WordDictionary dict, PersonalAutocorrectStore store, TypingTelemetryLog log) {
        if (telemetryFile == null || dict == null || store == null || !telemetryFile.isFile()) return;
        long now = System.currentTimeMillis();
        long lastTune = store.tuningParams().lastTunedMs();
        boolean tuneDue = lastTune == 0 || now - lastTune >= MIN_INTERVAL_MS;
        long lastCurate = store.lastGemmaCuratedMs();
        boolean curateDue = ctx != null
                && (lastCurate == 0 || now - lastCurate >= GemmaTelemetryCurator.MIN_INTERVAL_MS)
                && GemmaTelemetryCurator.isCharging(ctx);
        if (!tuneDue && !curateDue) return;
        if (!RUNNING.compareAndSet(false, true)) return;
        Context appCtx = ctx == null ? null : ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                if (tuneDue) {
                    Result r = runReplay(telemetryFile, dict, store, now);
                    if (r.ran() && log != null) {
                        log.logTune(r.eventsRead(), r.scoreBefore(), r.scoreAfter(),
                                r.after().twoThumbChordMs(), r.after().hitboxLmBias(),
                                r.after().autoReplaceMaxCost(), r.after().mediumRankMaxCost(),
                                r.after().splitBeatSingleRank());
                    }
                }
                if (curateDue) {
                    List<GemmaTelemetryCurator.CandidateItem> candidates = extractCurationCandidates(telemetryFile);
                    GemmaTelemetryCurator.curateIfEligible(appCtx, candidates, dict, store, log, now);
                }
            } catch (Throwable ignored) {
                // Never disrupt IME lifecycle
            } finally {
                RUNNING.set(false);
            }
        }, "hex-auto-tuner");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Extracts recent undo and retype items from telemetry for Gemma 4 semantic curation. */
    static List<GemmaTelemetryCurator.CandidateItem> extractCurationCandidates(File telemetryFile) {
        List<JSONObject> events = readTailEvents(telemetryFile, MAX_TAIL_LINES);
        List<GemmaTelemetryCurator.CandidateItem> out = new ArrayList<>();
        String prevWord = "";
        for (JSONObject e : events) {
            String ev = e.optString("ev", "");
            if ("session".equals(ev)) {
                prevWord = "";
            } else if ("space".equals(ev)) {
                String fix = e.optString("fix", "");
                String raw = e.optString("raw", "");
                if (!fix.isEmpty()) prevWord = fix;
                else if (!raw.isEmpty()) prevWord = raw;
            } else if ("backspace".equals(ev)) {
                String undid = e.optString("undid", "");
                String restored = e.optString("restored", "");
                if (!undid.isEmpty() && !restored.isEmpty()) {
                    out.add(new GemmaTelemetryCurator.CandidateItem(restored, undid, "undo", prevWord));
                }
            } else if ("retype".equals(ev)) {
                String from = e.optString("from", "");
                String to = e.optString("to", "");
                if (!from.isEmpty() && !to.isEmpty()) {
                    out.add(new GemmaTelemetryCurator.CandidateItem(from, to, "retype", prevWord));
                }
            }
        }
        return out;
    }

    /** Synchronous replay entry point (also directly callable from JVM unit tests). */
    public static Result runReplay(
            File telemetryFile, WordDictionary dict, PersonalAutocorrectStore store, long nowMs) {
        TypingTuningParams before = store.tuningParams();
        if (telemetryFile == null || !telemetryFile.isFile() || dict == null || dict.size() == 0) {
            return new Result(false, 0, 0, 0, 0, 0, 0, before, before);
        }
        List<JSONObject> events = readTailEvents(telemetryFile, MAX_TAIL_LINES);
        if (events.size() < MIN_EVENTS_TO_TUNE) {
            return new Result(false, events.size(), 0, 0, 0, 0, 0, before, before);
        }

        List<WordCase> kept = new ArrayList<>();
        List<WordCase> undos = new ArrayList<>();
        List<WordCase> retypes = new ArrayList<>();
        List<Long> interKeyDts = new ArrayList<>();

        int twoThumbTotal = 0, twoThumbBs = 0;
        int adaptiveTotal = 0, adaptiveBs = 0;
        String prevCommittedWord = "";
        long prevCharTs = -1L;
        char prevTapChar = 0;
        boolean backfillBigrams = store.bigramOffsetCount() < 30;
        int backfilled = 0;

        for (int i = 0; i < events.size(); i++) {
            JSONObject e = events.get(i);
            String ev = e.optString("ev", "");
            if ("session".equals(ev)) {
                prevCommittedWord = "";
                prevCharTs = -1L;
                prevTapChar = 0;
            } else if ("tap".equals(ev) && "CHAR".equals(e.optString("kind", ""))) {
                long ts = e.optLong("ts", -1L);
                if (prevCharTs > 0 && ts > prevCharTs && ts - prevCharTs < 400L) {
                    interKeyDts.add(ts - prevCharTs);
                }
                prevCharTs = ts;

                String key = e.optString("key", "").toLowerCase(Locale.ROOT);
                String rawKey = e.optString("rawKey", "");
                boolean nextBs = hasUpcomingBackspace(events, i, 2);
                if (!rawKey.isEmpty()) {
                    adaptiveTotal++;
                    if (nextBs) adaptiveBs++;
                }
                if (key.length() == 1 && key.charAt(0) >= 'a' && key.charAt(0) <= 'z') {
                    char ch = key.charAt(0);
                    if (backfillBigrams && !nextBs && prevTapChar >= 'a' && prevTapChar <= 'z'
                            && e.has("dx") && e.has("dy") && backfilled < 1200) {
                        float dx = (float) e.optDouble("dx", 0.0);
                        float dy = (float) e.optDouble("dy", 0.0);
                        float kbW = (float) e.optDouble("w", 412.0);
                        float kw = Math.max(24f, kbW / 10.4f);
                        float kh = 54f;
                        store.recordThumbSample(prevTapChar, ch, dx, dy, kw, kh, false);
                        backfilled++;
                    }
                    prevTapChar = ch;
                } else {
                    prevTapChar = 0;
                }
            } else if ("space".equals(ev)) {
                prevCharTs = -1L;
                prevTapChar = 0;
                String via = e.optString("via", "");
                String raw = e.optString("raw", "");
                String fix = e.optString("fix", "");
                boolean undoneSoon = hasUpcomingUndo(events, i, 2);
                if (via.contains("two_thumb")) {
                    twoThumbTotal++;
                    if (hasUpcomingBackspace(events, i, 2)) twoThumbBs++;
                }
                if (!raw.isEmpty() && !fix.isEmpty()
                        && ("spacebar_autocorrect".equals(via) || "two_thumb_autocorrect".equals(via))) {
                    if (!undoneSoon) {
                        kept.add(new WordCase(raw, fix, prevCommittedWord));
                    }
                    prevCommittedWord = fix;
                } else if (!raw.isEmpty()) {
                    prevCommittedWord = raw;
                }
            } else if ("backspace".equals(ev)) {
                prevCharTs = -1L;
                prevTapChar = 0;
                String undid = e.optString("undid", "");
                String restored = e.optString("restored", "");
                if (!undid.isEmpty() && !restored.isEmpty()) {
                    undos.add(new WordCase(restored, undid, prevCommittedWord));
                }
            } else if ("retype".equals(ev)) {
                String from = e.optString("from", "");
                String to = e.optString("to", "");
                if (!from.isEmpty() && !to.isEmpty()) {
                    retypes.add(new WordCase(from, to, prevCommittedWord));
                }
            }
        }

        TypingTuningParams current = before;

        // 1. Tune two-thumb chord window from observed rollover timing & false-trigger rate
        if (twoThumbTotal >= 6) {
            double falseRate = (double) twoThumbBs / twoThumbTotal;
            long targetChord = current.twoThumbChordMs();
            if (falseRate > 0.15) {
                long tightened = targetChord - 5L;
                if (interKeyDts.size() >= 50) {
                    Collections.sort(interKeyDts);
                    long p5 = interKeyDts.get((int) (interKeyDts.size() * 0.05));
                    tightened = Math.min(tightened, Math.round(p5 * 0.42));
                }
                current = current.withTwoThumbChordMs(tightened);
            } else if (twoThumbTotal >= 10 && falseRate < 0.04 && targetChord < 40L) {
                current = current.withTwoThumbChordMs(targetChord + 3L);
            }
        }

        // 2. Tune adaptive hitbox LM bias from observed adaptive-shift backspace rate
        if (adaptiveTotal >= 25) {
            double bsRate = (double) adaptiveBs / adaptiveTotal;
            if (bsRate > 0.10) {
                current = current.withHitboxLmBias(current.hitboxLmBias() - 0.03f);
            } else if (adaptiveTotal >= 40 && bsRate < 0.04) {
                current = current.withHitboxLmBias(current.hitboxLmBias() + 0.02f);
            }
        }

        // 3. Counterfactual coordinate descent over decoder cutoffs
        AutocorrectEngine replayEngine = new AutocorrectEngine(
                KeyboardLanguage.EN, dict, store, false, SystemUserDictionary.Snapshot.EMPTY, true);
        int scoreBefore = evaluate(replayEngine, current, kept, undos, retypes, true);
        int bestScore = scoreBefore;
        TypingTuningParams bestParams = current;

        int[] maxCostGrid = {18, 21, 24, 27, 30};
        int[] medCostGrid = {36, 41, 46, 50};
        int[] splitRankGrid = {1500, 2200, 3000, 4200};

        for (int pass = 0; pass < 2; pass++) {
            for (int mc : maxCostGrid) {
                TypingTuningParams cand = bestParams.withDecoderCutoffs(
                        mc, bestParams.mediumRankMaxCost(), bestParams.splitBeatSingleRank());
                int sc = evaluate(replayEngine, cand, kept, undos, retypes, false);
                if (sc < bestScore) { bestScore = sc; bestParams = cand; }
            }
            for (int med : medCostGrid) {
                TypingTuningParams cand = bestParams.withDecoderCutoffs(
                        bestParams.autoReplaceMaxCost(), med, bestParams.splitBeatSingleRank());
                int sc = evaluate(replayEngine, cand, kept, undos, retypes, false);
                if (sc < bestScore) { bestScore = sc; bestParams = cand; }
            }
            for (int sr : splitRankGrid) {
                TypingTuningParams cand = bestParams.withDecoderCutoffs(
                        bestParams.autoReplaceMaxCost(), bestParams.mediumRankMaxCost(), sr);
                int sc = evaluate(replayEngine, cand, kept, undos, retypes, false);
                if (sc < bestScore) { bestScore = sc; bestParams = cand; }
            }
        }

        int totalCases = kept.size() + undos.size() + retypes.size();
        TypingTuningParams finalParams = bestParams.withRunMeta(nowMs, totalCases, scoreBefore, bestScore);
        store.setTuningParams(finalParams);
        return new Result(true, events.size(), kept.size(), undos.size(), retypes.size(),
                scoreBefore, bestScore, before, finalParams);
    }

    /**
     * Lower score is better: penalizes reproduced undos (3x), unfixed retypes (2x), and lost kept fixes (4x).
     * Rejects any candidate that drops below 94% kept-autocorrect recall.
     */
    private static int evaluate(
            AutocorrectEngine engine,
            TypingTuningParams params,
            List<WordCase> kept,
            List<WordCase> undos,
            List<WordCase> retypes,
            boolean isBaseline) {
        engine.setTuningParamsOverride(params);
        int keptPreserved = 0;
        for (WordCase c : kept) {
            String ctx = c.prevWord().isEmpty() ? c.raw() : c.prevWord() + " " + c.raw();
            var fix = engine.correctOnSpace(ctx, List.of());
            if (fix != null && fix.caseMatched().equalsIgnoreCase(c.expected())) {
                keptPreserved++;
            }
        }
        int lostKept = kept.size() - keptPreserved;
        if (!isBaseline && kept.size() >= 10 && keptPreserved < (int) Math.floor(kept.size() * 0.94)) {
            return Integer.MAX_VALUE / 2;
        }
        int reproducedUndos = 0;
        for (WordCase c : undos) {
            String ctx = c.prevWord().isEmpty() ? c.raw() : c.prevWord() + " " + c.raw();
            var fix = engine.correctOnSpace(ctx, List.of());
            if (fix != null && fix.caseMatched().equalsIgnoreCase(c.expected())) {
                reproducedUndos++;
            }
        }
        int unfixedRetypes = 0;
        for (WordCase c : retypes) {
            String ctx = c.prevWord().isEmpty() ? c.raw() : c.prevWord() + " " + c.raw();
            var fix = engine.correctOnSpace(ctx, List.of());
            if (fix == null || !fix.caseMatched().equalsIgnoreCase(c.expected())) {
                unfixedRetypes++;
            }
        }
        return reproducedUndos * 3 + unfixedRetypes * 2 + lostKept * 4;
    }

    private static boolean hasUpcomingBackspace(List<JSONObject> events, int idx, int lookahead) {
        int end = Math.min(events.size(), idx + 1 + lookahead);
        for (int j = idx + 1; j < end; j++) {
            if ("backspace".equals(events.get(j).optString("ev", ""))) return true;
        }
        return false;
    }

    private static boolean hasUpcomingUndo(List<JSONObject> events, int idx, int lookahead) {
        int end = Math.min(events.size(), idx + 1 + lookahead);
        for (int j = idx + 1; j < end; j++) {
            JSONObject e = events.get(j);
            if ("backspace".equals(e.optString("ev", "")) && !e.optString("undid", "").isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static List<JSONObject> readTailEvents(File file, int maxLines) {
        ArrayDeque<String> ring = new ArrayDeque<>(maxLines + 1);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                if (ring.size() == maxLines) ring.removeFirst();
                ring.addLast(line);
            }
        } catch (IOException ignored) {
            return List.of();
        }
        List<JSONObject> out = new ArrayList<>(ring.size());
        for (String s : ring) {
            try {
                out.add(new JSONObject(s));
            } catch (JSONException ignored) {}
        }
        return out;
    }
}
