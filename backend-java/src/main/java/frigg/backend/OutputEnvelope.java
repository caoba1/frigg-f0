// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

/**
 * One output emitted by the Output Queue, strictly in sequence order.
 * When {@code dummy} is true, {@code result} is the OQ's placeholder payload
 * (its {@code dummy} flag is also set) and a WARTER is waiting for the late
 * real frame.
 */
public record OutputEnvelope(String frameId, int seq, AnalysisResult result, boolean dummy) {

    public String toJson() {
        return "{\"frame_id\":" + (frameId == null ? "null" : MiniJson.quote(frameId))
                + ",\"seq\":" + seq
                + ",\"dummy\":" + dummy
                + ",\"result\":" + result.toJson() + "}";
    }
}
