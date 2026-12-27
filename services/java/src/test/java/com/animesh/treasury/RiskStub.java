// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Stands in for the risk service. The score of a payment is in its amount: 100.92 scores 0.92. */
final class RiskStub {
    static final ObjectMapper JSON = JsonMapper.builder().build();
    final HttpServer server;
    final List<String> authorizations = new CopyOnWriteArrayList<>();
    final List<JsonNode> scenarios = new CopyOnWriteArrayList<>();
    final List<JsonNode> forecasts = new CopyOnWriteArrayList<>();
    final List<JsonNode> decisions = new CopyOnWriteArrayList<>();
    volatile int broken; // an HTTP status that every call gets, or 0
    volatile boolean empty;
    volatile String tooLittleHistory; // a currency that gets no forecast
    volatile Runnable whileScoring = () -> { };

    RiskStub() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        on("/v1/scores", body -> scores(body));
        on("/v1/forecasts", body -> {
            forecasts.add(body);
            List<Object> all = new ArrayList<>();
            for (JsonNode series : body.get("series")) {
                if (series.get("currency").asString().equals(tooLittleHistory)) {
                    continue;
                }
                List<Object> days = new ArrayList<>();
                for (int i = 1; i <= 7; i++) {
                    double balance = series.get("balance").asDouble();
                    days.add(Map.of("day", LocalDate.parse(body.get("from").asString()).plusDays(i).toString(),
                            "low", balance - 100 * i, "middle", balance, "high", balance + 100 * i));
                }
                all.add(Map.of("currency", series.get("currency").asString(), "modelVersion", "liquidity:1", "days", days));
            }
            return Map.of("forecasts", all);
        });
        on("/v1/scenarios", body -> {
            scenarios.add(body);
            return Map.of("lowestHeadroomEur", -5, "advice", "Bring in 5 EUR by day 2");
        });
        server.createContext("/v1/models", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/versions/9/decisions")) {
                answer(exchange, 409, "{\"detail\":\"Another person has to approve this version\"}", "application/problem+json");
            } else if (path.endsWith("/versions/8/decisions")) {
                answer(exchange, 404, "", "text/plain");
            } else {
                if (exchange.getRequestMethod().equals("POST")) {
                    decisions.add(JSON.readTree(exchange.getRequestBody().readAllBytes()));
                }
                reply(exchange, Map.of("path", path));
            }
        });
        server.createContext("/v1/reports/held-payments", exchange -> reply(exchange, Map.of("rows", List.of(
                Map.of("day", "2026-12-01", "rail", "SWIFT", "currency", "EUR", "held", 2, "amountEur", 12.5),
                Map.of("day", "=1+1", "rail", "a,\"b\"", "currency", "-x")), "query", exchange.getRequestURI().getQuery())));
        server.start();
    }

    private Object scores(JsonNode body) {
        whileScoring.run();
        List<Object> scores = new ArrayList<>();
        for (JsonNode payment : body.get("payments")) {
            double score = payment.get("amount").decimalValue().remainder(java.math.BigDecimal.ONE).doubleValue();
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", payment.get("id").asString());
            one.put("score", score);
            one.put("complete", !payment.get("accountId").asString().startsWith("NO-HISTORY"));
            one.put("reasons", List.of(Map.of("code", "NEW_BENEFICIARY", "text", "First payment to this account", "weight", 1.2)));
            one.put("inputs", Map.of("newBeneficiary", 1));
            scores.add(one);
        }
        return Map.of("modelVersion", "payment-risk:3", "scores", scores);
    }

    interface Handler {
        Object answer(JsonNode body) throws IOException;
    }

    private void on(String path, Handler handler) {
        server.createContext(path, exchange -> {
            JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
            reply(exchange, handler.answer(body));
        });
    }

    private void reply(HttpExchange exchange, Object body) throws IOException {
        authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
        if (broken != 0) {
            answer(exchange, broken, "{}", "application/json");
        } else {
            answer(exchange, 200, empty ? "{}" : JSON.writeValueAsString(body), "application/json");
        }
    }

    static void answer(HttpExchange exchange, int status, String body, String type) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (exchange) {
            exchange.getResponseBody().write(bytes);
        }
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
