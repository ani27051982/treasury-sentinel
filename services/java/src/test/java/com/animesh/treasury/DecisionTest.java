// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.animesh.treasury.cases.Decisions;
import com.animesh.treasury.command.ActionBoundary;
import com.animesh.treasury.command.ActionBoundary.NotPermittedException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

class DecisionTest extends Platform {
    @Autowired
    private ActionBoundary boundary;
    @Autowired
    private Decisions decisions;

    @DynamicPropertySource
    static void own(DynamicPropertyRegistry registry) {
        database(registry, "decisions");
    }

    @Test
    void twoPeopleReleaseAPayment() throws Exception {
        UUID id = held(key("release"), "100.92");
        JsonNode page = read(as("vera", "VIEWER"), "/api/v1/cases");
        assertThat(page.get("total").asInt()).isEqualTo(1);
        assertThat(page.get("cases").get(0).get("number").asString()).startsWith("PAY-2");
        assertThat(page.get("cases").get(0).get("reason").asString()).isEqualTo("First payment to this account");

        JsonNode proposal = propose(id, "RELEASE");
        assertThat(proposal.get("yours").asBoolean()).isTrue();
        assertThat(detail(id).get("status").asString()).isEqualTo("PROPOSED");
        assertThat(detail(id).get("proposals").get(0).get("yours").asBoolean()).isFalse();
        answer("amir", "APPROVER", id, proposal, "CONFIRM").andExpect(status().isOk());
        eventually(() -> stateOf(id).equals("RELEASED"));

        JsonNode closed = detail(id);
        assertThat(closed.get("outcome").asString()).isEqualTo("RELEASED");
        assertThat(closed.get("commands").get(0).get("status").asString()).isEqualTo("DONE");
        assertThat(RAIL.received).filteredOn(c -> c.get("tenant").asString().equals(company)).hasSize(1)
                .allSatisfy(c -> assertThat(c.get("action").asString()).isEqualTo("RELEASE"));
        assertThat(read(as("vera", "VIEWER"), "/api/v1/cases?status=CLOSED").get("total").asInt()).isEqualTo(1);
        assertThat(sql.sql("SELECT payload FROM outbox_event WHERE event_type = 'case.closed' AND event_key = ?")
                .param(id.toString()).query(String.class).single()).contains("\"byPeople\":true", "Called the client");
        for (String action : new String[] {"decision.proposed", "decision.confirmed", "case.closed"}) {
            assertThat(auditCount(action)).isEqualTo(1);
        }
        postAs(as("ravi", "RISK_OFFICER"), "/api/v1/cases/" + id + "/proposals",
                Map.of("action", "REJECT", "rationale", "Changed my mind")).andExpect(status().isConflict());
        postAs(as("ravi", "RISK_OFFICER"), "/api/v1/cases/" + id + "/investigations", Map.of())
                .andExpect(status().isConflict());
    }

