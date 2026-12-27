// Author: Animesh Kumar Dubey
package com.animesh.treasury.overview;

import com.animesh.treasury.accounts.Positions;
import com.animesh.treasury.accounts.Positions.Position;
import com.animesh.treasury.market.MarketData;
import com.animesh.treasury.outbox.Outbox;
import com.animesh.treasury.security.Caller;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The numbers on the first page of the console. */
@RestController
public class OverviewController {
    private final JdbcClient sql;
    private final Positions positions;
    private final MarketData market;
    private final CircuitBreakerRegistry breakers;
    private final Clock clock;

    public OverviewController(JdbcClient sql, Positions positions, MarketData market, CircuitBreakerRegistry breakers,
            Clock clock) {
        this.sql = sql;
        this.positions = positions;
        this.market = market;
        this.breakers = breakers;
        this.clock = clock;
    }

    public record Hour(Instant hour, long payments, long held) {
    }

    /** @param scoringAnswers false while every payment is held because the risk model is away */
    public record Overview(Instant at, BigDecimal availableEur, BigDecimal changePercent, long payments, long passed,
            long held, long waitForProposal, long waitForSecondPerson, long dueSoon, boolean scoringAnswers,
            boolean railAnswers, List<Hour> hours) {
    }

    private record Cases(long open, long proposed, long dueSoon) {
    }

    private record Payments(long all, long passed, long held) {
    }

    @GetMapping("/api/v1/overview")
    Overview overview(Caller caller) {
        Instant now = clock.instant();
        var rates = market.rates();
        List<Position> current = positions.current(caller.tenant());
        BigDecimal available = total(current, rates);
        BigDecimal yesterday = total(positions.at(caller.tenant(), now.minus(1, ChronoUnit.DAYS)), rates);
        Payments payments = sql.sql("SELECT count(*) AS all, count(*) FILTER (WHERE status = 'PASSED') AS passed, "
                + "count(*) FILTER (WHERE status NOT IN ('PASSED', 'RECEIVED')) AS held FROM payment "
                + "WHERE tenant = ? AND received_at > ?")
                .params(caller.tenant(), Outbox.utc(now.minus(1, ChronoUnit.DAYS))).query(Payments.class).single();
        Cases cases = sql.sql("SELECT count(*) FILTER (WHERE status = 'OPEN') AS open, "
                + "count(*) FILTER (WHERE status = 'PROPOSED') AS proposed, count(*) FILTER (WHERE due_at < ?) AS due_soon "
                + "FROM risk_case WHERE tenant = ? AND status IN ('OPEN', 'PROPOSED')")
                .params(Outbox.utc(now.plus(4, ChronoUnit.HOURS)), caller.tenant()).query(Cases.class).single();
        return new Overview(now, available, change(yesterday, available), payments.all(), payments.passed(),
                payments.held(), cases.open(), cases.proposed(), cases.dueSoon(), state("scoring") == State.CLOSED, state("rail") != State.OPEN,
                hours(caller.tenant(), now));
    }

    private static BigDecimal total(List<Position> list, java.util.Map<String, MarketData.Rate> rates) {
        return list.stream().map(p -> p.availableEur(rates)).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal change(BigDecimal before, BigDecimal now) {
        return before.signum() == 0 ? null : now.subtract(before).multiply(BigDecimal.valueOf(100))
                .divide(before.abs(), 1, RoundingMode.HALF_UP);
    }

    /** Half open says nothing yet: scoring counts as back after good answers, the rail, which is seldom called, at once. */
    private State state(String breaker) {
        return breakers.circuitBreaker(breaker).getState();
    }

    private List<Hour> hours(String tenant, Instant now) {
        return sql.sql("""
                SELECT hour, count(p.id) AS payments, count(p.id) FILTER (WHERE p.status NOT IN ('PASSED', 'RECEIVED')) AS held
                FROM generate_series(date_trunc('hour', :now::timestamptz) - interval '23 hours',
                    date_trunc('hour', :now::timestamptz), interval '1 hour') AS hour
                LEFT JOIN payment p ON p.tenant = :tenant AND p.received_at >= hour AND p.received_at < hour + interval '1 hour'
                GROUP BY hour ORDER BY hour""").param("now", Outbox.utc(now)).param("tenant", tenant)
                .query(Hour.class).list();
    }
}
