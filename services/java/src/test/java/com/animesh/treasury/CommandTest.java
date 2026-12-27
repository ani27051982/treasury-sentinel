// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import com.animesh.treasury.command.CommandSteps;
import com.animesh.treasury.command.RailCommand;
import com.animesh.treasury.command.RailResult;
import com.animesh.treasury.intake.Masking;
import dev.dbos.transact.DBOS;
import java.time.Duration;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/** What happens between a decision and the rail, with a rail that misbehaves in every way it can. */
class CommandTest extends Platform {
    @Autowired
    private DBOS dbos;
    @Autowired
    private CommandSteps steps;

    @DynamicPropertySource
    static void own(DynamicPropertyRegistry registry) {
        database(registry, "commands");
    }

    private UUID confirmed(String kind) throws Exception {
        UUID id = held(key(kind), "100.92");
        answer("amir", "APPROVER", id, propose(id, "RELEASE"), "CONFIRM");
        return id;
    }

    /** Decided, but nobody told the saga: the service stopped in between. */
    private UUID decidedOnly(String kind) throws Exception {
        UUID id = held(key(kind), "100.92");
        JsonNode proposal = propose(id, "RELEASE");
        sql.sql("UPDATE proposal SET status = 'CONFIRMED', checker = 'amir', checker_id = 'amir' WHERE id = ?::uuid")
                .param(proposal.get("id").asString()).update();
        sql.sql("UPDATE risk_case SET status = 'CONFIRMED', action = 'RELEASE', updated_at = now() - interval '1 hour' "
                + "WHERE id = ?").param(id).update();
        return id;
    }

    private long received(UUID id) {
        String prefix = id.toString().replace("-", "");
        return RAIL.received.stream().filter(c -> c.get("commandId").asString().startsWith(prefix)).count();
    }

    @Test
    void aSilentRailIsAskedAndTheCommandIsNotSentAgain() throws Exception {
        UUID id = confirmed("silent");
        eventually(() -> stateOf(id).equals("RELEASED"));
        assertThat(received(id)).isEqualTo(1);
        JsonNode command = detail(id).get("commands").get(0);
        assertThat(command.get("statusChecks").asInt()).isEqualTo(2);
        assertThat(command.get("reference").asString()).startsWith("RAIL-");
    }

    @Test
    void aLostCommandIsVoidedBeforeANewOneIsSent() throws Exception {
        UUID id = confirmed("lost");
        eventually(() -> stateOf(id).equals("RELEASED"));
        JsonNode sent = detail(id).get("commands");
        assertThat(sent).extracting(c -> c.get("status").asString()).containsExactly("VOID", "DONE");
        assertThat(received(id)).isEqualTo(2);
    }

    @Test
    void aRailThatStaysSilentIsAskedForAsLongAsItTakes() throws Exception {
        UUID id = confirmed("silent-long");
        eventually(() -> auditCount("command.unanswered") == 1);
        assertThat(detail(id).get("status").asString()).isIn("CHECKING", "CLOSED");
        eventually(() -> stateOf(id).equals("RELEASED"));
        assertThat(received(id)).isEqualTo(1);
    }

    @Test
    void refusalsAreFinalOnlyWhenTheyAreAboutThePayment() throws Exception {
        UUID refused = confirmed("refuse");
        eventually(() -> stateOf(refused).equals("REFUSED"));
        assertThat(detail(refused).get("outcome").asString()).isEqualTo("REFUSED");
        UUID badSignature = confirmed("badsign");
        eventually(() -> stateOf(badSignature).equals("RELEASED"));
        assertThat(detail(badSignature).get("commands").get(0).get("detail").asString()).isEqualTo("The rail answered 401");
        for (String kind : new String[] {"odd", "empty"}) { // answers that say nothing: the rail is asked
            UUID id = confirmed(kind);
            eventually(() -> stateOf(id).equals("RELEASED"));
            assertThat(detail(id).get("commands").get(0).get("statusChecks").asInt()).isEqualTo(1);
        }
    }

