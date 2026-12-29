// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Fault injection (Carlos's scenario, 2026-12-29): the analyzer dies the
 * way a C executable dies of a SIGSEGV — mid-work, without a word, and it
 * never comes back. This wrapper stands in for that executable.
 *
 * The first {@code deathAfterFrames} calls are analyzed by the real
 * delegate, normally. From the next call on, the analyzer is dead: the
 * call never returns a result and never throws. There is deliberately no
 * recoverable exception and no fake result — a dead process sends
 * nothing, so the only way the pipeline can learn about the death is the
 * absence of results: frames keep arriving, the AFB keeps accepting them,
 * and the OQ's per-frame timers are what notice that nobody is answering
 * anymore. That is exactly what this simulation exists to check.
 *
 * The one log line this class ever writes is the harness announcing the
 * injection at the moment of death (the way a fault-injection framework
 * would); it is not a signal to the pipeline — the pipeline is told
 * nothing and must cope with the silence on its own.
 *
 * Activated only by configuration (see {@link PipelineConfig}:
 * SIMULAR_ANALIZADOR_MUERTO / SIMULAR_MUERTE_TRAS_FRAMES); the normal
 * backend never wraps its analyzer in this.
 */
public final class DeadAnalyzerSimulation implements FrameAnalyzer {

    private static final Logger LOG =
            Logger.getLogger(DeadAnalyzerSimulation.class.getName());

    private final FrameAnalyzer delegate;
    private final int deathAfterFrames;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicBoolean deathAnnounced = new AtomicBoolean();
    /** Never counted down: a dead process never answers again. */
    private final CountDownLatch neverAnswers = new CountDownLatch(1);

    public DeadAnalyzerSimulation(FrameAnalyzer delegate, int deathAfterFrames) {
        if (delegate == null) {
            throw new IllegalArgumentException("delegate analyzer must not be null");
        }
        if (deathAfterFrames < 0) {
            throw new IllegalArgumentException("deathAfterFrames must be >= 0");
        }
        this.delegate = delegate;
        this.deathAfterFrames = deathAfterFrames;
    }

    @Override
    public AnalysisResult analyze(byte[] data, String filetype) {
        int call = calls.incrementAndGet();
        if (call <= deathAfterFrames) {
            return delegate.analyze(data, filetype);
        }
        if (deathAnnounced.compareAndSet(false, true)) {
            LOG.severe("SIMULATED ANALYZER DEATH (fault injection): the analyzer "
                    + "has died as if by SIGSEGV after " + deathAfterFrames
                    + " analyzed frame(s); from here on it produces no results, "
                    + "throws nothing, and never comes back");
        }
        // The dead process: this call is never answered. Interruption does
        // not revive it (a corpse does not respond to signals it can no
        // longer receive); the calling worker thread stays here, and the
        // pipeline learns of the death only through the missing results.
        while (true) {
            try {
                neverAnswers.await();
            } catch (InterruptedException e) {
                // Deliberately swallowed, and the interrupt flag is NOT
                // restored: the simulated process is dead, not paused.
            }
        }
    }

    /** How many frames the analyzer has been asked to analyze. */
    public int callsReceived() {
        return calls.get();
    }

    /** True once the death point has been reached (the analyzer was asked
     *  for one frame more than it was ever going to answer). */
    public boolean isDead() {
        return calls.get() > deathAfterFrames;
    }

    /** The configured death point: how many frames are analyzed normally
     *  before the analyzer dies. */
    public int deathAfterFrames() {
        return deathAfterFrames;
    }
}
