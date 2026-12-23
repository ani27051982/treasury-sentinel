// Author: Animesh Kumar Dubey
package com.animesh.treasury.command;

import com.animesh.treasury.cases.CaseStore;
import com.animesh.treasury.cases.Decisions;
import com.animesh.treasury.config.TreasuryProperties;
import dev.dbos.transact.DBOS;
import dev.dbos.transact.StartWorkflowOptions;
import dev.dbos.transact.workflow.WorkflowState;
import dev.dbos.transact.workflow.WorkflowStatus;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Starts command sagas, ends the time of cases that nobody decided, and picks up what was left
 * behind: by a replica that never came back, or between saving a decision and starting its saga.
 */
@Component
public class CommandRunner {
    private static final Logger LOG = LoggerFactory.getLogger(CommandRunner.class);
    private final DBOS dbos;
    private final CommandWorkflow workflow;
    private final CaseStore cases;
    private final Decisions decisions;
    private final TreasuryProperties.Cases settings;
    private final Clock clock;

    public CommandRunner(DBOS dbos, CommandWorkflow workflow, CaseStore cases, Decisions decisions,
            TreasuryProperties settings, Clock clock) {
        this.dbos = dbos;
        this.workflow = workflow;
        this.cases = cases;
        this.decisions = decisions;
        this.settings = settings.cases();
        this.clock = clock;
    }

    /** Starting it twice changes nothing, because the case id is its id. */
    public void start(UUID caseId) {
        String id = caseId.toString();
        dbos.startWorkflow(() -> workflow.run(id), new StartWorkflowOptions(id));
    }

    /** Rejects payments whose time is over. Returns how many there were. */
    public int expire() {
        int expired = 0;
        for (UUID id : cases.overdue(clock.instant())) {
            if (decisions.expire(id)) {
                start(id);
                expired++;
            }
        }
        return expired;
    }

    public int sweep() {
        List<UUID> left = cases.leftBehind(clock.instant().minus(settings.staleAfter()));
        left.forEach(this::pickUp);
        return left.size();
    }

    private void pickUp(UUID caseId) {
        String id = caseId.toString();
        Optional<WorkflowState> state = dbos.getWorkflowStatus(id).map(WorkflowStatus::status);
        LOG.warn("Picking up case {}, whose command saga is {}", id, state.map(Enum::name).orElse("missing"));
        if (state.isEmpty()) {
            start(caseId);
        } else if (state.get().isTerminal()) {
            // It broke for good. Every step looks at the stored data first, so it can start afresh.
            dbos.deleteWorkflow(id);
            start(caseId);
        } else {
            dbos.resumeWorkflow(id);
        }
    }
}
