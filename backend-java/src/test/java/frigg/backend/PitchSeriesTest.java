// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The three pitch point sets (acfZcr / yin / spectralPeaks) the frontend
 * history shows: each method must speak for itself in every result, and
 * the pre-existing top-level fields must keep their old meaning (the
 * ACF-ZCR chain). Before this work the backend served only the ACF-ZCR
 * set; YIN lived
 * only inside aubio in the Python reference, and spectral peaks nowhere.
 */
class PitchSeriesTest {

    private final WavFrameAnalyzer analyzer =
            new WavFrameAnalyzer(TestSupport.config(2.0, 64));

    @Test
    void sineAt440GivesAllThreeSeries() {
        AnalysisResult result = analyzer.analyze(wavSine(44100, 440, 0.5, 0.5), "audio/wav");
        assertNull(result.error);
        assertTrue(result.series.acfZcr.detected);
        assertEquals(440.0, result.series.acfZcr.pitchHz, 3.0);
        assertTrue(result.series.yin.detected);
        assertEquals(440.0, result.series.yin.pitchHz, 3.0);
        assertTrue(result.series.spectralPeaks.detected);
        assertEquals(440.0, result.series.spectralPeaks.pitchHz, 5.0);
        // The top-level fields are still the ACF-ZCR chain, unchanged.
        assertEquals(result.series.acfZcr.pitchHz, result.pitchHz);
        assertTrue(result.detected);
    }

    @Test
    void sineAt220GivesAllThreeSeries() {
        AnalysisResult result = analyzer.analyze(wavSine(44100, 220, 0.5, 0.5), "audio/wav");
        assertNull(result.error);
        assertEquals(220.0, result.series.acfZcr.pitchHz, 3.0);
        assertEquals(220.0, result.series.yin.pitchHz, 3.0);
        assertEquals(220.0, result.series.spectralPeaks.pitchHz, 5.0);
    }

    @Test
    void aRealFrontendSizedFrameGivesAllThreeSeries() {
        // 60 ms at 44.1 kHz: the frame size the frontend actually sends.
        AnalysisResult result = analyzer.analyze(wavSine(44100, 440, 0.06, 0.5), "audio/wav");
        assertNull(result.error);
        assertTrue(result.series.acfZcr.detected, "acfZcr: " + result.series.describe());
        assertTrue(result.series.yin.detected, "yin: " + result.series.describe());
        assertTrue(result.series.spectralPeaks.detected,
                "spectralPeaks: " + result.series.describe());
        assertEquals(440.0, result.series.yin.pitchHz, 4.0);
        assertEquals(440.0, result.series.spectralPeaks.pitchHz, 6.0);
    }

    @Test
    void yinFindsTheFundamentalOfAHarmonicTone() {
        // 150 Hz fundamental with a weaker 300 Hz harmonic: YIN and the
        // ACF-ZCR chain track the period (150), not the strongest partial.
        AnalysisResult result = analyzer.analyze(
                wavHarmonics(44100, 150, 0.5, 0.4, 0.2), "audio/wav");
        assertNull(result.error);
        assertEquals(150.0, result.series.yin.pitchHz, 3.0);
        assertEquals(150.0, result.series.acfZcr.pitchHz, 3.0);
    }

    @Test
    void silenceGivesNoSeries() {
        AnalysisResult result = analyzer.analyze(wavSine(44100, 0, 0.5, 0.0), "audio/wav");
        assertNull(result.error);
        assertFalse(result.series.acfZcr.detected);
        assertFalse(result.series.yin.detected);
        assertFalse(result.series.spectralPeaks.detected);
        assertNull(result.series.yin.pitchHz);
        assertNull(result.series.spectralPeaks.pitchHz);
    }

    @Test
    void belowTheEnergyThresholdNothingIsMeasured() {
        // A real 440 Hz tone, but too quiet to pass the energy gate: like
        // the reference, no method runs at all.
        AnalysisResult result = analyzer.analyze(wavSine(44100, 440, 0.5, 0.005), "audio/wav");
        assertNull(result.error);
        assertFalse(result.detected);
        assertFalse(result.series.acfZcr.detected);
        assertFalse(result.series.yin.detected);
        assertFalse(result.series.spectralPeaks.detected);
    }

    @Test
    void noiseIsNotAPitchForYinOrSpectralPeaks() {
        AnalysisResult result = analyzer.analyze(wavNoise(44100, 0.5, 0.5), "audio/wav");
        assertNull(result.error);
        assertFalse(result.series.yin.detected,
                "YIN must not invent a period for noise: " + result.series.describe());
        assertFalse(result.series.spectralPeaks.detected,
                "no spectral peak stands out of noise: " + result.series.describe());
    }

    @Test
    void seriesTravelInTheJsonWithTheOldFieldsUntouched() {
        AnalysisResult result = analyzer.analyze(wavSine(44100, 440, 0.5, 0.5), "audio/wav");
        String json = result.toJson();
        assertTrue(json.startsWith("{\"pitchHz\":"), json);
        assertTrue(json.contains("\"series\":{\"acfZcr\":{\"pitchHz\":"), json);
        assertTrue(json.contains("\"yin\":{\"pitchHz\":"), json);
        assertTrue(json.contains("\"spectralPeaks\":{\"pitchHz\":"), json);
        assertTrue(json.contains("\"detected\":true"), json);
    }

