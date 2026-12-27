// Author: Animesh Kumar Dubey
package com.animesh.treasury.screening;

import com.animesh.treasury.accounts.Positions;
import com.animesh.treasury.accounts.Positions.Position;
import com.animesh.treasury.cases.CaseStore;
import com.animesh.treasury.cases.TenantPolicies;
import com.animesh.treasury.cases.TenantPolicies.Policy;
import com.animesh.treasury.config.TreasuryProperties;
import com.animesh.treasury.intake.Masking;
import com.animesh.treasury.intake.Payment;
import com.animesh.treasury.intake.Payment.Status;
import com.animesh.treasury.intake.Remembered;
import com.animesh.treasury.intelligence.RiskScores;
import com.animesh.treasury.intelligence.RiskScores.Answer;
import com.animesh.treasury.intelligence.RiskScores.Question;
import com.animesh.treasury.intelligence.RiskScores.Reason;
import com.animesh.treasury.intelligence.RiskScores.Score;
import com.animesh.treasury.liquidity.ForecastStore;
import com.animesh.treasury.market.MarketData.Rate;
import com.animesh.treasury.outbox.Outbox;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Decides for each new payment whether it may go on or is held for two people. It may only go on
 * with a complete score below the limit. Without one it is held: nothing passes unscored.
 */
@Service
public class Screening {
    static final Reason NO_SCORE = new Reason("SCORING_UNAVAILABLE", "The risk model did not answer, so a person decides", 1);
    static final Reason NO_HISTORY = new Reason("HISTORY_UNAVAILABLE", "The payment history could not be read, so a person decides", 1);
    static final Reason OVER_LIMIT = new Reason("AMOUNT_LIMIT", "Every payment of this size is held", 1);
    private final RiskScores scores;
    private final TenantPolicies policies;
    private final CaseStore cases;
    private final Masking masking;
    private final Remembered remembered;
    private final Positions positions;
    private final ForecastStore forecasts;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final JdbcClient sql;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final TreasuryProperties settings;
    private final Clock clock;

    public Screening(RiskScores scores, TenantPolicies policies, CaseStore cases, Masking masking, Remembered remembered,
            Positions positions, ForecastStore forecasts, Outbox outbox, TransactionTemplate transaction, JdbcClient sql,
            ObjectMapper json, MeterRegistry meters, TreasuryProperties settings, Clock clock) {
        this.scores = scores;
        this.policies = policies;
        this.cases = cases;
        this.masking = masking;
        this.remembered = remembered;
        this.positions = positions;
        this.forecasts = forecasts;
        this.outbox = outbox;
        this.transaction = transaction;
        this.sql = sql;
        this.json = json;
        this.meters = meters;
        this.settings = settings;
        this.clock = clock;
        // Alerts on a counter that starts at its first event would miss that event.
        for (String why : List.of("score", NO_SCORE.code(), NO_HISTORY.code(), OVER_LIMIT.code())) {
            counter("held", why);
        }
        counter("passed", "score");
    }

    private io.micrometer.core.instrument.Counter counter(String result, String why) {
        return meters.counter("treasury.screenings", "result", result, "why", why.toLowerCase());
    }

    /** What the rails and the analytics learn about a payment. A rail lets it go on only when it reads PASSED. */
    public record Screened(UUID paymentId, String key, Status result, BigDecimal score, String modelVersion,
            List<Reason> reasons, JsonNode inputs) {
    }

    /** What the investigation starts from. */
    public record Opened(UUID caseId, String number, String accountId, String beneficiaryKey, String rail,
            BigDecimal amount, String currency, BigDecimal amountEur, String beneficiaryCountry, String purpose,
            Instant requestedAt, BigDecimal score, String modelVersion, List<Reason> reasons, JsonNode inputs,
            Instant dueAt, boolean alert, BigDecimal availableEur, BigDecimal accountAvailableEur,
            BigDecimal minimumEur, List<JsonNode> forecasts) {
    }

    /** Screens one batch of waiting payments and returns how many there were. */
    public int batch() {
        List<Payment> waiting = claim();
        if (waiting.isEmpty()) {
            return 0;
        }
        Answer answer = scores.ask(waiting.stream().map(p -> new Question(p.id(), p.tenant(), p.accountId(),
                masking.key(p.tenant(), p.beneficiaryAccount()), p.rail().name(), p.amount(), p.currency(), p.amountEur(),
                p.beneficiaryCountry(), p.requestedAt())).toList(), perEur());
        Map<String, Policy> limits = new HashMap<>();
        waiting.forEach(p -> limits.computeIfAbsent(p.tenant(), policies::of));
        transaction.executeWithoutResult(tx -> waiting.forEach(payment ->
                store(payment, answer.byPayment().get(payment.id()), answer.modelVersion(), limits.get(payment.tenant()))));
        return waiting.size();
    }

