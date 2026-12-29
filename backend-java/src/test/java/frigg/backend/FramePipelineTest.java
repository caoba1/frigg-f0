// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end audit of the assembled pipeline against the specification. */
class FramePipelineTest {

    /** Analyzer whose result encodes the seq carried in the data byte. */
    private static FrameAnalyzer echoAnalyzer() {
        return (data, filetype) -> new AnalysisResult(
                (double) data[0], data[0], 0.5, true, null, false);
    }

    @Test
    void framesAreProcessedFifoAndOutputsFollowTheTrueOrder() throws InterruptedException {
        FramePipeline pipeline = new FramePipeline(TestSupport.config(30.0, 64), echoAnalyzer());
        pipeline.start();
        try {
            FramePipeline.OutputHandle[] handles = new FramePipeline.OutputHandle[5];
            for (int seq = 0; seq < 5; seq++) {
                handles[seq] = pipeline.submit("file_frame_" + seq,
                        new byte[]{(byte) seq}, "audio/wav");
            }
            for (int seq = 0; seq < 5; seq++) {
                OutputEnvelope output = handles[seq].await(5000);
                assertNotNull(output, "frame " + seq + " should produce an output");
                assertEquals(seq, output.seq());
                assertFalse(output.dummy());
                assertEquals((double) seq, output.result().pitchHz);
            }
            List<Integer> emittedSeqs = pipeline.oq().emitted().stream()
                    .map(OutputEnvelope::seq).toList();
            assertEquals(List.of(0, 1, 2, 3, 4), emittedSeqs);
            // Every emitted envelope carries its frame's identity: the OQ
            // is told about the frame before it is enqueued, so a fast
            // processor can never produce an anonymous (frameId-less)
            // parked output.
            for (OutputEnvelope envelope : pipeline.oq().emitted()) {
                assertEquals("file_frame_" + envelope.seq(), envelope.frameId());
            }
            // After processing, the frames' arrival signals are closed.
            // This test collected every output by awaiting its handle —
            // acting as the drawer — so the frames' state is DRAWN.
            for (int seq = 0; seq < 5; seq++) {
                FrameRecord record = pipeline.tracker().get(seq);
                assertFalse(record.pendingSignal().isOpen());
                assertEquals(FrameState.DRAWN, record.state());
            }
        } finally {
            pipeline.stop();
        }
    }

