// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    /** The remittance information is optional in ISO 20022, and the purpose is optional in the API too. */
    @Test
    void aMessageWithoutRemittanceInformationHasNoPurpose() throws IOException {
        try (var file = getClass().getResourceAsStream("/pacs008.xml")) {
            String message = new String(file.readAllBytes(), StandardCharsets.UTF_8).replaceAll("<RmtInf>.*</RmtInf>", "");
            assertThat(Pacs008.read(message.strip(), Rail.SWIFT).purpose()).isNull();
            String structured = message.replace("</CdtTrfTxInf>", "<RmtInf><Strd/></RmtInf></CdtTrfTxInf>");
            assertThat(Pacs008.read(structured.strip(), Rail.SWIFT).purpose()).isNull();
        }
    }

    /** A document type can name files to read or texts that grow without end, so a message with one is not read at all. */
    @Test
    void aDocumentTypeIsRefused() throws IOException {
        try (var file = getClass().getResourceAsStream("/pacs008.xml")) {
            String message = new String(file.readAllBytes(), StandardCharsets.UTF_8).strip()
                    .replace("?><Document", "?><!DOCTYPE Document [<!ENTITY y \"z\">]><Document")
                    .replace("freight", "&y;");
            assertThat(message).contains("<!DOCTYPE").contains("&y;");
            assertThatThrownBy(() -> Pacs008.read(message, Rail.SWIFT)).hasMessageContaining("not a readable payment message");
        }
    }
}
