// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.animesh.treasury.config.LogExport;
import com.animesh.treasury.screening.ScreeningLoop;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** With everything on that runs by the clock, a payment finds its way alone, and so do the log lines. */
@TestPropertySource(properties = {"treasury.background=true", "treasury.every.relay=PT0.1S", "treasury.every.expiry=PT0.2S",
        "treasury.every.sweep=PT0.2S", "treasury.every.archive=PT0.2S", "treasury.every.forecast=PT0.2S",
        "treasury.every.forecast-delay=PT0.1S", "treasury.every.gauges=PT0.2S", "treasury.every.clean-up=PT0.2S",
        "management.logging.export.otlp.enabled=true", "management.otlp.metrics.export.enabled=true",
        "management.otlp.metrics.export.step=1s",
        "management.opentelemetry.logging.export.schedule-delay=PT0.2S"})
class BackgroundTest extends Platform {
    private static final List<String> LOGS = new CopyOnWriteArrayList<>();
    private static final List<String> METRICS = new CopyOnWriteArrayList<>();
    private static final HttpServer COLLECTOR = collector();
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private LogExport logs;
    @Autowired
    private ScreeningLoop loop;
    @Autowired
    private ThreadPoolTaskScheduler timers;

    private static HttpServer collector() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            Map.of("/v1/logs", LOGS, "/v1/metrics", METRICS).forEach((path, kept) -> server.createContext(path, exchange -> {
                kept.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            }));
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
        registry.add("management.otlp.metrics.export.url",
                () -> "http://127.0.0.1:" + COLLECTOR.getAddress().getPort() + "/v1/metrics");
        registry.add("management.opentelemetry.logging.export.otlp.endpoint",
                () -> "http://127.0.0.1:" + COLLECTOR.getAddress().getPort() + "/v1/logs");
    }

    @Test
    void oneTimerThatWaitsDoesNotStopTheOthers() throws Exception {
        CountDownLatch away = new CountDownLatch(1);
        try {
            for (int stuck = 0; stuck < 6; stuck++) {
                timers.submit(() -> away.await(20, TimeUnit.SECONDS));
            }
            timers.submit(() -> { }).get(10, TimeUnit.SECONDS);
        } finally {
            away.countDown();
        }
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
        eventually(() -> meters.get("treasury.cases.open").gauge().value() == 0);
        eventually(() -> METRICS.stream().anyMatch(body -> body.contains("treasury.cases.open")
                && body.contains("resilience4j.circuitbreaker.state") && body.contains("treasury.dead.letters")));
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
