// Author: Animesh Kumar Dubey
package com.animesh.treasury.liquidity;

import com.animesh.treasury.market.MarketData;
import com.animesh.treasury.market.MarketData.Rate;
import com.animesh.treasury.outbox.Outbox;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The last good forecast of every currency, shown with its age while the risk service is away. */
@Repository
public class ForecastStore {
    private final JdbcClient sql;
    private final MarketData market;
    private final ObjectMapper json;

    public ForecastStore(JdbcClient sql, MarketData market, ObjectMapper json) {
        this.sql = sql;
        this.market = market;
        this.json = json;
    }

    public record Stored(String currency, Instant madeAt, String body) {
    }

    public Map<String, Rate> rates() {
        return market.rates();
    }

    void save(String tenant, String currency, Instant now, JsonNode forecast) {
        sql.sql("INSERT INTO liquidity_forecast (tenant, currency, made_at, body) VALUES (?, ?, ?, ?::jsonb) "
                + "ON CONFLICT (tenant, currency) DO UPDATE SET made_at = excluded.made_at, body = excluded.body")
                .params(tenant, currency, Outbox.utc(now), json.writeValueAsString(forecast)).update();
    }

    Optional<Stored> last(String tenant, String currency) {
        return sql.sql("SELECT currency, made_at, body FROM liquidity_forecast WHERE tenant = ? AND currency = ?")
                .params(tenant, currency).query(Stored.class).optional();
    }

    public List<JsonNode> stored(String tenant) {
        return sql.sql("SELECT currency, made_at, body FROM liquidity_forecast WHERE tenant = ? ORDER BY currency")
                .param(tenant).query(Stored.class).list().stream().map(row -> json.readTree(row.body())).toList();
    }
}
