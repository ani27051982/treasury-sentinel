// Author: Animesh Kumar Dubey
package com.animesh.treasury.accounts;

import com.animesh.treasury.market.MarketData.Rate;
import com.animesh.treasury.outbox.Outbox;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Current balances. They live in Redis, where the risk service reads them too, and every balance
 * event is kept in PostgreSQL. When Redis is away the database answers, only more slowly.
 */
@Service
public class Positions {
    private static final Logger LOG = LoggerFactory.getLogger(Positions.class);
    /**
     * Writes balances (account, time, value) unless a newer one is there: events can arrive in any order. One
     * balance alone is not written into an empty Redis, because it would then look like all that there is.
     */
    private static final RedisScript<Long> KEEP_NEWEST = new DefaultRedisScript<>("""
            if ARGV[1] == 'one' and redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
            for i = 2, #ARGV, 3 do
                local old = redis.call('HGET', KEYS[1], ARGV[i])
                if not old or cjson.decode(old)['asOfMillis'] <= tonumber(ARGV[i + 1]) then
                    redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 2])
                end
            end
            return 1
            """, Long.class);
    private static final String NEWEST = "SELECT DISTINCT ON (account_id) account_id, currency, balance, credit_limit, "
            + "as_of FROM balance_event WHERE tenant = ? AND as_of <= ? ORDER BY account_id, as_of DESC, received_at DESC";
    private final StringRedisTemplate redis;
    private final JdbcClient sql;
    private final ObjectMapper json;

    public Positions(StringRedisTemplate redis, JdbcClient sql, ObjectMapper json) {
        this.redis = redis;
        this.sql = sql;
        this.json = json;
    }

    public record Position(String accountId, String currency, BigDecimal balance, BigDecimal creditLimit, Instant asOf) {
        public BigDecimal available() {
            return balance.add(creditLimit);
        }

        public BigDecimal availableEur(Map<String, Rate> rates) {
            return rates.get(currency).toEur(available());
        }
    }

    private record Hot(String currency, BigDecimal balance, BigDecimal creditLimit, long asOfMillis) {
    }

    /** The change in all balances of one currency on one day. */
    public record DayFlow(LocalDate day, BigDecimal net) {
    }

    static String key(String tenant) {
        return "position:" + tenant;
    }

    /** Runs after the balance event is stored. A failure here is repaired by the next event or a reload. */
    public void remember(String tenant, Position position) {
        if (!write(tenant, "one", List.of(position))) {
            reload(tenant); // Redis lost its data, or this tenant is new
        }
    }

    /** Puts the newest balance of every account from the database into Redis. */
    public List<Position> reload(String tenant) {
        List<Position> stored = stored(tenant);
        write(tenant, "all", stored);
        return stored;
    }

    /** Returns false when Redis knows nothing about this tenant and {@code what} is only one balance. */
    private boolean write(String tenant, String what, List<Position> positions) {
        List<String> values = new ArrayList<>(List.of(what));
        for (Position p : positions) {
            Hot hot = new Hot(p.currency(), p.balance(), p.creditLimit(), p.asOf().toEpochMilli());
            values.addAll(List.of(p.accountId(), Long.toString(hot.asOfMillis()), json.writeValueAsString(hot)));
        }
        try {
            return redis.execute(KEEP_NEWEST, List.of(key(tenant)), values.toArray()) == 1;
        } catch (DataAccessException away) {
            LOG.warn("Redis did not take a balance: {}", away.getMessage());
            return true;
        }
    }

    public List<Position> current(String tenant) {
        try {
            Map<String, String> hot = redis.<String, String>opsForHash().entries(key(tenant));
            if (!hot.isEmpty()) {
                return hot.entrySet().stream().map(entry -> position(entry.getKey(), entry.getValue()))
                        .sorted((a, b) -> a.accountId().compareTo(b.accountId())).toList();
            }
        } catch (DataAccessException away) {
            LOG.warn("Reading balances from the database, because Redis is away: {}", away.getMessage());
            return stored(tenant);
        }
        return reload(tenant); // Redis lost its data, or this tenant is new
    }

    private Position position(String accountId, String value) {
        Hot hot = json.readValue(value, Hot.class);
        return new Position(accountId, hot.currency(), hot.balance(), hot.creditLimit(), Instant.ofEpochMilli(hot.asOfMillis()));
    }

    private List<Position> stored(String tenant) {
        return at(tenant, Instant.parse("9999-01-01T00:00:00Z"));
    }

    /** The balances as they were at one moment, from the stored events. */
    public List<Position> at(String tenant, Instant when) {
        return sql.sql(NEWEST).params(tenant, Outbox.utc(when)).query(Position.class).list();
    }

    /** Net flow per day of one currency, oldest first, from the closing balance of every account. */
    public List<DayFlow> flows(String tenant, String currency, LocalDate from, LocalDate to) {
        return sql.sql("""
                WITH days AS (SELECT generate_series(:from::date - 1, :to::date, interval '1 day')::date AS day),
                accounts AS (SELECT DISTINCT account_id FROM balance_event WHERE tenant = :tenant AND currency = :currency),
                closing AS (SELECT days.day, sum(last.balance) AS balance FROM days CROSS JOIN accounts
                    LEFT JOIN LATERAL (SELECT balance FROM balance_event b WHERE b.tenant = :tenant
                        AND b.account_id = accounts.account_id AND b.as_of < (days.day + 1)::timestamp AT TIME ZONE 'UTC'
                        ORDER BY b.as_of DESC, b.received_at DESC LIMIT 1) last ON true
                    GROUP BY days.day)
                SELECT day, net FROM (SELECT day, balance - lag(balance) OVER (ORDER BY day) AS net FROM closing) flows
                WHERE net IS NOT NULL ORDER BY day""")
                .param("tenant", tenant).param("currency", currency).param("from", from).param("to", to)
                .query(DayFlow.class).list();
    }
}
