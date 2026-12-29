// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Specification points 2 (AFB FIFO) and 3 (arrival signal). */
class AnalysisFrameBufferTest {

    @Test
    void fifoOrderIsArrivalOrderNotSequenceOrder() throws InterruptedException {
        AnalysisFrameBuffer afb = new AnalysisFrameBuffer(new ArrivalSignal());
        SequenceTracker tracker = new SequenceTracker();
        // Arrive out of sequence order: 2, 0, 1. The AFB must hand them back
        // in that same (true arrival) order.
        for (int seq : new int[]{2, 0, 1}) {
            afb.put(tracker.register("file_frame_" + seq, new byte[0], "audio/wav").record());
        }
        assertEquals(List.of(2, 0, 1), afb.peekSeqs());
        assertEquals(2, afb.take(100).seq());
        assertEquals(0, afb.take(100).seq());
        assertEquals(1, afb.take(100).seq());
        assertEquals(0, afb.size());
    }

    @Test
    void removeDrainsOneFrameAndKeepsTheFifoOrderOfTheRest() throws InterruptedException {
        AnalysisFrameBuffer afb = new AnalysisFrameBuffer(new ArrivalSignal());
        SequenceTracker tracker = new SequenceTracker();
        for (int seq : new int[]{0, 1, 2, 3}) {
            afb.put(tracker.register("file_frame_" + seq, new byte[0], "audio/wav").record());
        }
        assertTrue(afb.remove(1), "a frame still waiting can be drained");
        assertEquals(List.of(0, 2, 3), afb.peekSeqs(),
                "the rest keep their true arrival order");
        assertFalse(afb.remove(1), "draining the same frame twice finds nothing");
        assertFalse(afb.remove(99), "an unknown seq drains nothing");
        assertEquals(0, afb.take(100).seq());
        assertFalse(afb.remove(0),
                "a frame the processor already took is no longer in the buffer");
        assertEquals(List.of(2, 3), afb.peekSeqs());
    }

    @Test
    void arrivalSignalOpensAtArrivalAndPutNotifiesSubscribers() {
        ArrivalSignal signal = new ArrivalSignal();
        List<Integer> notified = new ArrayList<>();
        signal.subscribe(record -> notified.add(record.seq()));
        AnalysisFrameBuffer afb = new AnalysisFrameBuffer(signal);
        SequenceTracker tracker = new SequenceTracker();

        FrameRecord record = tracker.register("file_frame_0", new byte[0], "audio/wav").record();
        // The signal opens at arrival (registration): the frame is here and
        // has not been processed yet.
        assertTrue(record.pendingSignal().isOpen());
        afb.put(record);

        assertTrue(record.pendingSignal().isOpen());
        assertEquals(List.of(0), notified);
    }
}
