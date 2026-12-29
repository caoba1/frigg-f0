// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Vigilante (Carlos's decision, 2026-12-29, closing findings H1 and
 * H5 of the dead-analyzer loop): the supervisor that declares the AP's
 * death. Before it existed, the frame the AP died on read in the record
 * as a plain TIMED_OUT (H1) and the HTTP contract said nothing about the
 * death — a 200 with a dummy, forever (H5). Now the declaration is
 * written to the log naming the frame, and every dummy emitted after it
 * carries the {@code "apDead"} mark in its own result.
 *
 * The other half of the decision is what does NOT happen: a slow AP is
 * never declared and never marked. Its frames time out, their late
 * results are discarded by their WARTERs with the delay measured —
 * Carlos's delay rule, untouched.
 */
class VigilanteTest {

    /** Analyzer whose result encodes the seq carried in the data byte. */
    private static FrameAnalyzer echoAnalyzer() {
        return (data, filetype) -> new AnalysisResult(
                (double) data[0], data[0], 0.5, true, null, false);
    }

    // --- The mark itself ---------------------------------------------------

    @Test
    void dummyPayloadCarriesTheMarkOnlyWhenTold() {
        AnalysisResult plain = AnalysisResult.dummy(2.0);
        assertTrue(plain.dummy);
        assertFalse(plain.apDead);
        assertFalse(plain.toJson().contains("apDead"),
                "an unmarked dummy must not mention the mark at all");

        AnalysisResult marked = AnalysisResult.dummy(2.0, true);
        assertTrue(marked.dummy);
        assertTrue(marked.apDead);
        assertTrue(marked.toJson().contains("\"apDead\":true"),
                "the mark travels in the dummy's own result JSON");
    }

    @Test
    void vigilanteThresholdDefaultsToThreeTimesTheOqTimeoutAndIsValidated() {
        PipelineConfig derived = TestSupport.config(0.5, 64);
        assertEquals(1.5, derived.vigilanteTimeoutSeconds, 1e-9,
                "default: three times the OQ frame timeout");
        assertThrows(IllegalArgumentException.class, () ->
                new PipelineConfig(1.0, 64, 6, 0.02, 80, 1000, 0, 10,
                        false, 0, 0.0));
        assertThrows(IllegalArgumentException.class, () ->
                new PipelineConfig(1.0, 64, 6, 0.02, 80, 1000, 0, 10,
                        false, 0, -2.0));
    }

    // --- Death: declaration, log, and the mark's boundary -------------------

    @Test
    void deadAnalyzerIsDeclaredAndOnlyLaterDummiesCarryTheMark() throws Exception {
        DeadAnalyzerSimulation simulation =
                new DeadAnalyzerSimulation(echoAnalyzer(), 0);
        // OQ timeout 0.3 s; Vigilante threshold 1.0 s. The first frames'
        // dummies go out at ~0.3 s — before the declaration — and must be
        // unmarked; frames submitted after the declaration get marked
        // dummies. The boundary is the declaration moment, not the death.
        PipelineConfig config = new PipelineConfig(0.3, 64, 6,
                0.02, 80, 1000, 0, 10, true, 0, 1.0);
        FramePipeline pipeline = new FramePipeline(config, simulation);
        pipeline.start();
        try (TestSupport.LogCapture vigilanteLog =
                     new TestSupport.LogCapture(Vigilante.class)) {
            List<FramePipeline.OutputHandle> earlyHandles = new ArrayList<>();
            for (int seq = 0; seq < 3; seq++) {
                earlyHandles.add(pipeline.submit("file_frame_" + seq,
                        new byte[]{(byte) seq}, "audio/wav"));
            }
            for (FramePipeline.OutputHandle handle : earlyHandles) {
                OutputEnvelope output = handle.await(5000);
                assertNotNull(output);
                assertTrue(output.dummy(),
                        "with a dead AP every output is the dummy");
                assertFalse(output.result().apDead,
                        "a dummy emitted before the declaration carries no mark");
                assertFalse(output.result().toJson().contains("apDead"));
            }
            assertFalse(pipeline.vigilante().isDead(),
                    "at the first dummies' time the Vigilante has not declared yet");

            // The declaration: in the log, naming the frame the AP died
            // on — seq 0, the frame in the dead analyzer's hands (H1).
            assertTrue(TestSupport.awaitTrue(
                    () -> pipeline.vigilante().isDead(), 5000),
                    "the Vigilante declares the AP dead");
            assertEquals(0, pipeline.vigilante().deathSeq(),
                    "the AP died on the first frame, the one in its hands");
            assertTrue(vigilanteLog.anyMessageContains("AP DEATH DECLARED"),
                    "the declaration is written to the backend log");
            assertTrue(vigilanteLog.anyMessageContains("seq=0"),
                    "the declaration names the frame the AP died on");
            assertTrue(vigilanteLog.anyMessageContains("file_frame_0"),
                    "and its frame_id");

            // Frames that arrive after the declaration: marked dummies.
            for (int seq = 3; seq < 6; seq++) {
                FramePipeline.OutputHandle handle = pipeline.submit(
                        "file_frame_" + seq, new byte[]{(byte) seq}, "audio/wav");
                OutputEnvelope output = handle.await(5000);
                assertNotNull(output);
                assertTrue(output.dummy());
                assertTrue(output.result().apDead,
                        "a dummy emitted after the declaration carries the mark");
                assertTrue(output.result().toJson().contains("\"apDead\":true"));
                assertTrue(output.toJson().contains("\"apDead\":true"),
                        "the mark is in the envelope JSON the response is built from");
            }
        } finally {
            pipeline.stop();
        }
    }

