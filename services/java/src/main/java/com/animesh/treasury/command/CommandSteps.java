// Author: Animesh Kumar Dubey
package com.animesh.treasury.command;

import com.animesh.treasury.audit.AuditTrail;
import com.animesh.treasury.cases.CaseStore;
import com.animesh.treasury.cases.RiskCase;
import com.animesh.treasury.cases.RiskCase.Action;
import com.animesh.treasury.cases.RiskCase.Outcome;
import com.animesh.treasury.command.ActionBoundary.Permit;
import com.animesh.treasury.intake.Payment;
import com.animesh.treasury.intake.PaymentStore;
import com.animesh.treasury.outbox.Outbox;
import dev.dbos.transact.workflow.Step;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The steps of the command saga. A step can run again when the service stops before its result was
 * saved, so each one first looks at what is stored. The call to the rail happens outside
 * transactions. A failing database makes a step wait and try again rather than lose the decision.
 */
@Component
public class CommandSteps {
    private static final int TRIES = 8;
    private final ActionBoundary boundary;
    private final RailClient rail;
    private final CommandStore commands;
    private final CaseStore cases;
    private final PaymentStore payments;
    private final AuditTrail audit;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Clock clock;

    public CommandSteps(ActionBoundary boundary, RailClient rail, CommandStore commands, CaseStore cases,
            PaymentStore payments, AuditTrail audit, Outbox outbox, TransactionTemplate transaction, ObjectMapper json,
            Clock clock) {
        this.boundary = boundary;
        this.rail = rail;
        this.commands = commands;
        this.cases = cases;
        this.payments = payments;
        this.audit = audit;
        this.outbox = outbox;
        this.transaction = transaction;
        this.json = json;
        this.clock = clock;
    }

    /** What the search for similar cases, the analytics and the model training learn from a closed case. */
    public record Closed(UUID caseId, String number, String accountId, String rail, Outcome outcome, Action action,
            boolean byPeople, String rationale, List<JsonNode> reasons, JsonNode inputs, Instant closedAt) {
    }

    /** Stores the command before anything is sent. The boundary decides whether there may be one. */
    @Step(name = "prepare", maxAttempts = TRIES)
    public String prepare(String caseId, int attempt) {
        UUID id = UUID.fromString(caseId);
        String commandId = RailCommand.id(id, attempt);
        Permit permit = boundary.permit(id);
        transaction.executeWithoutResult(tx -> {
            commands.prepare(commandId, id, attempt, permit, clock.instant());
            cases.moveTo(id, RiskCase.Status.CONFIRMED, null, clock.instant());
        });
        return commandId;
    }

    /** Sends the command, once. If it may have been sent before, its result is unknown. */
    @Step(name = "send", maxAttempts = TRIES)
    public RailResult send(String commandId) {
        boolean mine = commands.markSent(commandId, clock.instant());
        RailCommand command = commands.get(commandId);
        if (!mine) {
            return command.status().isFinal() ? new RailResult(command.status(), command.reference(), command.detail())
                    : RailResult.unknown("The service stopped while this command was being sent");
        }
        RailResult result = rail.send(commandId, boundary.permit(command.caseId()));
        commands.result(commandId, result, false, clock.instant());
        return result;
    }

    @Step(name = "ask", maxAttempts = TRIES)
    public RailResult ask(String commandId) {
        RailResult result = rail.ask(commandId);
        transaction.executeWithoutResult(tx -> {
            commands.result(commandId, result, true, clock.instant());
            // Shows the sweep that somebody is on it.
            cases.moveTo(commands.get(commandId).caseId(), result.conclusive() ? RiskCase.Status.CONFIRMED
                    : RiskCase.Status.CHECKING, null, clock.instant());
        });
        return result;
    }

    /** The planned questions are used up. The questions go on more slowly, and an alert calls a person. */
    @Step(name = "unanswered", maxAttempts = TRIES)
    public void unanswered(String caseId) {
        RiskCase decided = cases.get(UUID.fromString(caseId));
        transaction.executeWithoutResult(tx -> audit.add(decided.tenant(), AuditTrail.SYSTEM, "command.unanswered",
                decided.label(), Map.of("action", decided.action())));
    }

    /** Closes the case with its audit entry and its events, in one transaction. */
    @Step(name = "finish", maxAttempts = TRIES)
    public String finish(String caseId, String commandId) {
        UUID id = UUID.fromString(caseId);
        return transaction.execute(tx -> {
            RiskCase decided = cases.lock(id);
            if (decided.status() == RiskCase.Status.CLOSED) {
                return decided.outcome().name();
            }
            RailCommand command = commands.get(commandId);
            var proposal = cases.confirmed(id);
            Outcome outcome = command.status() == RailCommand.Status.REFUSED ? Outcome.REFUSED
                    : proposal.isEmpty() ? Outcome.EXPIRED
                    : decided.action() == Action.RELEASE ? Outcome.RELEASED : Outcome.REJECTED;
            Instant now = clock.instant();
            Payment payment = payments.byId(id);
            cases.close(id, outcome, now);
            payments.moveTo(id, Payment.Status.valueOf(outcome.name()), now);
            audit.add(decided.tenant(), AuditTrail.SYSTEM, "case.closed", decided.label(), Map.of("outcome", outcome,
                    "command", commandId, "permittedBy", command.permittedBy(),
                    "reference", String.valueOf(command.reference())));
            outbox.add(Outbox.CASES, caseId, "case.closed", decided.tenant(), new Closed(id, decided.label(),
                    payment.accountId(), payment.rail().name(), outcome, decided.action(), proposal.isPresent(),
                    proposal.map(p -> p.rationale()).orElse("Nobody decided in time"),
                    json.readTree(payment.reasons()).valueStream().toList(), json.readTree(payment.inputs()), now));
            return outcome.name();
        });
    }
}
