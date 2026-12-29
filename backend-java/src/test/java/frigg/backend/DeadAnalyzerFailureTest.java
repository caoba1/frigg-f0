// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Carlos's fault scenario (2026-12-29): the analyzer dies the way a C
 * executable dies of a SIGSEGV — it stops answering and never comes back —
 * while frames keep arriving and are dropped ("ve botando los paquetes
 * que entran"). These tests check what the AFB/OQ/WARTER architecture does
 * under that sustained failure: the OQ answers every frame with its dummy
 * in strict sequence order, WARTERs are born and follow the pool rule, the
 * log keeps every discard, and the session close flushes everything.
 *
 * Each scenario also writes a correlatable trace (one line per sequence:
 * final destination and relative times) under target/, in the format
 *   seq=&lt;n&gt; destino=&lt;procesado|dummy|descartado|sin_salida&gt;
 *       t_llegada_ms=&lt;ms&gt; t_resolucion_ms=&lt;ms&gt;
 * so it can be lined up against the frontend loop's trace of the same
 * scenario.
 */
class DeadAnalyzerFailureTest {

    /** Analyzer whose result encodes the seq carried in the data byte. */
    private static FrameAnalyzer echoAnalyzer() {
        return (data, filetype) -> new AnalysisResult(
                (double) data[0], data[0], 0.5, true, null, false);
    }

    private static PipelineConfig failureConfig(double timeoutSeconds, int warterPoolMax,
                                                int deathAfterFrames) {
        return new PipelineConfig(timeoutSeconds, warterPoolMax, 6,
                0.02, 80, 1000, 0, 10, true, deathAfterFrames);
    }

    /** Live capture of everything the OQ emits, in emission order. The
     *  OQ's own retained list is only the NFP window (retention rule), so
     *  a full-session trace has to be captured as emissions happen. */
    private static final class EmissionCapture {
        final List<OutputEnvelope> order = new CopyOnWriteArrayList<>();
        final Map<Integer, Long> nanos = new ConcurrentHashMap<>();

        void registerOn(FramePipeline pipeline) {
            pipeline.oq().addListener(envelope -> {
                order.add(envelope);
                nanos.put(envelope.seq(), System.nanoTime());
            });
        }

        List<Integer> seqs() {
            return order.stream().map(OutputEnvelope::seq).toList();
        }

        List<Boolean> dummyFlags() {
            return order.stream().map(OutputEnvelope::dummy).toList();
        }
    }

    // --- The simulation itself -------------------------------------------

    @Test
    void deadAnalyzerDelegatesUpToTheDeathPointThenNeverAnswers() throws Exception {
        DeadAnalyzerSimulation simulation =
                new DeadAnalyzerSimulation(echoAnalyzer(), 2);
        assertEquals(1.0, simulation.analyze(new byte[]{1}, "audio/wav").pitchHz);
        assertEquals(2.0, simulation.analyze(new byte[]{2}, "audio/wav").pitchHz);
        assertFalse(simulation.isDead());

        Thread doomed = new Thread(
                () -> simulation.analyze(new byte[]{3}, "audio/wav"), "doomed-call");
        doomed.setDaemon(true);
        doomed.start();
        assertTrue(TestSupport.awaitTrue(simulation::isDead, 3000));
        Thread.sleep(300);
        assertTrue(doomed.isAlive(),
                "a dead analyzer neither returns nor throws: the call is simply never answered");
        assertEquals(3, simulation.callsReceived());
    }

    @Test
    void failureConfigurationIsValidated() {
        assertThrows(IllegalArgumentException.class, () ->
                new PipelineConfig(1.0, 64, 6, 0.02, 80, 1000, 0, 10, true, -1));
        assertThrows(IllegalArgumentException.class, () ->
                new DeadAnalyzerSimulation(null, 0));
        assertThrows(IllegalArgumentException.class, () ->
                new DeadAnalyzerSimulation(echoAnalyzer(), -1));
    }

    // --- Scenario A: dead from the very first frame -----------------------

    @Test
    void analyzerDeadFromTheStartEveryFrameGetsItsDummyInOrder() throws Exception {
        DeadAnalyzerSimulation simulation =
                new DeadAnalyzerSimulation(echoAnalyzer(), 0);
        FramePipeline pipeline =
                new FramePipeline(failureConfig(0.3, 64, 0), simulation);
        EmissionCapture capture = new EmissionCapture();
        capture.registerOn(pipeline);
        pipeline.start();
        try (TestSupport.LogCapture oqLog =
                     new TestSupport.LogCapture(OutputQueue.class)) {
            int frames = 6;
            FramePipeline.OutputHandle[] handles =
                    new FramePipeline.OutputHandle[frames];
            for (int seq = 0; seq < frames; seq++) {
                handles[seq] = pipeline.submit("file_frame_" + seq,
                        new byte[]{(byte) seq}, "audio/wav");
            }
            for (int seq = 0; seq < frames; seq++) {
                OutputEnvelope output = handles[seq].await(5000);
                assertNotNull(output, "the OQ must answer frame " + seq
                        + " even with the analyzer dead");
                assertTrue(output.dummy(),
                        "with a dead analyzer every output is the dummy");
                assertEquals(seq, output.seq());
            }
            assertEquals(List.of(0, 1, 2, 3, 4, 5), capture.seqs(),
                    "dummies leave the OQ strictly in sequence order");

            // The single worker is parked inside the dead analyzer on the
            // first frame; the rest are never taken by the processor.
            assertTrue(simulation.isDead());
            assertEquals(1, simulation.callsReceived(),
                    "only the frame being analyzed at the death is ever taken");
            // Carlos's drain rule (2026-12-29, closing finding H2): once a
            // frame's dummy is out and its WARTER governs the discard, the
            // frame leaves the AFB instead of occupying it all session.
            // (This assertion read frames - 1 before the fix: that was
            // the H2 evidence.)
            assertEquals(0, pipeline.afb().size(),
                    "once their dummies are out, the frames behind the death "
                            + "are drained from the AFB");
            FrameRecord first = pipeline.tracker().get(0);
            assertEquals(FrameState.TIMED_OUT, first.state(),
                    "the record shows the OQ's decision (dummy), not the "
                            + "processor's reality: the worker is still parked "
                            + "inside the dead analyzer with this frame");
            assertTrue(first.pendingSignal().isOpen(),
                    "its arrival signal never closes: nothing ever finishes it");
            for (int seq = 1; seq < frames; seq++) {
                assertEquals(FrameState.TIMED_OUT, pipeline.tracker().get(seq).state());
            }

            // A WARTER waits for every dummy, and none of them will ever
            // see its frame: there is no late arrival to discard.
            List<Warter> warters = new ArrayList<>();
            for (int seq = 0; seq < frames; seq++) {
                Warter warter = pipeline.oq().warterFor(seq);
                assertNotNull(warter, "a WARTER must wait for seq=" + seq);
                assertFalse(warter.hasCompleted());
                assertNull(warter.delaySeconds(),
                        "no frame ever arrives late: no delay is ever measured");
                warters.add(warter);
            }
            assertTrue(oqLog.anyMessageContains("emitting DUMMY output"),
                    "every dummy emission is in the log");

            writeTrace("target/traza-fallo-analizador-escenario-a.txt",
                    "# escenario A: analizador muerto desde el inicio "
                            + "(SIMULAR_MUERTE_TRAS_FRAMES=0), 6 frames, "
                            + "timeout OQ 0.3 s, pool WARTER 64",
                    pipeline, capture, frames);

            // Session close: every WARTER is disintegrated and writes its
            // final line; nothing the session did is lost from the log.
            try (TestSupport.LogCapture warterLog =
                         new TestSupport.LogCapture(Warter.class)) {
                pipeline.stop();
                for (Warter warter : warters) {
                    assertTrue(warter.awaitFinished(5000),
                            "shutdown waits for every WARTER's final line");
                    assertTrue(warter.isDisintegrated());
                }
                assertTrue(warterLog.anyMessageContains(
                        "disintegrated without the frame ever arriving"),
                        "each WARTER's end is in the log");
            }
        } finally {
            pipeline.stop();
        }
    }

    // --- Scenario B: dies after 3 frames (the correlatable trace) ---------

    @Test
    void analyzerDiesAfterThreeFramesRestIsDummiesInStrictOrder() throws Exception {
        DeadAnalyzerSimulation simulation =
                new DeadAnalyzerSimulation(echoAnalyzer(), 3);
        FramePipeline pipeline =
                new FramePipeline(failureConfig(0.3, 64, 3), simulation);
        EmissionCapture capture = new EmissionCapture();
        capture.registerOn(pipeline);
        pipeline.start();
        try {
            int frames = 8;
            FramePipeline.OutputHandle[] handles =
                    new FramePipeline.OutputHandle[frames];
            for (int seq = 0; seq < frames; seq++) {
                handles[seq] = pipeline.submit("file_frame_" + seq,
                        new byte[]{(byte) seq}, "audio/wav");
            }
            for (int seq = 0; seq < frames; seq++) {
                OutputEnvelope output = handles[seq].await(5000);
                assertNotNull(output);
                if (seq < 3) {
                    assertFalse(output.dummy(),
                            "frames before the death are processed for real");
                    assertEquals((double) seq, output.result().pitchHz);
                } else {
                    assertTrue(output.dummy(),
                            "from the death on, every output is the dummy");
                }
            }
            assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7), capture.seqs(),
                    "real outputs and dummies together keep the strict order");
            assertEquals(List.of(false, false, false, true, true, true, true, true),
                    capture.dummyFlags());

            assertEquals(4, simulation.callsReceived(),
                    "three frames analyzed, the fourth call is the death");
            assertEquals(0, pipeline.afb().size(),
                    "frames 4..7 are never taken by the processor, and once "
                            + "their dummies are out they are drained from "
                            + "the AFB instead of occupying it all session "
                            + "(before the drain rule this read 4: finding H2)");
            assertEquals(FrameState.TIMED_OUT, pipeline.tracker().get(3).state(),
                    "seq=3 is the frame in the dead analyzer's hands: the "
                            + "record shows the OQ's dummy decision, while its "
                            + "worker is still parked inside analyze()");
            for (int seq = 0; seq < 3; seq++) {
                assertEquals(FrameState.DRAWN, pipeline.tracker().get(seq).state());
                assertNull(pipeline.oq().warterFor(seq),
                        "no WARTER for a frame that was processed in time");
            }
            for (int seq = 3; seq < frames; seq++) {
                assertNotNull(pipeline.oq().warterFor(seq),
                        "a WARTER waits for every frame from the death on");
            }

            writeTrace("target/traza-fallo-analizador-escenario-b.txt",
                    "# escenario B: analizador muere tras 3 frames "
                            + "(SIMULAR_MUERTE_TRAS_FRAMES=3), 8 frames, "
                            + "timeout OQ 0.3 s, pool WARTER 64",
                    pipeline, capture, frames);
        } finally {
            pipeline.stop();
        }
    }

    // --- Scenario C: the WARTER pool rule under sustained death -----------

    @Test
    void warterPoolDisintegratesOnOverflowAndRefillsUnderSustainedDeath()
            throws Exception {
        DeadAnalyzerSimulation simulation =
                new DeadAnalyzerSimulation(echoAnalyzer(), 0);
        FramePipeline pipeline =
                new FramePipeline(failureConfig(0.2, 3, 0), simulation);
        EmissionCapture capture = new EmissionCapture();
        capture.registerOn(pipeline);
        pipeline.start();
        try (TestSupport.LogCapture oqLog =
                     new TestSupport.LogCapture(OutputQueue.class)) {
            int frames = 7;
            FramePipeline.OutputHandle[] handles =
                    new FramePipeline.OutputHandle[frames];
            for (int seq = 0; seq < frames; seq++) {
                handles[seq] = pipeline.submit("file_frame_" + seq,
                        new byte[]{(byte) seq}, "audio/wav");
            }
            // Hold on to the first WARTER before the overflow removes it.
            assertTrue(TestSupport.awaitTrue(
                    () -> pipeline.oq().warterFor(0) != null, 5000));
            Warter firstWarter = pipeline.oq().warterFor(0);

            for (int seq = 0; seq < frames; seq++) {
                OutputEnvelope output = handles[seq].await(5000);
                assertNotNull(output);
                assertTrue(output.dummy());
            }
            assertEquals(List.of(0, 1, 2, 3, 4, 5, 6), capture.seqs(),
                    "even while the pool overflows, dummies keep the strict order");

            // Pool of 3: dummies 0,1,2 fill it; dummy 3 overflows it and
            // ALL disintegrate, the new one included (Carlos's rule).
            assertTrue(firstWarter.awaitFinished(5000),
                    "the overflow disintegrates the waiting WARTERs");
            assertTrue(firstWarter.isDisintegrated());
            assertTrue(oqLog.anyMessageContains("disintegrating ALL"),
                    "the pool disintegration is in the log");
            assertTrue(TestSupport.awaitTrue(
                    () -> pipeline.oq().warterFor(0) == null, 5000),
                    "a disintegrated WARTER leaves the pool");

            // And the failure is sustained: the pool refills from the
            // dummies that keep coming (4, 5, 6 fill it again).
            assertTrue(TestSupport.awaitTrue(
                    () -> pipeline.oq().warterPoolSize() == 3, 5000),
                    "after the overflow the pool refills with the next WARTERs");
            assertNotNull(pipeline.oq().warterFor(6));
        } finally {
            pipeline.stop();
        }
    }

    // --- Scenario D: sustained death does not fill the AFB ----------------

    @Test
    void sustainedDeathLeavesTheBufferEmptyOnceTheDummiesAreOut() throws Exception {
        DeadAnalyzerSimulation simulation =
                new DeadAnalyzerSimulation(echoAnalyzer(), 0);
        FramePipeline pipeline =
                new FramePipeline(failureConfig(0.2, 64, 0), simulation);
        EmissionCapture capture = new EmissionCapture();
        capture.registerOn(pipeline);
        pipeline.start();
        try {
            int frames = 30;
            FramePipeline.OutputHandle[] handles =
                    new FramePipeline.OutputHandle[frames];
            for (int seq = 0; seq < frames; seq++) {
                handles[seq] = pipeline.submit("file_frame_" + seq,
                        new byte[]{(byte) seq}, "audio/wav");
            }
            for (int seq = 0; seq < frames; seq++) {
                OutputEnvelope output = handles[seq].await(5000);
                assertNotNull(output);
                assertTrue(output.dummy());
            }
            assertEquals(30, capture.seqs().size(),
                    "every frame got its dummy, in order");
            // Without the dummy drain the buffer would still hold 29
            // frames at this point — every frame that queued behind the
            // death — and it would keep growing with the session. With
            // the drain, a frame leaves the buffer the moment its dummy
            // goes out: the AFB holds only frames whose fate is open.
            assertEquals(0, pipeline.afb().size(),
                    "under sustained death the AFB must not accumulate "
                            + "the whole session");
            assertTrue(pipeline.afb().peekSeqs().isEmpty());
            assertEquals(1, simulation.callsReceived(),
                    "only the death frame was ever taken by the processor");
        } finally {
            pipeline.stop();
        }
    }

    // --- The correlatable trace -------------------------------------------

    /**
     * One line per sequence: final destination and times relative to the
     * first frame's arrival. destino: procesado (real output emitted),
     * dummy (the OQ's dummy went out), descartado (a WARTER discarded the
     * late result), sin_salida (no output by trace time).
     */
    private static void writeTrace(String fileName, String header,
                                   FramePipeline pipeline,
                                   EmissionCapture capture, int frames) {
        long t0 = pipeline.tracker().get(0).arrivedNanos();
        Map<Integer, OutputEnvelope> bySeq = new ConcurrentHashMap<>();
        for (OutputEnvelope envelope : capture.order) {
            bySeq.put(envelope.seq(), envelope);
        }
        StringBuilder trace = new StringBuilder(header).append('\n');
        for (int seq = 0; seq < frames; seq++) {
            FrameRecord record = pipeline.tracker().get(seq);
            OutputEnvelope envelope = bySeq.get(seq);
            String destino;
            if (record != null && record.state() == FrameState.DISCARDED_LATE) {
                destino = "descartado";
            } else if (envelope == null) {
                destino = "sin_salida";
            } else {
                destino = envelope.dummy() ? "dummy" : "procesado";
            }
            long arrivedMs = (record == null) ? -1
                    : (record.arrivedNanos() - t0) / 1_000_000;
            Long emittedNanos = capture.nanos.get(seq);
            long resolvedMs = (emittedNanos == null) ? -1
                    : (emittedNanos - t0) / 1_000_000;
            trace.append("seq=").append(seq)
                    .append(" destino=").append(destino)
                    .append(" t_llegada_ms=").append(arrivedMs)
                    .append(" t_resolucion_ms=").append(resolvedMs)
                    .append('\n');
        }
        System.out.print(trace);
        try {
            Files.writeString(Path.of(fileName), trace.toString(),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("could not write the trace", e);
        }
    }
}
