// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * Configuration for the AFB/OQ frame pipeline and the audio analysis.
 *
 * Environment variable names and defaults mirror the Python reference
 * backend (backend/config_processing.py and backend/config_interface.py) so
 * both backends are tuned the same way. Every value is adjustable by Carlos
 * via the environment; tests construct explicit instances instead.
 */
public final class PipelineConfig {

    /** Seconds the Output Queue waits for a frame's result before emitting
     *  a dummy output for it and spawning a WARTER. Default 2.0 s. */
    public final double oqFrameTimeoutSeconds;

    /** Maximum WARTERs waiting on late frames at once. If spawning one more
     *  would exceed this, the whole pool disintegrates (and logs it) —
     *  including the new WARTER that triggered the overflow, which does
     *  not survive either (Carlos's decision, 2026-12-29). Default 64. */
    public final int warterPoolMax;

    /** NFP ("number frames past"): how many frames into the past a processor
     *  may look from the frame it is currently processing.
     *  Carlos set this to 6 for now (2026-12-29). Default 6. */
    public final int nfpFramesPast;

    /** RMS energy (0-1) required to attempt pitch detection. Default 0.02. */
    public final double energyThreshold;

    /** Pitch range in Hz. Defaults 80..1000. */
    public final int minPitchHz;
    public final int maxPitchHz;

    /** HTTP port. Default 8080 (same as the Python backend's FLASK_PORT). */
    public final int port;

    /** Maximum accepted audio payload, in MiB. Default 10. */
    public final int maxAudioSizeMb;

    /** Fault injection (Carlos's scenario, 2026-12-29): when true, the
     *  analyzer is wrapped in a {@link DeadAnalyzerSimulation} and dies —
     *  as if the C executable that reviews the frame and returns the pitch
     *  had taken a SIGSEGV — producing no results ever again, while frames
     *  keep arriving. Off by default; the normal backend is unaffected. */
    public final boolean simulateDeadAnalyzer;

    /** Death point of the fault injection: how many frames the analyzer
     *  still analyzes normally before dying. 0 = dead from the very first
     *  frame. Only meaningful when {@link #simulateDeadAnalyzer} is on. */
    public final int analyzerDeathAfterFrames;

    /** The Vigilante's silence threshold, in seconds: if the AP (the
     *  Audio Processor) returns no result for longer than this while work
     *  is in progress or pending, the {@link Vigilante} declares the AP
     *  dead — once, in the log, naming the frame it died on — and every
     *  dummy the OQ emits from then on carries the {@code "apDead"} mark.
     *  The default is derived as three times the OQ frame timeout: the
     *  OQ's own per-frame timers get their full say first (several frames
     *  can time out and be answered with dummies, governed by the WARTER
     *  delay rule, before anyone calls the AP dead), and a merely slow AP
     *  — whose results keep arriving inside this window — is never
     *  declared. Set explicitly via VIGILANTE_TIMEOUT_SECONDS. */
    public final double vigilanteTimeoutSeconds;

    public PipelineConfig(double oqFrameTimeoutSeconds, int warterPoolMax, int nfpFramesPast,
                          double energyThreshold, int minPitchHz, int maxPitchHz,
                          int port, int maxAudioSizeMb) {
        this(oqFrameTimeoutSeconds, warterPoolMax, nfpFramesPast, energyThreshold,
                minPitchHz, maxPitchHz, port, maxAudioSizeMb, false, 0);
    }

    public PipelineConfig(double oqFrameTimeoutSeconds, int warterPoolMax, int nfpFramesPast,
                          double energyThreshold, int minPitchHz, int maxPitchHz,
                          int port, int maxAudioSizeMb,
                          boolean simulateDeadAnalyzer, int analyzerDeathAfterFrames) {
        this(oqFrameTimeoutSeconds, warterPoolMax, nfpFramesPast, energyThreshold,
                minPitchHz, maxPitchHz, port, maxAudioSizeMb,
                simulateDeadAnalyzer, analyzerDeathAfterFrames,
                3.0 * oqFrameTimeoutSeconds);
    }

    public PipelineConfig(double oqFrameTimeoutSeconds, int warterPoolMax, int nfpFramesPast,
                          double energyThreshold, int minPitchHz, int maxPitchHz,
                          int port, int maxAudioSizeMb,
                          boolean simulateDeadAnalyzer, int analyzerDeathAfterFrames,
                          double vigilanteTimeoutSeconds) {
        if (oqFrameTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("oqFrameTimeoutSeconds must be > 0");
        }
        if (warterPoolMax < 1) {
            throw new IllegalArgumentException("warterPoolMax must be >= 1");
        }
        if (nfpFramesPast < 0) {
            throw new IllegalArgumentException("nfpFramesPast must be >= 0");
        }
        if (analyzerDeathAfterFrames < 0) {
            throw new IllegalArgumentException("analyzerDeathAfterFrames must be >= 0");
        }
        if (vigilanteTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("vigilanteTimeoutSeconds must be > 0");
        }
        this.oqFrameTimeoutSeconds = oqFrameTimeoutSeconds;
        this.warterPoolMax = warterPoolMax;
        this.nfpFramesPast = nfpFramesPast;
        this.energyThreshold = energyThreshold;
        this.minPitchHz = minPitchHz;
        this.maxPitchHz = maxPitchHz;
        this.port = port;
        this.maxAudioSizeMb = maxAudioSizeMb;
        this.simulateDeadAnalyzer = simulateDeadAnalyzer;
        this.analyzerDeathAfterFrames = analyzerDeathAfterFrames;
        this.vigilanteTimeoutSeconds = vigilanteTimeoutSeconds;
    }

    /** Configuration from the environment, with the documented defaults. */
    public static PipelineConfig fromEnvironment() {
        double oqTimeoutSeconds = envDouble("OQ_FRAME_TIMEOUT_SECONDS", 2.0);
        return new PipelineConfig(
                oqTimeoutSeconds,
                envInt("WARTER_POOL_MAX", 64),
                envInt("NFP_FRAMES_PAST", 6),
                envDouble("ENERGY_THRESHOLD", 0.02),
                envInt("MIN_PITCH_HZ", 80),
                envInt("MAX_PITCH_HZ", 1000),
                envInt("FLASK_PORT", 8080),
                envInt("MAX_AUDIO_SIZE_MB", 10),
                envBool("SIMULAR_ANALIZADOR_MUERTO", false),
                envInt("SIMULAR_MUERTE_TRAS_FRAMES", 0),
                envDouble("VIGILANTE_TIMEOUT_SECONDS", 3.0 * oqTimeoutSeconds));
    }

    private static boolean envBool(String name, boolean fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        if (normalized.equals("true") || normalized.equals("1")
                || normalized.equals("yes") || normalized.equals("si")
                || normalized.equals("sí")) {
            return true;
        }
        if (normalized.equals("false") || normalized.equals("0")
                || normalized.equals("no")) {
            return false;
        }
        throw new IllegalStateException(
                "Environment variable " + name + " is not a boolean: " + value);
    }

    private static int envInt(String name, int fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "Environment variable " + name + " is not an integer: " + value, e);
        }
    }

    private static double envDouble(String name, double fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "Environment variable " + name + " is not a number: " + value, e);
        }
    }
}
