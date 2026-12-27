// Author: Animesh Kumar Dubey
package com.animesh.treasury.market;

import com.animesh.treasury.config.Problem;
import com.animesh.treasury.config.TreasuryProperties;
import com.animesh.treasury.outbox.Outbox;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Exchange rates and bank holidays from the market feed. Amounts are compared in euros. */
@Service
public class MarketData {
    private static final BigDecimal LARGEST_MOVE = new BigDecimal("0.25");
    private final JdbcClient sql;
    private final TreasuryProperties.Intake settings;
    private final Clock clock;

    public MarketData(JdbcClient sql, TreasuryProperties properties, Clock clock) {
        this.sql = sql;
        this.settings = properties.intake();
        this.clock = clock;
    }

    public record Rate(String currency, BigDecimal perEur, Instant asOf) {
        public BigDecimal toEur(BigDecimal amount) {
            return amount.divide(perEur, 2, RoundingMode.HALF_UP);
        }
    }

    public record Holiday(String calendar, LocalDate day, String name) {
    }

    /** One message of the feed: how many units one euro buys, and the coming holidays. */
    public record Update(Instant asOf, Map<String, BigDecimal> perEur, List<Holiday> holidays) {
    }

    public Map<String, Rate> rates() {
        return sql.sql("SELECT currency, per_eur, as_of FROM fx_rate").query(Rate.class).list().stream()
                .collect(Collectors.toMap(Rate::currency, Function.identity()));
    }

    public Rate rate(String currency) {
        return sql.sql("SELECT currency, per_eur, as_of FROM fx_rate WHERE currency = ?").param(currency)
                .query(Rate.class).optional()
                .orElseThrow(() -> Problem.unusable("There is no exchange rate for " + currency));
    }

    public List<Holiday> holidays(LocalDate from, LocalDate to) {
        return sql.sql("SELECT calendar, day, name FROM holiday WHERE day BETWEEN ? AND ? ORDER BY day, calendar")
                .params(from, to).query(Holiday.class).list();
    }

    /**
     * Stores an update; an older one than what is stored changes nothing. A rate that jumps by more
     * than a quarter is far more likely a broken feed than a market, so it stops the message. So does a
     * time in the future: every true rate until then would be older and change nothing.
     */
    @Transactional
    public void apply(Update update) {
        if (update.asOf().isAfter(clock.instant().plus(settings.mayBeAhead()))) {
            throw Problem.unusable("The rates lie in the future");
        }
        Map<String, Rate> known = rates();
        update.perEur().forEach((currency, perEur) -> {
            Rate before = known.get(currency);
            // The starting values are old, so the first real rate may be anywhere.
            if (perEur.signum() <= 0 || before != null && before.asOf().isAfter(update.asOf().minusSeconds(86_400))
                    && perEur.subtract(before.perEur()).abs().compareTo(before.perEur().multiply(LARGEST_MOVE)) > 0) {
                throw Problem.unusable("The rate for " + currency + " is not believable");
            }
            sql.sql("INSERT INTO fx_rate (currency, per_eur, as_of) VALUES (?, ?, ?) ON CONFLICT (currency) DO UPDATE "
                    + "SET per_eur = excluded.per_eur, as_of = excluded.as_of WHERE fx_rate.as_of < excluded.as_of")
                    .params(currency, perEur, Outbox.utc(update.asOf())).update();
        });
        update.holidays().forEach(holiday -> sql.sql("INSERT INTO holiday (calendar, day, name) VALUES (?, ?, ?) "
                + "ON CONFLICT (calendar, day) DO UPDATE SET name = excluded.name")
                .params(holiday.calendar(), holiday.day(), holiday.name()).update());
    }

    /** Seconds since the newest rate, for the alert on a silent feed. */
    public long age(Instant now) {
        return sql.sql("SELECT extract(epoch FROM ?::timestamptz - max(as_of))::bigint FROM fx_rate")
                .param(Outbox.utc(now)).query(Long.class).single();
    }
}
