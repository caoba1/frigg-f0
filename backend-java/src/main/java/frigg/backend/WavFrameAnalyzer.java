// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.nio.charset.StandardCharsets;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * WAV frame analysis, a Java port of the Python reference behavior
 * (backend/audio_processor.py, analyze_audio_frame): RMS energy, then pitch
 * by autocorrelation with a zero-crossing fallback, gated by the energy
 * threshold. The Python YIN path depends on aubio, which has no counterpart
 * here; when aubio is absent the Python code falls back to exactly this
 * autocorrelation path, so behavior matches that configuration.
 *
 * Like the reference, this analyzer never throws: failures are reported in
 * the result's "error" field, with the same messages.
 */
public final class WavFrameAnalyzer implements FrameAnalyzer {

    private static final Logger LOG = Logger.getLogger(WavFrameAnalyzer.class.getName());

    private final PipelineConfig config;

    public WavFrameAnalyzer(PipelineConfig config) {
        this.config = config;
    }

    @Override
    public AnalysisResult analyze(byte[] data, String filetype) {
        try {
            if (filetype == null || !filetype.toLowerCase().contains("wav")) {
                // TODO: webm support, as in the Python reference.
                throw new IllegalArgumentException("Only WAV format supported currently");
            }
            DecodedWav wav = decodeWav(data);
            float[] samples = wav.samples;
            if (samples.length == 0) {
                return new AnalysisResult(null, 0.0, 0.0, false, "Empty audio data", false);
            }
            double energy = calculateEnergy(samples);
            Double pitch = null;
            if (energy >= config.energyThreshold) {
                pitch = detectPitchAutocorrelation(samples, wav.sampleRate,
                        config.minPitchHz, config.maxPitchHz);
                if (pitch == null) {
                    pitch = detectPitchZeroCrossing(samples, wav.sampleRate);
                }
            }
            boolean detected = pitch != null;
            // harmonicEnergy mirrors the Python reference's documented DUMMY
            // placeholder (calculate_harmonic_energy): 0.5 when a pitch was
            // detected, 0.0 otherwise, until a real measurement replaces it.
            double harmonicEnergy = detected ? 0.5 : 0.0;
            return new AnalysisResult(pitch, round(energy, 6), harmonicEnergy,
                    detected, null, false);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Frame analysis failed: " + e.getMessage(), e);
            return AnalysisResult.error("Processing failed: " + e.getMessage());
        }
    }

    static double calculateEnergy(float[] samples) {
        if (samples.length == 0) {
            return 0.0;
        }
        double sum = 0.0;
        for (float s : samples) {
            sum += (double) s * s;
        }
        return Math.sqrt(sum / samples.length);
    }

    /**
     * Autocorrelation pitch detection, ported from
     * _detect_pitch_autocorrelation_py. Only the lags the reference actually
     * searches are computed, which is equivalent but avoids the full
     * O(n^2) correlation.
     */
    static Double detectPitchAutocorrelation(float[] samples, int sampleRate,
                                             int minFreq, int maxFreq) {
        if (samples.length < 2048) {
            return null;
        }
        int windowSize = Math.min(samples.length, sampleRate);
        int offset = samples.length - windowSize;
        double mean = 0.0;
        for (int i = offset; i < samples.length; i++) {
            mean += samples[i];
        }
        mean /= windowSize;
        double[] window = new double[windowSize];
        for (int i = 0; i < windowSize; i++) {
            window[i] = samples[offset + i] - mean;
        }

        int minLag = sampleRate / maxFreq;
        int maxLag = sampleRate / minFreq;
        int regionEnd = Math.max(minLag + 100, maxLag);
        if (regionEnd - minLag < 2) {
            return null;
        }
        double[] region = new double[regionEnd - minLag];
        double regionMax = Double.NEGATIVE_INFINITY;
        for (int lag = minLag; lag < regionEnd; lag++) {
            double acc = 0.0;
            for (int i = 0; i + lag < windowSize; i++) {
                acc += window[i] * window[i + lag];
            }
            region[lag - minLag] = acc;
            regionMax = Math.max(regionMax, acc);
        }

        int period = -1;
        for (int i = 1; i < region.length - 1; i++) {
            if (region[i] > region[i - 1] && region[i] > region[i + 1]
                    && region[i] > 0.3 * regionMax) {
                period = i + minLag;
                break;
            }
        }
        if (period <= 0) {
            return null;
        }
        double frequency = (double) sampleRate / period;
        if (minFreq <= frequency && frequency <= maxFreq) {
            return round(frequency, 2);
        }
        return null;
    }

