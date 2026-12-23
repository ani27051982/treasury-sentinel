// Author: Animesh Kumar Dubey
package com.animesh.treasury.cases;

import com.animesh.treasury.audit.AuditTrail;
import com.animesh.treasury.config.Problem;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Puts the investigation's recommendation on its case. It is advice: nothing here can decide a case. */
@Component
@ConditionalOnProperty(name = "treasury.intake.feeds-enabled", havingValue = "true")
public class RecommendationListener {
    private static final Logger LOG = LoggerFactory.getLogger(RecommendationListener.class);
    static final String TOPIC = "treasury.recommendations";
    private final CaseStore cases;
    private final AuditTrail audit;
    private final ObjectMapper json;
    private final Clock clock;

    public RecommendationListener(CaseStore cases, AuditTrail audit, ObjectMapper json, Clock clock) {
        this.cases = cases;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
    }

    record Message(String tenant, UUID caseId, JsonNode recommendation) {
    }

    @KafkaListener(topics = TOPIC)
    @Transactional
    public void recommended(String body) {
        Message message = json.readValue(body, Message.class);
        if (message.tenant() == null || message.caseId() == null || message.recommendation() == null) {
            throw Problem.unusable("The recommendation is not complete");
        }
        RiskCase held = cases.of(message.tenant(), message.caseId());
        if (!cases.recommend(held.id(), json.writeValueAsString(message.recommendation()), clock.instant())) {
            LOG.info("A recommendation for {} came after the decision", held.label());
            return;
        }
        audit.add(held.tenant(), "investigation", "case.recommended", held.label(),
                Map.of("advice", message.recommendation().path("action").asString("none"),
                        "confidence", message.recommendation().path("confidence").asDouble(0)));
    }
}
