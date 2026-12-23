// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.animesh.treasury.accounts.Positions;
import com.animesh.treasury.accounts.Positions.Position;
import com.animesh.treasury.audit.AuditTrail;
import com.animesh.treasury.config.ApiErrors;
import com.animesh.treasury.config.Guards;
import com.animesh.treasury.config.Guards.Guard;
import com.animesh.treasury.config.Guards.NotCalledException;
import com.animesh.treasury.config.HttpClients;
import com.animesh.treasury.config.LogExport;
import com.animesh.treasury.config.ServiceIdentity;
import com.animesh.treasury.config.TreasuryProperties;
import com.animesh.treasury.intake.Masking;
import com.animesh.treasury.intake.Remembered;
import com.animesh.treasury.outbox.Outbox;
import com.animesh.treasury.outbox.Outbox.Waiting;
import com.animesh.treasury.outbox.OutboxRelay;
import com.animesh.treasury.overview.Gauges;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class UnitTest {
    private static TreasuryProperties settings(String url, String registration) {
        TreasuryProperties.Call call = new TreasuryProperties.Call(Duration.ofMillis(500), 1, 2, 2, Duration.ofSeconds(30));
        return new TreasuryProperties(new TreasuryProperties.Intake(false, Duration.ZERO, "secret", Duration.ZERO), null,
                new TreasuryProperties.Intelligence(URI.create(url), registration, call, call, call),
                new TreasuryProperties.Rail(URI.create(url), "s", call, List.of(), Duration.ZERO, Duration.ZERO), null,
                new TreasuryProperties.Outbox(10, Duration.ofSeconds(60), Duration.ofDays(1)), null);
    }

    private static StringRedisTemplate redisAway() {
        LettuceConnectionFactory nobody = new LettuceConnectionFactory("127.0.0.1", 1);
        nobody.afterPropertiesSet();
        nobody.start();
        return new StringRedisTemplate(nobody);
    }

    @Test
    void withoutRedisTheDatabaseAnswers() {
        JdbcClient sql = mock();
        JdbcClient.StatementSpec statement = mock();
        JdbcClient.MappedQuerySpec<Position> rows = mock();
        Position stored = new Position("A", "EUR", BigDecimal.TEN, BigDecimal.ONE, Instant.EPOCH);
        when(sql.sql(anyString())).thenReturn(statement);
        when(statement.params(any(Object[].class))).thenReturn(statement);
        when(statement.query(Position.class)).thenReturn(rows);
        when(rows.list()).thenReturn(List.of(stored));
        Positions positions = new Positions(redisAway(), sql, JsonMapper.builder().build());
        positions.remember("t", stored);
        assertThat(positions.current("t")).containsExactly(stored);
        Remembered remembered = new Remembered(redisAway());
        assertThat(remembered.first("x", Duration.ofMinutes(1))).isTrue();
    }

    @Test
    void aGuardStopsCallsAndCountsOnlyRealFailures() throws Exception {
        TreasuryProperties.Call call = settings("http://x", "").rail().command();
        Guard guard = new Guards(CircuitBreakerRegistry.ofDefaults(), BulkheadRegistry.ofDefaults()).named("x", call);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch leave = new CountDownLatch(1);
        Thread first = Thread.ofVirtual().start(() -> guard.call(() -> {
            inside.countDown();
            try {
                return leave.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                return false;
            }
        }));
        inside.await();
        assertThatThrownBy(() -> guard.call(() -> 1)).isInstanceOf(NotCalledException.class).hasMessageContaining("full");
        leave.countDown();
        first.join();
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> guard.call(() -> {
                throw new HttpClientErrorException(org.springframework.http.HttpStatus.NOT_FOUND);
            })).isInstanceOf(HttpClientErrorException.class);
        }
        assertThatThrownBy(() -> guard.call(() -> { // one good and one bad call: half of them failed
            throw new ResourceAccessException("x");
        })).isInstanceOf(ResourceAccessException.class);
        assertThatThrownBy(() -> guard.call(() -> 1)).isInstanceOf(NotCalledException.class).hasMessageContaining("OPEN");
    }

    @Test
    void serviceCallsCarryATokenThatIsFetchedOnce() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            seen.add("token " + new String(exchange.getRequestBody().readAllBytes()));
            RiskStub.answer(exchange, 200, "{\"access_token\":\"abc\",\"token_type\":\"Bearer\",\"expires_in\":300}",
                    "application/json");
        });
        server.createContext("/api", exchange -> {
            seen.add("api " + exchange.getRequestHeaders().getFirst("Authorization"));
            RiskStub.answer(exchange, 204, "", "text/plain");
        });
        server.createContext("/refuses", exchange -> RiskStub.answer(exchange, 401, "", "text/plain"));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            ObjectProvider<ClientRegistrationRepository> provider = mock();
            when(provider.getObject()).thenReturn(registrations(base + "/token"));
            RestClient client = new HttpClientsAccess().scoring(settings(base, "risk-service"), provider);
            client.get().uri("/api").retrieve().toBodilessEntity();
            client.get().uri("/api").retrieve().toBodilessEntity();
            assertThat(seen).containsExactly("token grant_type=client_credentials", "api Bearer abc", "api Bearer abc");
            RestClient refused = RestClient.builder().baseUrl(base).requestInterceptor(
                    new ServiceIdentity(registrations(base + "/refuses"), "risk-service", Duration.ofMillis(500))).build();
            RestClient notSetUp = RestClient.builder().baseUrl(base).requestInterceptor(new ServiceIdentity(
                    registrations(base + "/token", AuthorizationGrantType.JWT_BEARER), "risk-service",
                    Duration.ofMillis(500))).build();
            for (RestClient without : List.of(refused, notSetUp)) {
                assertThatThrownBy(() -> without.get().uri("/api").retrieve().toBodilessEntity())
                        .as("no sign-in looks like any other failed call").isInstanceOf(ResourceAccessException.class);
            }
        } finally {
            server.stop(0);
        }
    }

    private static class HttpClientsAccess {
        RestClient scoring(TreasuryProperties settings, ObjectProvider<ClientRegistrationRepository> provider) throws Exception {
            var method = HttpClients.class.getDeclaredMethod("scoringRestClient", RestClient.Builder.class,
                    TreasuryProperties.class, ObjectProvider.class);
            method.setAccessible(true);
            return (RestClient) method.invoke(new HttpClients(), RestClient.builder(), settings, provider);
        }
    }

    private static ClientRegistrationRepository registrations(String tokenUri) {
        return registrations(tokenUri, AuthorizationGrantType.CLIENT_CREDENTIALS);
    }

    private static ClientRegistrationRepository registrations(String tokenUri, AuthorizationGrantType grant) {
        return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId("risk-service")
                .clientId("treasury-api").clientSecret("s").authorizationGrantType(grant)
                .tokenUri(tokenUri).build());
    }

    @Test
    void anEventThatKafkaDoesNotTakeWaits() {
        Outbox outbox = mock();
        KafkaTemplate<String, String> kafka = mock();
        Waiting one = new Waiting(UUID.randomUUID(), "t", "k", "{}", 0);
        Waiting two = new Waiting(UUID.randomUUID(), "t", "k2", "{}", 3);
        when(outbox.claim(10, Duration.ofSeconds(60))).thenReturn(List.of(one, two));
        when(kafka.send("t", "k", "{}")).thenThrow(new IllegalStateException("no broker"));
        when(kafka.send("t", "k2", "{}")).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("late")));
        OutboxRelay relay = new OutboxRelay(outbox, kafka, settings("http://x", ""), Clock.systemUTC());
        assertThat(relay.relay()).isZero();
        verify(outbox).failed(one, "java.lang.IllegalStateException: no broker");
        verify(outbox).failed(two, "java.lang.IllegalStateException: late");

        when(outbox.claim(10, Duration.ofSeconds(60))).thenReturn(List.of(one));
        org.mockito.Mockito.doReturn(new CompletableFuture<>()).when(kafka).send("t", "k", "{}");
        Thread.currentThread().interrupt();
        assertThat(relay.relay()).isZero();
        assertThat(Thread.interrupted()).isTrue();
    }

    @Test
    void theGaugesSurviveADatabaseThatIsAway() {
        com.animesh.treasury.cases.CaseStore cases = mock();
        when(cases.count(any())).thenThrow(new DataAccessResourceFailureException("away"));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        new Gauges(cases, mock(), mock(), mock(), mock(), mock(), meters, Clock.systemUTC()).refresh();
        assertThat(meters.get("treasury.cases.open").gauge().value()).isZero();
    }

    @Test
    void problemsWithTheDatabaseAreTemporary() throws Exception {
        var method = ApiErrors.class.getDeclaredMethod("databaseAway", Exception.class);
        method.setAccessible(true);
        var answer = (org.springframework.http.ResponseEntity<?>) method.invoke(new ApiErrors(),
                new DataAccessResourceFailureException("away"));
        assertThat(answer.getStatusCode().value()).isEqualTo(503);
        assertThat(answer.getHeaders().getFirst("Retry-After")).isEqualTo("10");
    }

    @Test
    void missingAlgorithmsAreAnError() {
        try (var digests = mockStatic(MessageDigest.class)) {
            digests.when(() -> MessageDigest.getInstance("SHA-256")).thenThrow(new NoSuchAlgorithmException());
            assertThatThrownBy(() -> AuditTrail.sha256("x")).isInstanceOf(IllegalStateException.class);
        }
        SecretKeySpec key = new SecretKeySpec(new byte[] {1}, "HmacSHA256");
        try (var macs = mockStatic(Mac.class)) {
            macs.when(() -> Mac.getInstance("HmacSHA256")).thenThrow(new NoSuchAlgorithmException());
            assertThatThrownBy(() -> Masking.hmac(key, "x")).isInstanceOf(IllegalStateException.class);
        }
        assertThat(Masking.lastFour("12")).isEqualTo("•••• 12");
    }

    @Test
    void theApplicationStartsSpringAndTheLogExportStops() {
        try (var spring = mockStatic(org.springframework.boot.SpringApplication.class)) {
            TreasuryApplication.main(new String[] {"x"});
            spring.verify(() -> org.springframework.boot.SpringApplication.run(TreasuryApplication.class, new String[] {"x"}));
        }
        LogExport export = new LogExport(io.opentelemetry.api.OpenTelemetry.noop());
        export.start();
        export.stop();
        assertThat(export.isRunning()).isFalse();
    }

    @Test
    void aPaymentThatIsDecidedAtTheLastMomentDoesNotExpire() {
        com.animesh.treasury.cases.CaseStore cases = mock();
        com.animesh.treasury.cases.Decisions decisions = mock();
        when(cases.overdue(any())).thenReturn(List.of(UUID.randomUUID()));
        assertThat(new com.animesh.treasury.command.CommandRunner(mock(), mock(), cases, decisions, settings("http://x", ""),
                Clock.systemUTC()).expire()).isZero();
    }

    @Test
    void onlyCallersAreResolved() throws Exception {
        var resolver = new com.animesh.treasury.security.CallerResolver();
        assertThat(resolver.supportsParameter(new org.springframework.core.MethodParameter(
                String.class.getMethod("concat", String.class), 0))).isFalse();
    }
}
