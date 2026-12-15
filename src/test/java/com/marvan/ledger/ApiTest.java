package com.marvan.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** End-to-end tests over real HTTP on an ephemeral port. */
class ApiTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private Javalin app;
    private String base;

    @BeforeEach
    void start() {
        app = App.create(new PaymentService(new Ledger())).start(0);
        base = "http://localhost:" + app.port();
    }

    @AfterEach
    void stop() {
        app.stop();
    }

    private HttpResponse<String> post(String path, String key, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (key != null) b.header("Idempotency-Key", key);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static final String PAYMENT = "{\"customerId\":\"cus_1\",\"merchantId\":\"mer_1\","
            + "\"amount\":2500,\"currency\":\"USD\"}";

    @Test
    void createReplayAndRefundOverHttp() throws Exception {
        var first = post("/payments", "key-1", PAYMENT);
        assertEquals(201, first.statusCode());
        JsonNode created = MAPPER.readTree(first.body());
        String id = created.get("id").asText();
        assertEquals("succeeded", created.get("status").asText());

        var replay = post("/payments", "key-1", PAYMENT);
        assertEquals(200, replay.statusCode());
        assertEquals("true", replay.headers().firstValue("Idempotent-Replayed").orElse(""));
        assertEquals(id, MAPPER.readTree(replay.body()).get("id").asText());

        var refund = post("/refunds", "rkey-1", "{\"paymentId\":\"" + id + "\",\"amount\":1000}");
        assertEquals(201, refund.statusCode());

        JsonNode payment = MAPPER.readTree(get("/payments/" + id).body());
        assertEquals("partially_refunded", payment.get("status").asText());
        assertEquals(1000, payment.get("refunded").asLong());

        JsonNode bal = MAPPER.readTree(get("/accounts/merchant/mer_1/balance?currency=USD").body());
        assertEquals(1500, bal.get("balance").asLong());
        assertTrue(MAPPER.readTree(get("/ledger/check").body()).get("balanced").asBoolean());
    }

    @Test
    void errorsHaveCorrectStatusAndShape() throws Exception {
        assertEquals(400, post("/payments", null, PAYMENT).statusCode());          // no key
        assertEquals(400, post("/payments", "k", "not json").statusCode());        // bad JSON
        assertEquals(404, get("/payments/pay_missing").statusCode());

        post("/payments", "k2", PAYMENT);
        var conflict = post("/payments", "k2", PAYMENT.replace("2500", "9999"));
        assertEquals(409, conflict.statusCode());
        assertEquals("idempotency_key_reused",
                MAPPER.readTree(conflict.body()).get("error").get("code").asText());

        String id = MAPPER.readTree(post("/payments", "k3", PAYMENT).body()).get("id").asText();
        var over = post("/refunds", "rk", "{\"paymentId\":\"" + id + "\",\"amount\":999999}");
        assertEquals(422, over.statusCode());
    }
}
