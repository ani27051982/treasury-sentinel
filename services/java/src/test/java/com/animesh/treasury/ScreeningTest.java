// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

class ScreeningTest extends Platform {
    @Autowired
    private MeterRegistry meters;

    @DynamicPropertySource
    static void own(DynamicPropertyRegistry registry) {
        database(registry, "screening");
    }

    private UUID taken(String account, String amount) throws Exception {
        return UUID.fromString(json(send(key("pay"), payment(account, amount))).get("id").asString());
    }

    private JsonNode event(String type, UUID payment) {
        String column = type.equals("case.opened") ? "caseId" : "paymentId";
        return RiskStub.JSON.readTree(sql.sql("SELECT payload FROM outbox_event WHERE event_type = ? "
                + "AND payload::jsonb -> 'data' ->> ? = ?").params(type, column, payment.toString())
                .query(String.class).single()).get("data");
    }

    @Test
    void aLowScorePassesAndAHighOneIsHeld() throws Exception {
        UUID low = taken("ACC-1", "100.69");
        UUID high = taken("ACC-1", "100.70");
        assertThat(screening.batch()).isEqualTo(2);
        assertThat(screening.batch()).isZero();
        assertThat(stateOf(low)).isEqualTo("PASSED");
        assertThat(stateOf(high)).isEqualTo("HELD");
        assertThat(event("payment.screened", low).get("result").asString()).isEqualTo("PASSED");
        JsonNode held = event("payment.screened", high);
        assertThat(held.get("modelVersion").asString()).isEqualTo("payment-risk:3");
        assertThat(held.get("reasons").get(0).get("code").asString()).isEqualTo("NEW_BENEFICIARY");
        assertThat(auditCount("case.opened")).isEqualTo(1);
    }

    @Test
    void withoutAScoreEveryPaymentIsHeld() throws Exception {
        double before = meters.get("treasury.screenings").tag("why", "scoring_unavailable").counter().count();
        RISK.broken = 503;
        UUID harmless = taken("ACC-1", "100.01");
        screening.batch();
        RISK.broken = 0;
        RISK.empty = true;
        UUID another = taken("ACC-1", "100.01");
        screening.batch();
        for (UUID id : new UUID[] {harmless, another}) {
            assertThat(stateOf(id)).isEqualTo("HELD");
            assertThat(detail(id).get("score").isNull()).isTrue();
            assertThat(detail(id).get("reasons").get(0).get("code").asString()).isEqualTo("SCORING_UNAVAILABLE");
        }
        assertThat(meters.get("treasury.screenings").tag("why", "scoring_unavailable").counter().count() - before)
                .isEqualTo(2);
    }

    @Test
    void theBreakerOpensAndClosesByItself() throws Exception {
        RISK.broken = 500;
        for (int i = 0; i < 25; i++) {
            taken("ACC-1", "100.01");
            screening.batch();
        }
        assertThat(read(as("vera", "VIEWER"), "/api/v1/overview").get("scoringAnswers").asBoolean()).isFalse();
        int asked = RISK.authorizations.size();
        UUID meanwhile = taken("ACC-1", "100.01");
        screening.batch();
        assertThat(stateOf(meanwhile)).isEqualTo("HELD");
        assertThat(RISK.authorizations).hasSize(asked); // it was not asked while the breaker is open
        Thread.sleep(1200); // half open: it may ask again, and nobody knows yet what comes back
        assertThat(read(as("vera", "VIEWER"), "/api/v1/overview").get("scoringAnswers").asBoolean()).isFalse();
        RISK.broken = 0;
        UUID after = taken("ACC-1", "100.01");
        screening.batch();
        assertThat(stateOf(after)).isEqualTo("PASSED");
        for (int i = 0; i < 25; i++) {
            taken("ACC-1", "100.01"); // fills the breaker's window with good answers for the other tests
            screening.batch();
        }
        assertThat(read(as("vera", "VIEWER"), "/api/v1/overview").get("scoringAnswers").asBoolean()).isTrue();
    }