    @Test
    void flatFieldsMirrorTheSeriesInTheJson() {
        // The frontend (PR #7) reads the three series as flat fields inside
        // the result, with exactly these names; absent means "not served".
        // This backend serves them, always present, number|null.
        AnalysisResult result = analyzer.analyze(wavSine(44100, 440, 0.5, 0.5), "audio/wav");
        String json = result.toJson();
        assertTrue(json.contains("\"pitchAcfZcrHz\":" + result.series.acfZcr.pitchHz), json);
        assertTrue(json.contains("\"pitchYinHz\":" + result.series.yin.pitchHz), json);
        assertTrue(json.contains("\"pitchPeakHz\":" + result.series.spectralPeaks.pitchHz), json);
        // The nested block stays: both shapes are served.
        assertTrue(json.contains("\"series\":{\"acfZcr\":{\"pitchHz\":"), json);
    }

    @Test
    void flatFieldsAreNullWhenNothingIsDetected() {
        String silence = analyzer.analyze(wavSine(44100, 0, 0.5, 0.5), "audio/wav").toJson();
        assertTrue(silence.contains(
                "\"pitchAcfZcrHz\":null,\"pitchYinHz\":null,\"pitchPeakHz\":null"), silence);
        String dummy = AnalysisResult.dummy(2.0).toJson();
        assertTrue(dummy.contains(
                "\"pitchAcfZcrHz\":null,\"pitchYinHz\":null,\"pitchPeakHz\":null"), dummy);
        String error = AnalysisResult.error("boom").toJson();
        assertTrue(error.contains(
                "\"pitchAcfZcrHz\":null,\"pitchYinHz\":null,\"pitchPeakHz\":null"), error);
    }

    @Test
    void dummyAndErrorResultsKeepTheSeriesShape() {
        String dummy = AnalysisResult.dummy(2.0).toJson();
        assertTrue(dummy.contains("\"dummy\":true"), dummy);
        assertTrue(dummy.contains(
                "\"series\":{\"acfZcr\":{\"pitchHz\":null,\"detected\":false},"
                        + "\"yin\":{\"pitchHz\":null,\"detected\":false},"
                        + "\"spectralPeaks\":{\"pitchHz\":null,\"detected\":false}}"), dummy);
        String error = AnalysisResult.error("boom").toJson();
        assertTrue(error.contains("\"series\":{\"acfZcr\":{\"pitchHz\":null"), error);
    }

    @Test
    void detectorsRefuseShortFrames() {
        float[] shortFrame = new float[512];
        assertNull(WavFrameAnalyzer.detectPitchYin(shortFrame, 44100, 80, 1000));
        assertNull(WavFrameAnalyzer.detectPitchSpectralPeaks(shortFrame, 44100, 80, 1000));
    }

    // --- WAV builders -------------------------------------------------

    private static byte[] wavSine(int sampleRate, double freqHz, double seconds,
                                  double amplitude) {
        int n = (int) (sampleRate * seconds);
        double[] samples = new double[n];
        for (int i = 0; i < n; i++) {
            samples[i] = (freqHz == 0) ? 0.0
                    : amplitude * Math.sin(2 * Math.PI * freqHz * i / sampleRate);
        }
        return wavOf(samples);
    }

    private static byte[] wavHarmonics(int sampleRate, double fundamental, double seconds,
                                       double ampFundamental, double ampHarmonic) {
        int n = (int) (sampleRate * seconds);
        double[] samples = new double[n];
        for (int i = 0; i < n; i++) {
            samples[i] = ampFundamental * Math.sin(2 * Math.PI * fundamental * i / sampleRate)
                    + ampHarmonic * Math.sin(2 * Math.PI * 2 * fundamental * i / sampleRate);
        }
        return wavOf(samples);
    }

    private static byte[] wavNoise(int sampleRate, double seconds, double amplitude) {
        int n = (int) (sampleRate * seconds);
        double[] samples = new double[n];
        long state = 0x12345678L; // deterministic LCG, no flakiness
        for (int i = 0; i < n; i++) {
            state = (state * 1103515245L + 12345L) & 0x7fffffffL;
            samples[i] = amplitude * (state / (double) 0x40000000L - 1.0);
        }
        return wavOf(samples);
    }

    private static byte[] wavOf(double[] samples) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeAscii(out, "RIFF");
        writeU32(out, 36 + samples.length * 2);
        writeAscii(out, "WAVE");
        writeAscii(out, "fmt ");
        writeU32(out, 16);
        writeU16(out, 1);
        writeU16(out, 1);
        writeU32(out, 44100);
        writeU32(out, 44100 * 2);
        writeU16(out, 2);
        writeU16(out, 16);
        writeAscii(out, "data");
        writeU32(out, samples.length * 2);
        for (double value : samples) {
            short sample = (short) Math.round(
                    Math.max(-1.0, Math.min(1.0, value)) * 32767);
            out.write(sample & 0xFF);
            out.write((sample >> 8) & 0xFF);
        }
        return out.toByteArray();
    }

    private static void writeAscii(ByteArrayOutputStream out, String text) {
        out.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
    }

    private static void writeU32(ByteArrayOutputStream out, long value) {
        out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt((int) value).array());
    }

    private static void writeU16(ByteArrayOutputStream out, int value) {
        out.writeBytes(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) value).array());
    }

    @Test
    void describeMentionsTheSeries() {
        AnalysisResult result = analyzer.analyze(wavSine(44100, 440, 0.5, 0.5), "audio/wav");
        assertNotNull(result.describe());
        assertTrue(result.describe().contains("yin="), result.describe());
        assertTrue(result.describe().contains("spectralPeaks="), result.describe());
    }
}
