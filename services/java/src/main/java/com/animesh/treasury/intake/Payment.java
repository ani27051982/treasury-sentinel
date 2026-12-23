// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** A stored payment. */
public record Payment(UUID id, String tenant, String eventKey, String bodyHash, String source, String accountId,
        Rail rail, BigDecimal amount, String currency, BigDecimal amountEur, String beneficiaryAccount,
        String beneficiaryCountry, String purpose, Instant requestedAt, Instant receivedAt, Status status,
        BigDecimal score, String modelVersion, String reasons, String inputs, Instant screenedAt) {

    /** REFUSED: the rail said no to our command, for example because its owner withdrew the payment. */
    public enum Status { RECEIVED, PASSED, HELD, RELEASED, REJECTED, EXPIRED, REFUSED }
}
