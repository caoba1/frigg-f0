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

/** Specification point 1: frames are identifiable and locatable. */
class SequenceTrackerTest {

    private static FrameRecord register(SequenceTracker tracker, String frameId) {
        return tracker.register(frameId, new byte[0], "audio/wav").record();
    }

    @Test
    void sequenceIsParsedFromFrameIdAndArrivalIsRecorded() {
        SequenceTracker tracker = new SequenceTracker();
        FrameRecord first = register(tracker, "file_frame_0");
        FrameRecord second = register(tracker, "file_frame_1");

        assertEquals(0, first.seq());
        assertEquals(1, second.seq());
        assertEquals(0, first.arrivalIndex());
        assertEquals(1, second.arrivalIndex());
        assertTrue(second.arrivedNanos() >= first.arrivedNanos());
        assertTrue(tracker.hasArrived(0));
        assertFalse(tracker.hasArrived(7));
    }

    @Test
    void gapsAreDetectedAndFramesCanBeLocated() {
        SequenceTracker tracker = new SequenceTracker();
        register(tracker, "file_frame_0");
        register(tracker, "file_frame_1");
        SequenceTracker.Registration reg = tracker.register("file_frame_4", new byte[0], "audio/wav");

        assertEquals(List.of(2, 3), reg.newGaps());
        assertEquals(List.of(2, 3), tracker.missing());
        assertTrue(tracker.isMissing(2));
        assertFalse(tracker.isMissing(4));
        // Locating neighbours: seq 4's predecessor (3) has not arrived,
        // seq 1's successor (2) has not arrived, seq 0's successor has.
        assertNull(tracker.predecessor(4));
        assertNull(tracker.successor(1));
        assertEquals(1, tracker.successor(0).seq());
        assertEquals(0, tracker.predecessor(1).seq());
    }

    @Test
    void arrivalOrderIsIndependentOfSequenceOrder() {
        SequenceTracker tracker = new SequenceTracker();
        register(tracker, "file_frame_5");
        register(tracker, "file_frame_3");
        assertEquals(List.of(5, 3), tracker.arrivalOrder());
    }

    @Test
    void duplicateKeepsTheFirstArrival() {
        SequenceTracker tracker = new SequenceTracker();
        FrameRecord first = register(tracker, "file_frame_2");
        FrameRecord duplicate = register(tracker, "file_frame_2");
        assertSame(first, duplicate);
        FrameRecord next = register(tracker, "file_frame_3");
        assertEquals(1, next.arrivalIndex()); // the duplicate consumed no index
    }

    @Test
    void frameIdWithoutNumberFallsBackToArrivalOrder() {
        SequenceTracker tracker = new SequenceTracker();
        register(tracker, "file_frame_5");
        FrameRecord assigned = register(tracker, "mystery_frame");
        assertEquals(6, assigned.seq());
    }

    @Test
    void forgetBelowReleasesOldRecordsAndForgottenFramesAreNotMissing() {
        SequenceTracker tracker = new SequenceTracker();
        for (int seq = 0; seq < 10; seq++) {
            register(tracker, "file_frame_" + seq);
        }
        tracker.forgetBelow(7); // retention is the NFP window (Carlos, 2026-12-29)

        assertEquals(3, tracker.size(), "only the window's records are kept");
        assertNull(tracker.get(3), "an old record is forgotten");
        assertNotNull(tracker.get(9), "a recent record is kept");
        assertFalse(tracker.isMissing(3),
                "a forgotten frame arrived and was released; it is not missing");
        assertTrue(tracker.missing().isEmpty(),
                "forgotten frames do not reappear as gaps");
        assertEquals(7, tracker.forgottenBelow());
    }
}
