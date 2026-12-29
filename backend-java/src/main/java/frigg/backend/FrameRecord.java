// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * One frame plus everything needed to locate it in the sequence: its
 * sequence number, its position in arrival order, and its arrival
 * timestamps (specification point 1).
 *
 * Packaging rule (Carlos, 2026-12-29): the frame is packed in the clear,
 * with no encryption and no quantization — {@link #data()} holds the
 * frame's bytes exactly as they arrived, and the whole pipeline (AFB,
 * processor, OQ) passes them through untouched, exactly as the frame came
 * out.
 */
public final class FrameRecord {

    private final int seq;
    private final String frameId;
    private final byte[] data;
    private final String filetype;
    private final int arrivalIndex;
    private final long arrivedNanos;
    private final long arrivedEpochMillis;
    private final PendingSignal pendingSignal = new PendingSignal();
    private volatile FrameState state = FrameState.ARRIVED;

    FrameRecord(int seq, String frameId, byte[] data, String filetype, int arrivalIndex,
                long arrivedNanos, long arrivedEpochMillis) {
        this.seq = seq;
        this.frameId = frameId;
        this.data = data;
        this.filetype = filetype;
        this.arrivalIndex = arrivalIndex;
        this.arrivedNanos = arrivedNanos;
        this.arrivedEpochMillis = arrivedEpochMillis;
    }

    public int seq() {
        return seq;
    }

    public String frameId() {
        return frameId;
    }

    public byte[] data() {
        return data;
    }

    public String filetype() {
        return filetype;
    }

    /** 0,1,2,... in the order frames arrived at the backend. */
    public int arrivalIndex() {
        return arrivalIndex;
    }

    /** Monotonic arrival timestamp (System.nanoTime()). */
    public long arrivedNanos() {
        return arrivedNanos;
    }

    /** Wall-clock arrival timestamp (System.currentTimeMillis()). */
    public long arrivedEpochMillis() {
        return arrivedEpochMillis;
    }

    public FrameState state() {
        return state;
    }

    public void state(FrameState newState) {
        this.state = newState;
    }

    /** Signal that is open while this frame has arrived and is unprocessed. */
    public PendingSignal pendingSignal() {
        return pendingSignal;
    }

    @Override
    public String toString() {
        return "FrameRecord[seq=" + seq + ", frameId=" + frameId
                + ", arrivalIndex=" + arrivalIndex + ", state=" + state + "]";
    }
}
