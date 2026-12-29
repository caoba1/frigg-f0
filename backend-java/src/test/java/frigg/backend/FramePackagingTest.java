// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Packaging rule (Carlos, 2026-12-29): the extracted frame is packed in the
 * clear, with no encryption and no quantization — the bytes travel through
 * the pipeline exactly as the frame came out.
 */
class FramePackagingTest {

    @Test
    void frameBytesTravelUntouchedFromSubmitToAnalyzer() throws InterruptedException {
        byte[] frameBytes = new byte[256];
        for (int i = 0; i < frameBytes.length; i++) {
            frameBytes[i] = (byte) (i * 37 + 11); // distinctive, non-trivial pattern
        }
        AtomicReference<byte[]> seenByAnalyzer = new AtomicReference<>();
        FrameAnalyzer capturing = (data, filetype) -> {
            seenByAnalyzer.set(data);
            return new AnalysisResult(440.0, 0.3, 0.5, true, null, false);
        };
        FramePipeline pipeline = new FramePipeline(TestSupport.config(30.0, 64), capturing);
        pipeline.start();
        try {
            FramePipeline.OutputHandle handle =
                    pipeline.submit("file_frame_0", frameBytes, "audio/wav");
            assertNotNull(handle.await(5000));

            // In the clear, unquantized: identical bytes at every stop.
            assertArrayEquals(frameBytes, pipeline.tracker().get(0).data(),
                    "the stored frame must be the frame, byte for byte");
            assertArrayEquals(frameBytes, seenByAnalyzer.get(),
                    "the analyzer must receive the frame exactly as it came out");
        } finally {
            pipeline.stop();
        }
    }
}
