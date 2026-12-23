// Author: Animesh Kumar Dubey
package com.animesh.treasury.command;

import com.animesh.treasury.audit.AuditTrail;
import com.animesh.treasury.cases.CaseStore;
import com.animesh.treasury.cases.Proposal;
import com.animesh.treasury.cases.RiskCase;
import com.animesh.treasury.cases.RiskCase.Action;
import com.animesh.treasury.cases.RiskCase.Status;
import com.animesh.treasury.intake.Payment;
import com.animesh.treasury.intake.PaymentStore;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The only way to a payment rail. It looks at the stored facts once more and hands out a permit, and
 * {@link RailClient} sends nothing without one. A release needs two different people; the only thing
 * this system may do on its own is reject a payment that nobody decided about in time.
 */
@Component
public class ActionBoundary {
    private final CaseStore cases;
    private final PaymentStore payments;
    private final Clock clock;

    public ActionBoundary(CaseStore cases, PaymentStore payments, Clock clock) {
        this.cases = cases;
        this.payments = payments;
        this.clock = clock;
    }

    /** Can only be made in this class. */
    public static final class Permit {
        private final String tenant;
        private final String paymentKey;
        private final Action action;
        private final String by;

        private Permit(String tenant, String paymentKey, Action action, String by) {
            this.tenant = tenant;
            this.paymentKey = paymentKey;
            this.action = action;
            this.by = by;
        }

        public String tenant() {
            return tenant;
        }

        public String paymentKey() {
            return paymentKey;
        }

        public Action action() {
            return action;
        }

        public String by() {
            return by;
        }
    }

    public static class NotPermittedException extends RuntimeException {
        NotPermittedException(String why) {
            super(why);
        }
    }

    public Permit permit(UUID caseId) {
        RiskCase decided = cases.get(caseId);
        Payment payment = payments.byId(caseId);
        if (decided.status() != Status.CONFIRMED && decided.status() != Status.CHECKING
                || payment.status() != Payment.Status.HELD) {
            throw new NotPermittedException(decided.label() + " is not waiting for a command");
        }
        return new Permit(decided.tenant(), payment.eventKey(), decided.action(),
                cases.confirmed(caseId).map(proposal -> people(decided, proposal)).orElseGet(() -> timeIsOver(decided)));
    }

    private static String people(RiskCase decided, Proposal proposal) {
        if (proposal.action() != decided.action() || proposal.makerId().equals(proposal.checkerId())) {
            throw new NotPermittedException(decided.label() + " was not decided by two people");
        }
        return proposal.maker() + ", " + proposal.checker();
    }

    private String timeIsOver(RiskCase decided) {
        if (decided.action() != Action.REJECT || clock.instant().isBefore(decided.dueAt())) {
            throw new NotPermittedException(decided.label() + " has no confirmed decision");
        }
        return AuditTrail.SYSTEM;
    }
}