    @Test
    void nobodyDecidesAlone() throws Exception {
        UUID id = held(key("alone"), "100.92");
        JsonNode proposal = propose(id, "RELEASE");
        answer("ravi", "APPROVER", id, proposal, "CONFIRM").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("A second person has to decide: you made this proposal yourself"));
        answer("vera", "VIEWER", id, proposal, "CONFIRM").andExpect(status().isForbidden());
        postAs(as("vera", "VIEWER"), "/api/v1/cases/" + id + "/proposals", Map.of("action", "RELEASE", "rationale", "0123456789"))
                .andExpect(status().isForbidden());
        postAs(as("rosa", "RISK_OFFICER"), "/api/v1/cases/" + id + "/proposals",
                Map.of("action", "RELEASE", "rationale", "0123456789")).andExpect(status().isConflict());
        assertThatThrownBy(() -> sql.sql("UPDATE proposal SET checker_id = maker_id WHERE case_id = ?").param(id).update())
                .isInstanceOf(DataAccessException.class); // the database holds the rule as well
        assertThatThrownBy(() -> boundary.permit(id)).isInstanceOf(NotPermittedException.class);
    }

    @Test
    void aDeclinedProposalOpensTheCaseAgain() throws Exception {
        UUID id = held(key("decline"), "100.92");
        JsonNode first = propose(id, "RELEASE");
        answer("amir", "APPROVER", id, first, "DECLINE").andExpect(jsonPath("$.status").value("OPEN"));
        answer("amir", "APPROVER", id, first, "CONFIRM").andExpect(status().isConflict());
        JsonNode second = propose(id, "REJECT");
        answer("amir", "APPROVER", id, first, "CONFIRM").andExpect(status().isConflict());
        answer("amir", "APPROVER", id, second, "CONFIRM").andExpect(status().isOk());
        eventually(() -> stateOf(id).equals("REJECTED"));
        assertThat(auditCount("decision.declined")).isEqualTo(1);
    }

    @Test
    void aLargePaymentNeedsASeniorApprover() throws Exception {
        UUID id = held(key("senior"), "1000000.92");
        JsonNode proposal = propose(id, "RELEASE");
        answer("amir", "APPROVER", id, proposal, "CONFIRM").andExpect(status().isForbidden());
        answer("sara", "SENIOR_APPROVER", id, proposal, "CONFIRM").andExpect(status().isOk());
        eventually(() -> stateOf(id).equals("RELEASED"));
        UUID other = held(key("senior"), "1000000.92");
        answer("amir", "APPROVER", other, propose(other, "RELEASE"), "DECLINE").andExpect(status().isOk());
    }

    @Test
    void anotherCompanySeesNothing() throws Exception {
        UUID id = held(key("tenant"), "100.92");
        JsonNode proposal = propose(id, "RELEASE");
        String owner = company;
        company = "company-other";
        mvc.perform(get("/api/v1/cases/" + id).with(as("vera", "VIEWER"))).andExpect(status().isNotFound());
        answer("amir", "APPROVER", id, proposal, "CONFIRM").andExpect(status().isNotFound());
        postAs(as("ravi", "RISK_OFFICER"), "/api/v1/cases/" + id + "/proposals",
                Map.of("action", "RELEASE", "rationale", "0123456789")).andExpect(status().isNotFound());
        assertThat(read(as("vera", "VIEWER"), "/api/v1/cases").get("total").asInt()).isZero();
        company = owner;
    }

    @Test
    void timeRunsOutAndThePaymentIsRejected() throws Exception {
        UUID open = held(key("late"), "100.92");
        UUID proposed = held(key("late"), "100.92");
        JsonNode proposal = propose(proposed, "RELEASE");
        assertThat(commands.expire()).isZero();
        clock.ahead(Duration.ofHours(24));
        answer("amir", "APPROVER", proposed, proposal, "CONFIRM").andExpect(status().isConflict());
        postAs(as("ravi", "RISK_OFFICER"), "/api/v1/cases/" + open + "/proposals",
                Map.of("action", "RELEASE", "rationale", "0123456789")).andExpect(status().isConflict());
        assertThat(commands.expire()).isGreaterThanOrEqualTo(2);
        assertThat(decisions.expire(open)).isFalse(); // once is enough
        for (UUID id : new UUID[] {open, proposed}) {
            eventually(() -> stateOf(id).equals("EXPIRED"));
            assertThat(detail(id).get("commands").get(0).get("action").asString()).isEqualTo("REJECT");
            assertThat(sql.sql("SELECT permitted_by FROM rail_command WHERE case_id = ?").param(id).query(String.class)
                    .single()).isEqualTo("system");
        }
        assertThat(detail(proposed).get("proposals").get(0).get("status").asString()).isEqualTo("EXPIRED");
    }

    /** What the boundary says when somebody has written to the database directly. */
    @Test
    void theBoundaryChecksTheStoredFactsOnceMore() throws Exception {
        UUID id = held(key("boundary"), "100.92");
        String confirmed = "UPDATE risk_case SET status = 'CONFIRMED', action = ? WHERE id = ?";
        sql.sql(confirmed).params("RELEASE", id).update();
        assertThatThrownBy(() -> boundary.permit(id)).hasMessageContaining("has no confirmed decision");
        sql.sql(confirmed).params("REJECT", id).update();
        assertThatThrownBy(() -> boundary.permit(id)).hasMessageContaining("has no confirmed decision");
        sql.sql("INSERT INTO proposal (id, case_id, action, rationale, maker, maker_id, created_at, status, checker, checker_id) "
                + "VALUES (?, ?, 'RELEASE', 'x', 'a', 'a', now(), 'CONFIRMED', 'b', 'b')").params(UUID.randomUUID(), id).update();
        assertThatThrownBy(() -> boundary.permit(id)).hasMessageContaining("was not decided by two people");
        sql.sql("ALTER TABLE proposal DROP CONSTRAINT proposal_check").update();
        sql.sql("UPDATE proposal SET action = 'REJECT', checker_id = 'a' WHERE case_id = ?").param(id).update();
        assertThatThrownBy(() -> boundary.permit(id)).hasMessageContaining("was not decided by two people");
        sql.sql("UPDATE risk_case SET status = 'CHECKING' WHERE id = ?").param(id).update();
        assertThatThrownBy(() -> boundary.permit(id)).hasMessageContaining("was not decided by two people");
        sql.sql("UPDATE payment SET status = 'PASSED' WHERE id = ?").param(id).update();
        assertThatThrownBy(() -> boundary.permit(id)).hasMessageContaining("is not waiting for a command");
        sql.sql("DELETE FROM proposal WHERE case_id = ?").param(id).update();
        sql.sql("UPDATE risk_case SET status = 'CLOSED', outcome = 'REJECTED' WHERE id = ?").param(id).update();
        sql.sql("ALTER TABLE proposal ADD CONSTRAINT proposal_check CHECK (checker_id IS NULL OR checker_id <> maker_id)").update();
    }

    @Test
    void aNewInvestigationCanBeAskedFor() throws Exception {
        UUID id = held(key("again"), "100.92");
        postAs(as("ravi", "RISK_OFFICER"), "/api/v1/cases/" + id + "/investigations", Map.of()).andExpect(status().isAccepted());
        propose(id, "REJECT");
        postAs(as("ravi", "RISK_OFFICER"), "/api/v1/cases/" + id + "/investigations", Map.of()).andExpect(status().isAccepted());
        assertThat(auditCount("investigation.requested")).isEqualTo(2);
    }
}
