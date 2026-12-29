// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * The three pitch point sets the frontend history shows (Carlos's fourth
 * round of frontend requirements, 2026-12-29): the spectral peaks set, the
 * YIN set and the backend's own set (autocorrelation with the zero-crossing
 * fallback, the chain that has always fed the top-level "pitchHz"). The
 * frontend radio buttons are 'peak' | 'yin' | 'rnd', mapping to
 * spectralPeaks | yin | own here; only the selected set is coloured, but all
 * three travel in every result so the history can show all three.
 *
 * JSON shape (additive; the pre-existing result fields are untouched):
 * {"own": PitchEstimate, "yin": PitchEstimate, "spectralPeaks": PitchEstimate}
 */
public final class PitchSeries {

    public final PitchEstimate own;
    public final PitchEstimate yin;
    public final PitchEstimate spectralPeaks;

    public PitchSeries(PitchEstimate own, PitchEstimate yin, PitchEstimate spectralPeaks) {
        this.own = own;
        this.yin = yin;
        this.spectralPeaks = spectralPeaks;
    }

    /** No estimate from any method (silence, error and dummy results). */
    public static final PitchSeries NONE =
            new PitchSeries(PitchEstimate.NONE, PitchEstimate.NONE, PitchEstimate.NONE);

    public String describe() {
        return "own=" + own.pitchHz + ", yin=" + yin.pitchHz
                + ", spectralPeaks=" + spectralPeaks.pitchHz;
    }

    public String toJson() {
        return "{\"own\":" + own.toJson()
                + ",\"yin\":" + yin.toJson()
                + ",\"spectralPeaks\":" + spectralPeaks.toJson() + "}";
    }
}
