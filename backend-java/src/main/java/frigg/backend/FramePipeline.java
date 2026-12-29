// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The whole frame pipeline (specification by Carlos, 2026-12-29):
 *
 *   submit() -&gt; SequenceTracker -&gt; AFB (FIFO) -&gt; processor -&gt; OQ -&gt; output
 *
 * The arrival signal fired by the AFB tells the OQ each frame is waiting
 * for output. One worker thread takes frames out of the AFB one by one, in
 * their true order, analyzes them with a {@link ProcessorContext} at hand
 * (present / past up to NFP / future), and delivers the results to the OQ,
 * which emits the outputs strictly in sequence order — a dummy plus a
 * WARTER when a frame is too late.
 *
 * Two standing rules (Carlos, 2026-12-29): frames are packed in the clear,
 * with no encryption and no quantization — the bytes travel through the
 * pipeline exactly as the frame came out (see {@link FrameRecord}); and an
 * output that leaves the OQ waits for the drawer, which is waiting for it
 * (see {@link DrawerSync}).
 *
 * The {@link Vigilante} supervises the processor: if the AP stops
 * returning results while work is in progress or pending, it declares the
 * AP dead in the log (naming the frame it died on), and every dummy the
 * OQ emits from then on carries the {@code "apDead"} mark.
 */
public final class FramePipeline {

    private static final Logger LOG = Logger.getLogger(FramePipeline.class.getName());

    /**
     * Handle for the OQ output of one submitted frame. Awaiting the handle
     * is the drawer side of the output synchronization (see DrawerSync):
     * the drawer waits for the frame, the frame's output waits for the
     * drawer, and {@link #await(long)} is where they meet — awaiting
     * collects the output from the OQ's drawer rendezvous.
     */
    public static final class OutputHandle {
        private final int seq;
        private final DrawerSync drawerSync;

        OutputHandle(int seq, DrawerSync drawerSync) {
            this.seq = seq;
            this.drawerSync = drawerSync;
        }

        public int seq() {
            return seq;
        }

        /** Drawer side: waits up to {@code timeoutMillis} for this frame's
         *  output and collects it from the OQ. */
        public OutputEnvelope await(long timeoutMillis) throws InterruptedException {
            return drawerSync.awaitFrame(seq, timeoutMillis);
        }

        public boolean isResolved() {
            return drawerSync.isCollected(seq);
        }
    }

    private final PipelineConfig config;
    private final FrameAnalyzer analyzer;
    private final SequenceTracker tracker = new SequenceTracker();
    private final ArrivalSignal signal = new ArrivalSignal();
    private final AnalysisFrameBuffer afb;
    private final FrameHistory history;
    private final OutputQueue oq;
    private final Vigilante vigilante;
    private volatile Consumer<ProcessorContext> contextHook;
    private volatile boolean running;
    private volatile boolean stopped;
    private Thread worker;

    public FramePipeline(PipelineConfig config, FrameAnalyzer analyzer) {
        this.config = config;
        this.analyzer = analyzer;
        this.afb = new AnalysisFrameBuffer(signal);
        this.history = new FrameHistory(config.nfpFramesPast);
        this.oq = new OutputQueue(config);
        // The OQ receives the arrival signal: a frame is waiting for output.
        signal.subscribe(oq::expect);
        oq.addListener(envelope -> {
            // The frame's state follows what the OQ decided for it. The
            // output itself is collected through the DrawerSync rendezvous
            // (see OutputHandle), not through this listener.
            FrameRecord record = tracker.get(envelope.seq());
            if (record != null) {
                record.state(envelope.dummy() ? FrameState.TIMED_OUT : FrameState.EMITTED);
            }
            if (envelope.dummy()) {
                // Dummy drain (Carlos's rule, 2026-12-29, closing finding
                // H2 of the dead-analyzer loop): this frame's output fate
                // is now definitively the dummy, and the WARTER the OQ
                // just launched governs its late discard — so if the
                // frame is still waiting in the AFB it no longer needs to
                // occupy it. A frame the processor already took is not in
                // the buffer and is untouched: its late result still
                // travels the WARTER path exactly as before.
                afb.remove(envelope.seq());
            }
        });
        oq.drawerSync().setOnCollected(seq -> {
            FrameRecord record = tracker.get(seq);
            if (record != null && record.state() == FrameState.EMITTED) {
                record.state(FrameState.DRAWN);
            }
        });
        oq.setLateDiscardListener(seq -> {
            FrameRecord record = tracker.get(seq);
            if (record != null) {
                record.state(FrameState.DISCARDED_LATE);
            }
        });
        // The Vigilante (Carlos's decision, 2026-12-29) watches the
        // processor: the worker reports each frame it takes and each
        // result it returns (see process()), and the Vigilante declares
        // the AP dead if results stop coming while work is in progress
        // or waiting in the AFB. Its declaration feeds the OQ's dummy
        // mark — the only outward signal of the death.
        this.vigilante = new Vigilante(config.vigilanteTimeoutSeconds,
                () -> afb.size() > 0,
                () -> {
                    java.util.List<Integer> waiting = afb.peekSeqs();
                    return waiting.isEmpty() ? -1 : waiting.get(0);
                },
                seq -> {
                    FrameRecord record = tracker.get(seq);
                    return record == null ? null : record.frameId();
                });
        oq.setApDeadSupplier(vigilante::isDead);
    }

