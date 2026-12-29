// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.LinkedHashMap;
import java.util.Map;

/** Thrown when a processor tries to look further into the past than NFP. */
class NfpExceededException extends IllegalArgumentException {
    NfpExceededException(int requested, int nfp) {
        super("Cannot look " + requested + " frames into the past: NFP is " + nfp);
    }
}

/**
 * The frames a processor can see around the one it is processing
 * (specification point 5): the present frame, the past frames up to NFP
 * ("number frames past") back, and the future frame if it has already
 * arrived. Frames older than the NFP window are evicted once the present
 * moves past them, so {@link #past(int)} beyond NFP fails loudly instead of
 * silently returning stale data.
 */
public final class FrameHistory {

    private final int nfp;
    private final Map<Integer, FrameRecord> frames = new LinkedHashMap<>();
    private Integer presentSeq;

    public FrameHistory(int nfpFramesPast) {
        if (nfpFramesPast < 0) {
            throw new IllegalArgumentException("nfpFramesPast must be >= 0");
        }
        this.nfp = nfpFramesPast;
    }

    public int nfp() {
        return nfp;
    }

    public synchronized void add(FrameRecord record) {
        frames.put(record.seq(), record);
    }

    /** Marks seq as the present frame and evicts frames outside the window. */
    public synchronized void setPresent(int seq) {
        presentSeq = seq;
        int oldestKept = seq - nfp;
        frames.keySet().removeIf(s -> s < oldestKept);
    }

    public synchronized Integer presentSeq() {
        return presentSeq;
    }

    public synchronized FrameRecord get(int seq) {
        return frames.get(seq);
    }

    /**
     * The frame {@code n} frames before the present (1 = the immediately
     * previous frame). Returns null when that frame never arrived (or was
     * the dummy-filled gap). Throws NfpExceededException when n &gt; NFP.
     */
    public synchronized FrameRecord past(int n) {
        if (presentSeq == null) {
            throw new IllegalStateException("No present frame set");
        }
        return pastFrom(presentSeq, n);
    }

    /** The frame {@code n} frames before an explicit present frame. */
    public synchronized FrameRecord pastFrom(int fromSeq, int n) {
        if (n < 1) {
            throw new IllegalArgumentException("n must be >= 1, got " + n);
        }
        if (n > nfp) {
            throw new NfpExceededException(n, nfp);
        }
        return frames.get(fromSeq - n);
    }

    /** The next frame (present + 1) if it has already arrived, else null. */
    public synchronized FrameRecord future() {
        if (presentSeq == null) {
            throw new IllegalStateException("No present frame set");
        }
        return futureFrom(presentSeq);
    }

    /** The frame right after an explicit present frame, if it arrived. */
    public synchronized FrameRecord futureFrom(int fromSeq) {
        return frames.get(fromSeq + 1);
    }
}
