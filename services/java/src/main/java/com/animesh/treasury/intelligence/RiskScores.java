// Author: Animesh Kumar Dubey
package com.animesh.treasury.intelligence;

import com.animesh.treasury.config.Guards;
import com.animesh.treasury.config.Guards.Guard;
import com.animesh.treasury.config.Guards.NotCalledException;
import com.animesh.treasury.config.TreasuryProperties;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/** Asks the risk service for scores. No answer in time is an answer too: those payments go to a person. */
@Component
public class RiskScores {
    private static final Logger LOG = LoggerFactory.getLogger(RiskScores.class);
    private final RestClient http;
    private final Guard guard;

    public RiskScores(@Qualifier("scoringRestClient") RestClient http, Guards guards, TreasuryProperties settings) {
        this.http = http;
        this.guard = guards.named("scoring", settings.intelligence().score());
    }

    public record Question(UUID id, String tenant, String accountId, String beneficiaryKey, String rail,
            BigDecimal amount, String currency, BigDecimal amountEur, String beneficiaryCountry, Instant requestedAt) {
    }

    public record Reason(String code, String text, double weight) {
    }

    /** @param complete false when the payment history could not be read, so the score rests on too little */
    public record Score(UUID id, BigDecimal score, boolean complete, List<Reason> reasons, JsonNode inputs) {
    }

    /** @param byPayment holds no entry for a payment that got no score */
    public record Answer(String modelVersion, Map<UUID, Score> byPayment) {
        static final Answer NONE = new Answer(null, Map.of());
    }

    /** @param perEur what one euro buys, because the balances in Redis are in their own currency */
    private record Questions(List<Question> payments, Map<String, BigDecimal> perEur) {
    }

    private record Scores(String modelVersion, List<Score> scores) {
    }

    public Answer ask(List<Question> payments, Map<String, BigDecimal> perEur) {
        try {
            Scores answer = guard.call(() -> http.post().uri("/v1/scores").body(new Questions(payments, perEur)).retrieve()
                    .body(Scores.class));
            return new Answer(answer.modelVersion(), answer.scores().stream()
                    .collect(Collectors.toMap(Score::id, Function.identity())));
        } catch (NotCalledException | RestClientException | NullPointerException noAnswer) {
            LOG.warn("{} payment(s) got no score: {}", payments.size(), noAnswer.getMessage());
            return Answer.NONE;
        }
    }
}
