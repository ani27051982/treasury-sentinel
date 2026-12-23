// Author: Animesh Kumar Dubey
package com.animesh.treasury.command;

import com.animesh.treasury.cases.RiskCase.Action;
import java.time.Instant;
import java.util.UUID;

/** One command to a payment rail. A new attempt is only made when the last one certainly did nothing. */
public record RailCommand(String id, UUID caseId, int attempt, Action action, String permittedBy, Status status,
        String reference, String detail, int statusChecks, Instant createdAt, Instant updatedAt) {
    public enum Status {
        PREPARED, SENT, UNKNOWN,
        /** The rail did it. */
        DONE,
        /** The rail will not do it. */
        REFUSED,
        /** It never reached the rail, or the rail promised to ignore it. */
        VOID;

        boolean isFinal() {
            return this == DONE || this == REFUSED || this == VOID;
        }
    }

    static String id(UUID caseId, int attempt) {
        return caseId.toString().replace("-", "") + "-" + attempt;
    }
}
