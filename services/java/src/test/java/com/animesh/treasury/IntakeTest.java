// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.animesh.treasury.accounts.Positions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

class IntakeTest extends Platform {
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private Positions positions;

    @DynamicPropertySource
    static void own(DynamicPropertyRegistry registry) {
        database(registry, "intake");
    }

    @Test
    void theSameEventAgainGetsTheFirstAnswer() throws Exception {
        String key = key("repeat");
        String id = json(send(key, payment("ACC-1", "100.10")).andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/api/v1/payment-events/" + key))
                .andExpect(jsonPath("$.repeated").value(false))).get("id").asString();
        send(key, payment("ACC-1", "100.1")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.repeated").value(true)).andExpect(jsonPath("$.id").value(id));
        send(key, payment("ACC-1", "100.11")).andExpect(status().isConflict());
        redis.delete("seen:" + company + ":" + key); // the database holds the same answer
        send(key, payment("ACC-1", "100.10")).andExpect(jsonPath("$.repeated").value(true));
        send(key, payment("ACC-1", "100.11")).andExpect(status().isConflict());
        mvc.perform(get("/api/v1/payment-events/" + key).with(source())).andExpect(jsonPath("$.status").value("RECEIVED"));
        mvc.perform(get("/api/v1/payment-events/other-key").with(source())).andExpect(status().isNotFound());
        assertThat(sql.sql("SELECT count(*) FROM outbox_event WHERE event_type = 'payment.taken' AND event_key = ?")
                .param(company + ":ACC-1").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void fiftyCopiesAtOnceMakeOnePaymentAndOneCase() throws Exception {
        String key = key("copies");
        Callable<Integer> copy = () -> send(key, payment("ACC-1", "100.95")).andReturn().getResponse().getStatus();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var answer : pool.invokeAll(java.util.Collections.nCopies(50, copy))) {
                assertThat(answer.get()).isEqualTo(202);
            }
        }
        while (screening.batch() > 0) {
            // until all are screened
        }
        assertThat(sql.sql("SELECT count(*) FROM risk_case WHERE tenant = ?").param(company).query(Long.class).single())
                .isEqualTo(1);
    }

    @Test
    void unusableEventsAreRefused() throws Exception {
        send("short", payment("ACC-1", "1")).andExpect(status().isUnprocessableContent());
        send(key("bad"), payment("ACC-1", "0")).andExpect(status().isBadRequest());
        send(key("bad"), "{").andExpect(status().isBadRequest());
        send(key("bad"), payment("ACC-1", "1", "XXX", Instant.now())).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("There is no exchange rate for XXX"));
        send(key("bad"), payment("ACC-1", "1", "EUR", Instant.now().plusSeconds(3600)))
                .andExpect(status().isUnprocessableContent());
        mvc.perform(post("/api/v1/payment-events").with(source()).contentType(MediaType.APPLICATION_JSON)
                .content(payment("ACC-1", "1"))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/payment-events").with(as("ravi", "RISK_OFFICER"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/payment-events")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v2/other").with(source())).andExpect(status().isForbidden());
    }

    @Test
    void aLateBalanceDoesNotReplaceANewerOne() throws Exception {
        Instant noon = Instant.parse("2026-12-10T12:00:00Z");
        balance("ACC-1", "EUR", "500.00", noon);
        balance("ACC-1", "EUR", "400.00", noon.minusSeconds(60));
        balance("ACC-2", "USD", "-10.00", noon);
        assertThat(positions.current(company)).extracting(p -> p.accountId() + " " + p.balance())
                .containsExactly("ACC-1 500.00", "ACC-2 -10.00");
        redis.delete("position:" + company); // read from the database, and put back
        assertThat(positions.current(company)).hasSize(2);
        assertThat(redis.opsForHash().size("position:" + company)).isEqualTo(2);
        assertThat(positions.at(company, noon.minusSeconds(30))).extracting(p -> p.balance().toPlainString())
                .containsExactly("400.00");
    }

    @Test
    void repeatedBalancesAreRecognised() throws Exception {
        Map<String, Object> body = Map.of("accountId", "ACC-1", "currency", "EUR", "balance", 5, "creditLimit", 100,
                "asOf", "2026-12-10T12:00:00Z");
        String key = key("same");
        for (int i = 0; i < 2; i++) {
            JsonNode answer = json(mvc.perform(post("/api/v1/balance-events").with(source()).header("Idempotency-Key", key)
                    .contentType(MediaType.APPLICATION_JSON).content(RiskStub.JSON.writeValueAsString(body))));
            assertThat(answer.get("repeated").asBoolean()).isEqualTo(i == 1);
        }
        assertThat(positions.current(company)).extracting(p -> p.available().intValue()).isEqualTo(List.of(105));
    }

    @Test
    void anAmountThatCannotBeStoredIsRefusedAndNotTriedAgain() throws Exception {
        send(key("large"), payment("ACC-1", "9999999999999999.99", "GBP", Instant.now()))
                .andExpect(status().isUnprocessableContent()).andExpect(header().doesNotExist("Retry-After"));
    }

    @Test
    void aBalanceAfterRedisLostItsDataBringsTheOtherAccountsBack() throws Exception {
        Instant noon = Instant.parse("2026-12-10T12:00:00Z");
        balance("ACC-1", "EUR", "500.00", noon);
        balance("ACC-2", "EUR", "70.00", noon);
        redis.delete("position:" + company);
        balance("ACC-2", "EUR", "80.00", noon.plusSeconds(60));
        assertThat(positions.current(company)).extracting(p -> p.accountId() + " " + p.balance())
                .containsExactly("ACC-1 500.00", "ACC-2 80.00");
    }

    @Test
    void aBalanceThatRedisMissedIsPutRightByAReload() throws Exception {
        Instant noon = Instant.parse("2026-12-10T12:00:00Z");
        balance("ACC-1", "EUR", "500.00", noon);
        Object old = redis.opsForHash().get("position:" + company, "ACC-1");
        balance("ACC-1", "EUR", "20.00", noon.plusSeconds(60));
        redis.opsForHash().put("position:" + company, "ACC-1", old); // as if Redis had been away for the second one
        positions.reload(company);
        assertThat(positions.current(company)).extracting(p -> p.balance().toPlainString()).containsExactly("20.00");
    }
}
