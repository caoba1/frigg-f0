// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
 */
public final class FramePipeline {

    private static final Logger LOG = Logger.getLogger(FramePipeline.class.getName());

    /** Handle for the OQ output of one submitted frame. */
    public static final class OutputHandle {
        private final int seq;
        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile OutputEnvelope envelope;

        OutputHandle(int seq) {
            this.seq = seq;
        }

        public int seq() {
            return seq;
        }

        void resolve(OutputEnvelope envelope) {
            this.envelope = envelope;
            latch.countDown();
        }

        /** Waits up to {@code timeoutMillis} for this frame's output. */
        public OutputEnvelope await(long timeoutMillis) throws InterruptedException {
            return latch.await(timeoutMillis, TimeUnit.MILLISECONDS) ? envelope : null;
        }

        public boolean isResolved() {
            return latch.getCount() == 0;
        }
    }

    private final PipelineConfig config;
    private final FrameAnalyzer analyzer;
    private final SequenceTracker tracker = new SequenceTracker();
    private final ArrivalSignal signal = new ArrivalSignal();
    private final AnalysisFrameBuffer afb;
    private final FrameHistory history;
    private final OutputQueue oq;
    private final Map<Integer, OutputHandle> handles = new ConcurrentHashMap<>();
    private volatile Consumer<ProcessorContext> contextHook;
    private volatile boolean running;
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
            OutputHandle handle = handles.get(envelope.seq());
            if (handle != null) {
                handle.resolve(envelope);
            }
        });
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
        LOG.info("FramePipeline started (OQ timeout=" + config.oqFrameTimeoutSeconds
                + " s, WARTER pool max=" + config.warterPoolMax
                + ", NFP=" + config.nfpFramesPast + ")");
    }

    public synchronized void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
        }
        oq.shutdown();
        LOG.info("FramePipeline stopped");
    }

    /**
     * Submits a frame to the pipeline and returns a handle for its output.
     * The frame is sequenced, stored in the AFB, and the arrival signal
     * opens (which tells the OQ the frame is waiting for output).
     */
    public OutputHandle submit(String frameId, byte[] data, String filetype) {
        SequenceTracker.Registration registration = tracker.register(frameId, data, filetype);
        FrameRecord record = registration.record();
        history.add(record);
        // Slots for frames this arrival reveals as missing, so output order
        // can advance past them (dummy + WARTER) instead of stalling.
        for (int gapSeq : registration.newGaps()) {
            oq.expectGap(gapSeq);
        }
        OutputHandle handle = new OutputHandle(record.seq());
        OutputHandle previous = handles.putIfAbsent(record.seq(), handle);
        if (previous != null) {
            return previous; // duplicate submission: the first one owns the output
        }
        // If the OQ already emitted this seq (a very late duplicate), resolve
        // immediately with what went out.
        for (OutputEnvelope envelope : oq.emitted()) {
            if (envelope.seq() == record.seq()) {
                handle.resolve(envelope);
                return handle;
            }
        }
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

    public PipelineConfig config() {
        return config;
    }
}
