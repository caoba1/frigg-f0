// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The output/drawer synchronization (Carlos, 2026-12-29), part of the OQ's
 * output contract: when a frame comes out of the OQ it waits, because the
 * drawer (the component that draws in the frontend) is also waiting — the
 * frame that leaves waits for the drawer, and the drawer waits for the
 * frame. They meet here:
 *
 * - The OQ side {@link #offer(OutputEnvelope) offers} each emitted output.
 *   From that moment the frame is out and waiting for the drawer:
 *   {@link #isWaitingForDrawer(int)} is true.
 * - The drawer side {@link #awaitFrame(int, long) waits} for the frame it
 *   wants to draw. Whichever side arrives first waits for the other.
 *   Collecting the frame ends the wait on both sides.
 * - The output side can also {@link #awaitCollected(int, long) wait} until
 *   the drawer has collected a frame.
 *
 * In the HTTP server, the drawer's agent is the request handler itself: it
 * collects the frame's output with awaitFrame() and the response carries
 * the frame to the frontend's drawer.
 */
public final class DrawerSync {

    private static final Logger LOG = Logger.getLogger(DrawerSync.class.getName());

    private final Map<Integer, OutputEnvelope> offered = new HashMap<>();
    private final Set<Integer> collected = new HashSet<>();
    private Consumer<Integer> onCollected;
    /** Retention watermark (Carlos's decision, 2026-12-29: retention is
     *  the NFP window): seqs strictly below this that the drawer already
     *  collected have been forgotten. Only ever advances. */
    private int forgottenBelow = Integer.MIN_VALUE;

    public synchronized void setOnCollected(Consumer<Integer> listener) {
        this.onCollected = listener;
    }

    /** OQ side: a frame's output has left the OQ and now waits for the drawer. */
    public synchronized void offer(OutputEnvelope envelope) {
        offered.put(envelope.seq(), envelope);
        LOG.info("DrawerSync: output for seq=" + envelope.seq()
                + " is out and waiting for the drawer");
        notifyAll();
    }

    /**
     * Drawer side: waits up to {@code timeoutMillis} for the output of the
     * frame with the given seq, and collects it. Returns null on timeout.
     * Collecting an already-collected frame returns it again immediately.
     */
    public OutputEnvelope awaitFrame(int seq, long timeoutMillis)
            throws InterruptedException {
        OutputEnvelope envelope;
        boolean firstCollection;
        synchronized (this) {
            long deadline = System.currentTimeMillis() + timeoutMillis;
            while (!offered.containsKey(seq)) {
                if (seq < forgottenBelow) {
                    // Already collected once and since forgotten under the
                    // NFP retention window: it will not be offered again.
                    return null;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return null;
                }
                wait(remaining);
            }
            envelope = offered.get(seq);
            firstCollection = collected.add(seq);
            if (firstCollection) {
                notifyAll();
            }
        }
        if (firstCollection) {
            LOG.info("DrawerSync: the drawer collected seq=" + seq);
            Consumer<Integer> listener = onCollected;
            if (listener != null) {
                try {
                    listener.accept(seq);
                } catch (RuntimeException e) {
                    LOG.log(Level.SEVERE, "DrawerSync: onCollected listener failed for seq="
                            + seq, e);
                }
            }
        }
        return envelope;
    }

    /**
     * Output side: waits up to {@code timeoutMillis} until the drawer has
     * collected the frame with the given seq. Returns true if collected.
     */
    public synchronized boolean awaitCollected(int seq, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!collected.contains(seq)) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return false;
            }
            wait(remaining);
        }
        return true;
    }

    /** True while the frame's output is out and the drawer has not taken it. */
    public synchronized boolean isWaitingForDrawer(int seq) {
        return offered.containsKey(seq) && !collected.contains(seq);
    }

    public synchronized boolean isCollected(int seq) {
        return collected.contains(seq);
    }

    /**
     * Forgets what the drawer already collected below {@code bound}
     * (retention is the NFP window, Carlos's decision 2026-12-29). An
     * output still waiting for the drawer is never forgotten: the drawer
     * sync rule outranks retention for a frame not yet collected.
     */
    public synchronized void forgetBelow(int bound) {
        if (bound > forgottenBelow) {
            forgottenBelow = bound;
        }
        offered.keySet().removeIf(seq -> seq < bound && collected.contains(seq));
        collected.removeIf(seq -> seq < bound && !offered.containsKey(seq));
        notifyAll();
    }

    /** How many outputs are currently offered to the drawer (kept). */
    public synchronized int offeredCount() {
        return offered.size();
    }

    /** How many outputs are currently waiting for the drawer. */
    public synchronized int waitingCount() {
        int count = 0;
        for (int seq : offered.keySet()) {
            if (!collected.contains(seq)) {
                count++;
            }
        }
        return count;
    }
}
