// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * The arrival signal of the specification (point 3): it opens when a frame
 * has arrived and has not been processed yet, and closes when the processor
 * finishes with that frame.
 */
public final class PendingSignal {

    private boolean open;

    public synchronized void open() {
        open = true;
        notifyAll();
    }

    public synchronized void close() {
        open = false;
        notifyAll();
    }

    public synchronized boolean isOpen() {
        return open;
    }

    /** Waits up to {@code millis} for the signal to close; returns isOpen(). */
    public synchronized boolean awaitClosed(long millis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + millis;
        while (open) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            wait(remaining);
        }
        return open;
    }
}
