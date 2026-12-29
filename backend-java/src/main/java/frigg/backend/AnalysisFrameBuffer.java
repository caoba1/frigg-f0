// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.logging.Logger;

/**
 * The AFB (Analysis Frame Buffer): the FIFO queue of frames awaiting
 * processing (specification point 2). Frames are stored in arrival order
 * and taken out one by one, in their true order.
 */
public final class AnalysisFrameBuffer {

    private static final Logger LOG = Logger.getLogger(AnalysisFrameBuffer.class.getName());

    private final Deque<FrameRecord> queue = new ArrayDeque<>();
    private final ArrivalSignal signal;

    public AnalysisFrameBuffer(ArrivalSignal signal) {
        this.signal = signal;
    }

    /** Stores a frame at the tail and opens the arrival signal for it. */
    public void put(FrameRecord record) {
        synchronized (this) {
            queue.addLast(record);
            notifyAll();
            LOG.info("AFB: frame enqueued seq=" + record.seq() + " (depth=" + queue.size() + ")");
        }
        // Opening the arrival signal tells the OQ (and anyone subscribed)
        // that this frame is here and unprocessed.
        signal.fire(record);
    }

    /**
     * Takes the oldest frame out (FIFO). Waits up to {@code timeoutMillis}
     * when the buffer is empty; returns null on timeout.
     */
    public FrameRecord take(long timeoutMillis) throws InterruptedException {
        synchronized (this) {
            long deadline = System.currentTimeMillis() + timeoutMillis;
            while (queue.isEmpty()) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return null;
                }
                wait(remaining);
            }
            FrameRecord record = queue.removeFirst();
            LOG.info("AFB: frame dequeued seq=" + record.seq() + " (depth=" + queue.size() + ")");
            return record;
        }
    }

    /** Sequence numbers currently buffered, in FIFO order. */
    public synchronized List<Integer> peekSeqs() {
        List<Integer> result = new ArrayList<>(queue.size());
        for (FrameRecord record : queue) {
            result.add(record.seq());
        }
        return result;
    }

    /** The buffered frame with the given seq, without removing it. */
    public synchronized FrameRecord peek(int seq) {
        for (FrameRecord record : queue) {
            if (record.seq() == seq) {
                return record;
            }
        }
        return null;
    }

    public synchronized int size() {
        return queue.size();
    }
}
