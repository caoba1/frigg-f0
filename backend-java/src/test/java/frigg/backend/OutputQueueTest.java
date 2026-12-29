// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Specification point 4: the OQ, its timers, dummies and WARTERs. */
class OutputQueueTest {

    private static final double TIMEOUT = 0.3;

    private static FrameRecord record(SequenceTracker tracker, int seq) {
        return tracker.register("file_frame_" + seq, new byte[0], "audio/wav").record();
    }

    private static AnalysisResult realResult(double energy) {
        return new AnalysisResult(440.0, energy, 0.5, true, null, false);
    }

    @Test
    void outputsLeaveInSequenceOrderEvenWhenResultsArriveOutOfOrder() {
        OutputQueue oq = new OutputQueue(TestSupport.config(30.0, 64));
        SequenceTracker tracker = new SequenceTracker();
        oq.expect(record(tracker, 0));
        oq.expect(record(tracker, 1));
        oq.expect(record(tracker, 2));

        oq.deliver(2, realResult(2.0));
        assertEquals(0, oq.emitted().size()); // 2 must wait for 0 and 1

        oq.deliver(0, realResult(0.0));
        assertEquals(List.of(0), seqs(oq.emitted()));

        oq.deliver(1, realResult(1.0));
        assertEquals(List.of(0, 1, 2), seqs(oq.emitted()));
        assertTrue(oq.emitted().stream().noneMatch(OutputEnvelope::dummy));
        oq.shutdown();
    }

    @Test
    void timeoutEmitsMarkedDummyAndLaunchesWarter() {
        OutputQueue oq = new OutputQueue(TestSupport.config(TIMEOUT, 64));
        SequenceTracker tracker = new SequenceTracker();
        oq.expect(record(tracker, 0));

        assertTrue(TestSupport.awaitTrue(() -> oq.emitted().size() == 1, 3000),
                "the dummy output should be emitted after the timeout");
        OutputEnvelope dummy = oq.emitted().get(0);
        assertTrue(dummy.dummy());
        assertTrue(dummy.result().dummy);
        assertNotNull(dummy.result().error);
        assertTrue(dummy.result().error.contains("dummy"),
                "the dummy payload must be distinguishable: " + dummy.result().error);
        assertNotNull(oq.warterFor(0), "a WARTER must be waiting for the late frame");
        oq.shutdown();
    }

    @Test
    void warterLogsTheDelayAndDiscardsTheLateFrame() throws InterruptedException {
        try (TestSupport.LogCapture logs = new TestSupport.LogCapture(Warter.class)) {
            OutputQueue oq = new OutputQueue(TestSupport.config(TIMEOUT, 64));
            SequenceTracker tracker = new SequenceTracker();
            oq.expect(record(tracker, 0));
            assertTrue(TestSupport.awaitTrue(() -> oq.warterFor(0) != null, 3000));
            Warter warter = oq.warterFor(0);

            Thread.sleep(250); // the frame is now clearly late
            oq.deliver(0, realResult(9.0));

            assertTrue(warter.awaitFinished(3000), "the WARTER should disintegrate");
            assertNotNull(warter.delaySeconds());
            assertTrue(warter.delaySeconds() >= 0.2,
                    "the WARTER must measure the delay, got " + warter.delaySeconds());
            assertTrue(logs.anyMessageContains("finally arrived")
                            && logs.anyMessageContains("discarding"),
                    "the WARTER must log the delay and the discard");
            // The late result was discarded: only the dummy ever went out.
            assertEquals(1, oq.emitted().size());
            assertTrue(oq.emitted().get(0).dummy());
            assertEquals(0, oq.warterPoolSize());
            oq.shutdown();
        }
    }

