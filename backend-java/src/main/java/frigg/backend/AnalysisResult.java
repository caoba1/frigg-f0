// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * The per-frame analysis result. Field names and JSON shape mirror the
 * Python reference backend's FrameAnalysisResult (backend/schemas.py),
 * which the frontend depends on:
 * {"pitchHz": number|null, "energy": number, "harmonicEnergy": number,
 *  "detected": boolean, "series": PitchSeries, "error"?: string,
 *  "dummy"?: true, "apDead"?: true}. The top-level pitchHz/detected are
 * the ACF-AMDF-HE series ("aa": AA for short, Carlos's house estimator —
 * his definitive name for the chain, 2026-12-29); "series" is additive
 * (2026-12-29) and carries all three point sets the frontend history
 * shows. The flat fields "pitchAaHz" / "pitchYinHz" / "pitchPeakHz"
 * (number|null, round 2) mirror the three sets at the top level of the
 * result: the frontend (PR #7) reads exactly those names, so both shapes
 * are served and the frontend does not have to change.
 */
public final class AnalysisResult {

    public final Double pitchHz;
    public final double energy;
    public final double harmonicEnergy;
    public final boolean detected;
    public final String error;
    /** True only on the OQ's dummy payload; real results never set it. */
    public final boolean dummy;
    /** The Vigilante's mark (Carlos's decision, 2026-12-29): true only on
     *  a dummy the OQ emits AFTER the {@link Vigilante} has declared the
     *  AP (Audio Processor) dead. Absent (false) on every real result and
     *  on every dummy emitted before the declaration — a merely slow AP
     *  never produces this mark; its late frames are governed by the
     *  WARTER delay rule instead. The mark travels in this result itself,
     *  in the same response as the dummy: there is no new channel. */
    public final boolean apDead;
    /** The three pitch point sets; never null (NONE when unmeasured). */
    public final PitchSeries series;

    public AnalysisResult(Double pitchHz, double energy, double harmonicEnergy,
                          boolean detected, String error, boolean dummy) {
        this(pitchHz, energy, harmonicEnergy, detected, error, dummy,
                PitchSeries.NONE, false);
    }

    public AnalysisResult(Double pitchHz, double energy, double harmonicEnergy,
                          boolean detected, String error, boolean dummy,
                          boolean apDead) {
        this(pitchHz, energy, harmonicEnergy, detected, error, dummy,
                PitchSeries.NONE, apDead);
    }

    public AnalysisResult(Double pitchHz, double energy, double harmonicEnergy,
                          boolean detected, String error, boolean dummy, PitchSeries series) {
        this(pitchHz, energy, harmonicEnergy, detected, error, dummy,
                series, false);
    }

    public AnalysisResult(Double pitchHz, double energy, double harmonicEnergy,
                          boolean detected, String error, boolean dummy,
                          PitchSeries series, boolean apDead) {
        this.pitchHz = pitchHz;
        this.energy = energy;
        this.harmonicEnergy = harmonicEnergy;
        this.detected = detected;
        this.error = error;
        this.dummy = dummy;
        this.apDead = apDead;
        this.series = series;
    }

    public static AnalysisResult error(String message) {
        return new AnalysisResult(null, 0.0, 0.0, false, message, false);
    }

    /** The dummy payload the OQ emits for a frame whose result is late. */
    public static AnalysisResult dummy(double timeoutSeconds) {
        return dummy(timeoutSeconds, false);
    }

    /** The dummy payload, with the Vigilante's mark when the AP's death
     *  has already been declared at emission time. */
    public static AnalysisResult dummy(double timeoutSeconds, boolean apDead) {
        return new AnalysisResult(null, 0.0, 0.0, false,
                "dummy output: frame result did not arrive within "
                        + timeoutSeconds + " s", true, apDead);
    }

    /**
     * A compact, human-readable rendering of what this result says — "lo
     * que el PF quería decir". The WARTER writes this to the log before
     * discarding a late frame (Carlos's decision, 2026-12-29): the delay is
     * measured and the discarded information is preserved in the log.
     */
    public String describe() {
        if (error != null) {
            return "error=" + error;
        }
        return "pitchHz=" + pitchHz + ", energy=" + energy
                + ", harmonicEnergy=" + harmonicEnergy + ", detected=" + detected
                + ", series{" + series.describe() + "}";
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(96);
        sb.append('{');
        sb.append("\"pitchHz\":").append(pitchHz == null ? "null" : Double.toString(pitchHz));
        sb.append(",\"energy\":").append(Double.toString(energy));
        sb.append(",\"harmonicEnergy\":").append(Double.toString(harmonicEnergy));
        sb.append(",\"detected\":").append(detected);
        sb.append(",\"series\":").append(series.toJson());
        sb.append(",\"pitchAaHz\":").append(nullable(series.aa.pitchHz));
        sb.append(",\"pitchYinHz\":").append(nullable(series.yin.pitchHz));
        sb.append(",\"pitchPeakHz\":").append(nullable(series.spectralPeaks.pitchHz));
        if (error != null) {
            sb.append(",\"error\":").append(MiniJson.quote(error));
        }
        if (dummy) {
            sb.append(",\"dummy\":true");
        }
        if (apDead) {
            sb.append(",\"apDead\":true");
        }
        sb.append('}');
        return sb.toString();
    }

    private static String nullable(Double value) {
        return value == null ? "null" : Double.toString(value);
    }
}
