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
import java.util.function.BooleanSupplier;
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
 *
 * Once the {@link Vigilante} has declared the AP dead, every dummy emitted
 * from that moment on also carries the {@code "apDead"} mark in its result
 * (Carlos's decision, 2026-12-29). The mark is the death's only outward
 * signal, and it travels in the response itself — no new channel.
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
    /** Whether the Vigilante has declared the AP dead. Consulted at the
     *  exact moment a dummy is emitted: dummies emitted after the
     *  declaration carry the {@code "apDead"} mark in their result, the
     *  ones before it do not (Carlos's decision, 2026-12-29, closing
     *  finding H5 of the dead-analyzer loop — the mark travels in the
     *  response itself, no new channel). Defaults to "not dead"; the
     *  pipeline wires the Vigilante in. */
    private volatile BooleanSupplier apDeadSupplier = () -> false;
    private Integer nextEmitSeq;
    /** Retention watermark (Carlos's decision, 2026-12-29: retention is
     *  the NFP window): slots, emitted envelopes and drawer records with a
     *  seq strictly below this have been forgotten. Only ever advances. */
    private int retentionBelowSeq = Integer.MIN_VALUE;
    private boolean shutdownDone;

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

    /** Wires the Vigilante's declaration into dummy emission (see the
     *  field's javadoc). The supplier is consulted per dummy, at emission
     *  time, so the mark's boundary is exactly the declaration moment. */
    public void setApDeadSupplier(BooleanSupplier supplier) {
        this.apDeadSupplier = supplier != null ? supplier : () -> false;
    }

    /** The mark for a dummy emitted right now. A failing supplier must
     *  never break emission: the dummy goes out unmarked and the failure
     *  is logged. */
    private boolean apDeadNow() {
        try {
            return apDeadSupplier.getAsBoolean();
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "OQ: AP-dead supplier failed; emitting "
                    + "the dummy without the Vigilante's mark", e);
            return false;
        }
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
        if (slot == null && seq < retentionBelowSeq) {
            // The slot was already forgotten under the NFP retention rule:
            // this result is late by more than the whole window. It must
            // not be parked as a new slot (that would resurrect and emit
            // it); it goes to its WARTER if one still waits, else it is
            // discarded here with its content in the log.
            discardLateLocked(seq, null, result);
            return;
        }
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
            discardLateLocked(seq, slot.deadlineNanos, result);
            return;
        }
        if (slot.result != null) {
            // A second delivery for a frame that already has its result
            // (e.g. a duplicated submission reprocessed): the first result
            // wins, mirroring the tracker's first-arrival rule. The
            // duplicate's content is logged before it is dropped, like
            // every other discarded PF (Carlos's decision, 2026-12-29).
            LOG.warning("OQ: duplicate result for seq=" + seq
                    + "; keeping the first one; the duplicate said: ["
                    + result.describe() + "]");
            return;
        }
        slot.result = result;
        LOG.info("OQ: result received for seq=" + seq);
        afterResultLocked(slot);
    }

    /**
     * Discards a result that arrived after its dummy went out. The WARTER
     * waiting for it takes it (and logs the delay and the content before
     * killing the PF); if no WARTER waits anymore, the OQ itself logs the
     * delay and what the frame wanted to say before discarding it, so the
     * information is never thrown away in silence (Carlos's decision,
     * 2026-12-29).
     */
    private void discardLateLocked(int seq, Long deadlineNanos, AnalysisResult result) {
        Warter warter = warterPool.get(seq);
        if (warter != null && warter.onLateArrival(result)) {
            LOG.info("OQ: late result for seq=" + seq + " handed to its WARTER");
        } else if (deadlineNanos != null) {
            double delay = (System.nanoTime() - deadlineNanos) / 1_000_000_000.0;
            String when = (delay >= 0)
                    ? String.format("it arrived %.3f s after its deadline", delay)
                    : "it arrived before its deadline (a duplicate delivery)";
            LOG.warning("OQ: late result for seq=" + seq + " but no WARTER is "
                    + "waiting; " + when + "; what it wanted to say: ["
                    + result.describe() + "] — discarding it");
        } else {
            LOG.warning("OQ: late result for seq=" + seq + " arrived after its slot "
                    + "was forgotten (older than the NFP retention window); what it "
                    + "wanted to say: [" + result.describe() + "] — discarding it");
        }
        notifyLateDiscarded(seq);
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
     *  the emission pointer if the slot was at it, and launches its WARTER.
     *  If the Vigilante has already declared the AP dead, the dummy's
     *  result carries the {@code "apDead"} mark as well. */
    private void emitDummyLocked(Slot slot) {
        boolean apDead = apDeadNow();
        LOG.warning("OQ: frame seq=" + slot.seq + " did not arrive within "
                + config.oqFrameTimeoutSeconds + " s — emitting DUMMY output "
                + "and launching a WARTER" + (apDead
                        ? " (the Vigilante has declared the AP dead: this "
                                + "dummy carries the \"apDead\" mark)"
                        : ""));
        emitLocked(new OutputEnvelope(slot.frameId, slot.seq,
                AnalysisResult.dummy(config.oqFrameTimeoutSeconds, apDead), true));
        slot.emitted = true;
        if (nextEmitSeq != null && slot.seq == nextEmitSeq) {
            nextEmitSeq++;
        }
        spawnWarterLocked(slot.seq, slot.deadlineNanos);
    }

    private void tryEmitLocked() {
        emitReadyLocked();
        pruneRetentionLocked();
    }

    private void emitReadyLocked() {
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

    /**
     * Retention is the NFP window (Carlos's decision, 2026-12-29, closing
     * loop-4 finding L4-5): once the emission pointer has moved on, slots
     * and emitted envelopes older than NFP frames behind it are freed, and
     * the drawer rendezvous forgets what it already handed over that far
     * back. An output still waiting for the drawer is never freed here —
     * the drawer sync rule outranks retention for a frame the drawer has
     * not collected yet. Slots not yet emitted stay, whatever their age:
     * the ordered stream still owes them their turn.
     */
    private void pruneRetentionLocked() {
        if (nextEmitSeq == null) {
            return;
        }
        int bound = nextEmitSeq - config.nfpFramesPast;
        if (bound <= retentionBelowSeq) {
            return;
        }
        retentionBelowSeq = bound;
        slots.values().removeIf(slot -> slot.emitted && slot.seq < bound);
        emitted.removeIf(envelope -> envelope.seq() < bound);
        drawerSync.forgetBelow(bound);
    }

    /** The retention watermark: seqs strictly below it have been forgotten
     *  by the OQ and the drawer rendezvous. */
    public synchronized int retentionBelowSeq() {
        return retentionBelowSeq;
    }

    /** How many slots the OQ currently holds (for tests and the log). */
    public synchronized int slotCount() {
        return slots.size();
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

    /** The outputs emitted so far that are still retained, in emission
     *  order. Retention is the NFP window (Carlos's decision, 2026-12-29):
     *  envelopes older than that behind the emission pointer have been
     *  freed. The ordered stream leaves strictly in sequence order; a
     *  detached output (a frame that arrived after the pointer had passed
     *  its seq) is appended when it is emitted, outside that order. */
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

    /**
     * Shutdown. The pipeline's events live only in this backend's log
     * (Carlos's decision, 2026-12-29: no event channel to the frontend),
     * and at close every one of them is delivered to the log — none is
     * lost. Concretely: every slot whose output never went out gets its
     * closing line here (its fate is not left silent), every WARTER is
     * disintegrated and this method waits for each WARTER thread to write
     * its own final line before returning, and a closing summary ends the
     * session's record.
     */
    public void shutdown() {
        List<Warter> warters;
        int emittedCount;
        synchronized (this) {
            if (shutdownDone) {
                return; // closing twice must not write the record twice
            }
            shutdownDone = true;
            for (Slot slot : slots.values()) {
                if (!slot.emitted) {
                    LOG.warning("OQ: closing with seq=" + slot.seq
                            + " still waiting for its result — no output will "
                            + "be emitted for it");
                }
            }
            emittedCount = emitted.size();
            warters = new ArrayList<>(warterPool.values());
            warterPool.clear();
        }
        for (Warter warter : warters) {
            warter.disintegrate();
        }
        for (Warter warter : warters) {
            try {
                // Bounded wait: a WARTER's final log line must land before
                // the session's record closes.
                warter.awaitFinished(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.warning("OQ: interrupted while waiting for WARTER seq="
                        + warter.seq() + " to close");
                break;
            }
        }
        timers.shutdownNow();
        LOG.info("OQ: shutdown complete — " + emittedCount
                + " output(s) emitted, " + warters.size()
                + " WARTER(s) disintegrated; every pipeline event of this "
                + "session is in the log");
    }
}