    @Test
    void warterPoolOverflowDisintegratesAllWartersAndLogsIt() {
        try (TestSupport.LogCapture logs = new TestSupport.LogCapture(OutputQueue.class)) {
            OutputQueue oq = new OutputQueue(TestSupport.config(TIMEOUT, 2));
            SequenceTracker tracker = new SequenceTracker();
            oq.expect(record(tracker, 0));
            oq.expect(record(tracker, 1));
            assertTrue(TestSupport.awaitTrue(() -> oq.warterPoolSize() == 2, 3000));
            Warter first = oq.warterFor(0);
            Warter second = oq.warterFor(1);

            oq.expect(record(tracker, 2));
            // Carlos's decision (2026-12-29): on overflow ALL WARTERs
            // disintegrate, including the new one that triggered it — it
            // does not enter the emptied pool and none survives. Frame 2's
            // dummy still goes out; only its WARTER is gone.
            assertTrue(TestSupport.awaitTrue(() -> oq.emitted().size() == 3, 3000),
                    "the third frame's dummy should still be emitted");
            assertTrue(TestSupport.awaitTrue(first::hasCompleted, 3000));
            assertTrue(TestSupport.awaitTrue(second::hasCompleted, 3000));
            assertTrue(first.isDisintegrated() && second.isDisintegrated(),
                    "the overflow must disintegrate all previous WARTERs");
            assertEquals(0, oq.warterPoolSize(),
                    "no WARTER survives an overflow, not even the new one");
            assertNull(oq.warterFor(2),
                    "the WARTER that triggered the overflow must not survive it");
            assertTrue(logs.anyMessageContains("WARTER pool overflow"),
                    "the overflow must be written to the log");

            // Frame 2's late result now finds no WARTER: it is discarded
            // and never emitted.
            oq.deliver(2, realResult(2.0));
            assertEquals(3, oq.emitted().size());
            oq.shutdown();
        }
    }

    @Test
    void blockedSlotTimeoutDefersItsDummyUntilThePointerReachesIt() throws Exception {
        OutputQueue oq = new OutputQueue(TestSupport.config(30.0, 64));
        SequenceTracker tracker = new SequenceTracker();
        oq.expect(record(tracker, 5));
        oq.expect(record(tracker, 6));

        // Frame 6's timer expires while 5 is still unresolved — the
        // interleaving a delayed timer thread could produce. The dummy
        // must not jump the queue, and the pointer must never land on an
        // already emitted slot.
        fireTimeout(oq, 6);
        assertEquals(0, oq.emitted().size(),
                "a blocked slot's dummy must wait for its turn");
        assertNull(oq.warterFor(6), "no WARTER before the dummy goes out");

        oq.deliver(5, realResult(5.0));
        assertEquals(List.of(5, 6), seqs(oq.emitted()),
                "5's real output, then 6's due dummy, in sequence order");
        assertFalse(oq.emitted().get(0).dummy());
        assertTrue(oq.emitted().get(1).dummy());
        assertNotNull(oq.warterFor(6),
                "the deferred dummy still launches its WARTER");
        oq.shutdown();
    }

    @Test
    void blockedSlotResultArrivingBeforeItsTurnBeatsTheDeferredDummy() throws Exception {
        OutputQueue oq = new OutputQueue(TestSupport.config(30.0, 64));
        SequenceTracker tracker = new SequenceTracker();
        oq.expect(record(tracker, 5));
        oq.expect(record(tracker, 6));

        fireTimeout(oq, 6); // 6's timer expires while it is blocked behind 5
        oq.deliver(6, realResult(6.0)); // but its result is here before its turn
        assertEquals(0, oq.emitted().size());

        oq.deliver(5, realResult(5.0));
        assertEquals(List.of(5, 6), seqs(oq.emitted()));
        assertTrue(oq.emitted().stream().noneMatch(OutputEnvelope::dummy),
                "a result that arrived before its turn goes out, not a dummy");
        assertNull(oq.warterFor(6), "no WARTER for a frame that made it");
        oq.shutdown();
    }

