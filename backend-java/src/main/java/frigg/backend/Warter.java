// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.concurrent.CountDownLatch;
import java.util.logging.Logger;

/**
 * A WARTER (specification point 4.2): spawned by the OQ when a frame's
 * result did not arrive in time and a dummy went out instead. The WARTER
 * waits for that one frame. When the frame finally arrives, the WARTER logs
 * how long it was delayed AND what the frame wanted to say — the content of
 * its result — then discards it and disintegrates (Carlos's decision,
 * 2026-12-29: the delay is measured, and the information the WARTER throws
 * away is also valid, so the log keeps it before the PF is killed). It can
 * also be disintegrated from outside (pool overflow, shutdown), which ends
 * it without the frame.
 */
public final class Warter implements Runnable {

    private static final Logger LOG = Logger.getLogger(Warter.class.getName());

    private final int seq;
    private final long deadlineNanos;
    private final Runnable onFinished;
    private final CountDownLatch finished = new CountDownLatch(1);
    private final Object lock = new Object();

    private AnalysisResult lateResult;
    private boolean disintegrated;
    private volatile Double delaySeconds;
    private Thread thread;

    Warter(int seq, long deadlineNanos, Runnable onFinished) {
        this.seq = seq;
        this.deadlineNanos = deadlineNanos;
        this.onFinished = onFinished;
    }

    public int seq() {
        return seq;
    }

    public synchronized void start() {
        thread = new Thread(this, "warter-seq-" + seq);
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void run() {
        AnalysisResult arrived = null;
        boolean wasDisintegrated;
        synchronized (lock) {
            while (lateResult == null && !disintegrated) {
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    LOG.warning("WARTER seq=" + seq + " interrupted; disintegrating");
                    disintegrated = true;
                }
            }
            arrived = lateResult;
            wasDisintegrated = disintegrated && arrived == null;
        }
        try {
            if (arrived != null) {
                double delay = (System.nanoTime() - deadlineNanos) / 1_000_000_000.0;
                delaySeconds = delay;
                LOG.info(String.format(
                        "WARTER seq=%d: the late frame finally arrived %.3f s after "
                                + "its deadline; what it wanted to say: [%s] — "
                                + "discarding it and disintegrating",
                        seq, delay, arrived.describe()));
            } else if (wasDisintegrated) {
                LOG.info("WARTER seq=" + seq
                        + ": disintegrated without the frame ever arriving");
            }
        } finally {
            finished.countDown();
            onFinished.run();
        }
    }

    /** Delivers the late frame's result to this WARTER. Returns false if it
     *  was already disintegrated (the caller then discards the result). */
    public boolean onLateArrival(AnalysisResult result) {
        synchronized (lock) {
            if (disintegrated || lateResult != null) {
                return false;
            }
            lateResult = result;
            lock.notifyAll();
            return true;
        }
    }

    /** Ends this WARTER without its frame. */
    public void disintegrate() {
        synchronized (lock) {
            disintegrated = true;
            lock.notifyAll();
        }
    }

    public boolean isDisintegrated() {
        synchronized (lock) {
            return disintegrated && lateResult == null;
        }
    }

    public boolean hasCompleted() {
        return finished.getCount() == 0;
    }

    /** Seconds the frame was late past its deadline, once it arrived. */
    public Double delaySeconds() {
        return delaySeconds;
    }

    /** The late frame's result once it arrived (what the PF wanted to say),
     *  or null if it never arrived. Kept so the discarded content stays
     *  inspectable after the WARTER logged it. */
    public AnalysisResult lateResult() {
        synchronized (lock) {
            return lateResult;
        }
    }

    /** Waits up to {@code millis} for this WARTER to end. */
    public boolean awaitFinished(long millis) throws InterruptedException {
        return finished.await(millis, java.util.concurrent.TimeUnit.MILLISECONDS);
    }
}
