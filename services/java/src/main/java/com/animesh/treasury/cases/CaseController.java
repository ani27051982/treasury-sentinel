// Author: Animesh Kumar Dubey
package com.animesh.treasury.cases;

import com.animesh.treasury.cases.CaseViews.Detail;
import com.animesh.treasury.cases.CaseViews.Page;
import com.animesh.treasury.cases.CaseViews.ProposalView;
import com.animesh.treasury.cases.RiskCase.Action;
import com.animesh.treasury.cases.RiskCase.Status;
import com.animesh.treasury.command.CommandRunner;
import com.animesh.treasury.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/cases")
public class CaseController {
    private final CaseViews views;
    private final Decisions decisions;
    private final CommandRunner commands;

    public CaseController(CaseViews views, Decisions decisions, CommandRunner commands) {
        this.views = views;
        this.decisions = decisions;
        this.commands = commands;
    }

    public record ProposalRequest(@NotNull Action action, @NotBlank @Size(min = 10, max = 1000) String rationale) {
    }

    public enum Answer { CONFIRM, DECLINE }

    public record AnswerRequest(@NotNull UUID proposalId, @NotNull Answer answer, @Size(max = 1000) String note) {
    }

    @GetMapping
    Page list(Caller caller, @RequestParam(defaultValue = "OPEN,PROPOSED,CONFIRMED,CHECKING") List<Status> status,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10_000) int page) {
        return views.page(caller.tenant(), status, page);
    }

    @GetMapping("/{id}")
    Detail detail(Caller caller, @PathVariable UUID id) {
        return views.detail(caller.tenant(), caller.id(), id);
    }

    @PostMapping("/{id}/proposals")
    @ResponseStatus(HttpStatus.CREATED)
    ProposalView propose(Caller caller, @PathVariable UUID id, @Valid @RequestBody ProposalRequest request) {
        return ProposalView.of(decisions.propose(caller, id, request.action(), request.rationale()), caller.id());
    }

    /** The answer says what the case looks like now; the command to the rail runs on by itself. */
    @PostMapping("/{id}/confirmations")
    Detail confirm(Caller caller, @PathVariable UUID id, @Valid @RequestBody AnswerRequest request) {
        if (decisions.answer(caller, id, request.proposalId(), request.answer() == Answer.CONFIRM, request.note())) {
            commands.start(id);
        }
        return views.detail(caller.tenant(), caller.id(), id);
    }

    @PostMapping("/{id}/investigations")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void investigate(Caller caller, @PathVariable UUID id) {
        decisions.investigateAgain(caller, id);
    }
}