    @Test
    void aScoreWithoutHistoryAndALargeAmountAreHeld() throws Exception {
        UUID blind = taken("NO-HISTORY-1", "100.05");
        UUID large = taken("ACC-1", "5000000.05");
        UUID both = taken("ACC-1", "5000000.95");
        screening.batch();
        assertThat(detail(blind).get("reasons").get(0).get("code").asString()).isEqualTo("HISTORY_UNAVAILABLE");
        assertThat(detail(large).get("reasons").get(1).get("code").asString()).isEqualTo("AMOUNT_LIMIT");
        assertThat(detail(large).get("needsSenior").asBoolean()).isTrue();
        assertThat(stateOf(both)).isEqualTo("HELD");
    }

    @Test
    void aCompanyCanHaveItsOwnLimit() throws Exception {
        sql.sql("INSERT INTO tenant_policy (tenant, hold_from, decide_within_s) VALUES (?, 0.3, 60)").param(company).update();
        UUID id = held(key("own"), "100.31");
        JsonNode view = detail(id);
        assertThat(Duration.between(Instant.parse(view.get("openedAt").asString()), Instant.parse(view.get("dueAt").asString())))
                .isEqualTo(Duration.ofMinutes(1));
        assertThat(view.get("beneficiary").asString()).isEqualTo("•••• 3000");
    }

    @Test
    void theInvestigationGetsTheLiquidityAndOnlyOneNoticePerBurst() throws Exception {
        balance("ACC-1", "USD", "1090.00", Instant.parse("2026-12-10T12:00:00Z"));
        read(as("vera", "VIEWER"), "/api/v1/liquidity"); // makes a forecast
        JsonNode first = event("case.opened", held(key("burst"), "100.90"));
        assertThat(first.get("forecasts").get(0).get("days")).hasSize(7);
        JsonNode second = event("case.opened", held(key("burst"), "100.90"));
        assertThat(first.get("alert").asBoolean()).isTrue();
        assertThat(second.get("alert").asBoolean()).isFalse();
        assertThat(first.get("accountAvailableEur").asInt()).isEqualTo(1000);
        assertThat(first.get("beneficiaryKey").asString()).hasSize(24);
        assertThat(first.toString()).doesNotContain("DE89370400440532013000");
    }

    @Test
    void aClaimThatRanOutIsTakenOver() throws Exception {
        UUID id = taken("ACC-1", "100.10");
        sql.sql("UPDATE payment SET claimed_until = now() + interval '20 seconds' WHERE id = ?").param(id).update();
        assertThat(screening.batch()).isZero(); // another replica is at it
        clock.ahead(Duration.ofSeconds(40));
        assertThat(screening.waitingFor(Duration.ofSeconds(30))).isEqualTo(1);
        assertThat(screening.batch()).isEqualTo(1);
        assertThat(stateOf(id)).isEqualTo("PASSED");
    }

    @Test
    void aResultThatComesTooLateChangesNothing() throws Exception {
        UUID id = taken("ACC-1", "100.95");
        RISK.whileScoring = () -> sql.sql("UPDATE payment SET status = 'PASSED' WHERE id = ?").param(id).update();
        assertThat(screening.batch()).isEqualTo(1);
        assertThat(stateOf(id)).isEqualTo("PASSED");
        assertThat(auditCount("case.opened")).isZero();
    }

    /** Each audit trail has one writer at a time, so two replicas must take the companies in the same order. */
    @Test
    void twoReplicasThatHoldPaymentsOfTheSameCompaniesDoNotBlockEachOther() throws Exception {
        String first = company;
        String second = company + "-b";
        CyclicBarrier bothClaimed = new CyclicBarrier(2);
        RISK.whileScoring = () -> {
            try {
                bothClaimed.await(5, TimeUnit.SECONDS);
            } catch (Exception late) {
                throw new IllegalStateException(late);
            }
        };
        try (var replicas = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 4; round++) { // which company a batch starts with is left to chance
                for (int i = 0; i < 200; i++) {
                    company = i % 2 == 0 ? first : second;
                    taken("ACC-1", "100.95");
                }
                for (var batch : replicas.invokeAll(List.<Callable<Integer>>of(screening::batch, screening::batch))) {
                    assertThat(batch.get()).isEqualTo(100);
                }
            }
        }
        assertThat(sql.sql("SELECT count(*) FROM risk_case WHERE tenant IN (?, ?)").params(first, second)
                .query(Long.class).single()).isEqualTo(800);
    }
}
