// Author: Animesh Kumar Dubey
package com.animesh.treasury.cases;

import java.time.Instant;
import java.util.UUID;

/** What the first person wants to do and why, and what the second person said. */
public record Proposal(UUID id, UUID caseId, RiskCase.Action action, String rationale, String maker, String makerId,
        Instant createdAt, Status status, String checker, String checkerId, String note, Instant decidedAt) {
    public enum Status { OPEN, CONFIRMED, DECLINED, EXPIRED }
}
