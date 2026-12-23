// Author: Animesh Kumar Dubey
package com.animesh.treasury.liquidity;

import com.animesh.treasury.liquidity.Scenarios.Run;
import com.animesh.treasury.security.Caller;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class LiquidityController {
    private final Liquidity liquidity;
    private final Scenarios scenarios;

    public LiquidityController(Liquidity liquidity, Scenarios scenarios) {
        this.liquidity = liquidity;
        this.scenarios = scenarios;
    }

    @GetMapping("/liquidity")
    Liquidity.View liquidity(Caller caller) {
        return liquidity.view(caller.tenant());
    }

    @GetMapping("/scenarios")
    List<Run> recent(Caller caller) {
        return scenarios.recent(caller.tenant());
    }

    @PostMapping("/scenarios")
    @ResponseStatus(HttpStatus.CREATED)
    Run run(Caller caller, @Valid @RequestBody Scenarios.Request request) {
        return scenarios.run(caller, request);
    }
}
