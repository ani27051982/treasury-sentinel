// Author: Animesh Kumar Dubey
package com.animesh.treasury.cases;

import java.time.Instant;
import java.util.UUID;

/** A held payment and what became of it. Its id is the payment's id. */
public record RiskCase(UUID id, long number, String tenant, Status status, Outcome outcome, Action action,
        Instant openedAt, Instant dueAt, String recommendation, Instant recommendedAt, Instant closedAt,
        Instant updatedAt) {

    /**
     * OPEN waits for a proposal, PROPOSED for a second person. CONFIRMED is decided and on its way
     * to the rail, CHECKING means that the rail has not said what it did, and CLOSED is the end.
     */
    public enum Status { OPEN, PROPOSED, CONFIRMED, CHECKING, CLOSED }

    public enum Outcome { RELEASED, REJECTED, EXPIRED, REFUSED }

    /** The only two things that can be done with a held payment. */
    public enum Action { RELEASE, REJECT }

    public static String label(long number) {
        return "PAY-" + number;
    }

    public String label() {
        return label(number);
    }
}