    /** Optional observer called with the context of each frame as the
     *  processor starts on it (used by tests and for observability). */
    public void setContextHook(Consumer<ProcessorContext> hook) {
        this.contextHook = hook;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        worker = new Thread(this::workerLoop, "afb-processor");
        worker.setDaemon(true);
        worker.start();
        vigilante.start();
        LOG.info("FramePipeline started (OQ timeout=" + config.oqFrameTimeoutSeconds
                + " s, WARTER pool max=" + config.warterPoolMax
                + ", NFP=" + config.nfpFramesPast
                + ", Vigilante timeout=" + config.vigilanteTimeoutSeconds + " s)");
    }

    public synchronized void stop() {
        running = false;
        stopped = true;
        if (worker != null) {
            worker.interrupt();
        }
        vigilante.stop();
        oq.shutdown();
        LOG.info("FramePipeline stopped (frames still waiting in the AFB: "
                + afb.size() + ")");
    }

    /**
     * Submits a frame to the pipeline and returns a handle for its output.
     * The frame is sequenced, stored in the AFB, and the arrival signal
     * opens (which tells the OQ the frame is waiting for output).
     *
     * The whole submission is atomic: registration, gap slots and the AFB
     * enqueue happen as one step, so concurrent submitters can never
     * invert the AFB's order against the tracker's arrival order — the
     * AFB hands frames to the processor in their true order of arrival.
     *
     * A duplicate submission (same frame_id) is not enqueued or processed
     * a second time: the first arrival is the one that counts, and the
     * returned handle resolves with that frame's output.
     */
    public synchronized OutputHandle submit(String frameId, byte[] data, String filetype) {
        if (stopped) {
            // A clear, immediate error instead of a frame silently queued
            // into a pipeline nobody will ever drain (loop-4 finding L4-8).
            throw new IllegalStateException("FramePipeline is stopped; frame "
                    + frameId + " was not accepted");
        }
        SequenceTracker.Registration registration = tracker.register(frameId, data, filetype);
        FrameRecord record = registration.record();
        // The handle is the drawer-side wait for this frame's output: if the
        // OQ already emitted it (a very late duplicate), the DrawerSync
        // rendezvous returns it immediately.
        OutputHandle handle = new OutputHandle(record.seq(), oq.drawerSync());
        if (registration.duplicate()) {
            LOG.info("FramePipeline: duplicate submission of frame_id=" + frameId
                    + " (seq=" + record.seq() + "); not enqueued again");
            return handle;
        }
        history.add(record);
        // Slots for frames this arrival reveals as missing, so output order
        // can advance past them (dummy + WARTER) instead of stalling.
        for (int gapSeq : registration.newGaps()) {
            oq.expectGap(gapSeq);
        }
        // The OQ is told now, before the frame is enqueued: a fast
        // processor can then never deliver a result before the frame's
        // slot exists with its identity (the AFB's arrival signal fires
        // the same expectation again when the frame is stored, and the
        // OQ deduplicates it).
        oq.expect(record);
        afb.put(record);
        return handle;
    }

    private void workerLoop() {
        while (running) {
            FrameRecord record;
            try {
                record = afb.take(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (!running) {
                    return;
                }
                continue;
            }
            if (record == null) {
                continue;
            }
            process(record);
        }
    }

    private void process(FrameRecord record) {
        record.state(FrameState.PROCESSING);
        history.setPresent(record.seq());
        // Retention is the NFP window (Carlos's decision, 2026-12-29): the
        // tracker's memory of the past is exactly that window behind the
        // present; older records are forgotten, as FrameHistory already
        // does with its own map.
        tracker.forgetBelow(record.seq() - config.nfpFramesPast);
        ProcessorContext context = new ProcessorContext(record, history);
        Consumer<ProcessorContext> hook = contextHook;
        if (hook != null) {
            try {
                hook.accept(context);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Processor context hook failed for seq="
                        + record.seq(), e);
            }
        }
        LOG.info("Processor: working on present seq=" + record.seq()
                + " (hasPast=" + context.hasPast() + ", hasFuture=" + context.hasFuture()
                + ", reachable past=" + context.pastFrames().size() + "/" + config.nfpFramesPast + ")");
        // The Vigilante's bookkeeping: this frame is now in the AP's
        // hands. If analyze() never returns (the AP died), this is the
        // frame the declaration will name.
        vigilante.frameStarted(record.seq());
        AnalysisResult result;
        try {
            result = analyzer.analyze(record.data(), record.filetype());
            if (result == null) {
                result = AnalysisResult.error("Processing failed: analyzer returned null");
            }
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "Analyzer threw for seq=" + record.seq(), e);
            result = AnalysisResult.error("Processing failed: " + e.getMessage());
        }
        // Control came back from the AP — even with an exception, the AP
        // answered. Only silence counts toward the Vigilante's threshold.
        vigilante.resultReturned();
        record.state(FrameState.PROCESSED);
        // The frame has been processed: its arrival signal closes.
        record.pendingSignal().close();
        oq.deliver(record.seq(), result);
    }

    public SequenceTracker tracker() {
        return tracker;
    }

    public AnalysisFrameBuffer afb() {
        return afb;
    }

    public FrameHistory history() {
        return history;
    }

    public OutputQueue oq() {
        return oq;
    }

    /** The Vigilante: the supervisor that declares the AP's death. */
    public Vigilante vigilante() {
        return vigilante;
    }

    public PipelineConfig config() {
        return config;
    }
}