    private Map<String, BigDecimal> perEur() {
        return forecasts.rates().values().stream().collect(Collectors.toMap(Rate::currency, Rate::perEur));
    }

    /**
     * Takes waiting payments for this replica only. A claim that ran out belongs to a replica that stopped. The
     * companies come in one order, because each audit trail is locked until a batch is stored: two replicas that
     * lock the same two in opposite orders would wait for each other.
     */
    private List<Payment> claim() {
        Instant now = clock.instant();
        return transaction.execute(tx -> sql.sql("UPDATE payment SET claimed_until = :until WHERE id IN (SELECT id FROM payment "
                + "WHERE status = 'RECEIVED' AND (claimed_until IS NULL OR claimed_until < :now) "
                + "ORDER BY received_at LIMIT :limit FOR UPDATE SKIP LOCKED) RETURNING *")
                .param("until", Outbox.utc(now.plus(settings.screening().claimFor()))).param("now", Outbox.utc(now))
                .param("limit", settings.screening().batch()).query(Payment.class).stream()
                .sorted(Comparator.comparing(Payment::tenant)).toList());
    }

    private void store(Payment payment, Score score, String modelVersion, Policy policy) {
        List<Reason> reasons = new ArrayList<>();
        String why = "score";
        boolean held;
        if (score == null) {
            why = NO_SCORE.code();
            reasons.add(NO_SCORE);
            held = true;
        } else {
            held = score.score().compareTo(policy.holdFrom()) >= 0;
            if (!score.complete()) {
                why = NO_HISTORY.code();
                reasons.add(NO_HISTORY);
                held = true;
            }
            reasons.addAll(score.reasons());
        }
        if (payment.amountEur().compareTo(policy.alwaysHoldEur()) >= 0) {
            why = held ? why : OVER_LIMIT.code();
            reasons.add(OVER_LIMIT);
            held = true;
        }
        Instant now = clock.instant();
        Status status = held ? Status.HELD : Status.PASSED;
        BigDecimal value = score == null ? null : score.score();
        JsonNode inputs = score == null ? json.createObjectNode() : score.inputs();
        int changed = sql.sql("UPDATE payment SET status = ?, score = ?, model_version = ?, reasons = ?::jsonb, "
                + "inputs = ?::jsonb, screened_at = ?, claimed_until = NULL, updated_at = ? "
                + "WHERE id = ? AND status = 'RECEIVED'")
                .params(status.name(), value, modelVersion, json.writeValueAsString(reasons),
                        json.writeValueAsString(inputs), Outbox.utc(now), Outbox.utc(now), payment.id()).update();
        if (changed == 0) {
            return; // another replica took it over after our claim ran out
        }
        counter(held ? "held" : "passed", why).increment();
        outbox.add(Outbox.SCREENINGS, payment.tenant() + ":" + payment.accountId(), "payment.screened", payment.tenant(),
                new Screened(payment.id(), payment.eventKey(), status, value, modelVersion, reasons, inputs));
        if (held) {
            open(payment, value, modelVersion, reasons, inputs, policy, now);
        }
    }

    private void open(Payment payment, BigDecimal score, String modelVersion, List<Reason> reasons, JsonNode inputs,
            Policy policy, Instant now) {
        Instant due = now.plus(policy.decideWithin());
        String number = cases.open(payment, now, due, Map.of("reasons", reasons.stream().map(Reason::code).toList(),
                "model", String.valueOf(modelVersion), "score", String.valueOf(score)));
        String beneficiary = masking.key(payment.tenant(), payment.beneficiaryAccount());
        // A burst from one account to one beneficiary is one story, so it sends one notice.
        boolean alert = remembered.first(payment.tenant() + ":" + payment.accountId() + ":" + beneficiary,
                settings.intake().alertOnce());
        List<Position> balances = positions.current(payment.tenant());
        var rates = forecasts.rates();
        outbox.add(Outbox.CASES, payment.id().toString(), "case.opened", payment.tenant(), new Opened(payment.id(), number,
                payment.accountId(), beneficiary, payment.rail().name(), payment.amount(), payment.currency(),
                payment.amountEur(), payment.beneficiaryCountry(), payment.purpose(), payment.requestedAt(), score,
                modelVersion, reasons, inputs, due, alert,
                balances.stream().map(p -> p.availableEur(rates)).reduce(BigDecimal.ZERO, BigDecimal::add),
                balances.stream().filter(p -> p.accountId().equals(payment.accountId())).map(p -> p.availableEur(rates))
                        .findFirst().orElse(null),
                policy.minimumEur(), forecasts.stored(payment.tenant())));
    }

    /** Payments that wait for longer than {@code tooLong}, for the alert. */
    public long waitingFor(Duration tooLong) {
        return sql.sql("SELECT count(*) FROM payment WHERE status = 'RECEIVED' AND received_at < ?")
                .param(Outbox.utc(clock.instant().minus(tooLong))).query(Long.class).single();
    }
}
