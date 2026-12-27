// Author: Animesh Kumar Dubey
package com.animesh.treasury.cases;

import com.animesh.treasury.audit.AuditTrail;
import com.animesh.treasury.cases.RiskCase.Action;
import com.animesh.treasury.cases.RiskCase.Outcome;
import com.animesh.treasury.cases.RiskCase.Status;
import com.animesh.treasury.config.Problem;
import com.animesh.treasury.intake.Payment;
import com.animesh.treasury.outbox.Outbox;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CaseStore {
    private final JdbcClient sql;
    private final AuditTrail audit;

    public CaseStore(JdbcClient sql, AuditTrail audit) {
        this.sql = sql;
        this.audit = audit;
    }

    /** Opens the case of a held payment and returns its number. */
    public String open(Payment payment, Instant now, Instant due, Map<String, ?> details) {
        long number = sql.sql("INSERT INTO risk_case (id, tenant, status, opened_at, due_at, updated_at) "
                + "VALUES (?, ?, 'OPEN', ?, ?, ?) RETURNING number")
                .params(payment.id(), payment.tenant(), Outbox.utc(now), Outbox.utc(due), Outbox.utc(now))
                .query(Long.class).single();
        audit.add(payment.tenant(), AuditTrail.SYSTEM, "case.opened", RiskCase.label(number), details);
        return RiskCase.label(number);
    }

    public RiskCase get(UUID id) {
        return sql.sql("SELECT * FROM risk_case WHERE id = ?").param(id).query(RiskCase.class).single();
    }

    RiskCase of(String tenant, UUID id) {
        return sql.sql("SELECT * FROM risk_case WHERE id = ? AND tenant = ?").params(id, tenant).query(RiskCase.class)
                .optional().orElseThrow(() -> Problem.notFound("case"));
    }

    /** Locks the case until the transaction ends, so two decisions cannot cross. */
    public RiskCase lock(UUID id) {
        return sql.sql("SELECT * FROM risk_case WHERE id = ? FOR UPDATE").param(id).query(RiskCase.class).single();
    }

    /**
     * A closed case stays closed, also when two replicas picked up its command.
     *
     * @param action what will be sent to the rail, once that is decided
     */
    public void moveTo(UUID id, Status status, Action action, Instant now) {
        sql.sql("UPDATE risk_case SET status = ?, action = coalesce(?, action), updated_at = ? WHERE id = ? "
                + "AND status <> 'CLOSED'")
                .params(status.name(), action == null ? null : action.name(), Outbox.utc(now), id).update();
    }

    public void close(UUID id, Outcome outcome, Instant now) {
        sql.sql("UPDATE risk_case SET status = 'CLOSED', outcome = ?, closed_at = ?, updated_at = ? WHERE id = ?")
                .params(outcome.name(), Outbox.utc(now), Outbox.utc(now), id).update();
    }

    /** Stores a recommendation unless the case is decided already. Returns false when it came too late. */
    boolean recommend(UUID id, String recommendation, Instant now) {
        return sql.sql("UPDATE risk_case SET recommendation = ?::jsonb, recommended_at = ? "
                + "WHERE id = ? AND status IN ('OPEN', 'PROPOSED')").params(recommendation, Outbox.utc(now), id).update() == 1;
    }

    /** Cases that nobody decided in time. */
    public List<UUID> overdue(Instant now) {
        return sql.sql("SELECT id FROM risk_case WHERE status IN ('OPEN', 'PROPOSED') AND due_at <= ? "
                + "ORDER BY due_at LIMIT 200").param(Outbox.utc(now)).query(UUID.class).list();
    }

    /** Decided cases whose command has not moved for a while. */
    public List<UUID> leftBehind(Instant before) {
        return sql.sql("SELECT id FROM risk_case WHERE status IN ('CONFIRMED', 'CHECKING') AND updated_at < ? "
                + "ORDER BY updated_at LIMIT 100").param(Outbox.utc(before)).query(UUID.class).list();
    }

    public long count(Status status) {
        return sql.sql("SELECT count(*) FROM risk_case WHERE status = ?").param(status.name()).query(Long.class).single();
    }

    public long dueBefore(Instant when) {
        return sql.sql("SELECT count(*) FROM risk_case WHERE status IN ('OPEN', 'PROPOSED') AND due_at < ?")
                .param(Outbox.utc(when)).query(Long.class).single();
    }

    void add(Proposal p) {
        sql.sql("INSERT INTO proposal (id, case_id, action, rationale, maker, maker_id, created_at, status) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(p.id(), p.caseId(), p.action().name(), p.rationale(), p.maker(), p.makerId(),
                        Outbox.utc(p.createdAt()), p.status().name()).update();
    }

    public Optional<Proposal> openProposal(UUID caseId) {
        return sql.sql("SELECT * FROM proposal WHERE case_id = ? AND status = 'OPEN'").param(caseId)
                .query(Proposal.class).optional();
    }

    public Optional<Proposal> confirmed(UUID caseId) {
        return sql.sql("SELECT * FROM proposal WHERE case_id = ? AND status = 'CONFIRMED'").param(caseId)
                .query(Proposal.class).optional();
    }

    List<Proposal> proposals(UUID caseId) {
        return sql.sql("SELECT * FROM proposal WHERE case_id = ? ORDER BY created_at").param(caseId)
                .query(Proposal.class).list();
    }

    void answer(UUID proposalId, Proposal.Status status, String checker, String checkerId, String note, Instant now) {
        sql.sql("UPDATE proposal SET status = ?, checker = ?, checker_id = ?, note = ?, decided_at = ? WHERE id = ?")
                .params(status.name(), checker, checkerId, note, Outbox.utc(now), proposalId).update();
    }
}
