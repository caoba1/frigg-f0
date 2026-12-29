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

/** The WAV analyzer must behave like the Python reference backend. */
class WavFrameAnalyzerTest {

    private final WavFrameAnalyzer analyzer =
            new WavFrameAnalyzer(TestSupport.config(2.0, 64));

    /** Builds a 16-bit mono WAV in memory: a sine at freqHz, or silence. */
    private static byte[] wavSine(int sampleRate, double freqHz, double seconds,
                                  double amplitude) {
        int n = (int) (sampleRate * seconds);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeAscii(out, "RIFF");
        writeU32(out, 36 + n * 2);
        writeAscii(out, "WAVE");
        writeAscii(out, "fmt ");
        writeU32(out, 16);
        writeU16(out, 1);          // PCM
        writeU16(out, 1);          // mono
        writeU32(out, sampleRate);
        writeU32(out, sampleRate * 2);
        writeU16(out, 2);          // block align
        writeU16(out, 16);         // bits per sample
        writeAscii(out, "data");
        writeU32(out, n * 2);
        for (int i = 0; i < n; i++) {
            double value = (freqHz == 0) ? 0.0
                    : amplitude * Math.sin(2 * Math.PI * freqHz * i / sampleRate);
            short sample = (short) Math.round(value * 32767);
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
    void sineAt440HzIsDetectedLikeTheReference() {
        AnalysisResult result = analyzer.analyze(wavSine(44100, 440, 0.5, 0.5), "audio/wav");
        assertNull(result.error);
        assertTrue(result.detected);
        assertNotNull(result.pitchHz);
        assertEquals(440.0, result.pitchHz, 3.0);
        assertTrue(result.energy > 0.1, "energy should be well above the threshold");
        assertEquals(0.5, result.harmonicEnergy);
        assertFalse(result.dummy);
    }

    @Test
    void silenceIsNotDetected() {
        AnalysisResult result = analyzer.analyze(wavSine(44100, 0, 0.5, 0.0), "audio/wav");
        assertNull(result.error);
        assertFalse(result.detected);
        assertNull(result.pitchHz);
        assertEquals(0.0, result.energy, 1e-9);
    }

    @Test
    void nonWavBytesReportTheReferenceError() {
        AnalysisResult result = analyzer.analyze(
                "this is not audio".getBytes(StandardCharsets.UTF_8), "audio/wav");
        assertNotNull(result.error);
        assertTrue(result.error.contains("Processing failed"), result.error);
        assertFalse(result.detected);
    }

    @Test
    void unsupportedFiletypeReportsTheReferenceError() {
        AnalysisResult result = analyzer.analyze(wavSine(44100, 440, 0.1, 0.5), "audio/webm");
        assertNotNull(result.error);
        assertTrue(result.error.contains("Only WAV format supported"), result.error);
    }
}