    // --- Slowness: no declaration, no mark, the delay rule intact -----------

    @Test
    void slowAnalyzerIsNeverDeclaredAndItsDummiesCarryNoMark() throws Exception {
        FrameAnalyzer slow = (data, filetype) -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new AnalysisResult((double) data[0], data[0], 0.5,
                    true, null, false);
        };
        // OQ timeout 0.3 s against a 0.4 s-per-frame AP: every frame
        // times out, its dummy goes out, and its late result is discarded
        // by its WARTER with the delay measured. The Vigilante's
        // threshold (1.5 s) sits well above the AP's latency: results
        // keep coming back, so the silence clock never runs out.
        PipelineConfig config = new PipelineConfig(0.3, 64, 6,
                0.02, 80, 1000, 0, 10, false, 0, 1.5);
        FramePipeline pipeline = new FramePipeline(config, slow);
        pipeline.start();
        try (TestSupport.LogCapture vigilanteLog =
                     new TestSupport.LogCapture(Vigilante.class)) {
            int frames = 4;
            FramePipeline.OutputHandle[] handles =
                    new FramePipeline.OutputHandle[frames];
            for (int seq = 0; seq < frames; seq++) {
                handles[seq] = pipeline.submit("file_frame_" + seq,
                        new byte[]{(byte) seq}, "audio/wav");
            }
            // Hold on to the first WARTER before it leaves the pool.
            assertTrue(TestSupport.awaitTrue(
                    () -> pipeline.oq().warterFor(0) != null, 5000));
            Warter firstWarter = pipeline.oq().warterFor(0);

            for (int seq = 0; seq < frames; seq++) {
                OutputEnvelope output = handles[seq].await(5000);
                assertNotNull(output);
                assertTrue(output.dummy(),
                        "a 0.4 s AP against a 0.3 s OQ timer: the dummy wins");
                assertFalse(output.result().apDead,
                        "slow is not dead: the dummy carries no mark");
            }

            // The delay rule did its work on the late result (measured,
            // logged, discarded) — the Vigilante changes none of that.
            assertTrue(firstWarter.awaitFinished(8000),
                    "the WARTER finishes when the late result arrives");
            assertNotNull(firstWarter.delaySeconds(),
                    "the WARTER measured the delay of the slow AP's result");

            // And after the whole slow session, still no declaration.
            assertFalse(pipeline.vigilante().isDead(),
                    "a slow AP is never declared dead");
            assertFalse(vigilanteLog.anyMessageContains("AP DEATH DECLARED"));
        } finally {
            pipeline.stop();
        }
    }
}
