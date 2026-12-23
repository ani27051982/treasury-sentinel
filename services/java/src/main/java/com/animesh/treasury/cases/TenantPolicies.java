// Author: Animesh Kumar Dubey
package com.animesh.treasury.cases;

import java.math.BigDecimal;
import java.time.Duration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The limits of one company. A company without its own row gets the usual ones. */
@Repository
public class TenantPolicies {
    private final JdbcClient sql;

    public TenantPolicies(JdbcClient sql) {
        this.sql = sql;
    }

    public record Policy(BigDecimal holdFrom, BigDecimal alwaysHoldEur, BigDecimal seniorFromEur, BigDecimal minimumEur,
            int decideWithinS) {
        static final Policy USUAL = new Policy(new BigDecimal("0.700"), new BigDecimal("5000000"),
                new BigDecimal("1000000"), new BigDecimal("2000000"), 86_400);

        public Duration decideWithin() {
            return Duration.ofSeconds(decideWithinS);
        }
    }

    public Policy of(String tenant) {
        return sql.sql("SELECT hold_from, always_hold_eur, senior_from_eur, minimum_eur, decide_within_s "
                + "FROM tenant_policy WHERE tenant = ?").param(tenant).query(Policy.class).optional().orElse(Policy.USUAL);
    }
}
