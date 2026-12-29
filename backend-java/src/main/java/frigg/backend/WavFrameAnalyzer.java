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
 * Since 2026-12-29 the result also carries the three pitch point sets of
 * Carlos's frontend requirements (PitchSeries): the ACF-AMDF-HE (AA) set is the chain
 * above (and still feeds the top-level pitchHz), the "yin" set is a real
 * YIN implementation in pure Java (difference function + cumulative mean
 * normalized difference, no aubio), and the "spectralPeaks" set is the
 * strongest peak of the window's magnitude spectrum. The Python reference
 * collapses its methods into one pitchHz by priority and has no spectral
 * peaks method at all; the three sets exist so the frontend history can
 * show them side by side.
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
            PitchSeries series = PitchSeries.NONE;
            if (energy >= config.energyThreshold) {
                pitch = detectPitchAutocorrelation(samples, wav.sampleRate,
                        config.minPitchHz, config.maxPitchHz);
                if (pitch == null) {
                    pitch = detectPitchZeroCrossing(samples, wav.sampleRate);
                }
                series = new PitchSeries(
                        new PitchEstimate(pitch),
                        new PitchEstimate(detectPitchYin(samples, wav.sampleRate,
                                config.minPitchHz, config.maxPitchHz)),
                        new PitchEstimate(detectPitchSpectralPeaks(samples, wav.sampleRate,
                                config.minPitchHz, config.maxPitchHz)));
            }
            boolean detected = pitch != null;
            // harmonicEnergy mirrors the Python reference's documented DUMMY
            // placeholder (calculate_harmonic_energy): 0.5 when a pitch was
            // detected, 0.0 otherwise, until a real measurement replaces it.
            double harmonicEnergy = detected ? 0.5 : 0.0;
            return new AnalysisResult(pitch, round(energy, 6), harmonicEnergy,
                    detected, null, false, series);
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

    /** CMND value below which a YIN lag counts as a reliable period. */
    private static final double YIN_THRESHOLD = 0.1;

    /**
     * YIN pitch detection (de Cheveigné & Kawahara), pure Java: squared
     * difference function over the analysis window, cumulative mean
     * normalized difference (CMND), first lag under the absolute threshold
     * walked down to its local minimum, parabolic interpolation of the
     * CMND for the refined lag. Returns null when no lag in the pitch
     * range gets under the threshold (no reliable period), mirroring how
     * the aubio path in the Python reference returns None when it has no
     * confident estimate.
     */
    static Double detectPitchYin(float[] samples, int sampleRate, int minFreq, int maxFreq) {
        if (samples.length < 1024) {
            return null;
        }
        int windowSize = Math.min(samples.length, sampleRate);
        int offset = samples.length - windowSize;
        int minLag = Math.max(2, sampleRate / maxFreq);
        int maxLag = sampleRate / minFreq;
        int integration = windowSize - maxLag;
        if (maxLag <= minLag || integration < 256) {
            return null;
        }
        double mean = 0.0;
        for (int i = offset; i < samples.length; i++) {
            mean += samples[i];
        }
        mean /= windowSize;
        double[] window = new double[windowSize];
        for (int i = 0; i < windowSize; i++) {
            window[i] = samples[offset + i] - mean;
        }

        // Cumulative mean normalized difference function, lags 0..maxLag.
        double[] cmnd = new double[maxLag + 1];
        cmnd[0] = 1.0;
        double runningSum = 0.0;
        for (int tau = 1; tau <= maxLag; tau++) {
            double diff = 0.0;
            for (int j = 0; j < integration; j++) {
                double delta = window[j] - window[j + tau];
                diff += delta * delta;
            }
            runningSum += diff;
            cmnd[tau] = (runningSum == 0.0) ? 1.0 : diff * tau / runningSum;
        }

        int tau = -1;
        for (int t = minLag; t <= maxLag; t++) {
            if (cmnd[t] < YIN_THRESHOLD) {
                int m = t;
                while (m + 1 <= maxLag && cmnd[m + 1] < cmnd[m]) {
                    m++;
                }
                tau = m;
                break;
            }
        }
        if (tau < 0) {
            return null;
        }
        double refinedLag = tau;
        if (tau > 0 && tau < maxLag) {
            double a = cmnd[tau - 1];
            double b = cmnd[tau];
            double c = cmnd[tau + 1];
            double denom = a - 2.0 * b + c;
            if (denom != 0.0) {
                refinedLag = tau + 0.5 * (a - c) / denom;
            }
        }
        if (refinedLag <= 0) {
            return null;
        }
        double frequency = sampleRate / refinedLag;
        if (minFreq <= frequency && frequency <= maxFreq) {
            return round(frequency, 2);
        }
        return null;
    }

    /**
     * How far the strongest in-range spectral peak must stand above the
     * median in-range magnitude to count as a detection. A real tone's
     * peak towers over the floor; broadband noise's maximum does not.
     */
    private static final double SPECTRAL_PEAK_PROMINENCE = 6.0;

    /**
     * Spectral-peaks pitch detection: Hann-window the analysis window,
     * take the magnitude spectrum (own radix-2 FFT), and report the
     * strongest peak inside the pitch range, refined by parabolic
     * interpolation. Returns null when no peak stands out from the
     * spectral floor by the prominence factor (e.g. broadband noise),
     * so the set stays honest instead of always naming some bin.
     */
    static Double detectPitchSpectralPeaks(float[] samples, int sampleRate,
                                           int minFreq, int maxFreq) {
        if (samples.length < 1024) {
            return null;
        }
        int windowSize = Math.min(samples.length, sampleRate);
        int offset = samples.length - windowSize;
        double mean = 0.0;
        for (int i = offset; i < samples.length; i++) {
            mean += samples[i];
        }
        mean /= windowSize;

        int n = Fft.nextPowerOfTwo(windowSize);
        double[] re = new double[n];
        double[] im = new double[n];
        for (int i = 0; i < windowSize; i++) {
            double hann = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (windowSize - 1));
            re[i] = (samples[offset + i] - mean) * hann;
        }
        Fft.fft(re, im);

        int kMin = Math.max(1, (int) Math.ceil((double) minFreq * n / sampleRate));
        int kMax = Math.min(n / 2 - 1, (int) Math.floor((double) maxFreq * n / sampleRate));
        if (kMax - kMin < 2) {
            return null;
        }
        double[] magnitudes = new double[kMax - kMin + 1];
        int peakBin = -1;
        double peakMagnitude = -1.0;
        for (int k = kMin; k <= kMax; k++) {
            double magnitude = Math.hypot(re[k], im[k]);
            magnitudes[k - kMin] = magnitude;
            if (magnitude > peakMagnitude) {
                peakMagnitude = magnitude;
                peakBin = k;
            }
        }
        double[] sorted = magnitudes.clone();
        java.util.Arrays.sort(sorted);
        double median = sorted[sorted.length / 2];
        if (peakMagnitude <= 0.0 || peakMagnitude < SPECTRAL_PEAK_PROMINENCE * median) {
            return null;
        }
        double refinedBin = peakBin;
        if (peakBin > kMin && peakBin < kMax) {
            double a = magnitudes[peakBin - 1 - kMin];
            double b = magnitudes[peakBin - kMin];
            double c = magnitudes[peakBin + 1 - kMin];
            double denom = a - 2.0 * b + c;
            if (denom != 0.0) {
                refinedBin = peakBin + 0.5 * (a - c) / denom;
            }
        }
        double frequency = refinedBin * sampleRate / n;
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
