// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The Output Queue, the OQ — "el cerebro de la empresa"
 * (specification point 4).
 *
 * The OQ learns from the arrival signal that a frame exists and is waiting
 * for output ({@link #expect(FrameRecord)}), and starts a timer for it.
 * Outputs leave the OQ strictly in sequence order. If a frame's result does
 * not arrive within the configured timeout, the OQ emits a dummy output for
 * that frame — clearly marked as dummy — and launches a WARTER to wait for
 * the late frame. When the frame finally arrives, its WARTER logs the
 * delay, discards it, and disintegrates. If the WARTER pool grows beyond
 * the configured maximum, all WARTERs disintegrate and the event is logged.
 *
 * Overflow reading (Carlos's decision, 2026-12-29): when the pool is full
 * and one more WARTER would be launched, ALL WARTERs disintegrate —
 * including the new one that triggered the overflow. The new WARTER does
 * not enter the emptied pool; no WARTER survives an overflow.
 *
 * A dummy is only ever emitted at the emission pointer (or immediately for
 * a detached slot, which no longer belongs to the ordered stream): if a
 * blocked slot's timer expires before its turn comes, the slot is marked
 * expired and its dummy goes out when the pointer reaches it. The strict
 * output order therefore holds by construction, not by timer luck.
 */
public final class OutputQueue {

    private static final Logger LOG = Logger.getLogger(OutputQueue.class.getName());

    private static final class Slot {
        final int seq;
        String frameId;            // null for a gap slot (frame never arrived)
        final long deadlineNanos;
        /** True when the frame arrived after the emission pointer had
         *  already passed its seq: it can no longer join the ordered
         *  stream, so its output is emitted on its own as soon as it is
         *  ready (or as a dummy when its timer expires). */
        final boolean detached;
        AnalysisResult result;     // set by deliver()
        boolean emitted;
        /** True when the slot's timer expired while the slot was still
         *  blocked behind the emission pointer: its dummy is due, and
         *  goes out the moment the pointer reaches this slot (unless the
         *  real result has arrived in the meantime). */
        boolean expired;
        ScheduledFuture<?> timer;

        Slot(int seq, String frameId, long deadlineNanos, boolean detached) {
            this.seq = seq;
            this.frameId = frameId;
            this.deadlineNanos = deadlineNanos;
            this.detached = detached;
        }
    }

    private final PipelineConfig config;
    private final DrawerSync drawerSync = new DrawerSync();
    private final ScheduledExecutorService timers;
    private final Map<Integer, Slot> slots = new HashMap<>();
    private final Map<Integer, Warter> warterPool = new HashMap<>();
    private final List<OutputEnvelope> emitted = new ArrayList<>();
    private final List<Consumer<OutputEnvelope>> listeners = new ArrayList<>();
    private Consumer<Integer> lateDiscardListener;
    private Integer nextEmitSeq;

    public OutputQueue(PipelineConfig config) {
        this.config = config;
        ThreadFactory daemonFactory = runnable -> {
            Thread thread = new Thread(runnable, "oq-timer");
            thread.setDaemon(true);
            return thread;
        };
        this.timers = Executors.newSingleThreadScheduledExecutor(daemonFactory);
    }

    public synchronized void addListener(Consumer<OutputEnvelope> listener) {
        listeners.add(listener);
    }

    /** Called when a late result is discarded (handed to its WARTER, or
     *  dropped because no WARTER was waiting anymore). */
    public synchronized void setLateDiscardListener(Consumer<Integer> listener) {
        this.lateDiscardListener = listener;
    }

    private void notifyLateDiscarded(int seq) {
        Consumer<Integer> listener = lateDiscardListener;
        if (listener != null) {
            try {
                listener.accept(seq);
            } catch (RuntimeException e) {
                LOG.log(Level.SEVERE, "OQ: late-discard listener failed for seq=" + seq, e);
            }
        }
    }

    /**
     * The arrival signal reached the OQ: this frame is waiting for output.
     * Starts the frame's timer.
     */
    public synchronized void expect(FrameRecord record) {
        openSlot(record.seq(), record.frameId());
    }

    /**
     * Opens an output slot for a sequence number the tracker reported as a
     * gap: the frame has not arrived, but output order requires its slot.
     * Its timer runs from now; if the frame never shows up, a dummy goes
     * out and a WARTER waits for it.
     */
    public synchronized void expectGap(int seq) {
        openSlot(seq, null);
    }

    private void openSlot(int seq, String frameId) {
        Slot existing = slots.get(seq);
        if (existing != null) {
            // A result may have been parked before the signal arrived; just
            // complete the slot's identity in that case.
            if (existing.frameId == null && frameId != null) {
                existing.frameId = frameId;
                LOG.fine("OQ: slot for seq=" + seq + " already open (parked result)");
            } else {
                LOG.fine("OQ: slot already open for seq=" + seq + "; ignoring duplicate expect");
            }
            return;
        }
        if (nextEmitSeq == null) {
            nextEmitSeq = seq;
        }
        boolean detached = seq < nextEmitSeq;
        long timeoutMillis = Math.round(config.oqFrameTimeoutSeconds * 1000.0);
        Slot slot = new Slot(seq, frameId,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis), detached);
        slots.put(seq, slot);
        slot.timer = timers.schedule(() -> onTimeout(seq), timeoutMillis, TimeUnit.MILLISECONDS);
        LOG.info("OQ: expecting output for seq=" + seq + " (frame_id=" + frameId
                + "), timer " + config.oqFrameTimeoutSeconds + " s");
        tryEmitLocked();
    }

    /**
     * A processor delivers a frame's result to the OQ. Results are emitted
     * in sequence order; a result for a frame whose dummy already went out
     * is handed to its WARTER (or discarded if no WARTER waits anymore).
     */
    public synchronized void deliver(int seq, AnalysisResult result) {
        Slot slot = slots.get(seq);
        if (slot == null) {
            // The processor finished before the arrival signal opened the
            // slot (the AFB fires the signal after enqueueing). Park the
            // result in a slot so expect() can emit it right away.
            LOG.info("OQ: result for seq=" + seq + " arrived before its slot; parking it");
            boolean detached = nextEmitSeq != null && seq < nextEmitSeq;
            slot = new Slot(seq, null, System.nanoTime(), detached);
            slot.result = result;
            slots.put(seq, slot);
            if (nextEmitSeq == null) {
                nextEmitSeq = seq;
            }
            afterResultLocked(slot);
            return;
        }
        if (slot.emitted) {
            Warter warter = warterPool.get(seq);
            if (warter != null && warter.onLateArrival(result)) {
                LOG.info("OQ: late result for seq=" + seq + " handed to its WARTER");
            } else {
                LOG.warning("OQ: late result for seq=" + seq
                        + " but no WARTER is waiting; discarding it");
            }
            notifyLateDiscarded(seq);
            return;
        }
        if (slot.result != null) {
            // A second delivery for a frame that already has its result
            // (e.g. a duplicated submission reprocessed): the first result
            // wins, mirroring the tracker's first-arrival rule.
            LOG.warning("OQ: duplicate result for seq=" + seq
                    + "; keeping the first one");
            return;
        }
        slot.result = result;
        LOG.info("OQ: result received for seq=" + seq);
        afterResultLocked(slot);
    }

    /** Emits a slot that just received its result: on its own when the slot
     *  is detached from the ordered stream, otherwise via the ordered
     *  emission pointer. */
    private void afterResultLocked(Slot slot) {
        if (slot.detached) {
            if (slot.timer != null) {
                slot.timer.cancel(false);
            }
            emitLocked(new OutputEnvelope(slot.frameId, slot.seq, slot.result, false));
            slot.emitted = true;
        } else {
            tryEmitLocked();
        }
    }

    private void onTimeout(int seq) {
        synchronized (this) {
            Slot slot = slots.get(seq);
            if (slot == null || slot.emitted || slot.result != null) {
                return;
            }
            if (!slot.detached && nextEmitSeq != null && seq != nextEmitSeq) {
                // Blocked behind the emission pointer: the dummy must not
                // jump the queue (outputs leave strictly in sequence
                // order), and the pointer must never step onto an already
                // emitted slot. Mark the slot expired; tryEmitLocked emits
                // its dummy the moment its turn comes.
                slot.expired = true;
                LOG.warning("OQ: frame seq=" + seq + " did not arrive within "
                        + config.oqFrameTimeoutSeconds + " s — its DUMMY output "
                        + "is due and will go out when the emission pointer "
                        + "reaches it");
                return;
            }
            emitDummyLocked(slot);
            tryEmitLocked();
        }
    }

    /** Emits the marked dummy for a slot whose result never came, advances
     *  the emission pointer if the slot was at it, and launches its WARTER. */
    private void emitDummyLocked(Slot slot) {
        LOG.warning("OQ: frame seq=" + slot.seq + " did not arrive within "
                + config.oqFrameTimeoutSeconds + " s — emitting DUMMY output "
                + "and launching a WARTER");
        emitLocked(new OutputEnvelope(slot.frameId, slot.seq,
                AnalysisResult.dummy(config.oqFrameTimeoutSeconds), true));
        slot.emitted = true;
        if (nextEmitSeq != null && slot.seq == nextEmitSeq) {
            nextEmitSeq++;
        }
        spawnWarterLocked(slot.seq, slot.deadlineNanos);
    }

    private void tryEmitLocked() {
        while (nextEmitSeq != null) {
            Slot slot = slots.get(nextEmitSeq);
            if (slot == null) {
                return;
            }
            if (slot.emitted) {
                // Defensive: the pointer never rests on an emitted slot.
                nextEmitSeq++;
                continue;
            }
            if (slot.result == null) {
                if (slot.expired) {
                    emitDummyLocked(slot);
                    continue;
                }
                return;
            }
            if (slot.timer != null) {
                slot.timer.cancel(false);
            }
            emitLocked(new OutputEnvelope(slot.frameId, slot.seq, slot.result, false));
            slot.emitted = true;
            nextEmitSeq++;
        }
    }

    private void emitLocked(OutputEnvelope envelope) {
        emitted.add(envelope);
        LOG.info("OQ: output emitted seq=" + envelope.seq() + " dummy=" + envelope.dummy());
        // Listeners first (they record the emission, e.g. the frame's
        // EMITTED state), and only then is the output offered to the
        // drawer rendezvous — so a fast drawer can never collect a frame
        // whose emission has not been recorded yet.
        for (Consumer<OutputEnvelope> listener : new ArrayList<>(listeners)) {
            try {
                listener.accept(envelope);
            } catch (RuntimeException e) {
                LOG.log(Level.SEVERE, "OQ: output listener failed for seq="
                        + envelope.seq(), e);
            }
        }
        // The frame is out: from here it waits for the drawer, which is
        // waiting for it (see DrawerSync — the output contract).
        drawerSync.offer(envelope);
    }

    private void spawnWarterLocked(int seq, long deadlineNanos) {
        if (warterPool.size() >= config.warterPoolMax) {
            // Carlos's decision (2026-12-29): on overflow ALL WARTERs
            // disintegrate, including the new one that triggered the
            // overflow — it does not enter the emptied pool, and no WARTER
            // survives. The late frame, if it ever arrives, will find no
            // WARTER waiting and be discarded by deliver().
            LOG.warning("OQ: WARTER pool overflow — pool reached its maximum of "
                    + config.warterPoolMax + "; disintegrating ALL "
                    + warterPool.size() + " WARTERs, and the new WARTER for seq="
                    + seq + " disintegrates with them (none survives)");
            for (Warter warter : warterPool.values()) {
                warter.disintegrate();
            }
            warterPool.clear();
            return;
        }
        Warter warter = new Warter(seq, deadlineNanos, () -> {
            synchronized (OutputQueue.this) {
                warterPool.remove(seq);
            }
        });
        warterPool.put(seq, warter);
        warter.start();
        LOG.info("OQ: WARTER launched for seq=" + seq + " (pool size="
                + warterPool.size() + ")");
    }

    /** All outputs emitted so far, in emission order. The ordered stream
     *  leaves strictly in sequence order; a detached output (a frame that
     *  arrived after the pointer had passed its seq) is appended when it
     *  is emitted, outside that order. */
    public synchronized List<OutputEnvelope> emitted() {
        return new ArrayList<>(emitted);
    }

    /** The rendezvous where emitted outputs wait for the drawer. */
    public DrawerSync drawerSync() {
        return drawerSync;
    }

    /** The WARTER currently waiting for seq, or null. */
    public synchronized Warter warterFor(int seq) {
        return warterPool.get(seq);
    }

    public synchronized int warterPoolSize() {
        return warterPool.size();
    }

    /** Stops the timers and disintegrates every WARTER (shutdown). */
    public void shutdown() {
        List<Warter> warters;
        synchronized (this) {
            warters = new ArrayList<>(warterPool.values());
            warterPool.clear();
        }
        for (Warter warter : warters) {
            warter.disintegrate();
        }
        timers.shutdownNow();
    }
}