    @Test
    void duplicateDeliveryKeepsTheFirstResult() {
        OutputQueue oq = new OutputQueue(TestSupport.config(30.0, 64));
        SequenceTracker tracker = new SequenceTracker();
        oq.expect(record(tracker, 0));
        oq.expect(record(tracker, 1));
        oq.deliver(1, realResult(1.0));
        oq.deliver(1, realResult(9.0)); // duplicate: the first result wins
        oq.deliver(0, realResult(0.0));
        assertEquals(List.of(0, 1), seqs(oq.emitted()));
        assertEquals(1.0, oq.emitted().get(1).result().energy,
                "the first delivered result is the one that goes out");
        oq.shutdown();
    }

    /** Fires a slot's timer callback directly, in whatever order the test
     *  needs — the real timer thread's execution order is not controllable
     *  from outside, and the OQ must be correct under any of them. */
    private static void fireTimeout(OutputQueue oq, int seq) throws Exception {
        var method = OutputQueue.class.getDeclaredMethod("onTimeout", int.class);
        method.setAccessible(true);
        method.invoke(oq, seq);
    }

    @Test
    void gapSlotProducesDummySoOutputOrderCanAdvance() {
        OutputQueue oq = new OutputQueue(TestSupport.config(TIMEOUT, 64));
        SequenceTracker tracker = new SequenceTracker();
        oq.expectGap(0); // frame 0 never arrived
        oq.expect(record(tracker, 1));
        oq.deliver(1, realResult(1.0));

        assertTrue(TestSupport.awaitTrue(() -> oq.emitted().size() == 2, 3000),
                "the gap's dummy and then frame 1's real output should be emitted");
        assertEquals(List.of(0, 1), seqs(oq.emitted()));
        assertTrue(oq.emitted().get(0).dummy());
        assertFalse(oq.emitted().get(1).dummy());
        oq.shutdown();
    }

    @Test
    void resultDeliveredBeforeExpectIsEmittedWhenTheSlotOpens() {
        OutputQueue oq = new OutputQueue(TestSupport.config(30.0, 64));
        SequenceTracker tracker = new SequenceTracker();
        // The processor can outrun the arrival signal (it fires after the
        // frame is enqueued). The OQ must not lose such a result.
        oq.deliver(0, realResult(3.0));
        oq.expect(record(tracker, 0));
        assertEquals(List.of(0), seqs(oq.emitted()));
        oq.shutdown();
    }

    @Test
    void frameArrivingBelowTheEmissionPointerStillGetsItsOutput() {
        OutputQueue oq = new OutputQueue(TestSupport.config(30.0, 64));
        SequenceTracker tracker = new SequenceTracker();
        oq.expect(record(tracker, 5)); // emission starts at 5
        oq.deliver(5, realResult(5.0));
        assertEquals(List.of(5), seqs(oq.emitted()));

        // Frame 3 arrives only now (out-of-order arrival). It can no longer
        // join the ordered stream, but its submitter still needs an output.
        oq.expect(record(tracker, 3));
        oq.deliver(3, realResult(3.0));
        assertTrue(TestSupport.awaitTrue(() -> oq.emitted().size() == 2, 2000),
                "the late-arriving frame 3 must still produce an output");
        assertEquals(3, oq.emitted().get(1).seq());
        assertFalse(oq.emitted().get(1).dummy());
        oq.shutdown();
    }

    // --- Carlos's decisions, 2026-12-29 (backend-decisiones loop, round 1) ---

    @Test
    void warterLogsWhatTheLateFrameWantedToSay() throws InterruptedException {
        try (TestSupport.LogCapture logs = new TestSupport.LogCapture(Warter.class)) {
            OutputQueue oq = new OutputQueue(TestSupport.config(TIMEOUT, 64));
            SequenceTracker tracker = new SequenceTracker();
            oq.expect(record(tracker, 0));
            assertTrue(TestSupport.awaitTrue(() -> oq.warterFor(0) != null, 3000));
            Warter warter = oq.warterFor(0);

            AnalysisResult late = new AnalysisResult(432.5, 0.75, 0.25, true, null, false);
            oq.deliver(0, late);

            assertTrue(warter.awaitFinished(3000), "the WARTER should disintegrate");
            // The delay is measured AND the discarded content is in the log:
            // what the PF wanted to say is not thrown away in silence.
            assertTrue(logs.anyMessageContains("what it wanted to say"),
                    "the WARTER must log the late frame's content");
            assertTrue(logs.anyMessageContains("432.5"),
                    "the WARTER log must carry the discarded pitch value");
            assertSame(late, warter.lateResult(),
                    "the WARTER keeps the discarded result inspectable");
            assertEquals(1, oq.emitted().size());
            assertTrue(oq.emitted().get(0).dummy());
            oq.shutdown();
        }
    }

