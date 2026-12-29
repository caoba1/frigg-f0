// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Assigns sequence numbers and tracks arrival order and gaps
 * (specification point 1). The sequence number is parsed from the trailing
 * integer of the frame_id the frontend already sends ("file_frame_12" -&gt;
 * 12); ids without a number fall back to arrival order. At any moment a
 * frame can be located: whether it arrived, which frame precedes or follows
 * it, and which sequence numbers are missing.
 */
public final class SequenceTracker {

    private static final Logger LOG = Logger.getLogger(SequenceTracker.class.getName());

    /** Result of registering a frame: the record, any newly seen gaps, and
     *  whether this arrival was a duplicate of an already registered frame
     *  (in which case the record is the first arrival's, and the frame
     *  must not be enqueued or processed a second time). */
    public record Registration(FrameRecord record, List<Integer> newGaps, boolean duplicate) {
    }

    private final Map<Integer, FrameRecord> records = new HashMap<>();
    private int arrivalCounter = 0;
    private Integer highestSeq;
    private Integer lowestSeq;
    /** Retention watermark (Carlos's decision, 2026-12-29: retention is
     *  the NFP window): records with a seq strictly below this have been
     *  forgotten. Only ever advances. */
    private int forgottenBelow = Integer.MIN_VALUE;

    /** Extracts the trailing integer of a frame_id, or null if it has none. */
    public static Integer parseSequence(String frameId) {
        if (frameId == null) {
            return null;
        }
        int start = frameId.length();
        while (start > 0 && Character.isDigit(frameId.charAt(start - 1))) {
            start--;
        }
        if (start == frameId.length()) {
            return null;
        }
        try {
            return Integer.parseInt(frameId.substring(start));
        } catch (NumberFormatException e) {
            LOG.warning("SequenceTracker: could not parse sequence from frame_id="
                    + frameId + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Registers an arriving frame. The returned Registration carries the
     * sequence numbers this arrival reveals as missing (skipped over) that
     * were not known missing before. Duplicates keep the first arrival.
     */
    public synchronized Registration register(String frameId, byte[] data, String filetype) {
        Integer parsed = parseSequence(frameId);
        int seq;
        if (parsed == null) {
            seq = (highestSeq == null) ? 0 : highestSeq + 1;
            LOG.info("SequenceTracker: frame_id " + frameId
                    + " has no sequence number; assigned seq=" + seq + " by arrival order");
        } else {
            seq = parsed;
        }

        List<Integer> newGaps = new ArrayList<>();
        if (highestSeq != null && seq > highestSeq + 1) {
            for (int s = highestSeq + 1; s < seq; s++) {
                if (!records.containsKey(s)) {
                    newGaps.add(s);
                }
            }
            if (!newGaps.isEmpty()) {
                LOG.warning("SequenceTracker: gap detected — frame(s) " + newGaps
                        + " missing before seq=" + seq + " (frame_id=" + frameId + ")");
            }
        }

        FrameRecord existing = records.get(seq);
        if (existing != null) {
            LOG.warning("SequenceTracker: duplicate frame seq=" + seq + " (frame_id="
                    + frameId + "); keeping the first arrival");
            return new Registration(existing, newGaps, true);
        }

        FrameRecord record = new FrameRecord(seq, frameId, data, filetype,
                arrivalCounter++, System.nanoTime(), System.currentTimeMillis());
        // The frame has arrived: its signal (arrived, not yet processed)
        // opens now, at registration. Opening it here — and not when the
        // AFB stores the frame — is what guarantees the signal can never
        // open after the processor already closed it.
        record.pendingSignal().open();
        records.put(seq, record);
        highestSeq = (highestSeq == null) ? seq : Math.max(highestSeq, seq);
        lowestSeq = (lowestSeq == null) ? seq : Math.min(lowestSeq, seq);
        LOG.info("SequenceTracker: frame arrived seq=" + seq + " frame_id=" + frameId
                + " arrival_index=" + record.arrivalIndex());
        return new Registration(record, newGaps, false);
    }

    /**
     * Forgets the records of frames older than {@code bound} (retention is
     * the NFP window, Carlos's decision 2026-12-29): the backend's memory
     * of the past is exactly that window, and anything older can be let go.
     * Forgotten frames are not "missing" — they arrived, were processed,
     * and were deliberately released.
     */
    public synchronized void forgetBelow(int bound) {
        if (bound > forgottenBelow) {
            forgottenBelow = bound;
        }
        records.keySet().removeIf(seq -> seq < forgottenBelow);
    }

    /** The retention watermark: seqs strictly below it have been forgotten. */
    public synchronized int forgottenBelow() {
        return forgottenBelow;
    }

    /** How many frame records are currently kept. */
    public synchronized int size() {
        return records.size();
    }

    public synchronized FrameRecord get(int seq) {
        return records.get(seq);
    }

    public synchronized boolean hasArrived(int seq) {
        return records.containsKey(seq);
    }

    /** True when seq lies inside the seen range but never arrived.
     *  Forgotten seqs (below the retention watermark) are not missing:
     *  they arrived and were released on purpose. */
    public synchronized boolean isMissing(int seq) {
        return seq >= forgottenBelow
                && lowestSeq != null && lowestSeq <= seq && seq <= highestSeq
                && !records.containsKey(seq);
    }

    /** All sequence numbers inside the seen range that never arrived. */
    public synchronized List<Integer> missing() {
        List<Integer> result = new ArrayList<>();
        if (lowestSeq == null) {
            return result;
        }
        for (int s = Math.max(lowestSeq, forgottenBelow); s <= highestSeq; s++) {
            if (!records.containsKey(s)) {
                result.add(s);
            }
        }
        return result;
    }

    /** The frame with seq-1, or null if it has not arrived. */
    public synchronized FrameRecord predecessor(int seq) {
        return records.get(seq - 1);
    }

    /** The frame with seq+1, or null if it has not arrived. */
    public synchronized FrameRecord successor(int seq) {
        return records.get(seq + 1);
    }

    /** Sequence numbers sorted by arrival, not by seq. */
    public synchronized List<Integer> arrivalOrder() {
        List<FrameRecord> byArrival = new ArrayList<>(records.values());
        byArrival.sort(Comparator.comparingInt(FrameRecord::arrivalIndex));
        List<Integer> result = new ArrayList<>(byArrival.size());
        for (FrameRecord record : byArrival) {
            result.add(record.seq());
        }
        return result;
    }
}
