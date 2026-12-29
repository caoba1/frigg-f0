// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * The three pitch point sets the frontend history shows (Carlos's fourth
 * round of frontend requirements, 2026-12-29): the spectral peaks set, the
 * YIN set and the ACF-AMDF-HE set (AA for short: Carlos's house estimator,
 * the chain that has always fed the top-level "pitchHz"; definitive name
 * 2026-12-29, superseding the interim name ACF-ZCR given earlier the same
 * day — it is not called "own"). The frontend
 * radio buttons are 'peak' | 'yin' | 'rnd', mapping to
 * spectralPeaks | yin | aa here; only the selected set is coloured, but
 * all three travel in every result so the history can show all three.
 *
 * JSON shape (additive; the pre-existing result fields are untouched):
 * {"aa": PitchEstimate, "yin": PitchEstimate, "spectralPeaks": PitchEstimate}
 */
public final class PitchSeries {

    public final PitchEstimate aa;
    public final PitchEstimate yin;
    public final PitchEstimate spectralPeaks;

    public PitchSeries(PitchEstimate aa, PitchEstimate yin, PitchEstimate spectralPeaks) {
        this.aa = aa;
        this.yin = yin;
        this.spectralPeaks = spectralPeaks;
    }

    /** No estimate from any method (silence, error and dummy results). */
    public static final PitchSeries NONE =
            new PitchSeries(PitchEstimate.NONE, PitchEstimate.NONE, PitchEstimate.NONE);

    public String describe() {
        return "aa=" + aa.pitchHz + ", yin=" + yin.pitchHz
                + ", spectralPeaks=" + spectralPeaks.pitchHz;
    }

    public String toJson() {
        return "{\"aa\":" + aa.toJson()
                + ",\"yin\":" + yin.toJson()
                + ",\"spectralPeaks\":" + spectralPeaks.toJson() + "}";
    }
}
