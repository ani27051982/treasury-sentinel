// Author: Animesh Kumar Dubey
package com.animesh.treasury.cases;

import com.animesh.treasury.audit.AuditTrail;
import com.animesh.treasury.cases.RiskCase.Action;
import com.animesh.treasury.cases.RiskCase.Status;
import com.animesh.treasury.config.Problem;
import com.animesh.treasury.intake.PaymentStore;
import com.animesh.treasury.outbox.Outbox;
import com.animesh.treasury.security.Caller;
import com.animesh.treasury.security.SecurityConfiguration;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Two people decide about a held payment. The first proposes with a reason, a different one
 * confirms or declines. Every step is saved together with its audit entry.
 */
@Service
public class Decisions {
    private final CaseStore cases;
    private final PaymentStore payments;
    private final TenantPolicies policies;
    private final AuditTrail audit;
    private final Outbox outbox;
    private final Clock clock;

    public Decisions(CaseStore cases, PaymentStore payments, TenantPolicies policies, AuditTrail audit, Outbox outbox,
            Clock clock) {
        this.cases = cases;
        this.payments = payments;
        this.policies = policies;
        this.audit = audit;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Transactional
    public Proposal propose(Caller maker, UUID caseId, Action action, String rationale) {
        cases.of(maker.tenant(), caseId);
        RiskCase held = cases.lock(caseId);
        Instant now = clock.instant();
        if (held.status() != Status.OPEN) {
            throw Problem.conflict(held.status() == Status.PROPOSED
                    ? "This case already has a proposal that waits for a second person" : "This case is already decided");
        }
        inTime(held, now);
        Proposal proposal = new Proposal(UUID.randomUUID(), caseId, action, rationale, maker.name(), maker.id(), now,
                Proposal.Status.OPEN, null, null, null, null);
        cases.add(proposal);
        cases.moveTo(caseId, Status.PROPOSED, null, now);
        audit.add(held.tenant(), maker.name(), "decision.proposed", held.label(),
                Map.of("action", action, "rationale", rationale, "proposal", proposal.id()));
        return proposal;
    }

    /** Returns true when the case is decided now, so its command can go to the rail. */
    @Transactional
    public boolean answer(Caller checker, UUID caseId, UUID proposalId, boolean confirm, String note) {
        cases.of(checker.tenant(), caseId);
        RiskCase held = cases.lock(caseId);
        Instant now = clock.instant();
        Proposal proposal = cases.openProposal(caseId).filter(open -> open.id().equals(proposalId))
                .orElseThrow(() -> Problem.conflict("This proposal no longer waits for an answer"));
        inTime(held, now);
        if (proposal.makerId().equals(checker.id())) {
            throw Problem.forbidden("A second person has to decide: you made this proposal yourself");
        }
        if (confirm && !checker.has(SecurityConfiguration.SENIOR_APPROVER)
                && payments.byId(caseId).amountEur().compareTo(policies.of(held.tenant()).seniorFromEur()) >= 0) {
            throw Problem.forbidden("A payment of this size needs a senior approver");
        }
        cases.answer(proposalId, confirm ? Proposal.Status.CONFIRMED : Proposal.Status.DECLINED, checker.name(),
                checker.id(), note, now);
        cases.moveTo(caseId, confirm ? Status.CONFIRMED : Status.OPEN, confirm ? proposal.action() : null, now);
        audit.add(held.tenant(), checker.name(), confirm ? "decision.confirmed" : "decision.declined", held.label(),
                Map.of("action", proposal.action(), "maker", proposal.maker(), "note", String.valueOf(note),
                        "proposal", proposalId));
        return confirm;
    }

    private static void inTime(RiskCase held, Instant now) {
        if (!now.isBefore(held.dueAt())) {
            throw Problem.conflict("The time to decide is over, so this payment is being rejected");
        }
    }

    /** Nobody decided in time: the payment is rejected, because letting it go would be the unsafe choice. */
    @Transactional
    public boolean expire(UUID caseId) {
        RiskCase held = cases.lock(caseId);
        Instant now = clock.instant();
        if (!List.of(Status.OPEN, Status.PROPOSED).contains(held.status())) {
            return false; // decided at the last moment, or expired by another replica
        }
        cases.openProposal(caseId).ifPresent(open ->
                cases.answer(open.id(), Proposal.Status.EXPIRED, null, null, "Nobody answered in time", now));
        cases.moveTo(caseId, Status.CONFIRMED, Action.REJECT, now);
        audit.add(held.tenant(), AuditTrail.SYSTEM, "decision.expired", held.label(),
                Map.of("action", Action.REJECT, "dueAt", held.dueAt()));
        return true;
    }

    /** Asks for a new recommendation, for example when the first one came without all of its evidence. */
    @Transactional
    public void investigateAgain(Caller caller, UUID caseId) {
        RiskCase held = cases.of(caller.tenant(), caseId);
        if (held.status() != Status.OPEN && held.status() != Status.PROPOSED) {
            throw Problem.conflict("This case is already decided");
        }
        outbox.add(Outbox.CASES, caseId.toString(), "case.investigate", held.tenant(), Map.of("caseId", caseId));
        audit.add(held.tenant(), caller.name(), "investigation.requested", held.label(), Map.of());
    }
}