    @Test
    void everyRequestIsSigned() throws Exception {
        UUID id = confirmed("silent");
        eventually(() -> stateOf(id).equals("RELEASED"));
        String command = RAIL.received.stream().filter(c -> c.get("paymentKey").asString().startsWith("silent"))
                .findFirst().orElseThrow().get("commandId").asString();
        SecretKeySpec secret = new SecretKeySpec("local-rail-secret".getBytes(), "HmacSHA256");
        assertThat(RAIL.signatures).filteredOn(s -> s.contains(command)).hasSizeGreaterThan(1).allSatisfy(line -> {
            String[] parts = line.split("\\|", -1);
            assertThat(parts[3]).isEqualTo(Masking.hmac(secret, parts[0] + "." + parts[1] + "." + parts[2]));
        });
    }

    @Test
    void theSweepStartsAndRestartsWhatWasLeftBehind() throws Exception {
        UUID neverStarted = decidedOnly("sweep");
        UUID broken = decidedOnly("silent-long-sweep");
        commands.start(broken);
        eventually(() -> received(broken) == 1);
        dbos.cancelWorkflow(broken.toString());
        UUID stuck = decidedOnly("silent-long-stuck");
        commands.start(stuck);
        eventually(() -> received(stuck) == 1);
        sql.sql("UPDATE risk_case SET updated_at = now() - interval '1 hour' WHERE id IN (?, ?, ?)")
                .params(neverStarted, broken, stuck).update();
        assertThat(commands.sweep()).isEqualTo(3);
        for (UUID id : new UUID[] {neverStarted, broken, stuck}) {
            eventually(() -> stateOf(id).equals("RELEASED"));
            assertThat(received(id)).isEqualTo(1);
        }
        assertThat(commands.sweep()).isZero();
    }

    /** Every step can run twice: the service may stop before the first result is saved. */
    @Test
    void aRepeatedStepDoesNotSendTwice() throws Exception {
        UUID id = decidedOnly("twice");
        String command = steps.prepare(id.toString(), 1);
        assertThat(steps.prepare(id.toString(), 1)).isEqualTo(command);
        assertThat(steps.send(command).status()).isEqualTo(RailCommand.Status.DONE);
        assertThat(steps.send(command).status()).isEqualTo(RailCommand.Status.DONE);
        assertThat(received(id)).isEqualTo(1);
        assertThat(steps.finish(id.toString(), command)).isEqualTo("RELEASED");
        assertThat(steps.finish(id.toString(), command)).isEqualTo("RELEASED");
        assertThat(auditCount("case.closed")).isEqualTo(1);

        UUID stopped = decidedOnly("stopped");
        String half = steps.prepare(stopped.toString(), 1);
        sql.sql("UPDATE rail_command SET status = 'SENT' WHERE id = ?").param(half).update();
        RailResult result = steps.send(half);
        assertThat(result.status()).isEqualTo(RailCommand.Status.UNKNOWN);
        assertThat(received(stopped)).isZero();
        sql.sql("UPDATE risk_case SET status = 'CLOSED', outcome = 'REJECTED' WHERE id = ?").param(stopped).update();
    }

    @Test
    void theClockDecidesWhatIsLeftBehind() throws Exception {
        UUID id = held(key("fresh"), "100.92");
        sql.sql("UPDATE risk_case SET status = 'CONFIRMED', action = 'REJECT', due_at = now() WHERE id = ?").param(id).update();
        assertThat(commands.sweep()).isZero();
        clock.ahead(Duration.ofMinutes(16));
        assertThat(commands.sweep()).isPositive();
        eventually(() -> stateOf(id).equals("EXPIRED"));
    }

    /** Two replicas can pick up the same case. The one that comes last must not open it again. */
    @Test
    void aLateQuestionDoesNotOpenAClosedCase() throws Exception {
        UUID id = decidedOnly("late-question");
        String command = steps.prepare(id.toString(), 1);
        steps.send(command);
        steps.finish(id.toString(), command);
        RAIL.silentFor.put(command, 1);
        assertThat(steps.ask(command).status()).isEqualTo(RailCommand.Status.UNKNOWN);
        assertThat(steps.ask(command).status()).isEqualTo(RailCommand.Status.DONE);
        JsonNode closed = detail(id);
        assertThat(closed.get("status").asString()).isEqualTo("CLOSED");
        assertThat(closed.get("commands").get(0).get("status").asString()).isEqualTo("DONE");
    }
}
