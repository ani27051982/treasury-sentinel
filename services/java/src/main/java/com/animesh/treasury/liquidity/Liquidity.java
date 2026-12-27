// Author: Animesh Kumar Dubey
package com.animesh.treasury.liquidity;

import com.animesh.treasury.accounts.Positions;
import com.animesh.treasury.accounts.Positions.Position;
import com.animesh.treasury.cases.TenantPolicies;
import com.animesh.treasury.config.Guards.NotCalledException;
import com.animesh.treasury.intelligence.RiskService;
import com.animesh.treasury.intelligence.RiskService.ForecastQuestion;
import com.animesh.treasury.intelligence.RiskService.Series;
import com.animesh.treasury.liquidity.ForecastStore.Stored;
import com.animesh.treasury.market.MarketData;
import com.animesh.treasury.market.MarketData.Holiday;
import com.animesh.treasury.market.MarketData.Rate;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** What a company can spend now, and what the next seven days look like. */
@Service
public class Liquidity {
    private static final Logger LOG = LoggerFactory.getLogger(Liquidity.class);
    private static final Duration FRESH = Duration.ofMinutes(20);
    static final int HISTORY_DAYS = 56;
    static final int AHEAD_DAYS = 7;
    private final Positions positions;
    private final MarketData market;
    private final TenantPolicies policies;
    private final ForecastStore store;
    private final RiskService risk;
    private final JdbcClient sql;
    private final ObjectMapper json;
    private final Clock clock;

    public Liquidity(Positions positions, MarketData market, TenantPolicies policies, ForecastStore store,
            RiskService risk, JdbcClient sql, ObjectMapper json, Clock clock) {
        this.positions = positions;
        this.market = market;
        this.policies = policies;
        this.store = store;
        this.risk = risk;
        this.sql = sql;
        this.json = json;
        this.clock = clock;
    }

    /** @param ageSeconds how old the forecast is; {@code old} is true when the last refresh did not work */
    public record CurrencyView(String currency, BigDecimal available, BigDecimal availableEur, JsonNode forecast,
            Instant madeAt, Long ageSeconds, boolean old) {
    }

    public record DayTotal(LocalDate day, BigDecimal lowEur, BigDecimal middleEur, BigDecimal highEur) {
    }

    public record View(BigDecimal availableEur, BigDecimal minimumEur, BigDecimal headroomEur, List<Position> positions,
            List<CurrencyView> currencies, List<DayTotal> days, List<Holiday> holidays) {
    }

    public View view(String tenant) {
        List<Position> current = positions.current(tenant);
        Map<String, Rate> rates = market.rates();
        Instant now = clock.instant();
        LocalDate today = now.atZone(ZoneOffset.UTC).toLocalDate();
        Map<String, BigDecimal> available = byCurrency(current);
        if (available.keySet().stream().anyMatch(currency -> age(tenant, currency, now).compareTo(FRESH) > 0)) {
            refresh(tenant);
        }
        Map<LocalDate, DayTotal> days = new TreeMap<>();
        List<CurrencyView> views = new ArrayList<>();
        available.forEach((currency, amount) -> {
            Optional<Stored> stored = store.last(tenant, currency);
            JsonNode forecast = stored.map(row -> json.readTree(row.body())).orElse(null);
            Duration age = stored.map(row -> Duration.between(row.madeAt(), now)).orElse(null);
            views.add(new CurrencyView(currency, amount, rates.get(currency).toEur(amount), forecast,
                    stored.map(Stored::madeAt).orElse(null), age == null ? null : age.toSeconds(),
                    age == null || age.compareTo(FRESH) > 0));
            if (forecast != null) {
                forecast.path("days").forEach(day -> add(days, day, rates.get(currency)));
            }
        });
        // A currency with too little history for a forecast counts with what is there now, so that it is not missing.
        views.stream().filter(view -> view.forecast() == null).map(CurrencyView::availableEur).forEach(still ->
                days.replaceAll((day, sum) -> new DayTotal(day, sum.lowEur().add(still), sum.middleEur().add(still),
                        sum.highEur().add(still))));
        BigDecimal total = views.stream().map(CurrencyView::availableEur).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal minimum = policies.of(tenant).minimumEur();
        return new View(total, minimum, total.subtract(minimum), current, views, List.copyOf(days.values()),
                market.holidays(today, today.plusDays(AHEAD_DAYS)));
    }

    private static Map<String, BigDecimal> byCurrency(List<Position> current) {
        return current.stream().collect(Collectors.toMap(Position::currency, Position::available, BigDecimal::add,
                TreeMap::new));
    }

    private Duration age(String tenant, String currency, Instant now) {
        return store.last(tenant, currency).map(row -> Duration.between(row.madeAt(), now)).orElse(Duration.ofDays(1));
    }

    /** Adding the low ends of all currencies is careful: they seldom go wrong on the same day. */
    private static void add(Map<LocalDate, DayTotal> days, JsonNode day, Rate rate) {
        DayTotal more = new DayTotal(LocalDate.parse(day.get("day").asString()), rate.toEur(day.get("low").decimalValue()),
                rate.toEur(day.get("middle").decimalValue()), rate.toEur(day.get("high").decimalValue()));
        days.merge(more.day(), more, (a, b) -> new DayTotal(a.day(), a.lowEur().add(b.lowEur()),
                a.middleEur().add(b.middleEur()), a.highEur().add(b.highEur())));
    }

    /** Asks for new forecasts. When there is no answer the last good ones stay, and their age shows. */
    boolean refresh(String tenant) {
        Instant now = clock.instant();
        LocalDate today = now.atZone(ZoneOffset.UTC).toLocalDate();
        LocalDate first = today.minusDays(HISTORY_DAYS);
        List<Series> series = byCurrency(positions.current(tenant)).entrySet().stream()
                .map(entry -> new Series(entry.getKey(), entry.getValue(),
                        positions.flows(tenant, entry.getKey(), first, today.minusDays(1)))).toList();
        List<LocalDate> holidays = market.holidays(first, today.plusDays(AHEAD_DAYS)).stream().map(Holiday::day)
                .distinct().toList();
        try {
            for (JsonNode forecast : risk.forecast(new ForecastQuestion(today, holidays, series))) {
                store.save(tenant, forecast.get("currency").asString(), now, forecast);
            }
            return true;
        } catch (NotCalledException | RestClientException | NullPointerException noAnswer) {
            LOG.warn("No new forecast for {}: {}", tenant, noAnswer.getMessage());
            return false;
        }
    }

    public void refreshAll() {
        sql.sql("SELECT DISTINCT tenant FROM balance_event").query(String.class).list().forEach(tenant -> {
            positions.reload(tenant); // a balance that came while Redis was away is only in the database
            refresh(tenant);
        });
    }
}
