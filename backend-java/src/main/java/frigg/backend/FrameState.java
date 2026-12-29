// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/** Lifecycle of one frame inside the pipeline. */
public enum FrameState {
    /** Registered and waiting in the AFB. */
    ARRIVED,
    /** Popped from the AFB, being analyzed. */
    PROCESSING,
    /** Analysis done, result delivered to the OQ. */
    PROCESSED,
    /** The OQ emitted this frame's real output; it is waiting for the
     *  drawer to collect it (output/drawer synchronization). */
    EMITTED,
    /** The drawer collected this frame's output from the OQ. */
    DRAWN,
    /** The OQ emitted a dummy output for this frame (result too late). */
    TIMED_OUT,
    /** Arrived after its dummy was emitted; a WARTER discarded it. */
    DISCARDED_LATE
}
