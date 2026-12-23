// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** The simulator's tests write exactly this file, so the two sides cannot drift apart. */
class PaymentMessageTest {
    @Test
    void readsTheMessageThatTheFeedSends() throws IOException {
        try (var file = getClass().getResourceAsStream("/pacs008.xml")) {
            String message = new String(file.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(Pacs008.read(message.strip(), Rail.SWIFT)).isEqualTo(new PaymentRequest("DEMO-AUR-operations-eur",
                    Rail.SWIFT, new BigDecimal("27275.07"), "EUR", "DEMODE054751880503", "DE", "Invoice <7> & freight",
                    Instant.parse("2026-12-09T15:30:00Z")));
        }
    }
}
