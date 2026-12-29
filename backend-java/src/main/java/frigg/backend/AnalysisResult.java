// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * The per-frame analysis result. Field names and JSON shape mirror the
 * Python reference backend's FrameAnalysisResult (backend/schemas.py),
 * which the frontend depends on:
 * {"pitchHz": number|null, "energy": number, "harmonicEnergy": number,
 *  "detected": boolean, "error"?: string, "dummy"?: true}.
 */
public final class AnalysisResult {

    public final Double pitchHz;
    public final double energy;
    public final double harmonicEnergy;
    public final boolean detected;
    public final String error;
    /** True only on the OQ's dummy payload; real results never set it. */
    public final boolean dummy;

    public AnalysisResult(Double pitchHz, double energy, double harmonicEnergy,
                          boolean detected, String error, boolean dummy) {
        this.pitchHz = pitchHz;
        this.energy = energy;
        this.harmonicEnergy = harmonicEnergy;
        this.detected = detected;
        this.error = error;
        this.dummy = dummy;
    }

    public static AnalysisResult error(String message) {
        return new AnalysisResult(null, 0.0, 0.0, false, message, false);
    }

    /** The dummy payload the OQ emits for a frame whose result is late. */
    public static AnalysisResult dummy(double timeoutSeconds) {
        return new AnalysisResult(null, 0.0, 0.0, false,
                "dummy output: frame result did not arrive within "
                        + timeoutSeconds + " s", true);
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
                + ", harmonicEnergy=" + harmonicEnergy + ", detected=" + detected;
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(96);
        sb.append('{');
        sb.append("\"pitchHz\":").append(pitchHz == null ? "null" : Double.toString(pitchHz));
        sb.append(",\"energy\":").append(Double.toString(energy));
        sb.append(",\"harmonicEnergy\":").append(Double.toString(harmonicEnergy));
        sb.append(",\"detected\":").append(detected);
        if (error != null) {
            sb.append(",\"error\":").append(MiniJson.quote(error));
        }
        if (dummy) {
            sb.append(",\"dummy\":true");
        }
        sb.append('}');
        return sb.toString();
    }
}
