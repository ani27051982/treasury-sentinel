// Author: Animesh Kumar Dubey
package com.animesh.treasury.models;

import com.animesh.treasury.audit.AuditTrail;
import com.animesh.treasury.intelligence.RiskService;
import com.animesh.treasury.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * The models and their approval. A new version serves only after a person other than the one who
 * asked for it has approved it; the risk service holds that rule, and the trail here records it.
 */
@RestController
@RequestMapping("/api/v1/models")
public class ModelController {
    private final RiskService risk;
    private final AuditTrail audit;
    private final TransactionTemplate transaction;

    public ModelController(RiskService risk, AuditTrail audit, TransactionTemplate transaction) {
        this.risk = risk;
        this.audit = audit;
        this.transaction = transaction;
    }

    public enum Decision { APPROVE, REJECT }

    public record DecisionRequest(@NotNull Decision decision, @NotBlank @Size(min = 10, max = 1000) String note) {
    }

    @GetMapping
    JsonNode all() {
        return risk.models();
    }

    @PostMapping("/{model}/versions/{version}/decisions")
    JsonNode decide(Caller caller, @PathVariable String model, @PathVariable int version,
            @Valid @RequestBody DecisionRequest request) {
        return recorded(caller, "model.decision", model + ":" + version,
                Map.of("decision", request.decision(), "note", request.note()),
                () -> risk.decide(model, version, request.decision() == Decision.APPROVE, caller.id(), caller.name(),
                        request.note()));
    }

    @PostMapping("/{model}/training-runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    JsonNode train(Caller caller, @PathVariable String model) {
        return recorded(caller, "model.training", model, Map.of(), () -> risk.train(model, caller.id(), caller.name()));
    }

    /** The intention is recorded first: a change that nobody can trace must not happen. */
    private JsonNode recorded(Caller caller, String action, String subject, Map<String, ?> details,
            Supplier<JsonNode> call) {
        add(caller, action, subject, details);
        try {
            return call.get();
        } catch (RuntimeException failed) {
            add(caller, action + ".failed", subject, Map.of("why", String.valueOf(failed.getMessage())));
            throw failed;
        }
    }

    private void add(Caller caller, String action, String subject, Map<String, ?> details) {
        transaction.executeWithoutResult(tx -> audit.add(caller.tenant(), caller.name(), action, subject, details));
    }
}
