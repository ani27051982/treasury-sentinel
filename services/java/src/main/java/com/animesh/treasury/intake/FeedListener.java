// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import com.animesh.treasury.config.Problem;
import com.animesh.treasury.market.MarketData;
import com.animesh.treasury.market.MarketData.Update;
import jakarta.validation.Validator;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Reads the three feeds: payments from the rails, balances from the ledger, and rates and holidays
 * from the market. They pass the same checks as the API. An event that can never be used goes to the
 * dead-letter topic; anything else is tried again until it works.
 */
@Component
@ConditionalOnProperty(name = "treasury.intake.feeds-enabled", havingValue = "true")
public class FeedListener {
    static final String PAYMENTS = "treasury.feed.payments";
    static final String BALANCES = "treasury.feed.balances";
    static final String MARKET = "treasury.feed.market";
    private final IntakeService intake;
    private final MarketData market;
    private final Validator validator;
    private final ObjectMapper json;

    public FeedListener(IntakeService intake, MarketData market, Validator validator, ObjectMapper json) {
        this.intake = intake;
        this.market = market;
        this.validator = validator;
        this.json = json;
    }

    /** @param message an ISO 20022 pacs.008 document */
    record PaymentMessage(String tenant, String key, Rail rail, String message) {
    }

    record BalanceMessage(String tenant, String key, BalanceRequest balance) {
    }

    @KafkaListener(topics = PAYMENTS)
    void payment(String body) {
        PaymentMessage event = json.readValue(body, PaymentMessage.class);
        intake.payment(known(event.tenant()), "payment-feed", IntakeController.usable(present(event.key())),
                checked(Pacs008.read(present(event.message()), event.rail())));
    }

    @KafkaListener(topics = BALANCES)
    void balance(String body) {
        BalanceMessage event = json.readValue(body, BalanceMessage.class);
        intake.balance(known(event.tenant()), IntakeController.usable(present(event.key())), checked(event.balance()));
    }

    @KafkaListener(topics = MARKET)
    void market(String body) {
        market.apply(json.readValue(body, Update.class));
    }

    private <T> T checked(T request) {
        Set<?> wrong = validator.validate(present(request));
        if (!wrong.isEmpty()) {
            throw Problem.unusable("The event is not valid: " + wrong.size() + " field(s)");
        }
        return request;
    }

    private static <T> T present(T part) {
        if (part == null) {
            throw Problem.unusable("The event is not complete");
        }
        return part;
    }

    private static String known(String tenant) {
        if (tenant == null || tenant.isBlank()) {
            throw Problem.unusable("The event names no tenant");
        }
        return tenant;
    }
}
