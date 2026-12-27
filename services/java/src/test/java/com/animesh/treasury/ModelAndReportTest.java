// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

class ModelAndReportTest extends Platform {
    @DynamicPropertySource
    static void own(DynamicPropertyRegistry registry) {
        database(registry, "models");
    }

    @Test
    void aModelNeedsAnApproverAndEveryDecisionIsRecorded() throws Exception {
        mvc.perform(get("/api/v1/models").with(as("vera", "VIEWER"))).andExpect(status().isOk());
        Map<String, String> approve = Map.of("decision", "APPROVE", "note", "Better on every measure");
        String path = "/api/v1/models/payment-risk/versions/";
        postAs(as("vera", "VIEWER"), path + "4/decisions", approve).andExpect(status().isForbidden());
        postAs(as("mona", "MODEL_APPROVER"), path + "4/decisions", approve).andExpect(status().isOk());
        JsonNode sent = RISK.decisions.getLast();
        assertThat(sent.get("approve").asBoolean()).isTrue();
        assertThat(sent.get("by").asString()).isEqualTo("mona");
        postAs(as("mona", "MODEL_APPROVER"), path + "9/decisions", Map.of("decision", "REJECT", "note", "0123456789"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Another person has to approve this version"));
        postAs(as("mona", "MODEL_APPROVER"), path + "8/decisions", approve).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("The risk service refused this request"));
        assertThat(auditCount("model.decision")).isEqualTo(3);
        assertThat(auditCount("model.decision.failed")).isEqualTo(2);
        postAs(as("ravi", "RISK_OFFICER"), "/api/v1/models/payment-risk/training-runs", Map.of()).andExpect(status().isAccepted());
        assertThat(auditCount("model.training")).isEqualTo(1);
        for (int refusal : new int[] {401, 403}) {
            RISK.broken = refusal; // our own sign-in is wrong, not the person's
            mvc.perform(get("/api/v1/models").with(as("vera", "VIEWER"))).andExpect(status().isBadGateway());
        }
    }

    @Test
    void theMonthlyReportIsAFileToo() throws Exception {
        JsonNode report = read(as("otto", "AUDITOR"), "/api/v1/reports/held-payments?month=2026-12");
        assertThat(report.get("query").asString()).isEqualTo("tenant=" + company + "&from=2026-12-01&to=2026-12-31");
        String file = mvc.perform(get("/api/v1/reports/held-payments/file?month=2026-12").with(as("otto", "AUDITOR")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=held-payments-2026-12.csv"))
                .andReturn().getResponse().getContentAsString();
        assertThat(file.split("\r\n")).containsExactly(
                "day,rail,currency,held,released,rejected,expired,refused,stillOpen,amountEur,medianMinutesToDecide",
                "2026-12-01,SWIFT,EUR,2,,,,,,12.5,", "\"'=1+1\",\"a,\"\"b\"\"\",\"'-x\",,,,,,,,");
        mvc.perform(get("/api/v1/reports/held-payments?month=x").with(as("otto", "AUDITOR"))).andExpect(status().isBadRequest());
    }

    @Test
    void reportsThatFailDoNotCloseTheModelsPage() throws Exception {
        RISK.broken = 503;
        for (int i = 0; i < 12; i++) {
            mvc.perform(get("/api/v1/reports/held-payments?month=2026-12").with(as("otto", "AUDITOR")))
                    .andExpect(status().isServiceUnavailable());
        }
        RISK.broken = 0;
        mvc.perform(get("/api/v1/models").with(as("vera", "VIEWER"))).andExpect(status().isOk());
    }
}