    /** Zero-crossing pitch detection, ported from the Python reference. */
    static Double detectPitchZeroCrossing(float[] samples, int sampleRate) {
        if (samples.length < 1000) {
            return null;
        }
        int[] crossings = new int[samples.length];
        int count = 0;
        for (int i = 1; i < samples.length; i++) {
            boolean prevNegative = samples[i - 1] < 0;
            boolean curNegative = samples[i] < 0;
            if (prevNegative != curNegative) {
                crossings[count++] = i - 1;
            }
        }
        if (count < 4) {
            return null;
        }
        int used = Math.min(count, 10);
        double[] periods = new double[used - 1];
        for (int i = 0; i < used - 1; i++) {
            periods[i] = crossings[i + 1] - crossings[i];
        }
        java.util.Arrays.sort(periods);
        double avgPeriod = periods[periods.length / 2];
        if (avgPeriod == 0 || avgPeriod < 10) {
            return null;
        }
        double frequency = sampleRate / avgPeriod;
        if (80 <= frequency && frequency <= 1000) {
            return round(frequency, 2);
        }
        return null;
    }

    private record DecodedWav(float[] samples, int sampleRate) {
    }

    /**
     * Decodes a PCM WAV (8/16/32-bit samples, mono or stereo), mirroring the
     * Python reference's decode_wav_from_bytes, including its int8 reading
     * of 8-bit samples. Throws IllegalArgumentException on invalid input.
     */
    static DecodedWav decodeWav(byte[] data) {
        try {
            if (data.length < 44
                    || !"RIFF".equals(new String(data, 0, 4, StandardCharsets.US_ASCII))
                    || !"WAVE".equals(new String(data, 8, 4, StandardCharsets.US_ASCII))) {
                throw new IllegalArgumentException("not a RIFF/WAVE file");
            }
            int channels = -1;
            int sampleRate = -1;
            int bitsPerSample = -1;
            int audioFormat = -1;
            int dataOffset = -1;
            int dataLength = -1;

            int pos = 12;
            while (pos + 8 <= data.length) {
                String chunkId = new String(data, pos, 4, StandardCharsets.US_ASCII);
                long chunkSize = u32le(data, pos + 4);
                int chunkStart = pos + 8;
                if (chunkStart + chunkSize > data.length && !"data".equals(chunkId)) {
                    throw new IllegalArgumentException("truncated chunk " + chunkId);
                }
                switch (chunkId) {
                    case "fmt " -> {
                        audioFormat = u16le(data, chunkStart);
                        channels = u16le(data, chunkStart + 2);
                        sampleRate = (int) u32le(data, chunkStart + 4);
                        bitsPerSample = u16le(data, chunkStart + 14);
                    }
                    case "data" -> {
                        dataOffset = chunkStart;
                        dataLength = (int) Math.min(chunkSize, data.length - chunkStart);
                    }
                    default -> {
                        // Other chunks (LIST, fact, ...) are skipped, as the
                        // Python wave module does.
                    }
                }
                pos = chunkStart + (int) chunkSize + (int) (chunkSize % 2);
            }
            if (channels < 0 || dataOffset < 0) {
                throw new IllegalArgumentException("missing fmt or data chunk");
            }
            if (audioFormat != 1) {
                throw new IllegalArgumentException("unsupported WAV format " + audioFormat);
            }
            if (channels != 1 && channels != 2) {
                throw new IllegalArgumentException("unsupported channel count " + channels);
            }
            int bytesPerSample = bitsPerSample / 8;
            if (bytesPerSample != 1 && bytesPerSample != 2 && bytesPerSample != 4) {
                throw new IllegalArgumentException("Unsupported sample width: " + bytesPerSample);
            }

            int totalSamples = dataLength / bytesPerSample;
            float[] raw = new float[totalSamples];
            double maxVal = (bytesPerSample == 1) ? 127.0
                    : (bytesPerSample == 2) ? 32767.0 : 2147483647.0;
            for (int i = 0; i < totalSamples; i++) {
                int off = dataOffset + i * bytesPerSample;
                long value = switch (bytesPerSample) {
                    case 1 -> data[off];
                    case 2 -> (short) ((data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8));
                    default -> (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8)
                            | ((data[off + 2] & 0xFF) << 16) | ((long) data[off + 3] << 24);
                };
                raw[i] = (float) (value / maxVal);
            }
            if (channels == 2) {
                float[] mono = new float[totalSamples / 2];
                for (int i = 0; i < mono.length; i++) {
                    mono[i] = (raw[2 * i] + raw[2 * i + 1]) / 2.0f;
                }
                return new DecodedWav(mono, sampleRate);
            }
            return new DecodedWav(raw, sampleRate);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Failed to parse WAV: " + e.getMessage(), e);
        }
    }

    private static int u16le(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static long u32le(byte[] data, int offset) {
        return (data[offset] & 0xFFL) | ((data[offset + 1] & 0xFFL) << 8)
                | ((data[offset + 2] & 0xFFL) << 16) | ((data[offset + 3] & 0xFFL) << 24);
    }

    private static double round(double value, int decimals) {
        double factor = Math.pow(10, decimals);
        return Math.round(value * factor) / factor;
    }
}
