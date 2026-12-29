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

    private static List<Integer> seqs(List<OutputEnvelope> envelopes) {
        return envelopes.stream().map(OutputEnvelope::seq).toList();
    }
}
