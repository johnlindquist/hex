package anomaly.hex.android.keyboard;

import java.util.Locale;

/**
 * Bounded, self-tunable typing parameters optimized on-device by {@link OnDeviceAutoTuner}
 * via counterfactual replay of local telemetry (undos, retypes, kept autocorrects, and rollover timing).
 * Every field is clamped to a safe range so automatic tuning can never destabilize typing.
 */
public record TypingTuningParams(
        long twoThumbChordMs,
        float sweetSpotRadius,
        float hitboxLmBias,
        int autoReplaceMaxCost,
        int mediumRankMaxCost,
        int splitBeatSingleRank,
        long lastTunedMs,
        int lastReplaySamples,
        int lastScoreBefore,
        int lastScoreAfter) {

    public static final TypingTuningParams DEFAULTS = new TypingTuningParams(
            TwoThumbSpaceDetector.DEFAULT_CHORD_WINDOW_MS,
            0.22f,
            0.20f,
            24,
            46,
            3000,
            0L,
            0,
            0,
            0);

    public TypingTuningParams {
        twoThumbChordMs = clampLong(twoThumbChordMs, 20L, 65L);
        sweetSpotRadius = clampFloat(sweetSpotRadius, 0.14f, 0.34f);
        hitboxLmBias = clampFloat(hitboxLmBias, 0.08f, 0.35f);
        autoReplaceMaxCost = clampInt(autoReplaceMaxCost, 16, 32);
        mediumRankMaxCost = clampInt(mediumRankMaxCost, 32, 54);
        splitBeatSingleRank = clampInt(splitBeatSingleRank, 1000, 6000);
        lastTunedMs = Math.max(0L, lastTunedMs);
        lastReplaySamples = Math.max(0, lastReplaySamples);
    }

    public TypingTuningParams withTwoThumbChordMs(long v) {
        return new TypingTuningParams(v, sweetSpotRadius, hitboxLmBias, autoReplaceMaxCost,
                mediumRankMaxCost, splitBeatSingleRank, lastTunedMs, lastReplaySamples, lastScoreBefore, lastScoreAfter);
    }

    public TypingTuningParams withHitboxLmBias(float v) {
        return new TypingTuningParams(twoThumbChordMs, sweetSpotRadius, v, autoReplaceMaxCost,
                mediumRankMaxCost, splitBeatSingleRank, lastTunedMs, lastReplaySamples, lastScoreBefore, lastScoreAfter);
    }

    public TypingTuningParams withDecoderCutoffs(int maxCost, int medCost, int splitRank) {
        return new TypingTuningParams(twoThumbChordMs, sweetSpotRadius, hitboxLmBias, maxCost,
                medCost, splitRank, lastTunedMs, lastReplaySamples, lastScoreBefore, lastScoreAfter);
    }

    public TypingTuningParams withRunMeta(long nowMs, int samples, int scoreBefore, int scoreAfter) {
        return new TypingTuningParams(twoThumbChordMs, sweetSpotRadius, hitboxLmBias, autoReplaceMaxCost,
                mediumRankMaxCost, splitBeatSingleRank, nowMs, samples, scoreBefore, scoreAfter);
    }

    public String serialize() {
        return String.format(Locale.US, "%d\t%.3f\t%.3f\t%d\t%d\t%d\t%d\t%d\t%d\t%d",
                twoThumbChordMs, sweetSpotRadius, hitboxLmBias, autoReplaceMaxCost,
                mediumRankMaxCost, splitBeatSingleRank, lastTunedMs, lastReplaySamples,
                lastScoreBefore, lastScoreAfter);
    }

    public static TypingTuningParams deserialize(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULTS;
        String[] p = raw.trim().split("\t");
        if (p.length < 6) return DEFAULTS;
        try {
            long chord = Long.parseLong(p[0]);
            float sweet = Float.parseFloat(p[1]);
            float bias = Float.parseFloat(p[2]);
            int maxCost = Integer.parseInt(p[3]);
            int medCost = Integer.parseInt(p[4]);
            int splitRank = Integer.parseInt(p[5]);
            long tunedMs = p.length >= 7 ? Long.parseLong(p[6]) : 0L;
            int samples = p.length >= 8 ? Integer.parseInt(p[7]) : 0;
            int before = p.length >= 9 ? Integer.parseInt(p[8]) : 0;
            int after = p.length >= 10 ? Integer.parseInt(p[9]) : 0;
            return new TypingTuningParams(chord, sweet, bias, maxCost, medCost, splitRank,
                    tunedMs, samples, before, after);
        } catch (NumberFormatException ignored) {
            return DEFAULTS;
        }
    }

    private static int clampInt(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    private static long clampLong(long v, long lo, long hi) { return Math.max(lo, Math.min(hi, v)); }
    private static float clampFloat(float v, float lo, float hi) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return lo;
        return Math.max(lo, Math.min(hi, v));
    }
}
