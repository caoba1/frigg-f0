// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * Iterative radix-2 FFT over double arrays, pure JDK, no dependencies.
 * The length must be a power of two. Used by the spectral-peaks pitch
 * estimate in WavFrameAnalyzer.
 */
final class Fft {

    private Fft() {
    }

    /** In-place forward FFT: re/im hold the input, then the spectrum. */
    static void fft(double[] re, double[] im) {
        int n = re.length;
        if (n != im.length || n < 2 || (n & (n - 1)) != 0) {
            throw new IllegalArgumentException("FFT length must be a power of two >= 2");
        }
        // Bit-reversal permutation.
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                double t = re[i];
                re[i] = re[j];
                re[j] = t;
                t = im[i];
                im[i] = im[j];
                im[j] = t;
            }
        }
        // Butterfly passes.
        for (int len = 2; len <= n; len <<= 1) {
            double angle = -2.0 * Math.PI / len;
            double wRe = Math.cos(angle);
            double wIm = Math.sin(angle);
            int half = len >> 1;
            for (int i = 0; i < n; i += len) {
                double curRe = 1.0;
                double curIm = 0.0;
                for (int k = 0; k < half; k++) {
                    int a = i + k;
                    int b = i + k + half;
                    double bRe = re[b] * curRe - im[b] * curIm;
                    double bIm = re[b] * curIm + im[b] * curRe;
                    re[b] = re[a] - bRe;
                    im[b] = im[a] - bIm;
                    re[a] += bRe;
                    im[a] += bIm;
                    double nextRe = curRe * wRe - curIm * wIm;
                    curIm = curRe * wIm + curIm * wRe;
                    curRe = nextRe;
                }
            }
        }
    }

    /** Smallest power of two >= value (value >= 1). */
    static int nextPowerOfTwo(int value) {
        int n = 1;
        while (n < value) {
            n <<= 1;
        }
        return n;
    }
}
