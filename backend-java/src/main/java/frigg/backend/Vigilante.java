// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The Vigilante (name by Carlos, 2026-12-29): the supervisor that watches
 * the AP — the Audio Processor, the component that reviews a frame and
 * returns its pitch — and declares its death.
 *
 * Why it exists (finding H1 of the dead-analyzer loop): when the AP dies
 * the way a C executable dies of a SIGSEGV, the frame in its hands reads
 * in the record as a plain TIMED_OUT — the OQ's per-frame decision — and
 * the only witnesses of the death are the open arrival signal and the
 * parked worker thread. Nothing named the death itself. The Vigilante is
 * that witness: when the processor has returned no result for longer than
 * its threshold while work is in progress or pending, it declares the AP
 * dead, once and finally, and writes the declaration to this backend's
 * log with the frame the AP died on.
 *
 * The declaration has exactly one outward effect, and it travels in the
 * response itself (finding H5, closed by the same decision): from the
 * declaration on, every dummy the OQ emits carries the {@code "apDead"}
 * mark (see {@link AnalysisResult}). There is no new channel. A slow AP
 * is not a dead AP: results that keep coming back, however late, keep
 * resetting the Vigilante's clock, no declaration is made and no dummy is
 * marked — late frames remain governed by the WARTER delay rule, exactly
 * as before.
 *
 * The silence clock is measured from the most recent of: the last result
 * the processor returned, the moment work last became pending, and the
 * moment the frame now in the AP's hands was taken. An idle pipeline
 * (nothing in progress, nothing pending) can therefore never be declared
 * dead, and a frame that starts after a long idle does not inherit the
 * idle time as silence.
 */
public final class Vigilante {

    private static final Logger LOG = Logger.getLogger(Vigilante.class.getName());

    private final double timeoutSeconds;
    private final long timeoutNanos;
    private final BooleanSupplier bufferHasWork;
    private final IntSupplier oldestWaitingSeq;
    private final IntFunction<String> frameIdLookup;

    private final AtomicLong lastResultNanos = new AtomicLong(System.nanoTime());
    private final AtomicInteger currentSeq = new AtomicInteger(-1);
    private final AtomicLong currentSinceNanos = new AtomicLong();
    /** When work last became pending (or -1 while there is no work). The
     *  tick maintains it; it keeps idle time out of the silence clock. */
    private final AtomicLong workPendingSinceNanos = new AtomicLong(-1);
    private final AtomicBoolean declared = new AtomicBoolean();
    private volatile int deathSeq = -1;
    private ScheduledExecutorService ticker;

