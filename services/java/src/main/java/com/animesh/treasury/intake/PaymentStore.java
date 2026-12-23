// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import com.animesh.treasury.outbox.Outbox;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentStore {
    private final JdbcClient sql;

    public PaymentStore(JdbcClient sql) {
        this.sql = sql;
    }

    /** Returns false when this tenant already sent this key. */
    boolean add(Payment p) {
        return sql.sql("INSERT INTO payment (id, tenant, event_key, body_hash, source, account_id, rail, amount, currency, "
                + "amount_eur, beneficiary_account, beneficiary_country, purpose, requested_at, received_at, status, "
                + "updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")
                .params(p.id(), p.tenant(), p.eventKey(), p.bodyHash(), p.source(), p.accountId(), p.rail().name(),
                        p.amount(), p.currency(), p.amountEur(), p.beneficiaryAccount(), p.beneficiaryCountry(),
                        p.purpose(), Outbox.utc(p.requestedAt()), Outbox.utc(p.receivedAt()), p.status().name(),
                        Outbox.utc(p.receivedAt())).update() == 1;
    }

    Optional<Payment> byKey(String tenant, String key) {
        return sql.sql("SELECT * FROM payment WHERE tenant = ? AND event_key = ?").params(tenant, key)
                .query(Payment.class).optional();
    }

    public Payment byId(UUID id) {
        return sql.sql("SELECT * FROM payment WHERE id = ?").param(id).query(Payment.class).single();
    }

    public void moveTo(UUID id, Payment.Status status, Instant now) {
        sql.sql("UPDATE payment SET status = ?, updated_at = ? WHERE id = ?")
                .params(status.name(), Outbox.utc(now), id).update();
    }
}
