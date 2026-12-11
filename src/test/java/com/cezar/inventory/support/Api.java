package com.cezar.inventory.support;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Cliente HTTP de verdade (java.net.http): os testes passam pelo Tomcat, pelo JSON e pelo handler de erros. */
public class Api {

    public record Response(int status, JsonNode body, HttpResponse<String> raw) {
        public String code() {
            return body.path("code").asString();
        }

        public UUID id() {
            return UUID.fromString(body.path("id").asString());
        }
    }

    private final HttpClient http = HttpClient.newBuilder().build();
    private final JsonMapper json;
    private final String base;

    public Api(int port, JsonMapper json) {
        this.base = "http://localhost:" + port;
        this.json = json;
    }

    public Response get(String path) {
        return send(HttpRequest.newBuilder(URI.create(base + path)).GET(), null);
    }

    public Response post(String path, Object body) {
        return post(path, body, Map.of());
    }

    public Response post(String path, Object body, Map<String, String> headers) {
        var builder = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json");
        headers.forEach(builder::header);
        String payload = body == null ? "" : body instanceof String s ? s : json.writeValueAsString(body);
        return send(builder.POST(HttpRequest.BodyPublishers.ofString(payload)), payload);
    }

    // ---- atalhos usados em vários testes ----

    public UUID createProduct(int quantity) {
        Response r = post("/products", Map.of("sku", "SKU-" + UUID.randomUUID(), "name", "Produto de teste", "initialQuantity", quantity));
        if (r.status() != 201) {
            throw new IllegalStateException("Falhou ao criar produto: " + r.raw().body());
        }
        return r.id();
    }

    public Response reserve(UUID productId, int quantity) {
        return post("/reservations", Map.of("productId", productId, "quantity", quantity));
    }

    public Response reserve(UUID productId, int quantity, String idempotencyKey) {
        return post("/reservations", Map.of("productId", productId, "quantity", quantity), Map.of("Idempotency-Key", idempotencyKey));
    }

    public JsonNode product(UUID id) {
        return get("/products/" + id).body();
    }

    private Response send(HttpRequest.Builder request, String ignored) {
        try {
            HttpResponse<String> r = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode body = r.body().isBlank() ? json.createObjectNode() : json.readTree(r.body());
            return new Response(r.statusCode(), body, r);
        } catch (IOException e) {
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }
}