    @Test
    void lateResultWithoutWarterIsDiscardedWithItsContentInTheLog() {
        try (TestSupport.LogCapture logs = new TestSupport.LogCapture(OutputQueue.class)) {
            OutputQueue oq = new OutputQueue(TestSupport.config(30.0, 64));
            SequenceTracker tracker = new SequenceTracker();
            oq.expect(record(tracker, 0));
            oq.deliver(0, realResult(0.0)); // emitted at once; no WARTER exists
            assertEquals(1, oq.emitted().size());

            // A second, late delivery for the same frame (no WARTER waits):
            // the OQ discards it, but logs its delay and its content first.
            oq.deliver(0, new AnalysisResult(432.5, 0.75, 0.25, true, null, false));
            assertEquals(1, oq.emitted().size(), "the late result must not be emitted");
            assertTrue(logs.anyMessageContains("no WARTER is waiting")
                            && logs.anyMessageContains("432.5"),
                    "the discard without a WARTER must still log delay and content");
            oq.shutdown();
        }
    }

    @Test
    void retentionIsTheNfpWindow() throws InterruptedException {
        // NFP = 3 for this test: nothing older than 3 frames behind the
        // emission pointer may be kept.
        PipelineConfig config = new PipelineConfig(30.0, 64, 3, 0.02, 80, 1000, 0, 10);
        OutputQueue oq = new OutputQueue(config);
        SequenceTracker tracker = new SequenceTracker();
        for (int seq = 0; seq < 12; seq++) {
            oq.expect(record(tracker, seq));
            oq.deliver(seq, realResult(seq));
            assertNotNull(oq.drawerSync().awaitFrame(seq, 3000));
        }
        assertEquals(12 - 3, oq.retentionBelowSeq(),
                "the watermark sits NFP behind the emission pointer (12)");
        assertTrue(oq.slotCount() <= 4,
                "slots older than the window are freed, kept=" + oq.slotCount());
        assertTrue(oq.emitted().size() <= 4,
                "emitted envelopes older than the window are freed, kept="
                        + oq.emitted().size());
        assertEquals(11, oq.emitted().get(oq.emitted().size() - 1).seq(),
                "the newest output is always kept");
        oq.shutdown();
    }

    @Test
    void resultForAForgottenFrameIsDiscardedNotResurrected() throws InterruptedException {
        PipelineConfig config = new PipelineConfig(30.0, 64, 3, 0.02, 80, 1000, 0, 10);
        OutputQueue oq = new OutputQueue(config);
        SequenceTracker tracker = new SequenceTracker();
        java.util.concurrent.atomic.AtomicInteger discards =
                new java.util.concurrent.atomic.AtomicInteger();
        oq.setLateDiscardListener(seq -> discards.incrementAndGet());
        for (int seq = 0; seq < 10; seq++) {
            oq.expect(record(tracker, seq));
            oq.deliver(seq, realResult(seq));
            assertNotNull(oq.drawerSync().awaitFrame(seq, 3000));
        }
        int kept = oq.emitted().size();
        // Frame 0 is long forgotten (watermark is 10-3=7): a stray late
        // delivery must be discarded, never parked and re-emitted.
        oq.deliver(0, realResult(99.0));
        assertEquals(kept, oq.emitted().size(),
                "a forgotten frame's result must not be emitted again");
        assertEquals(1, discards.get(), "the discard is reported as a late discard");
        oq.shutdown();
    }

    // --- Round 2 audit: interactions between the decisions ---

