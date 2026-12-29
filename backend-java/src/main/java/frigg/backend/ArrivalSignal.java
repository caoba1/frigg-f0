// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The arrival signal (specification point 3). Fired by the AFB when a frame
 * is stored: the frame has arrived and has not been processed yet. The OQ
 * subscribes to this signal — receiving it means the frame is waiting for
 * output. Each frame's own {@link PendingSignal} opens earlier, at
 * registration in the SequenceTracker (the moment of arrival), so it can
 * never open after the processor has already closed it.
 */
public final class ArrivalSignal {

    private static final Logger LOG = Logger.getLogger(ArrivalSignal.class.getName());

    private final List<Consumer<FrameRecord>> subscribers = new ArrayList<>();

    public synchronized void subscribe(Consumer<FrameRecord> callback) {
        subscribers.add(callback);
    }

    public void fire(FrameRecord record) {
        List<Consumer<FrameRecord>> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(subscribers);
        }
        for (Consumer<FrameRecord> callback : snapshot) {
            try {
                callback.accept(record);
            } catch (RuntimeException e) {
                LOG.log(Level.SEVERE, "ArrivalSignal: subscriber failed for seq="
                        + record.seq(), e);
            }
        }
    }
}
