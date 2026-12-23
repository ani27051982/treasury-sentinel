// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;

import com.animesh.treasury.config.LogExport;
import com.animesh.treasury.screening.ScreeningLoop;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** With everything on that runs by the clock, a payment finds its way alone, and so do the log lines. */
@TestPropertySource(properties = {"treasury.background=true", "treasury.every.relay=PT0.1S", "treasury.every.expiry=PT0.2S",
        "treasury.every.sweep=PT0.2S", "treasury.every.archive=PT0.2S", "treasury.every.forecast=PT0.2S",
        "treasury.every.forecast-delay=PT0.1S", "treasury.every.gauges=PT0.2S", "treasury.every.clean-up=PT0.2S",
        "management.logging.export.otlp.enabled=true",
        "management.opentelemetry.logging.export.schedule-delay=PT0.2S"})
class BackgroundTest extends Platform {
    private static final List<String> LOGS = new CopyOnWriteArrayList<>();
    private static final HttpServer COLLECTOR = collector();
    @Autowired
    private LogExport logs;
    @Autowired
    private ScreeningLoop loop;

    private static HttpServer collector() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/logs", exchange -> {
                LOGS.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    @DynamicPropertySource
    static void own(DynamicPropertyRegistry registry) {
        database(registry, "background");
        registry.add("spring.kafka.consumer.group-id", () -> "background-test");
        registry.add("management.opentelemetry.logging.export.otlp.endpoint",
                () -> "http://127.0.0.1:" + COLLECTOR.getAddress().getPort() + "/v1/logs");
    }

    @Test
    void aPaymentIsScreenedHeldAndRejectedWhenItsTimeIsOver() throws Exception {
        balance("ACC-1", "EUR", "1000", Instant.now());
        UUID id = UUID.fromString(json(send(key("auto"), payment("ACC-1", "100.92"))).get("id").asString());
        eventually(() -> stateOf(id).equals("HELD"));
        eventually(() -> sql.sql("SELECT count(*) FROM outbox_event WHERE status = 'PENDING'").query(Long.class).single() == 0);
        JsonNode view = read(as("vera", "VIEWER"), "/api/v1/liquidity");
        assertThat(view.get("days")).hasSize(7);
        clock.ahead(Duration.ofHours(25));
        eventually(() -> stateOf(id).equals("EXPIRED"));
        clock.ahead(Duration.ZERO);
        eventually(() -> {
            try {
                return mvc.perform(get("/actuator/prometheus")).andReturn().getResponse().getContentAsString()
                        .contains("treasury_cases_open 0.0");
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
        mvc.perform(get("/actuator/prometheus")).andExpect(content().string(Matchers.containsString(
                "resilience4j_circuitbreaker_state{name=\"scoring\",state=\"open\"} 0.0")));
    }

    @Test
    void logLinesReachTheCollector() throws Exception {
        assertThat(logs.isRunning()).isTrue();
        LoggerFactory.getLogger(BackgroundTest.class).warn("a line for the collector");
        eventually(() -> LOGS.stream().anyMatch(body -> body.contains("a line for the collector")));
    }

    @Test
    void screeningGoesOnAfterADatabaseError() throws Exception {
        sql.sql("ALTER TABLE payment RENAME TO payment_away").update();
        Thread.sleep(1500);
        sql.sql("ALTER TABLE payment_away RENAME TO payment").update();
        UUID id = UUID.fromString(json(send(key("after"), payment("ACC-1", "100.10"))).get("id").asString());
        eventually(() -> stateOf(id).equals("PASSED"));
        assertThat(loop.isRunning()).isTrue();
        loop.stop();
        assertThat(loop.isRunning()).isFalse();
        loop.start();
        Thread.currentThread().interrupt();
        loop.stop(); // told to hurry up
        assertThat(Thread.interrupted()).isTrue();
        loop.start();
    }
}
