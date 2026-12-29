// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Specification point 5, loop-4 finding L4-7: the processor context is a
 * snapshot. Reading it after the pipeline moved on (and the history
 * evicted beyond NFP) still answers about the present it was taken at.
 */
class ProcessorContextTest {

    private static FrameRecord record(SequenceTracker tracker, int seq) {
        return tracker.register("file_frame_" + seq, new byte[0], "audio/wav").record();
    }

    @Test
    void contextReadLateStillSeesThePastItHadWhenProcessing() {
        SequenceTracker tracker = new SequenceTracker();
        FrameHistory history = new FrameHistory(6);
        // Frames 0..9 have arrived; the processor is working on 8, and the
        // future block (9) is already there.
        for (int seq = 0; seq <= 9; seq++) {
            history.add(record(tracker, seq));
        }
        history.setPresent(8);
        FrameRecord present = history.get(8);
        ProcessorContext context = new ProcessorContext(present, history);

        // The pipeline moves far ahead: the live history now evicts
        // everything the context was looking at.
        for (int seq = 10; seq <= 30; seq++) {
            history.add(record(tracker, seq));
        }
        history.setPresent(30);
        assertEquals(24, history.past(6).seq(),
                "sanity: the live history really did move on");

        // The snapshot still answers about frame 8's neighbourhood.
        assertSame(present, context.present());
        assertTrue(context.hasPast());
        assertEquals(7, context.past(1).seq());
        assertEquals(2, context.past(6).seq(),
                "the full NFP window survives in the snapshot");
        assertEquals(6, context.pastFrames().size());
        assertThrows(NfpExceededException.class, () -> context.past(7),
                "the NFP limit still applies to a snapshot read");
        assertNotNull(context.future(),
                "the future frame that had arrived is part of the snapshot");
        assertEquals(9, context.future().seq());
    }
}
