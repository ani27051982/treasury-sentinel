// Author: Animesh Kumar Dubey
package com.animesh.treasury.command;

import com.animesh.treasury.config.TreasuryProperties;
import dev.dbos.transact.DBOS;
import dev.dbos.transact.workflow.Workflow;
import java.time.Duration;
import org.springframework.stereotype.Service;

/**
 * Takes one decision to the payment rail, whatever happens on the way. Each step's result is saved in
 * PostgreSQL, so a restart continues after the last finished step.
 *
 * <p>The rule that matters most: while it is unknown whether the rail acted, nothing is sent again.
 * The rail is asked, for as long as it takes.
 */
@Service
public class CommandWorkflow {
    private final CommandSteps steps;
    private final DBOS dbos;
    private final TreasuryProperties.Rail settings;

    public CommandWorkflow(CommandSteps steps, DBOS dbos, TreasuryProperties settings) {
        this.steps = steps;
        this.dbos = dbos;
        this.settings = settings.rail();
    }

    /** The workflow id is the case id. */
    @Workflow(name = "command")
    public String run(String caseId) {
        for (int attempt = 1;; attempt++) {
            String commandId = steps.prepare(caseId, attempt);
            RailResult result = steps.send(commandId);
            if (!result.conclusive()) {
                result = findOut(caseId, commandId);
            }
            if (result.status() != RailCommand.Status.VOID) {
                return steps.finish(caseId, commandId);
            }
            dbos.sleep(settings.retryAfter());
        }
    }

    private RailResult findOut(String caseId, String commandId) {
        for (Duration wait : settings.statusChecks()) {
            dbos.sleep(wait);
            RailResult answer = steps.ask(commandId);
            if (answer.conclusive()) {
                return answer;
            }
        }
        steps.unanswered(caseId);
        while (true) {
            dbos.sleep(settings.laterChecks());
            RailResult answer = steps.ask(commandId);
            if (answer.conclusive()) {
                return answer;
            }
        }
    }
}
