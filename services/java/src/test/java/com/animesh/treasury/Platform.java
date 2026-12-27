// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.animesh.treasury.command.CommandRunner;
import com.animesh.treasury.screening.Screening;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;

/**
 * The running service with a real PostgreSQL, a real Redis and a real Kafka broker. The risk service
 * and the rail are small HTTP servers. What runs by the clock is off, so each test says what happens
 * when; every test uses its own company, so none sees the data of another.
 */
@SpringBootTest(properties = {"spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "treasury.background=false", "treasury.intake.feeds-enabled=true",
        "treasury.rail.command.timeout=1s", "treasury.rail.command.window=100", "treasury.rail.command.minimum-calls=100",
        "treasury.rail.status-checks=PT0.1S,PT0.1S,PT0.1S",
        "treasury.rail.later-checks=PT0.2S", "treasury.rail.retry-after=PT0.1S",
        "treasury.intelligence.score.timeout=2s", "treasury.intelligence.score.open-for=PT1S",
        "treasury.intelligence.model.minimum-calls=10",
        "treasury.intelligence.forecast.window=20", "treasury.intelligence.forecast.minimum-calls=20"})
@EmbeddedKafka(partitions = 1, topics = {"treasury.feed.payments", "treasury.feed.balances", "treasury.feed.market",
        "treasury.payments", "treasury.positions", "treasury.screenings", "treasury.cases", "treasury.recommendations",
        "treasury.dead-letter"})
@Import(Platform.Clocks.class)
abstract class Platform {
    private static final EmbeddedPostgres POSTGRES = startPostgres();
    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
    static final RiskStub RISK = new RiskStub();
    static final RailStub RAIL = new RailStub();
    private static final AtomicInteger COMPANIES = new AtomicInteger();
    private static final AtomicInteger KEYS = new AtomicInteger();

    static {
        REDIS.start();
    }

    @Autowired
    WebApplicationContext context;
    @Autowired
    JdbcClient sql;
    @Autowired
    Screening screening;
    @Autowired
    CommandRunner commands;
    @Autowired
    MovableClock clock;
    MockMvc mvc;
    String company;

    @TestConfiguration
    static class Clocks {
        @Bean
        @Primary
        MovableClock movableClock() {
            return new MovableClock();
        }
    }

    private static EmbeddedPostgres startPostgres() {
        try {
            return EmbeddedPostgres.start();
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    static void database(DynamicPropertyRegistry registry, String name) {
        try (var connection = POSTGRES.getPostgresDatabase().getConnection();
                var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + name);
        } catch (SQLException error) {
            throw new IllegalStateException(error);
        }
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl("postgres", name));
    }

    @DynamicPropertySource
    static void addresses(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.data.redis.url", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        registry.add("treasury.intelligence.base-url", RISK::url);
        registry.add("treasury.rail.base-url", RAIL::url);
    }

    @BeforeEach
    void start() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        company = "company-" + COMPANIES.incrementAndGet();
        clock.ahead(Duration.ZERO);
    }

    @AfterEach
    void repair() {
        RISK.broken = 0;
        RISK.empty = false;
        RISK.tooLittleHistory = null;
        RISK.whileScoring = () -> { };
    }

    RequestPostProcessor as(String person, String... roles) {
        return jwt().jwt(token -> token.subject(person).claim("tenant", company)).authorities(
                Stream.of(roles).map(role -> new SimpleGrantedAuthority("ROLE_" + role)).toArray(SimpleGrantedAuthority[]::new));
    }

    RequestPostProcessor source() {
        return as("erp", "PAYMENT_SOURCE");
    }

    static String key(String kind) {
        return kind + "-" + String.format("%06d", KEYS.incrementAndGet());
    }

    static String payment(String account, String amount) {
        return payment(account, amount, "EUR", Instant.parse("2026-12-01T10:00:00Z"));
    }

    static String payment(String account, String amount, String currency, Instant at) {
        return RiskStub.JSON.writeValueAsString(Map.of("accountId", account, "rail", "SWIFT", "amount", amount,
                "currency", currency, "beneficiaryAccount", "DE89370400440532013000", "beneficiaryCountry", "DE",
                "purpose", "Invoice 17", "requestedAt", at.toString()));
    }

    ResultActions send(String key, String body) throws Exception {
        return mvc.perform(post("/api/v1/payment-events").with(source()).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    void balance(String account, String currency, String balance, Instant asOf) throws Exception {
        mvc.perform(post("/api/v1/balance-events").with(source()).header("Idempotency-Key", key("balance"))
                .contentType(MediaType.APPLICATION_JSON).content(RiskStub.JSON.writeValueAsString(Map.of("accountId", account,
                        "currency", currency, "balance", balance, "asOf", asOf.toString()))));
    }

    ResultActions postAs(RequestPostProcessor who, String path, Object body) throws Exception {
        return mvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON)
                .content(RiskStub.JSON.writeValueAsString(body)));
    }

    JsonNode read(RequestPostProcessor who, String path) throws Exception {
        return json(mvc.perform(get(path).with(who)));
    }

    static JsonNode json(ResultActions answer) throws Exception {
        return RiskStub.JSON.readTree(answer.andReturn().getResponse().getContentAsString());
    }

    /** Takes a payment and holds it. The score is in the cents: 100.92 scores 0.92. */
    UUID held(String key, String amount) throws Exception {
        UUID id = UUID.fromString(json(send(key, payment("ACC-1", amount))).get("id").asString());
        while (screening.batch() > 0) {
            // until every waiting payment is screened
        }
        assertThat(stateOf(id)).isEqualTo("HELD");
        return id;
    }

    String stateOf(UUID payment) {
        return sql.sql("SELECT status FROM payment WHERE id = ?").param(payment).query(String.class).single();
    }

    JsonNode detail(UUID id) throws Exception {
        return read(as("vera", "VIEWER"), "/api/v1/cases/" + id);
    }

    JsonNode propose(UUID id, String action) throws Exception {
        return json(postAs(as("ravi", "RISK_OFFICER"), "/api/v1/cases/" + id + "/proposals",
                Map.of("action", action, "rationale", "Called the client, who confirms it")));
    }

    ResultActions answer(String person, String role, UUID id, JsonNode proposal, String answer) throws Exception {
        return postAs(as(person, role), "/api/v1/cases/" + id + "/confirmations",
                Map.of("proposalId", proposal.get("id").asString(), "answer", answer, "note", "Checked"));
    }

    static void eventually(BooleanSupplier check) throws InterruptedException {
        for (int i = 0; i < 200 && !check.getAsBoolean(); i++) {
            Thread.sleep(50);
        }
        assertThat(check.getAsBoolean()).isTrue();
    }

    long auditCount(String action) {
        return sql.sql("SELECT count(*) FROM audit_entry WHERE tenant = ? AND action = ?").params(company, action)
                .query(Long.class).single();
    }
}