    @Test
    void warterOutlivesItsPrunedSlotAndStillLogsTheContent() throws InterruptedException {
        try (TestSupport.LogCapture logs = new TestSupport.LogCapture(Warter.class)) {
            // Short timer so frame 0 dummies out; NFP = 2 so its slot is
            // pruned long before its late result shows up.
            PipelineConfig config = new PipelineConfig(TIMEOUT, 64, 2,
                    0.02, 80, 1000, 0, 10);
            OutputQueue oq = new OutputQueue(config);
            SequenceTracker tracker = new SequenceTracker();
            oq.expect(record(tracker, 0));
            assertTrue(TestSupport.awaitTrue(() -> oq.warterFor(0) != null, 3000),
                    "frame 0 dummies out and its WARTER waits");
            Warter warter = oq.warterFor(0);

            for (int seq = 1; seq <= 6; seq++) {
                oq.expect(record(tracker, seq));
                oq.deliver(seq, realResult(seq));
                assertNotNull(oq.drawerSync().awaitFrame(seq, 3000));
            }
            assertTrue(oq.retentionBelowSeq() > 0,
                    "slot 0 is forgotten by now (watermark=" + oq.retentionBelowSeq() + ")");

            int emittedBefore = oq.emitted().size();
            oq.deliver(0, new AnalysisResult(432.5, 0.75, 0.25, true, null, false));

            assertTrue(warter.awaitFinished(3000),
                    "the WARTER still receives its frame after the slot was pruned");
            assertTrue(logs.anyMessageContains("432.5"),
                    "and logs what the frame wanted to say");
            assertEquals(emittedBefore, oq.emitted().size(),
                    "the late result is discarded, never emitted");
            oq.shutdown();
        }
    }

    @Test
    void duplicateDeliveryLogsTheDiscardedContent() {
        try (TestSupport.LogCapture logs = new TestSupport.LogCapture(OutputQueue.class)) {
            OutputQueue oq = new OutputQueue(TestSupport.config(30.0, 64));
            SequenceTracker tracker = new SequenceTracker();
            oq.expect(record(tracker, 0));
            oq.expect(record(tracker, 1));
            // Slot 1 has its result but is blocked behind the pointer: a
            // second delivery for it is a duplicate whose content used to
            // be dropped with a bare warning.
            oq.deliver(1, realResult(1.0));
            oq.deliver(1, new AnalysisResult(432.5, 0.75, 0.25, true, null, false));
            assertTrue(logs.anyMessageContains("duplicate result")
                            && logs.anyMessageContains("432.5"),
                    "a discarded duplicate's content is logged, not silently dropped");
            oq.shutdown();
        }
    }

    @Test
    void shutdownDeliversEveryPendingEventToTheLog() {
        try (TestSupport.LogCapture oqLogs = new TestSupport.LogCapture(OutputQueue.class);
             TestSupport.LogCapture warterLogs = new TestSupport.LogCapture(Warter.class)) {
            OutputQueue oq = new OutputQueue(TestSupport.config(TIMEOUT, 64));
            SequenceTracker tracker = new SequenceTracker();
            oq.expect(record(tracker, 0)); // will dummy out and spawn a WARTER
            assertTrue(TestSupport.awaitTrue(() -> oq.warterFor(0) != null, 3000));
            Warter warter = oq.warterFor(0);
            oq.expect(record(tracker, 1)); // still waiting for its result at close

            oq.shutdown();

            assertTrue(warter.hasCompleted(),
                    "shutdown returns only after each WARTER wrote its final line");
            assertTrue(warterLogs.anyMessageContains("disintegrated without the frame"),
                    "the WARTER's closing event is in the log");
            assertTrue(oqLogs.anyMessageContains("seq=1")
                            && oqLogs.anyMessageContains("still waiting for its result"),
                    "a slot left waiting gets its closing line: no event is lost");
            assertTrue(oqLogs.anyMessageContains("shutdown complete"),
                    "the closing summary ends the session's record");
        }
    }

    private static List<Integer> seqs(List<OutputEnvelope> envelopes) {
        return envelopes.stream().map(OutputEnvelope::seq).toList();
    }
}
