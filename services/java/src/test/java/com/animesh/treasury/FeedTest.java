// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import com.animesh.treasury.accounts.Positions;
import com.animesh.treasury.market.MarketData;
import com.animesh.treasury.outbox.Outbox;
import com.animesh.treasury.outbox.OutboxRelay;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.apache.kafka.clients.consumer.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

class FeedTest extends Platform {
    @Autowired
    private KafkaTemplate<String, String> kafka;
    @Autowired
    private EmbeddedKafkaBroker broker;
    @Autowired
    private Positions positions;
    @Autowired
    private MarketData market;
    @Autowired
    private OutboxRelay relay;
    @Autowired
    private Outbox outbox;

    @DynamicPropertySource
    static void own(DynamicPropertyRegistry registry) {
        database(registry, "feeds");
        registry.add("spring.kafka.consumer.group-id", () -> "feeds-test");
    }

    static String pacs008(String amount) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08"><FIToFICstmrCdtTrf><CdtTrfTxInf>
                <IntrBkSttlmAmt Ccy="EUR">%s</IntrBkSttlmAmt><AccptncDtTm>2026-12-01T10:00:00+01:00</AccptncDtTm>
                <DbtrAcct><Id><Othr><Id>ACC-1</Id></Othr></Id></DbtrAcct>
                <Cdtr><PstlAdr><Ctry>DE</Ctry></PstlAdr></Cdtr>
                <CdtrAcct><Id><Othr><Id>DE89370400440532013000</Id></Othr></Id></CdtrAcct>
                <RmtInf><Ustrd>Invoice 9</Ustrd></RmtInf></CdtTrfTxInf></FIToFICstmrCdtTrf></Document>""".formatted(amount);
    }

    private void feed(Object tenant, Object key, Object rail, Object message) {
        Map<String, Object> event = new HashMap<>();
        event.put("tenant", tenant);
        event.put("key", key);
        event.put("rail", rail);
        event.put("message", message);
        kafka.send("treasury.feed.payments", "k", RiskStub.JSON.writeValueAsString(event));
    }

    private List<String> all(String topic) {
        try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<String, String>(new HashMap<>(
                KafkaTestUtils.consumerProps(broker, "read-" + UUID.randomUUID(), false)),
                new org.apache.kafka.common.serialization.StringDeserializer(),
                new org.apache.kafka.common.serialization.StringDeserializer()).createConsumer()) {
            broker.consumeFromAnEmbeddedTopic(consumer, topic);
            List<String> values = new ArrayList<>();
            StreamSupport.stream(KafkaTestUtils.getRecords(consumer, Duration.ofSeconds(3)).spliterator(), false)
                    .forEach(record -> values.add(record.value()));
            return values;
        }
    }

    @Test
    void thePaymentFeedReadsIso20022() throws Exception {
        feed(company, "feed-0001", "SEPA_INSTANT", pacs008("250.10"));
        feed(company, "feed-0001", "SEPA_INSTANT", pacs008("250.10"));
        eventually(() -> sql.sql("SELECT count(*) FROM payment WHERE tenant = ?").param(company).query(Long.class).single() == 1);
        var stored = sql.sql("SELECT amount, purpose, requested_at::text AS at, source FROM payment WHERE tenant = ?")
                .param(company).query().singleRow();
        assertThat((BigDecimal) stored.get("amount")).isEqualByComparingTo("250.10");
        assertThat(stored.get("purpose")).isEqualTo("Invoice 9");
        assertThat(stored.get("source")).isEqualTo("payment-feed");
        assertThat(Instant.parse("2026-12-01T09:00:00Z")).isEqualTo(sql.sql("SELECT requested_at FROM payment WHERE tenant = ?")
                .param(company).query(java.time.OffsetDateTime.class).single().toInstant());
    }

    @Test
    void whatCannotBeUsedGoesToTheDeadLetterTopicAndTheRestGoesOn() throws Exception {
        String good = pacs008("1.10");
        feed(null, "feed-bad1", "SWIFT", good);
        feed(" ", "feed-bad1", "SWIFT", good);
        feed(company, null, "SWIFT", good);
        feed(company, "feed-bad1", "SWIFT", null);
        feed(company, "feed-bad1", "SWIFT", "no xml");
        feed(company, "feed-bad1", "SWIFT", good.replace("<Ctry>DE</Ctry>", ""));
        feed(company, "feed-bad1", "SWIFT", good.replace("CdtTrfTxInf", "Other"));
        feed(company, "feed-bad1", "SWIFT", good.replace("1.10", "much"));
        feed(company, "feed-bad1", null, good);
        feed(company, "feed-bad1", "SWIFT", "<!DOCTYPE x [<!ENTITY y SYSTEM \"file:///etc/passwd\">]>" + good);
        kafka.send("treasury.feed.payments", "k", "{broken");
        kafka.send("treasury.feed.balances", "k", RiskStub.JSON.writeValueAsString(Map.of("tenant", company, "key", "feed-bad1")));
        kafka.send("treasury.feed.market", "k", "{\"asOf\":\"2026-12-20T00:00:00Z\",\"perEur\":{\"USD\":-1},\"holidays\":[]}");
        kafka.send("treasury.recommendations", "k", "{\"tenant\":\"x\"}");
        kafka.send("treasury.recommendations", "k", "{\"tenant\":\"x\",\"caseId\":\"" + UUID.randomUUID() + "\"}");
        kafka.send("treasury.recommendations", "k", "{\"caseId\":\"" + UUID.randomUUID() + "\"}");
        feed(company, "feed-good", "SWIFT", good);
        eventually(() -> sql.sql("SELECT count(*) FROM payment WHERE tenant = ?").param(company).query(Long.class).single() == 1);
        assertThat(all("treasury.dead-letter")).hasSizeGreaterThanOrEqualTo(16);
    }

    @Test
    void balancesAndRatesArrive() throws Exception {
        kafka.send("treasury.feed.balances", "k", RiskStub.JSON.writeValueAsString(Map.of("tenant", company, "key", "feed-balance-1",
                "balance", Map.of("accountId", "A", "currency", "CHF", "balance", 10, "asOf", "2026-12-20T00:00:00Z"))));
        kafka.send("treasury.feed.market", "k", RiskStub.JSON.writeValueAsString(Map.of("asOf", "2026-12-20T00:00:00Z",
                "perEur", Map.of("CHF", 0.94), "holidays", List.of(Map.of("calendar", "TARGET", "day", "2027-01-01", "name", "New Year")))));
        eventually(() -> positions.current(company).size() == 1 && market.rate("CHF").perEur().compareTo(new BigDecimal("0.94")) == 0);
    }

    @Test
    void aRecommendationIsPutOnTheCaseUntilItIsDecided() throws Exception {
        UUID id = held(key("advice"), "100.92");
        String message = RiskStub.JSON.writeValueAsString(Map.of("tenant", company, "caseId", id.toString(),
                "recommendation", Map.of("action", "REJECT", "confidence", 0.8)));
        kafka.send("treasury.recommendations", "k", message);
        eventually(() -> auditCount("case.recommended") == 1);
        assertThat(detail(id).get("recommendation").get("action").asString()).isEqualTo("REJECT");
        answer("amir", "APPROVER", id, propose(id, "REJECT"), "CONFIRM");
        eventually(() -> stateOf(id).equals("REJECTED"));
        String next = key("advice");
        UUID other = held(next, "100.92");
        kafka.send("treasury.recommendations", "k", message);
        kafka.send("treasury.recommendations", "k", message.replace(id.toString(), other.toString()));
        eventually(() -> auditCount("case.recommended") == 2); // the late one was left out
    }

    @Test
    void eventsLeaveInOrderAndAreRemovedLater() throws Exception {
        balance("A", "EUR", "10", Instant.parse("2026-12-20T00:00:00Z"));
        send(key("event"), payment("A", "1.10"));
        while (relay.relay() > 0) {
            // until everything is sent
        }
        assertThat(outbox.oldestWaiting()).isZero();
        assertThat(all("treasury.payments")).filteredOn(value -> value.contains("\"" + company + "\"")).hasSize(1).first()
                .satisfies(value -> assertThat(value).contains("beneficiaryKey").doesNotContain("DE89370400440532013000"));
        assertThat(all("treasury.positions")).filteredOn(value -> value.contains("\"" + company + "\"")).hasSize(1);
        assertThat(relay.cleanUp()).isZero();
        clock.ahead(Duration.ofDays(8));
        assertThat(relay.cleanUp()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void aFailedEventWaitsTwiceAsLongEachTime() throws Exception {
        balance("A", "EUR", "10", Instant.parse("2026-12-20T00:00:00Z"));
        Outbox.Waiting event = outbox.claim(100, Duration.ofSeconds(60)).stream()
                .filter(waiting -> waiting.eventKey().equals(company + ":A")).findFirst().orElseThrow();
        for (int[] tryAndWait : new int[][] {{0, 1}, {3, 8}, {20, 60}}) {
            outbox.failed(new Outbox.Waiting(event.id(), "t", "k", "{}", tryAndWait[0]), "no broker");
            long wait = sql.sql("SELECT extract(epoch FROM next_attempt_at - now())::bigint FROM outbox_event WHERE id = ?")
                    .param(event.id()).query(Long.class).single();
            assertThat(wait).isBetween(tryAndWait[1] - 2L, tryAndWait[1] + 1L);
        }
        clock.ahead(Duration.ofMinutes(3));
        while (relay.relay() > 0) {
            // leave nothing behind for the other tests
        }
    }

    /** Correct JSON, but nothing that could ever be stored. Tried again for ever it would hold up every payment behind it. */
    @Test
    void whatTheDatabaseCannotHoldDoesNotStopTheFeed() throws Exception {
        String large = pacs008("9999999999999999.99").replace("\"EUR\"", "\"GBP\""); // too many euros for the column
        feed(company, "feed-large", "SWIFT", large);
        feed("t".repeat(41), "feed-tenant", "SWIFT", pacs008("1.10"));
        kafka.send("treasury.feed.payments", "k", "null");
        feed(company, "feed-after", "SWIFT", pacs008("1.10"));
        eventually(() -> sql.sql("SELECT count(*) FROM payment WHERE tenant = ?").param(company).query(Long.class).single() == 1);

        kafka.send("treasury.feed.market", "k", "{\"asOf\":\"2026-12-21T00:00:00Z\",\"perEur\":{\"SGD\":1.47}}");
        kafka.send("treasury.feed.market", "k", "{\"asOf\":\"2026-12-21T00:00:00Z\",\"perEur\":{\"SGD\":null},\"holidays\":[]}");
        kafka.send("treasury.feed.market", "k", "{\"asOf\":\"2026-12-21T00:00:00Z\",\"perEur\":{\"SGD\":1.48},\"holidays\":[]}");
        eventually(() -> market.rate("SGD").perEur().compareTo(new BigDecimal("1.48")) == 0);
        assertThat(all("treasury.dead-letter")).anyMatch(value -> value.contains("feed-large"))
                .anyMatch(value -> value.contains("feed-tenant"));
    }

    @Test
    void eventsAreClaimedInTheOrderInWhichTheyWereSaved() throws Exception {
        for (int i = 0; i < 60; i++) {
            balance("A", "EUR", String.valueOf(i), Instant.parse("2026-12-20T00:00:00Z").plusSeconds(i));
        }
        List<Integer> balances = outbox.claim(1000, Duration.ofSeconds(60)).stream()
                .filter(waiting -> waiting.eventKey().equals(company + ":A"))
                .map(waiting -> RiskStub.JSON.readTree(waiting.payload()).get("data").get("balance").asInt()).toList();
        assertThat(balances).hasSize(60).isSorted();
        clock.ahead(Duration.ofMinutes(3));
        while (relay.relay() > 0) {
            // leave nothing behind for the other tests
        }
    }
}
