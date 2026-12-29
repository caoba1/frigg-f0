// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What a processor sees while it processes a frame (specification point 5):
 * it knows it is processing the present frame, whether it already has the
 * future block and the past blocks, and it can reach any frame up to NFP
 * frames into the past.
 *
 * The context is a snapshot, taken when the processor starts on the frame:
 * the past window and the future frame are captured at that moment, so
 * reading the context later — after the pipeline has moved on and the
 * history has evicted beyond NFP — still answers about THIS present frame
 * and the neighbourhood it had when it was processed (loop-4 finding L4-7).
 */
public final class ProcessorContext {

    private final FrameRecord present;
    private final int presentSeq;
    private final int nfp;
    /** Past frames by distance from the present (1 = immediately previous);
     *  only frames that had arrived are present in the map. */
    private final Map<Integer, FrameRecord> pastByDistance;
    private final FrameRecord future;

    ProcessorContext(FrameRecord present, FrameHistory history) {
        this.present = present;
        // The context is a snapshot: it always answers about THIS present
        // frame, even if the pipeline has already moved on to later frames.
        this.presentSeq = present.seq();
        this.nfp = history.nfp();
        this.pastByDistance = new HashMap<>();
        for (int n = 1; n <= nfp; n++) {
            FrameRecord past = history.pastFrom(presentSeq, n);
            if (past != null) {
                pastByDistance.put(n, past);
            }
        }
        this.future = history.futureFrom(presentSeq);
    }

    /** The frame being processed right now. */
    public FrameRecord present() {
        return present;
    }

    /** True when at least the immediately previous frame is available. */
    public boolean hasPast() {
        return nfp >= 1 && past(1) != null;
    }

    /** True when the next frame has already arrived. */
    public boolean hasFuture() {
        return future() != null;
    }

    /** The frame {@code n} frames before the present (1..NFP). Throws
     *  NfpExceededException when n &gt; NFP, as the history does. */
    public FrameRecord past(int n) {
        if (n < 1) {
            throw new IllegalArgumentException("n must be >= 1, got " + n);
        }
        if (n > nfp) {
            throw new NfpExceededException(n, nfp);
        }
        return pastByDistance.get(n);
    }

    /** All reachable past frames, oldest first, up to NFP of them. */
    public List<FrameRecord> pastFrames() {
        List<FrameRecord> result = new ArrayList<>();
        for (int n = nfp; n >= 1; n--) {
            FrameRecord record = pastByDistance.get(n);
            if (record != null) {
                result.add(record);
            }
        }
        return result;
    }

    /** The next frame, if it had already arrived when processing started. */
    public FrameRecord future() {
        return future;
    }
}
