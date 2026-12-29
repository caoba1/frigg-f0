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
 *
 * One way out besides the processor's {@link #take(long)}: the dummy
 * drain. A frame whose OQ slot has already resolved as dummy — its
 * output fate is definitive and its late discard is already governed by
 * the WARTER the OQ launched for it — does not need to keep occupying
 * the buffer (Carlos's rule, 2026-12-29, closing finding H2 of the
 * dead-analyzer loop): {@link #remove(int)} takes it out, bytes and all,
 * so under a sustained analyzer death the buffer holds only frames whose
 * fate is still open, never the whole session.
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

    /**
     * Takes the buffered frame with the given seq out of the buffer
     * without processing it (the dummy drain — see the class comment).
     * Only a frame still waiting here can be drained: a frame the
     * processor already took is in its hands, not in the buffer, and its
     * late result still travels the WARTER path as always. Returns true
     * when a frame was actually removed.
     */
    public boolean remove(int seq) {
        synchronized (this) {
            boolean removed = queue.removeIf(record -> record.seq() == seq);
            if (removed) {
                LOG.info("AFB: frame drained seq=" + seq
                        + " — its slot already resolved as dummy and its "
                        + "late discard is governed by its WARTER; it no "
                        + "longer occupies the buffer (depth=" + queue.size() + ")");
            }
            return removed;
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
