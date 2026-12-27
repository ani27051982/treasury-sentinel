// Author: Animesh Kumar Dubey
package com.animesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import reactor.core.publisher.Mono;

/** The gateway as it runs: real HTTP on both sides, a real Redis and tokens signed by a stub issuer. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "spring.cloud.gateway.server.webflux.httpclient.response-timeout=700ms", "gateway.limiter-check=PT0.2S",
        "management.server.port=0", "MAX_CONCURRENT_CALLS=60", "management.logging.export.otlp.enabled=true",
        "management.tracing.export.enabled=true", "management.otlp.metrics.export.enabled=true",
        "management.otlp.metrics.export.step=1s", "spring.data.redis.timeout=2s",
        "management.opentelemetry.logging.export.schedule-delay=PT0.2S",
        "resilience4j.circuitbreaker.instances.treasury-api.wait-duration-in-open-state=60s"})
@DirtiesContext
class GatewayTest {
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
    private static final List<String> SEEN = new CopyOnWriteArrayList<>();
    private static final List<String> LOGS = new CopyOnWriteArrayList<>();
    private static final List<String> METRICS = new CopyOnWriteArrayList<>();
    private static final RSAKey KEY = key();
    private static final HttpServer STUB = start();
    private static volatile int code;
    private static volatile long delay;
    private final HttpClient http = HttpClient.newHttpClient();
    @Value("${local.server.port}")
    private int port;
    @Value("${local.management.port}")
    private int managementPort;
    @Autowired
    private CircuitBreakerRegistry breakers;
    @Autowired
    private BulkheadRegistry bulkheads;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private LogExport logExport;

    private static RSAKey key() {
        try {
            return new RSAKeyGenerator(2048).keyID("k1").generate();
        } catch (JOSEException error) {
            throw new IllegalStateException(error);
        }
    }

    private static HttpServer start() {
        REDIS.start();
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/certs", exchange -> answer(exchange, 200, new JWKSet(KEY.toPublicJWK()).toString()));
            server.createContext("/v1/traces", exchange -> answer(exchange, 200, "{}"));
            server.createContext("/v1/logs", exchange -> keep(exchange, LOGS));
            server.createContext("/v1/metrics", exchange -> keep(exchange, METRICS));
            server.createContext("/", exchange -> answer(exchange, 200, "the console"));
            server.createContext("/api", exchange -> {
                var headers = exchange.getRequestHeaders();
                SEEN.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " tenant="
                        + headers.getFirst("X-Tenant-Id") + " trace=" + headers.getFirst("traceparent"));
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                answer(exchange, code, "{\"ok\":true}");
            });
            server.start();
            return server;
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    private static void keep(HttpExchange exchange, List<String> into) throws IOException {
        into.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        answer(exchange, 200, "{}");
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.getResponseHeaders().add("Server", "secret-version");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String stub = "http://127.0.0.1:" + STUB.getAddress().getPort();
        registry.add("API_URL", () -> stub);
        registry.add("CONSOLE_URL", () -> stub);
        registry.add("OIDC_ISSUER_URI", () -> "http://issuer/realms/treasury");
        registry.add("OIDC_JWK_SET_URI", () -> stub + "/certs");
        registry.add("REDIS_URL", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        registry.add("OTEL_EXPORTER_OTLP_ENDPOINT", () -> stub);
    }

    @BeforeEach
    void reset() {
        SEEN.clear();
        code = 200;
        delay = 0;
        breakers.circuitBreaker("treasury-api").reset();
        breakers.circuitBreaker("treasury-events").reset();
    }

    private HttpResponse<String> call(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), BodyHandlers.ofString());
    }

    private static String token(String audience, String user, String tenant, Instant expires, RSAKey signer)
            throws JOSEException {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
                new JWTClaimsSet.Builder().issuer("http://issuer/realms/treasury").audience(audience).subject(user)
                        .claim("tenant", tenant).expirationTime(Date.from(expires)).build());
        jwt.sign(new RSASSASigner(signer));
        return "Bearer " + jwt.serialize();
    }

    /** Somebody nobody has counted yet. */
    private static String someone() throws JOSEException {
        return someone("t-" + UUID.randomUUID());
    }

    private static String someone(String tenant) throws JOSEException {
        return token("treasury-api", "u-" + UUID.randomUUID(), tenant, Instant.now().plusSeconds(300), KEY);
    }

    @Test
    void passesCallsOnWithATraceAndWithoutForgedIdentity() throws Exception {
        var answer = call("GET", "/api/v1/cases?limit=5", null, "Authorization", someone(), "X-Tenant-Id",
                "someone-else");
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(SEEN).hasSize(1).first().asString().contains("tenant=null");
        String trace = answer.headers().firstValue("X-Trace-Id").orElseThrow();
        assertThat(trace).hasSize(32);
        assertThat(SEEN.getFirst()).as("the same trace goes on").contains(trace);
        assertThat(answer.headers().firstValue("Server")).isEmpty();
        assertThat(answer.headers().firstValue("Cache-Control")).contains("no-store");
    }

    @Test
    void theConsoleIsPublicAndTheApiNeedsAValidToken() throws Exception {
        assertThat(call("GET", "/", null).body()).isEqualTo("the console");
        assertThat(call("GET", "/assets/index.js", null).body()).isEqualTo("the console");
        assertThat(call("POST", "/", "x").statusCode()).isEqualTo(404);
        assertThat(call("GET", "/fallback/writes", null).statusCode()).isEqualTo(401);

        var nobody = call("GET", "/api/v1/cases", null);
        assertThat(nobody.statusCode()).isEqualTo(401);
        assertThat(nobody.body()).contains("Sign in first");
        assertThat(nobody.headers().firstValue("Content-Type")).contains("application/problem+json");
        assertThat(nobody.headers().firstValue("X-Trace-Id")).isPresent();

        Instant later = Instant.now().plusSeconds(300);
        RSAKey stranger = new RSAKeyGenerator(2048).keyID("k1").generate();
        for (String bad : List.of(token("risk-service", "u", "t", later, KEY),
                token("treasury-api", "u", "t", Instant.now().minusSeconds(300), KEY),
                token("treasury-api", "u", "t", later, stranger), "Bearer nonsense")) {
            var refused = call("GET", "/api/v1/cases", null, "Authorization", bad);
            assertThat(refused.statusCode()).isEqualTo(401);
            assertThat(refused.body()).contains("not valid");
        }
        assertThat(SEEN).isEmpty();
    }

    @Test
    void callsAreLimitedPerPersonAndOthersAreNotAffected() throws Exception {
        String busy = someone("shared");
        HttpRequest list = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/cases"))
                .header("Authorization", busy).build();
        var answers = Stream.generate(() -> http.sendAsync(list, BodyHandlers.ofString())).limit(100).toList();
        long refused = answers.stream().filter(answer -> answer.join().statusCode() == 429).count();
        assertThat(refused).as("100 at once, 40 are allowed and 20 more every second").isBetween(15L, 60L);
        assertThat(call("GET", "/api/v1/cases", null, "Authorization", someone("shared")).statusCode()).isEqualTo(200);
    }

    @Test
    void eventsHaveALimitPerCompanyThatPeopleDoNotShare() throws Exception {
        HttpRequest.Builder event = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                + "/api/v1/payment-events")).header("Authorization", someone("eager")).header("Idempotency-Key", "k-1")
                .POST(BodyPublishers.ofString("{}"));
        // Fifty at a time, so that the bulkhead has room for all of them.
        List<Integer> codes = new ArrayList<>();
        for (int round = 0; round < 8; round++) {
            Stream.generate(() -> http.sendAsync(event.build(), BodyHandlers.ofString())).limit(50).toList()
                    .forEach(answer -> codes.add(answer.join().statusCode()));
        }
        assertThat(codes).as("200 at once and 100 more every second").containsOnly(200, 429);
        assertThat(codes.stream().filter(code -> code == 200).count()).isGreaterThanOrEqualTo(200);
        assertThat(call("GET", "/api/v1/cases", null, "Authorization", someone("eager")).statusCode()).isEqualTo(200);
        assertThat(call("POST", "/api/v1/payment-events", "{}", "Authorization", someone("calm"), "Idempotency-Key",
                "k-1").statusCode()).isEqualTo(200);
    }

    private interface Calls {
        void run() throws Exception;
    }

    /** Leaves room for five calls only, so that a slow machine sees too many at once as surely as a fast one. */
    private void nearlyFull(String lane, int size, Calls calls) throws Exception {
        Bulkhead bulkhead = bulkheads.bulkhead(lane);
        assertThat(bulkhead.getMetrics().getMaxAllowedConcurrentCalls()).isEqualTo(size);
        for (int i = 5; i < size; i++) bulkhead.acquirePermission();
        try {
            calls.run();
        } finally {
            for (int i = 5; i < size; i++) bulkhead.releasePermission();
        }
    }

    @Test
    void aFloodOfEventsLeavesRoomForDecisions() throws Exception {
        delay = 300;
        HttpRequest event = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/balance-events"))
                .header("Authorization", someone("busy")).header("Idempotency-Key", "k")
                .POST(BodyPublishers.ofString("{}")).build();
        nearlyFull("treasury-events", 150, () -> {
            var events = Stream.generate(() -> http.sendAsync(event, BodyHandlers.ofString())).limit(45).toList();
            var decision = call("POST", "/api/v1/cases/c-1/proposals", "{}", "Authorization", someone("busy"));
            assertThat(decision.statusCode()).isEqualTo(200);
            assertThat(events.stream().map(answer -> answer.join().statusCode())).as("150 fit").contains(200, 503);
        });
        assertThat(breakers.circuitBreaker("treasury-events").getState().name()).isEqualTo("CLOSED");
    }

    @Test
    void anAddressThatFloodsIsStoppedBeforeItsTokenIsLookedAt() throws Exception {
        AddressLimitFilter strict = new AddressLimitFilter(context, 1, 2, 1);
        var answers = new ArrayList<Object>();
        for (String address : List.of("10.1.1.1", "10.1.1.1", "10.1.1.1", "10.1.1.1", "10.2.2.2")) {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/cases")
                    .header("X-Forwarded-For", "6.6.6.6, " + address));
            strict.filter(exchange, next -> Mono.fromRunnable(() -> answers.add("passed " + address))).block();
            if (exchange.getResponse().getStatusCode() != null) {
                answers.add(exchange.getResponse().getStatusCode().value());
            }
        }
        assertThat(answers).startsWith("passed 10.1.1.1", "passed 10.1.1.1").contains(429)
                .endsWith("passed 10.2.2.2");
    }

    @Test
    void bigBodiesAreRefused() throws Exception {
        assertThat(call("POST", "/api/v1/scenarios", "x".repeat(270_000), "Authorization", someone()).statusCode())
                .isEqualTo(413);
        assertThat(SEEN).isEmpty();
    }

    @Test
    void readsAreRetriedAndChangesNever() throws Exception {
        code = 503;
        assertThat(call("GET", "/api/v1/cases/1", null, "Authorization", someone()).statusCode()).isEqualTo(503);
        assertThat(SEEN).hasSize(3);
        SEEN.clear();
        assertThat(call("POST", "/api/v1/scenarios", "{}", "Authorization", someone()).statusCode()).isEqualTo(503);
        assertThat(SEEN).hasSize(1);
    }

    @Test
    void aSilentServiceGetsAPlannedAnswerAndThenARest() throws Exception {
        delay = 1500;
        var answer = call("POST", "/api/v1/scenarios", "{}", "Authorization", someone());
        assertThat(answer.statusCode()).isEqualTo(503);
        assertThat(answer.body()).contains("same Idempotency-Key");
        assertThat(answer.headers().firstValue("Retry-After")).contains("10");
        for (int i = 0; i < 9; i++) {
            call("POST", "/api/v1/scenarios", "{}", "Authorization", someone());
        }
        int asked = SEEN.size();
        long started = System.nanoTime();
        assertThat(call("GET", "/api/v1/cases/1", null, "Authorization", someone()).body()).contains("Try again");
        assertThat((System.nanoTime() - started) / 1_000_000).as("answers at once").isLessThan(500);
        assertThat(SEEN).hasSize(asked);
    }

    @Test
    void manyAtOnceAreServedAndTooManyDoNotOpenTheBreaker() throws Exception {
        delay = 300;
        List<HttpRequest> requests = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            requests.add(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/cases"))
                    .header("Authorization", someone()).POST(BodyPublishers.ofString("{}")).build());
        }
        nearlyFull("treasury-api", 60, () -> {
            var answers = requests.stream().map(request -> http.sendAsync(request, BodyHandlers.ofString())).toList();
            assertThat(answers.stream().map(answer -> answer.join().statusCode()))
                    .as("60 fit, the rest is told to come back").contains(200, 503);
        });
        assertThat(breakers.circuitBreaker("treasury-api").getState().name()).isEqualTo("CLOSED");
    }

    @Test
    void withoutRedisCallsPassAndTheAlertMetricDrops() throws Exception {
        String person = someone();
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertThat(call("GET", "/api/v1/cases", null, "Authorization", person).statusCode()).isEqualTo(200);
            waitForLimiter(0);
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        waitForLimiter(1);
    }

    private void waitForLimiter(int value) throws InterruptedException {
        for (int i = 0; i < 100 && meters.get("gateway.rate.limiter.up").gauge().value() != value; i++) {
            Thread.sleep(100);
        }
        assertThat(meters.get("gateway.rate.limiter.up").gauge().value()).isEqualTo(value);
    }

    @Test
    void healthMetricsAndLogsLeaveThroughTheirOwnDoors() throws Exception {
        assertThat(call("GET", "/actuator/health", null).body()).as("not on the public port").isEqualTo("the console");
        var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort
                + "/actuator/health/liveness")).build(), BodyHandlers.ofString());
        assertThat(health.body()).contains("UP");
        assertThat(logExport.isRunning()).isTrue();
        org.slf4j.LoggerFactory.getLogger("test").warn("a line for the collector");
        waitFor(LOGS, "a line for the collector");
        waitFor(METRICS, "gateway.rate.limiter.up");
        waitFor(METRICS, "resilience4j.circuitbreaker.state");
    }

    private static void waitFor(List<String> arrived, String text) throws InterruptedException {
        for (int i = 0; i < 80 && arrived.stream().noneMatch(line -> line.contains(text)); i++) {
            Thread.sleep(100);
        }
        assertThat(arrived).anyMatch(line -> line.contains(text));
    }
}
