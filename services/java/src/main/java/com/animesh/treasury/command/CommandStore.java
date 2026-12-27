// Author: Animesh Kumar Dubey
package com.animesh.treasury.command;

import com.animesh.treasury.command.ActionBoundary.Permit;
import com.animesh.treasury.outbox.Outbox;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class CommandStore {
    private final JdbcClient sql;

    CommandStore(JdbcClient sql) {
        this.sql = sql;
    }

    RailCommand get(String id) {
        return sql.sql("SELECT * FROM rail_command WHERE id = ?").param(id).query(RailCommand.class).single();
    }

    /** Making the same attempt twice changes nothing. */
    void prepare(String id, UUID caseId, int attempt, Permit permit, Instant now) {
        sql.sql("INSERT INTO rail_command (id, case_id, attempt, action, permitted_by, status, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, 'PREPARED', ?, ?) ON CONFLICT DO NOTHING")
                .params(id, caseId, attempt, permit.action().name(), permit.by(), Outbox.utc(now), Outbox.utc(now)).update();
    }

    /** True for the one caller that may send this command. */
    boolean markSent(String id, Instant now) {
        return sql.sql("UPDATE rail_command SET status = 'SENT', updated_at = ? WHERE id = ? AND status = 'PREPARED'")
                .params(Outbox.utc(now), id).update() == 1;
    }

    /** A final result stays: a question that another replica asked may come back later and know less. */
    void result(String id, RailResult result, boolean asked, Instant now) {
        sql.sql("UPDATE rail_command SET status = ?, reference = ?, detail = ?, status_checks = status_checks + ?, "
                + "updated_at = ? WHERE id = ? AND status NOT IN ('DONE', 'REFUSED', 'VOID')")
                .params(result.status().name(), result.reference(), result.detail(), asked ? 1 : 0, Outbox.utc(now), id)
                .update();
    }
}
