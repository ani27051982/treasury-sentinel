// Author: Animesh Kumar Dubey
package com.animesh.treasury.cases;

import com.animesh.treasury.cases.RiskCase.Action;
import com.animesh.treasury.cases.RiskCase.Outcome;
import com.animesh.treasury.cases.RiskCase.Status;
import com.animesh.treasury.command.RailCommand;
import com.animesh.treasury.intake.Masking;
import com.animesh.treasury.intake.Payment;
import com.animesh.treasury.intake.PaymentStore;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** What the console shows of a case. Account numbers of beneficiaries are cut to their last four digits. */
@Component
public class CaseViews {
    static final int PAGE = 25;
    private final JdbcClient sql;
    private final CaseStore cases;
    private final PaymentStore payments;
    private final TenantPolicies policies;
    private final ObjectMapper json;

    public CaseViews(JdbcClient sql, CaseStore cases, PaymentStore payments, TenantPolicies policies, ObjectMapper json) {
        this.sql = sql;
        this.cases = cases;
        this.payments = payments;
        this.policies = policies;
        this.json = json;
    }

    public record Summary(UUID id, String number, Status status, Outcome outcome, String accountId, String rail,
            BigDecimal amount, String currency, BigDecimal score, String reason, Instant openedAt, Instant dueAt,
            String maker) {
    }

    public record Page(List<Summary> cases, long total, int page, int size) {
    }

    /** @param maker who proposed, without the account id: {@code yours} tells callers what they need to know */
    public record ProposalView(UUID id, Action action, String rationale, String maker, boolean yours, Instant createdAt,
            Proposal.Status status, String checker, String note, Instant decidedAt) {
        static ProposalView of(Proposal p, String callerId) {
            return new ProposalView(p.id(), p.action(), p.rationale(), p.maker(), p.makerId().equals(callerId),
                    p.createdAt(), p.status(), p.checker(), p.note(), p.decidedAt());
        }
    }

    public record CommandView(String id, Action action, RailCommand.Status status, String reference, String detail,
            int statusChecks, Instant updatedAt) {
    }

    public record Detail(UUID id, String number, Status status, Outcome outcome, String accountId, String rail,
            BigDecimal amount, String currency, BigDecimal amountEur, String beneficiary, String beneficiaryCountry,
            String purpose, Instant requestedAt, Instant openedAt, Instant dueAt, Instant closedAt, BigDecimal score,
            String modelVersion, JsonNode reasons, JsonNode inputs, JsonNode recommendation, Instant recommendedAt,
            boolean needsSenior, List<ProposalView> proposals, List<CommandView> commands) {
    }

    private record Row(UUID id, long number, Status status, Outcome outcome, String accountId, String rail,
            BigDecimal amount, String currency, BigDecimal score, String reason, Instant openedAt, Instant dueAt,
            String maker) {
        Summary view() {
            return new Summary(id, RiskCase.label(number), status, outcome, accountId, rail, amount, currency, score,
                    reason, openedAt, dueAt, maker);
        }
    }

    /** The most urgent first while a case is open, the newest first once it is closed. */
    public Page page(String tenant, List<Status> statuses, int page) {
        List<String> names = statuses.stream().map(Enum::name).toList();
        String order = statuses.equals(List.of(Status.CLOSED)) ? "c.closed_at DESC" : "c.due_at, c.number";
        List<Summary> rows = sql.sql("SELECT c.id, c.number, c.status, c.outcome, p.account_id, p.rail, p.amount, "
                + "p.currency, p.score, p.reasons -> 0 ->> 'text' AS reason, c.opened_at, c.due_at, "
                + "(SELECT maker FROM proposal WHERE case_id = c.id AND status = 'OPEN') AS maker "
                + "FROM risk_case c JOIN payment p ON p.id = c.id WHERE c.tenant = :tenant AND c.status IN (:statuses) "
                + "ORDER BY " + order + " LIMIT :size OFFSET :skip")
                .param("tenant", tenant).param("statuses", names).param("size", PAGE).param("skip", page * PAGE)
                .query(Row.class).list().stream().map(Row::view).toList();
        long total = sql.sql("SELECT count(*) FROM risk_case WHERE tenant = :tenant AND status IN (:statuses)")
                .param("tenant", tenant).param("statuses", names).query(Long.class).single();
        return new Page(rows, total, page, PAGE);
    }

    public Detail detail(String tenant, String callerId, UUID id) {
        RiskCase c = cases.of(tenant, id);
        Payment p = payments.byId(id);
        return new Detail(id, c.label(), c.status(), c.outcome(), p.accountId(), p.rail().name(), p.amount(), p.currency(),
                p.amountEur(), Masking.lastFour(p.beneficiaryAccount()), p.beneficiaryCountry(), p.purpose(),
                p.requestedAt(), c.openedAt(), c.dueAt(), c.closedAt(), p.score(), p.modelVersion(),
                json.readTree(p.reasons()), json.readTree(p.inputs()),
                Optional.ofNullable(c.recommendation()).map(json::readTree).orElse(null), c.recommendedAt(),
                p.amountEur().compareTo(policies.of(tenant).seniorFromEur()) >= 0,
                cases.proposals(id).stream().map(proposal -> ProposalView.of(proposal, callerId)).toList(),
                sql.sql("SELECT * FROM rail_command WHERE case_id = ? ORDER BY attempt").param(id)
                        .query(CommandView.class).list());
    }
}
