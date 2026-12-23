// Author: Animesh Kumar Dubey
package com.animesh.treasury.overview;

import com.animesh.treasury.intelligence.RiskService;
import com.animesh.treasury.security.Caller;
import java.time.YearMonth;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** The monthly report on held payments, built from the analytics store. */
@RestController
@RequestMapping("/api/v1/reports/held-payments")
public class ReportController {
    static final List<String> COLUMNS = List.of("day", "rail", "currency", "held", "released", "rejected", "expired",
            "refused", "stillOpen", "amountEur", "medianMinutesToDecide");
    private final RiskService risk;

    public ReportController(RiskService risk) {
        this.risk = risk;
    }

    @GetMapping
    JsonNode report(Caller caller, @RequestParam YearMonth month) {
        return risk.heldPayments(caller.tenant(), month.atDay(1), month.atEndOfMonth());
    }

    @GetMapping(path = "/file", produces = "text/csv")
    ResponseEntity<String> file(Caller caller, @RequestParam YearMonth month) {
        String rows = report(caller, month).path("rows").valueStream()
                .map(row -> COLUMNS.stream().map(column -> cell(row.path(column).asString("")))
                        .collect(Collectors.joining(",")) + "\r\n").collect(Collectors.joining());
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=held-payments-" + month + ".csv")
                .body(String.join(",", COLUMNS) + "\r\n" + rows);
    }

    /** Quoted, and never the start of a formula when a spreadsheet opens the file. */
    static String cell(String value) {
        String safe = value.matches("(?s)[=+@\t\r].*|-[^0-9].*") ? "'" + value : value;
        return safe.matches("[A-Za-z0-9 .:_-]*") ? safe : '"' + safe.replace("\"", "\"\"") + '"';
    }
}