    /**
     * @param timeoutSeconds  silence threshold; configurable via
     *                        {@code VIGILANTE_TIMEOUT_SECONDS}, defaulting
     *                        to three times the OQ frame timeout (see
     *                        {@link PipelineConfig})
     * @param bufferHasWork   whether frames are still waiting in the AFB
     * @param oldestWaitingSeq seq of the oldest frame waiting in the AFB,
     *                        or -1 when none (used to name the death frame
     *                        when no frame is in the AP's hands)
     * @param frameIdLookup   seq -&gt; frame_id for the log line, may
     *                        return null; may be null itself
     */
    public Vigilante(double timeoutSeconds, BooleanSupplier bufferHasWork,
                     IntSupplier oldestWaitingSeq, IntFunction<String> frameIdLookup) {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("Vigilante timeout must be > 0");
        }
        if (bufferHasWork == null || oldestWaitingSeq == null) {
            throw new IllegalArgumentException("Vigilante work suppliers must not be null");
        }
        this.timeoutSeconds = timeoutSeconds;
        this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(
                Math.round(timeoutSeconds * 1000.0));
        this.bufferHasWork = bufferHasWork;
        this.oldestWaitingSeq = oldestWaitingSeq;
        this.frameIdLookup = frameIdLookup != null ? frameIdLookup : seq -> null;
    }

    public synchronized void start() {
        if (ticker != null) {
            return;
        }
        long tickMillis = Math.min(250L, Math.max(10L,
                Math.round(timeoutSeconds * 1000.0 / 10.0)));
        ThreadFactory daemonFactory = runnable -> {
            Thread thread = new Thread(runnable, "vigilante");
            thread.setDaemon(true);
            return thread;
        };
        ticker = Executors.newSingleThreadScheduledExecutor(daemonFactory);
        ticker.scheduleWithFixedDelay(() -> {
            try {
                checkNow();
            } catch (RuntimeException e) {
                // The Vigilante must never die silently itself: a failed
                // check is logged and the next tick tries again.
                LOG.log(Level.WARNING, "Vigilante: check failed", e);
            }
        }, tickMillis, tickMillis, TimeUnit.MILLISECONDS);
        LOG.info("Vigilante: watching the AP (silence threshold "
                + timeoutSeconds + " s)");
    }

    public synchronized void stop() {
        if (ticker != null) {
            ticker.shutdownNow();
            ticker = null;
        }
    }

    /** The processor took this frame into the AP's hands. */
    public void frameStarted(int seq) {
        currentSeq.set(seq);
        currentSinceNanos.set(System.nanoTime());
    }

    /** The processor returned a result (any result: the AP answered).
     *  This is what resets the silence clock — a slow AP keeps answering,
     *  so it is never declared dead. */
    public void resultReturned() {
        lastResultNanos.set(System.nanoTime());
        currentSeq.set(-1);
    }

    /** True once the AP's death has been declared. The declaration is
     *  final: a dead AP does not come back. */
    public boolean isDead() {
        return declared.get();
    }

    /** The frame the AP died on, or -1 before any declaration. */
    public int deathSeq() {
        return deathSeq;
    }

    public double timeoutSeconds() {
        return timeoutSeconds;
    }

    /** One supervision check. Runs on the Vigilante's own thread; also
     *  called directly by tests. */
    void checkNow() {
        if (declared.get()) {
            return;
        }
        long now = System.nanoTime();
        boolean inProgress = currentSeq.get() >= 0;
        boolean pending = bufferHasWork.getAsBoolean();
        if (!inProgress && !pending) {
            workPendingSinceNanos.set(-1);
            return;
        }
        long pendingSince = workPendingSinceNanos.get();
        if (pendingSince < 0) {
            workPendingSinceNanos.set(now);
            pendingSince = now;
        }
        long baseline = Math.max(lastResultNanos.get(), pendingSince);
        if (inProgress) {
            baseline = Math.max(baseline, currentSinceNanos.get());
        }
        if (now - baseline <= timeoutNanos) {
            return;
        }
        int seq = inProgress ? currentSeq.get() : oldestWaitingSeq.getAsInt();
        if (seq < 0) {
            return; // work exists but no frame can be named yet; next tick
        }
        declare(seq, (now - baseline) / 1_000_000_000.0);
    }

    private void declare(int seq, double silenceSeconds) {
        if (!declared.compareAndSet(false, true)) {
            return;
        }
        deathSeq = seq;
        String frameId = null;
        try {
            frameId = frameIdLookup.apply(seq);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Vigilante: frame_id lookup failed for seq="
                    + seq, e);
        }
        LOG.severe("Vigilante: AP DEATH DECLARED — the Audio Processor (AP) "
                + "has returned no result for "
                + String.format(java.util.Locale.ROOT, "%.3f", silenceSeconds)
                + " s with work in progress or pending; it died on frame seq="
                + seq + (frameId != null ? " (frame_id=" + frameId + ")" : "")
                + ". From now on, every dummy the OQ emits carries the "
                + "\"apDead\" mark in its result. The declaration is final: "
                + "a dead AP does not come back. (Until this line, that "
                + "frame read in the record as a plain TIMED_OUT; the "
                + "Vigilante is what names the death — closing finding H1 "
                + "of the dead-analyzer loop, and the mark closes H5.)");
    }
}
