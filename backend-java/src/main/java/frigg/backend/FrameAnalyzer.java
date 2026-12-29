// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * Analyzes one frame's audio bytes. Implementations must not throw for bad
 * input: like the Python reference (analyze_audio_frame), failures are
 * reported inside the result's "error" field.
 */
public interface FrameAnalyzer {
    AnalysisResult analyze(byte[] data, String filetype);
}
