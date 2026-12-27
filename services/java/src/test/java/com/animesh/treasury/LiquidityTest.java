// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.animesh.treasury.accounts.Positions;
import com.animesh.treasury.liquidity.Liquidity;
import com.animesh.treasury.market.MarketData;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

class LiquidityTest extends Platform {
    @Autowired
    private Positions positions;
    @Autowired
    private Liquidity liquidity;
    @Autowired
    private MarketData market;
    @Autowired
    private TransactionTemplate transaction;

    @DynamicPropertySource
    static void own(DynamicPropertyRegistry registry) {
        database(registry, "liquidity");
    }

    private JsonNode view() throws Exception {
        return read(as("vera", "VIEWER"), "/api/v1/liquidity");
    }

    @Test
    void flowsComeFromTheClosingBalanceOfEveryAccount() throws Exception {
        balance("A", "EUR", "100", Instant.parse("2026-12-01T09:00:00Z"));
        balance("A", "EUR", "150", Instant.parse("2026-12-02T09:00:00Z"));
        balance("A", "EUR", "120", Instant.parse("2026-12-02T18:00:00Z"));
        balance("B", "EUR", "10", Instant.parse("2026-12-01T09:00:00Z"));
        balance("B", "EUR", "40", Instant.parse("2026-12-04T09:00:00Z"));
        balance("C", "USD", "7", Instant.parse("2026-12-01T09:00:00Z"));
        assertThat(positions.flows(company, "EUR", LocalDate.parse("2026-11-25"), LocalDate.parse("2026-12-04")))
                .extracting(flow -> flow.day() + " " + flow.net())
                .containsExactly("2026-12-02 20.00", "2026-12-03 0.00", "2026-12-04 30.00");
    }

    @Test
    void theViewAddsCurrenciesUpAndShowsTheForecast() throws Exception {
        assertThat(view().get("currencies")).isEmpty();
        Instant now = Instant.now();
        balance("A", "EUR", "3000000", now);
        balance("B", "USD", "1090", now);
        JsonNode view = view();
        assertThat(view.get("availableEur").asDouble()).isEqualTo(3_001_000);
        assertThat(view.get("headroomEur").asDouble()).isEqualTo(1_001_000);
        assertThat(view.get("days")).hasSize(7);
        assertThat(view.get("days").get(0).get("lowEur").asDouble()).isEqualTo(3_000_808.26);
        assertThat(view.get("currencies").get(0).get("old").asBoolean()).isFalse();
        int asked = RISK.forecasts.size();
        view();
        assertThat(RISK.forecasts).hasSize(asked); // fresh enough
    }

    @Test
    void theLastGoodForecastStaysWithItsAge() throws Exception {
        balance("A", "EUR", "500", Instant.now());
        RISK.broken = 503;
        JsonNode none = view().get("currencies").get(0);
        assertThat(none.get("forecast").isNull()).isTrue();
        assertThat(none.get("old").asBoolean()).isTrue();
        postAs(as("vera", "VIEWER"), "/api/v1/scenarios", Map.of("name", "x")).andExpect(status().isConflict());
        RISK.broken = 0;
        view();
        clock.ahead(Duration.ofHours(1));
        RISK.empty = true;
        JsonNode old = view().get("currencies").get(0);
        assertThat(old.get("old").asBoolean()).isTrue();
        assertThat(old.get("ageSeconds").asLong()).isGreaterThan(3500);
        assertThat(old.get("forecast").get("days")).hasSize(7);
        RISK.empty = false;
        liquidity.refreshAll();
        assertThat(view().get("currencies").get(0).get("old").asBoolean()).isFalse();
    }

    @Test
    void aScenarioSendsEveryChangeInEuros() throws Exception {
        balance("A", "EUR", "500", Instant.now());
        UUID held = held(key("scenario"), "109.92");
        Map<String, Object> request = Map.of("name", "Credit line", "outflowPercent", 20,
                "fundings", List.of(Map.of("currency", "USD", "amount", 109, "day", 2)),
                "delays", List.of(Map.of("currency", "EUR", "amount", 50, "day", 1, "by", 3)),
                "rateMoves", List.of(Map.of("currency", "USD", "percent", -10)), "releases", List.of(held.toString()));
        JsonNode run = json(postAs(as("vera", "VIEWER"), "/api/v1/scenarios", request).andExpect(status().isCreated()));
        assertThat(run.get("result").get("advice").asString()).startsWith("Bring in");
        JsonNode asked = RISK.scenarios.getLast();
        assertThat(asked.get("changes")).extracting(c -> c.get("day").asInt() + " " + c.get("eur").asDouble())
                .containsExactly("2 100.0", "1 50.0", "4 -50.0", "1 -109.92");
        assertThat(asked.get("exposure").get("EUR").asInt()).isEqualTo(500);
        assertThat(read(as("vera", "VIEWER"), "/api/v1/scenarios")).hasSize(1);
        postAs(as("vera", "VIEWER"), "/api/v1/scenarios", Map.of("name", "y", "releases", List.of(UUID.randomUUID())))
                .andExpect(status().isNotFound());
        postAs(as("vera", "VIEWER"), "/api/v1/scenarios", Map.of("name", "y", "outflowPercent", 900))
                .andExpect(status().isBadRequest());
        RISK.broken = 503;
        postAs(as("vera", "VIEWER"), "/api/v1/scenarios", Map.of("name", "y")).andExpect(status().isServiceUnavailable());
    }