    @Test
    void arrivalSignalIsOpenWhileTheFrameIsUnprocessed() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        FrameAnalyzer blocking = (data, filetype) -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new AnalysisResult(1.0, 1.0, 0.5, true, null, false);
        };
        FramePipeline pipeline = new FramePipeline(TestSupport.config(30.0, 64), blocking);
        pipeline.start();
        try {
            FramePipeline.OutputHandle handle = pipeline.submit("file_frame_0",
                    new byte[]{0}, "audio/wav");
            FrameRecord record = pipeline.tracker().get(0);
            // Wait until the processor is inside the analyzer.
            assertTrue(TestSupport.awaitTrue(
                    () -> record.state() == FrameState.PROCESSING, 3000));
            assertTrue(record.pendingSignal().isOpen(),
                    "arrived and not yet processed: the signal must be open");
            release.countDown();
            assertNotNull(handle.await(5000));
            assertTrue(TestSupport.awaitTrue(
                    () -> !record.pendingSignal().isOpen(), 3000),
                    "once processed, the signal must close");
        } finally {
            release.countDown();
            pipeline.stop();
        }
    }

    @Test
    void stuckFrameProducesDummyThenItsLateResultIsDiscardedByTheWarter()
            throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        FrameAnalyzer blocking = (data, filetype) -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new AnalysisResult(7.0, 7.0, 0.5, true, null, false);
        };
        FramePipeline pipeline = new FramePipeline(TestSupport.config(0.3, 64), blocking);
        pipeline.start();
        try {
            FramePipeline.OutputHandle handle = pipeline.submit("file_frame_0",
                    new byte[]{0}, "audio/wav");
            OutputEnvelope output = handle.await(5000);
            assertNotNull(output, "the OQ must answer even for a stuck frame");
            assertTrue(output.dummy(), "the stuck frame's output must be the dummy");
            assertEquals(FrameState.TIMED_OUT, pipeline.tracker().get(0).state());

            Warter warter = pipeline.oq().warterFor(0);
            assertNotNull(warter);
            release.countDown(); // the frame finally gets processed, too late
            assertTrue(warter.awaitFinished(5000), "the WARTER should finish it");
            assertNotNull(warter.delaySeconds(), "the WARTER must log the delay");
            assertEquals(FrameState.DISCARDED_LATE, pipeline.tracker().get(0).state());
            assertEquals(1, pipeline.oq().emitted().size(),
                    "the late result must never be emitted");
        } finally {
            release.countDown();
            pipeline.stop();
        }
    }

    @Test
    void queuedFramesWhoseDummyWentOutAreDrainedAndNeverAnalyzed()
            throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        FrameAnalyzer blocking = (data, filetype) -> {
            calls.incrementAndGet();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new AnalysisResult(7.0, 7.0, 0.5, true, null, false);
        };
        FramePipeline pipeline = new FramePipeline(TestSupport.config(0.3, 64), blocking);
        pipeline.start();
        try {
            FramePipeline.OutputHandle handle0 = pipeline.submit("file_frame_0",
                    new byte[]{0}, "audio/wav");
            FramePipeline.OutputHandle handle1 = pipeline.submit("file_frame_1",
                    new byte[]{1}, "audio/wav");
            FramePipeline.OutputHandle handle2 = pipeline.submit("file_frame_2",
                    new byte[]{2}, "audio/wav");
            // All three slots time out behind the stuck first frame: the
            // dummies go out in order while frames 1 and 2 still sit in
            // the AFB.
            OutputEnvelope out0 = handle0.await(5000);
            OutputEnvelope out1 = handle1.await(5000);
            OutputEnvelope out2 = handle2.await(5000);
            assertNotNull(out0);
            assertNotNull(out1);
            assertNotNull(out2);
            assertTrue(out0.dummy() && out1.dummy() && out2.dummy());
            // Carlos's drain rule (2026-12-29): frames 1 and 2 left the
            // buffer when their dummies went out — the processor never
            // spends work on results that only exist to be discarded.
            assertEquals(0, pipeline.afb().size(),
                    "the queued frames are drained once their dummies are out");
            assertEquals(1, calls.get(),
                    "only the frame in the processor's hands is ever analyzed");
            // The frame in the processor's hands is untouched by the
            // drain: when it finally finishes, its WARTER still takes the
            // late result, measures the delay and discards it, as always.
            Warter warter0 = pipeline.oq().warterFor(0);
            assertNotNull(warter0);
            release.countDown();
            assertTrue(warter0.awaitFinished(5000), "the WARTER should finish it");
            assertNotNull(warter0.delaySeconds(), "the WARTER must log the delay");
            assertEquals(FrameState.DISCARDED_LATE, pipeline.tracker().get(0).state());
            assertEquals(1, calls.get(),
                    "the drained frames are never analyzed, not even afterwards");
            // The drained frames' WARTERs simply never see their frame:
            // the same governed end as under a dead analyzer.
            assertNotNull(pipeline.oq().warterFor(1));
            assertFalse(pipeline.oq().warterFor(1).hasCompleted());
            assertNotNull(pipeline.oq().warterFor(2));
            assertFalse(pipeline.oq().warterFor(2).hasCompleted());
        } finally {
            release.countDown();
            pipeline.stop();
        }
    }

    @Test
    void processorContextSeesPresentPastAndFuture() throws InterruptedException {
        CountDownLatch firstFrameGate = new CountDownLatch(1);
        AtomicReference<ProcessorContext> contextOfFrame1 = new AtomicReference<>();
        FrameAnalyzer gated = (data, filetype) -> {
            if (data[0] == 0) {
                try {
                    firstFrameGate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new AnalysisResult((double) data[0], 1.0, 0.5, true, null, false);
        };
        FramePipeline pipeline = new FramePipeline(TestSupport.config(30.0, 64), gated);
        pipeline.setContextHook(context -> {
            if (context.present().seq() == 1) {
                contextOfFrame1.set(context);
            }
        });
        pipeline.start();
        try {
            pipeline.submit("file_frame_0", new byte[]{0}, "audio/wav");
            pipeline.submit("file_frame_1", new byte[]{1}, "audio/wav");
            pipeline.submit("file_frame_2", new byte[]{2}, "audio/wav");
            firstFrameGate.countDown();

            assertTrue(TestSupport.awaitTrue(() -> contextOfFrame1.get() != null, 5000));
            ProcessorContext context = contextOfFrame1.get();
            assertEquals(1, context.present().seq());
            assertTrue(context.hasPast());
            assertEquals(0, context.past(1).seq());
            assertTrue(context.hasFuture(), "frame 2 arrived while frame 0 was processing");
            assertEquals(2, context.future().seq());
            assertThrows(NfpExceededException.class, () -> context.past(7));
        } finally {
            firstFrameGate.countDown();
            pipeline.stop();
        }
    }

    @Test
    void emittedOutputWaitsForTheDrawerUntilItIsCollected() throws InterruptedException {
        FramePipeline pipeline = new FramePipeline(TestSupport.config(30.0, 64), echoAnalyzer());
        pipeline.start();
        try {
            FramePipeline.OutputHandle handle = pipeline.submit("file_frame_0",
                    new byte[]{0}, "audio/wav");
            // The frame comes out of the OQ... and waits, because the drawer
            // has not collected it yet. Its state is EMITTED, not DRAWN.
            assertTrue(TestSupport.awaitTrue(
                    () -> pipeline.oq().drawerSync().isWaitingForDrawer(0), 3000),
                    "the emitted output must be waiting for the drawer");
            assertEquals(FrameState.EMITTED, pipeline.tracker().get(0).state());

            // The drawer (this test, through the handle) collects it.
            OutputEnvelope output = handle.await(5000);
            assertNotNull(output);
            assertFalse(pipeline.oq().drawerSync().isWaitingForDrawer(0));
            assertTrue(pipeline.oq().drawerSync().isCollected(0));
            assertEquals(FrameState.DRAWN, pipeline.tracker().get(0).state());
        } finally {
            pipeline.stop();
        }
    }

    @Test
    void duplicateSubmissionIsNotProcessedTwiceAndKeepsItsEmittedState()
            throws InterruptedException {
        AtomicInteger analyses = new AtomicInteger();
        FrameAnalyzer counting = (data, filetype) -> {
            analyses.incrementAndGet();
            return new AnalysisResult((double) data[0], data[0], 0.5, true, null, false);
        };
        FramePipeline pipeline = new FramePipeline(TestSupport.config(30.0, 64), counting);
        pipeline.start();
        try {
            FramePipeline.OutputHandle first = pipeline.submit("file_frame_0",
                    new byte[]{0}, "audio/wav");
            FramePipeline.OutputHandle duplicate = pipeline.submit("file_frame_0",
                    new byte[]{0}, "audio/wav");

            OutputEnvelope out1 = first.await(5000);
            OutputEnvelope out2 = duplicate.await(5000);
            assertNotNull(out1);
            assertSame(out1, out2,
                    "the duplicate's handle resolves with the first frame's output");
            assertEquals(1, analyses.get(),
                    "a duplicate frame must not be analyzed a second time");
            assertEquals(1, pipeline.oq().emitted().size());
            // Regression: the reprocessed duplicate used to reach the OQ as
            // a "late" result and overwrite the frame's state with
            // DISCARDED_LATE. The frame emitted and was drawn; that is its
            // final state.
            assertEquals(FrameState.DRAWN, pipeline.tracker().get(0).state());
        } finally {
            pipeline.stop();
        }
    }

    @Test
    void concurrentSubmissionsKeepArrivalOrderInTheBuffer() throws Exception {
        // The pipeline is not started, so the AFB accumulates and its order
        // is observable: it must be the tracker's arrival order even when
        // many threads submit at once (submission is atomic).
        FramePipeline pipeline = new FramePipeline(TestSupport.config(30.0, 64), echoAnalyzer());
        try {
            int frames = 24;
            List<Integer> shuffled = new ArrayList<>();
            for (int i = 0; i < frames; i++) {
                shuffled.add(i);
            }
            Collections.shuffle(shuffled, new Random(42));
            ExecutorService pool = Executors.newFixedThreadPool(6);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int seq : shuffled) {
                futures.add(pool.submit(() -> {
                    go.await();
                    pipeline.submit("file_frame_" + seq,
                            new byte[]{(byte) seq}, "audio/wav");
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
            pool.shutdown();
            assertEquals(pipeline.tracker().arrivalOrder(), pipeline.afb().peekSeqs(),
                    "the AFB must hand frames over in their true arrival order");
        } finally {
            pipeline.stop();
        }
    }

    @Test
    void skippedFrameGetsDummyAndWarterInsteadOfBlockingTheStream()
            throws InterruptedException {
        FramePipeline pipeline = new FramePipeline(TestSupport.config(0.3, 64), echoAnalyzer());
        pipeline.start();
        try {
            pipeline.submit("file_frame_0", new byte[]{0}, "audio/wav");
            // Frame 1 never arrives; frame 2 reveals the gap.
            FramePipeline.OutputHandle handle2 = pipeline.submit("file_frame_2",
                    new byte[]{2}, "audio/wav");
            OutputEnvelope output2 = handle2.await(5000);
            assertNotNull(output2);
            assertFalse(output2.dummy());

            List<OutputEnvelope> emitted = pipeline.oq().emitted();
            assertEquals(List.of(0, 1, 2),
                    emitted.stream().map(OutputEnvelope::seq).toList());
            assertTrue(emitted.get(1).dummy(),
                    "the missing frame's slot must be filled with a dummy");
            assertNotNull(pipeline.oq().warterFor(1),
                    "a WARTER must wait for the missing frame");
            assertTrue(pipeline.tracker().isMissing(1));
        } finally {
            pipeline.stop();
        }
    }

    // --- Carlos's decisions, 2026-12-29 (backend-decisiones loop, round 1) ---

    @Test
    void pipelineRetentionIsTheNfpWindow() throws InterruptedException {
        FramePipeline pipeline = new FramePipeline(TestSupport.config(30.0, 64), echoAnalyzer());
        pipeline.start();
        try {
            int frames = 20;
            FramePipeline.OutputHandle[] handles =
                    new FramePipeline.OutputHandle[frames];
            for (int seq = 0; seq < frames; seq++) {
                handles[seq] = pipeline.submit("file_frame_" + seq,
                        new byte[]{(byte) seq}, "audio/wav");
            }
            for (int seq = 0; seq < frames; seq++) {
                assertNotNull(handles[seq].await(5000));
            }
            // The last frame processed is 19; the tracker's memory of the
            // past is exactly the NFP window (6) behind it.
            assertTrue(TestSupport.awaitTrue(
                    () -> pipeline.tracker().forgottenBelow() >= frames - 1 - 6, 3000),
                    "the tracker forgets everything older than the NFP window");
            assertTrue(pipeline.tracker().size() <= 7,
                    "tracker records stay within the window, kept="
                            + pipeline.tracker().size());
            assertTrue(pipeline.oq().emitted().size() <= 7,
                    "emitted envelopes stay within the window, kept="
                            + pipeline.oq().emitted().size());
            assertFalse(pipeline.tracker().isMissing(0),
                    "a forgotten frame is not a missing frame");
        } finally {
            pipeline.stop();
        }
    }

    @Test
    void submitAfterStopFailsLoudlyInsteadOfQueueingForever() {
        FramePipeline pipeline = new FramePipeline(TestSupport.config(30.0, 64), echoAnalyzer());
        pipeline.start();
        pipeline.stop();
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> pipeline.submit("file_frame_0", new byte[]{0}, "audio/wav"),
                "submitting to a stopped pipeline must fail at once (L4-8)");
        assertTrue(error.getMessage().contains("stopped"),
                "the error says why: " + error.getMessage());
    }
}
