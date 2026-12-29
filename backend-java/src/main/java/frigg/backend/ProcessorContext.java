// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.ArrayList;
import java.util.List;

/**
 * What a processor sees while it processes a frame (specification point 5):
 * it knows it is processing the present frame, whether it already has the
 * future block and the past blocks, and it can reach any frame up to NFP
 * frames into the past.
 */
public final class ProcessorContext {

    private final FrameRecord present;
    private final int presentSeq;
    private final FrameHistory history;

    ProcessorContext(FrameRecord present, FrameHistory history) {
        this.present = present;
        // The context is a snapshot: it always answers about THIS present
        // frame, even if the pipeline has already moved on to later frames.
        this.presentSeq = present.seq();
        this.history = history;
    }

    /** The frame being processed right now. */
    public FrameRecord present() {
        return present;
    }

    /** True when at least the immediately previous frame is available. */
    public boolean hasPast() {
        return history.nfp() >= 1 && past(1) != null;
    }

    /** True when the next frame has already arrived. */
    public boolean hasFuture() {
        return future() != null;
    }

    /** The frame {@code n} frames before the present (1..NFP). */
    public FrameRecord past(int n) {
        return history.pastFrom(presentSeq, n);
    }

    /** All reachable past frames, oldest first, up to NFP of them. */
    public List<FrameRecord> pastFrames() {
        List<FrameRecord> result = new ArrayList<>();
        for (int n = history.nfp(); n >= 1; n--) {
            FrameRecord record = history.pastFrom(presentSeq, n);
            if (record != null) {
                result.add(record);
            }
        }
        return result;
    }

    /** The next frame, if it has already arrived. */
    public FrameRecord future() {
        return history.futureFrom(presentSeq);
    }
}
