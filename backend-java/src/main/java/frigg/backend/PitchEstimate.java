// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * One pitch estimation method's verdict for a frame: the pitch it found, or
 * "not detected". JSON shape: {"pitchHz": number|null, "detected": boolean}.
 */
public final class PitchEstimate {

    public final Double pitchHz;
    public final boolean detected;

    public PitchEstimate(Double pitchHz) {
        this.pitchHz = pitchHz;
        this.detected = pitchHz != null;
    }

    /** No pitch from this method (below threshold, no reliable estimate). */
    public static final PitchEstimate NONE = new PitchEstimate(null);

    public String toJson() {
        return "{\"pitchHz\":" + (pitchHz == null ? "null" : Double.toString(pitchHz))
                + ",\"detected\":" + detected + "}";
    }
}