    @Test
    void theOverviewCountsOneDay() throws Exception {
        assertThat(read(as("vera", "VIEWER"), "/api/v1/overview").get("changePercent").isNull()).isTrue();
        balance("A", "EUR", "1000", Instant.now().minus(3, ChronoUnit.DAYS));
        balance("A", "EUR", "1100", Instant.now());
        held(key("overview"), "100.92");
        send(key("overview"), payment("A", "1.10"));
        screening.batch();
        mvc.perform(get("/api/v1/overview").with(as("vera", "VIEWER"))).andExpect(jsonPath("$.changePercent").value(10.0))
                .andExpect(jsonPath("$.payments").value(2)).andExpect(jsonPath("$.passed").value(1))
                .andExpect(jsonPath("$.held").value(1)).andExpect(jsonPath("$.waitForProposal").value(1))
                .andExpect(jsonPath("$.hours.length()").value(24)).andExpect(jsonPath("$.hours[23].payments").value(2));
    }

    @Test
    void ratesMustBeBelievable() {
        Instant now = Instant.parse("2026-12-20T00:00:00Z");
        var usd = new MarketData.Update(now, Map.of("USD", new java.math.BigDecimal("1.20")), List.of(
                new MarketData.Holiday("TARGET", LocalDate.parse("2026-12-25"), "Christmas Day")));
        market.apply(usd);
        market.apply(new MarketData.Update(now.minusSeconds(60), Map.of("USD", new java.math.BigDecimal("1.10")), List.of()));
        assertThat(market.rate("USD").perEur()).isEqualByComparingTo("1.20"); // the older one changed nothing
        for (String wrong : List.of("0", "2.00", "0.50")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> market.apply(new MarketData.Update(now.plusSeconds(60),
                    Map.of("USD", new java.math.BigDecimal(wrong)), List.of()))).hasMessageContaining("not believable");
        }
        market.apply(new MarketData.Update(now, Map.of("JPY", new java.math.BigDecimal("160")), List.of()));
        assertThat(market.rate("JPY").toEur(new java.math.BigDecimal("1600"))).isEqualByComparingTo("10");
        assertThat(market.holidays(LocalDate.parse("2026-12-24"), LocalDate.parse("2026-12-26"))).hasSize(1);
        assertThat(market.age(now.plusSeconds(5))).isEqualTo(5);
        market.apply(new MarketData.Update(now, Map.of("USD", new java.math.BigDecimal("1.09")), List.of()));
        sql.sql("UPDATE fx_rate SET per_eur = 1.09 WHERE currency = 'USD'").update();
    }

    @Test
    void aDayEndsAtMidnightUtcWhereverTheServiceRuns() throws Exception {
        balance("A", "EUR", "100", Instant.parse("2026-12-01T12:00:00Z"));
        balance("A", "EUR", "150", Instant.parse("2026-12-02T20:00:00Z"));
        for (String zone : List.of("UTC", "Asia/Kolkata", "America/New_York")) {
            transaction.executeWithoutResult(tx -> {
                sql.sql("SET LOCAL TIME ZONE '" + zone + "'").update();
                assertThat(positions.flows(company, "EUR", LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-03")))
                        .as(zone).extracting(flow -> flow.day() + " " + flow.net())
                        .containsExactly("2026-12-02 50.00", "2026-12-03 0.00");
            });
        }
    }

    @Test
    void aCurrencyWithoutAForecastStaysInTheTotal() throws Exception {
        balance("A", "EUR", "3000000", Instant.now());
        balance("B", "CHF", "950000", Instant.now());
        RISK.tooLittleHistory = "CHF";
        JsonNode view = view();
        double chf = view.get("currencies").get(0).get("availableEur").asDouble();
        assertThat(view.get("currencies").get(0).get("forecast").isNull()).isTrue();
        assertThat(view.get("days").get(0).get("middleEur").asDouble()).isEqualTo(3_000_000 + chf);
        assertThat(view.get("days").get(0).get("lowEur").asDouble()).isEqualTo(2_999_900 + chf);
    }

    @Test
    void aScenarioTakesOnlyAmountsThatAPaymentCouldHaveAndEachReleaseOnce() throws Exception {
        balance("A", "EUR", "500", Instant.now());
        for (String kind : List.of("fundings", "delays")) {
            postAs(as("vera", "VIEWER"), "/api/v1/scenarios", Map.of("name", "x", kind, List.of(Map.of("currency", "EUR",
                    "amount", new java.math.BigDecimal("1e100000"), "day", 1, "by", 1)))).andExpect(status().isBadRequest());
        }
        String held = held(key("scenario"), "109.92").toString();
        postAs(as("vera", "VIEWER"), "/api/v1/scenarios", Map.of("name", "x", "releases", List.of(held, held)))
                .andExpect(status().isCreated());
        assertThat(RISK.scenarios.getLast().get("changes")).hasSize(1);
    }

    @Test
    void ratesFromTheFutureAreRefused() {
        var later = new MarketData.Update(Instant.now().plus(1, ChronoUnit.DAYS),
                Map.of("INR", new java.math.BigDecimal("98")), List.of());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> market.apply(later)).hasMessageContaining("in the future");
        assertThat(market.rate("INR").perEur()).isEqualByComparingTo("97.5");
    }
}
