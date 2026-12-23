// Author: Animesh Kumar Dubey
package com.animesh.treasury;

import static com.animesh.treasury.RiskStub.JSON;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;

/** Stands in for a payment rail. How it behaves depends on the payment's key. */
final class RailStub {
    final HttpServer server;
    final Map<String, String> done = new ConcurrentHashMap<>();
    final Map<String, Integer> silentFor = new ConcurrentHashMap<>();
    final List<JsonNode> received = new CopyOnWriteArrayList<>();
    final List<String> signatures = new CopyOnWriteArrayList<>();
    final Map<String, Integer> tries = new ConcurrentHashMap<>();

    RailStub() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/commands", this::handle);
        server.start();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes());
        signatures.add(exchange.getRequestHeaders().getFirst("X-Signed-At") + "|" + path + "|" + body + "|"
                + exchange.getRequestHeaders().getFirst("X-Signature"));
        if (path.equals("/commands")) {
            command(exchange, JSON.readTree(body));
            return;
        }
        String id = path.split("/")[2];
        if (silentFor.merge(id, -1, Integer::sum) >= 0) {
            RiskStub.answer(exchange, 503, "", "text/plain");
        } else if (path.endsWith("/void")) {
            done.putIfAbsent(id, "VOID");
            state(exchange, id);
        } else if (done.containsKey(id)) {
            state(exchange, id);
        } else {
            RiskStub.answer(exchange, 404, "", "text/plain");
        }
    }

    private void command(HttpExchange exchange, JsonNode command) throws IOException {
        String id = command.get("commandId").asString();
        String key = command.get("paymentKey").asString();
        int attempt = tries.merge(key, 1, Integer::sum);
        received.add(command);
        if (key.contains("refuse")) {
            RiskStub.answer(exchange, 422, "", "text/plain");
        } else if (key.contains("badsign") && attempt == 1) {
            RiskStub.answer(exchange, 401, "", "text/plain");
        } else if (key.contains("lost") && attempt == 1) {
            silentFor.put(id, 1);
            RiskStub.answer(exchange, 503, "", "text/plain");
        } else if (key.contains("odd")) {
            done.put(id, "DONE");
            RiskStub.answer(exchange, 200, "{\"status\":\"SENT\"}", "application/json");
        } else if (key.contains("empty")) {
            done.put(id, "DONE");
            RiskStub.answer(exchange, 200, "{}", "application/json");
        } else if (key.contains("silent")) {
            done.put(id, "DONE");
            silentFor.put(id, key.contains("long") ? 5 : 1);
            RiskStub.answer(exchange, 200, "", "application/json");
        } else {
            done.put(id, "DONE");
            state(exchange, id);
        }
    }

    private void state(HttpExchange exchange, String id) throws IOException {
        RiskStub.answer(exchange, 200, JSON.writeValueAsString(Map.of("status", done.get(id), "reference", "RAIL-" + id.substring(0, 6))),
                "application/json");
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
