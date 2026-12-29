// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Specification point 5: the processor's view — present, future, and the
 * past up to NFP frames back. NFP is 6 (Carlos, 2026-12-29).
 */
class FrameHistoryTest {

    private static FrameRecord record(SequenceTracker tracker, int seq) {
        return tracker.register("file_frame_" + seq, new byte[0], "audio/wav").record();
    }

    @Test
    void nfpDefaultsToSix() {
        assertEquals(6, PipelineConfig.fromEnvironment().nfpFramesPast);
        assertEquals(6, new FrameHistory(6).nfp());
    }

    @Test
    void processorReachesUpToNfpFramesIntoThePastAndNoFurther() {
        FrameHistory history = new FrameHistory(6);
        SequenceTracker tracker = new SequenceTracker();
        for (int seq = 0; seq <= 7; seq++) {
            history.add(record(tracker, seq));
        }
        history.setPresent(7);
        ProcessorContext context = new ProcessorContext(tracker.get(7), history);

        assertEquals(7, context.present().seq());
        assertTrue(context.hasPast());
        assertEquals(6, context.past(1).seq());
        assertEquals(1, context.past(6).seq()); // exactly NFP frames back: allowed
        assertThrows(NfpExceededException.class, () -> context.past(7),
                "looking 7 frames back with NFP=6 must be refused");
        assertEquals(6, context.pastFrames().size());
        assertEquals(1, context.pastFrames().get(0).seq()); // oldest first
    }

    @Test
    void framesOlderThanTheNfpWindowAreEvicted() {
        FrameHistory history = new FrameHistory(6);
        SequenceTracker tracker = new SequenceTracker();
        for (int seq = 0; seq <= 7; seq++) {
            history.add(record(tracker, seq));
        }
        history.setPresent(7);
        assertNull(history.get(0), "seq 0 is 7 frames back: outside the NFP window");
    }

    @Test
    void processorKnowsWhetherItHasTheFutureBlock() {
        FrameHistory history = new FrameHistory(6);
        SequenceTracker tracker = new SequenceTracker();
        history.add(record(tracker, 0));
        history.add(record(tracker, 1));
        history.setPresent(0);
        ProcessorContext atZero = new ProcessorContext(tracker.get(0), history);
        assertTrue(atZero.hasFuture());
        assertEquals(1, atZero.future().seq());

        history.setPresent(1);
        ProcessorContext atOne = new ProcessorContext(tracker.get(1), history);
        assertFalse(atOne.hasFuture());
        assertNull(atOne.future());
    }

    @Test
    void missingPastFrameReadsAsAbsentNotAsError() {
        FrameHistory history = new FrameHistory(6);
        SequenceTracker tracker = new SequenceTracker();
        history.add(record(tracker, 3)); // frames 0..2 never arrived
        history.setPresent(3);
        ProcessorContext context = new ProcessorContext(tracker.get(3), history);
        assertFalse(context.hasPast());
        assertNull(context.past(1));
    }
}
