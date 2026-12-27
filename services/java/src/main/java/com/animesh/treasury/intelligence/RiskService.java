// Author: Animesh Kumar Dubey
package com.animesh.treasury.intelligence;

import com.animesh.treasury.accounts.Positions.DayFlow;
import com.animesh.treasury.config.Guards;
import com.animesh.treasury.config.Guards.Guard;
import com.animesh.treasury.config.TreasuryProperties;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/** Everything else the risk service does: forecasts, what-if runs, its models and the reports. */
@Component
public class RiskService {
    private final RestClient forecasting;
    private final RestClient models;
    private final Guard forecastGuard;
    private final Guard modelGuard;

    public RiskService(@Qualifier("forecastRestClient") RestClient forecasting,
            @Qualifier("modelRestClient") RestClient models, Guards guards, TreasuryProperties settings) {
        this.forecasting = forecasting;
        this.models = models;
        this.forecastGuard = guards.named("forecast", settings.intelligence().forecast());
        this.modelGuard = guards.named("models", settings.intelligence().model());
    }

    public record Series(String currency, BigDecimal balance, List<DayFlow> flows) {
    }

    public record ForecastQuestion(LocalDate from, List<LocalDate> holidays, List<Series> series) {
    }

    private record Forecasts(List<JsonNode> forecasts) {
    }

    /** One forecast per currency; a currency with too little history is left out. */
    public List<JsonNode> forecast(ForecastQuestion question) {
        return forecastGuard.call(() -> forecasting.post().uri("/v1/forecasts").body(question).retrieve()
                .body(Forecasts.class)).forecasts();
    }

    public JsonNode scenario(Object question) {
        return forecastGuard.call(() -> forecasting.post().uri("/v1/scenarios").body(question).retrieve()
                .body(JsonNode.class));
    }

    public JsonNode models() {
        return modelGuard.call(() -> models.get().uri("/v1/models").retrieve().body(JsonNode.class));
    }

    /** @param by the person's id, which the risk service compares with whoever asked for the training */
    public JsonNode decide(String model, int version, boolean approve, String by, String name, String note) {
        return modelGuard.call(() -> models.post().uri("/v1/models/{model}/versions/{version}/decisions", model, version)
                .body(Map.of("approve", approve, "by", by, "name", name, "note", note)).retrieve().body(JsonNode.class));
    }

    public JsonNode train(String model, String by, String name) {
        return modelGuard.call(() -> models.post().uri("/v1/models/{model}/training-runs", model)
                .body(Map.of("by", by, "name", name)).retrieve().body(JsonNode.class));
    }

    /**
     * Has no breaker here, because the risk service has one for the analytics store: a store that is away
     * must not keep people from the models.
     */
    public JsonNode heldPayments(String tenant, LocalDate from, LocalDate to) {
        return models.get().uri("/v1/reports/held-payments?tenant={tenant}&from={from}&to={to}", tenant, from, to)
                .retrieve().body(JsonNode.class);
    }
}
