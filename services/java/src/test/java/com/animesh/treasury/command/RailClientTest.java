// Author: Animesh Kumar Dubey
package com.animesh.treasury.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.animesh.treasury.cases.CaseStore;
import com.animesh.treasury.cases.RiskCase;
import com.animesh.treasury.command.ActionBoundary.Permit;
import com.animesh.treasury.config.Guards;
import com.animesh.treasury.config.TreasuryProperties;
import com.animesh.treasury.intake.Payment;
import com.animesh.treasury.intake.PaymentStore;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class RailClientTest {
    @Test
    void whileTheBreakerIsOpenNothingIsSentAndANewAttemptIsSafe() {
        UUID id = UUID.randomUUID();
        CaseStore cases = mock();
        PaymentStore payments = mock();
        when(cases.get(id)).thenReturn(new RiskCase(id, 1, "t", RiskCase.Status.CONFIRMED, null, RiskCase.Action.REJECT,
                Instant.EPOCH, Instant.EPOCH, null, null, null, Instant.EPOCH));
        when(cases.confirmed(id)).thenReturn(Optional.empty());
        when(payments.byId(id)).thenReturn(new Payment(id, "t", "key", null, null, null, null, null, null, null, null, null,
                null, null, null, Payment.Status.HELD, null, null, null, null, null));
        Permit permit = new ActionBoundary(cases, payments, Clock.systemUTC()).permit(id);
        TreasuryProperties settings = new TreasuryProperties(null, null, null, new TreasuryProperties.Rail(
                URI.create("http://127.0.0.1:1"), "s", new TreasuryProperties.Call(Duration.ofSeconds(1), 1, 2, 2,
                Duration.ofSeconds(30)), List.of(), null, null), null, null, null);
        RailClient rail = new RailClient(RestClient.create("http://127.0.0.1:1"),
                new Guards(CircuitBreakerRegistry.ofDefaults(), BulkheadRegistry.ofDefaults()), settings,
                JsonMapper.builder().build(), Clock.systemUTC());
        for (int i = 0; i < 2; i++) {
            assertThat(rail.send("c-1", permit).status()).isEqualTo(RailCommand.Status.UNKNOWN);
        }
        assertThat(rail.send("c-1", permit)).satisfies(result -> {
            assertThat(result.status()).isEqualTo(RailCommand.Status.VOID);
            assertThat(result.detail()).startsWith("Not sent");
        });
    }
}
