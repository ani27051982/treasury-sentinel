// Author: Animesh Kumar Dubey
package com.animesh.treasury.liquidity;

import com.animesh.treasury.config.Problem;
import com.animesh.treasury.intelligence.RiskService;
import com.animesh.treasury.liquidity.Liquidity.DayTotal;
import com.animesh.treasury.liquidity.Liquidity.View;
import com.animesh.treasury.market.MarketData;
import com.animesh.treasury.outbox.Outbox;
import com.animesh.treasury.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** What-if runs over the forecast: funding, later settlement, releases and shocks. Nothing is booked. */
@Service
public class Scenarios {
    private final Liquidity liquidity;
    private final MarketData market;
    private final RiskService risk;
    private final JdbcClient sql;
    private final ObjectMapper json;
    private final Clock clock;

    public Scenarios(Liquidity liquidity, MarketData market, RiskService risk, JdbcClient sql, ObjectMapper json,
            Clock clock) {
        this.liquidity = liquidity;
        this.market = market;
        this.risk = risk;
        this.sql = sql;
        this.json = json;
        this.clock = clock;
    }

    /** Money that comes in, for example from a credit line. */
    public record Funding(@NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
            @NotNull @Positive @Digits(integer = 16, fraction = 2) BigDecimal amount, @Min(1) @Max(7) int day) {
    }

    /** An outgoing payment that is planned for {@code day} and leaves {@code by} days later instead. */
    public record Delay(@NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
            @NotNull @Positive @Digits(integer = 16, fraction = 2) BigDecimal amount, @Min(1) @Max(7) int day,
            @Min(1) @Max(7) int by) {
    }

    public record Move(@NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
            @NotNull @DecimalMin("-50") @DecimalMax("50") BigDecimal percent) {
    }

    /**
     * @param releases held payments that would leave tomorrow
     * @param outflowPercent how much more (or less) than expected flows out
     */
    public record Request(@NotBlank @Size(max = 80) String name, @Size(max = 10) List<@Valid Funding> fundings,
            @Size(max = 10) List<@Valid Delay> delays, @Size(max = 10) List<@Valid Move> rateMoves,
            @Size(max = 25) List<UUID> releases, @NotNull @DecimalMin("-50") @DecimalMax("200") BigDecimal outflowPercent) {
        public Request {
            fundings = fundings == null ? List.of() : fundings;
            delays = delays == null ? List.of() : delays;
            rateMoves = rateMoves == null ? List.of() : rateMoves;
            releases = releases == null ? List.of() : releases;
            outflowPercent = outflowPercent == null ? BigDecimal.ZERO : outflowPercent;
        }
    }

    public record Run(UUID id, String requestedBy, Instant at, JsonNode request, JsonNode result) {
    }

    private record Stored(UUID id, String requestedBy, Instant at, String request, String result) {
    }

    private record Released(String currency, BigDecimal amount) {
    }

    private record Change(int day, BigDecimal eur, String what) {
    }

    /** In euros, so the risk service needs no rates. {@code exposure} is what each currency is worth now. */
    private record Question(BigDecimal availableEur, BigDecimal minimumEur, List<DayTotal> days, List<Change> changes,
            Map<String, BigDecimal> exposure, List<Move> rateMoves, BigDecimal outflowPercent) {
    }

    public Run run(Caller caller, Request request) {
        View now = liquidity.view(caller.tenant());
        if (now.days().isEmpty()) {
            throw Problem.conflict("There is no forecast yet to try this on");
        }
        List<Change> changes = new java.util.ArrayList<>();
        request.fundings().forEach(f -> changes.add(new Change(f.day(), eur(f.currency(), f.amount()), "funding")));
        request.delays().forEach(d -> {
            changes.add(new Change(d.day(), eur(d.currency(), d.amount()), "delayed"));
            changes.add(new Change(d.day() + d.by(), eur(d.currency(), d.amount()).negate(), "settled later"));
        });
        request.releases().stream().distinct().forEach(id -> {
            Released held = sql.sql("SELECT currency, amount FROM payment WHERE id = ? AND tenant = ? AND status = 'HELD'")
                    .params(id, caller.tenant()).query(Released.class).optional()
                    .orElseThrow(() -> Problem.notFound("held payment"));
            changes.add(new Change(1, eur(held.currency(), held.amount()).negate(), "released"));
        });
        Map<String, BigDecimal> exposure = new java.util.TreeMap<>();
        now.currencies().forEach(view -> exposure.put(view.currency(), view.availableEur()));
        JsonNode result = risk.scenario(new Question(now.availableEur(), now.minimumEur(), now.days(), changes, exposure,
                request.rateMoves(), request.outflowPercent()));
        Run run = new Run(UUID.randomUUID(), caller.name(), clock.instant(), json.valueToTree(request), result);
        sql.sql("INSERT INTO scenario_run (id, tenant, requested_by, at, request, result) VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb)")
                .params(run.id(), caller.tenant(), run.requestedBy(), Outbox.utc(run.at()),
                        json.writeValueAsString(request), json.writeValueAsString(result)).update();
        return run;
    }

    private BigDecimal eur(String currency, BigDecimal amount) {
        return market.rate(currency).toEur(amount);
    }

    public List<Run> recent(String tenant) {
        return sql.sql("SELECT id, requested_by, at, request, result FROM scenario_run WHERE tenant = ? "
                + "ORDER BY at DESC LIMIT 10").param(tenant).query(Stored.class).list().stream()
                .map(row -> new Run(row.id(), row.requestedBy(), row.at(), json.readTree(row.request()),
                        json.readTree(row.result()))).toList();
    }
}
