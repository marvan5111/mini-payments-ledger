package com.marvan.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.http.Context;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class App {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private App() {}

    public static Javalin create(PaymentService service) {
        Javalin app = Javalin.create(cfg -> cfg.showJavalinBanner = false);

        app.post("/payments", ctx -> {
            var result = service.createPayment(ctx.header("Idempotency-Key"),
                    body(ctx, PaymentService.CreatePaymentRequest.class));
            respond(ctx, result.replayed(), paymentJson(result.value()));
        });

        app.get("/payments/{id}", ctx -> ctx.json(paymentJson(service.getPayment(ctx.pathParam("id")))));

        app.post("/refunds", ctx -> {
            var result = service.createRefund(ctx.header("Idempotency-Key"),
                    body(ctx, PaymentService.CreateRefundRequest.class));
            respond(ctx, result.replayed(), result.value());
        });

        app.get("/accounts/{type}/{id}/balance", ctx -> {
            String currency = ctx.queryParam("currency");
            if (currency == null) throw ApiException.badRequest("currency query parameter is required");
            String id = ctx.pathParam("id");
            long balance = switch (ctx.pathParam("type")) {
                case "customer" -> service.customerBalance(id, currency);
                case "merchant" -> service.merchantBalance(id, currency);
                default -> throw ApiException.notFound("account type must be customer or merchant");
            };
            ctx.json(Map.of("account", ctx.pathParam("type") + ":" + id, "currency", currency, "balance", balance));
        });

        app.get("/ledger/check", ctx -> ctx.json(Map.of("balanced", service.ledgerBalanced())));

        app.exception(ApiException.class, (e, ctx) -> ctx.status(e.status())
                .json(Map.of("error", Map.of("code", e.code(), "message", e.getMessage()))));
        app.exception(Exception.class, (e, ctx) -> ctx.status(500)
                .json(Map.of("error", Map.of("code", "internal_error", "message", "Unexpected error."))));
        return app;
    }

    private static <T> T body(Context ctx, Class<T> type) {
        try {
            return ctx.bodyAsClass(type);
        } catch (Exception e) {
            throw ApiException.badRequest("Request body is not valid JSON for this endpoint.");
        }
    }

    private static void respond(Context ctx, boolean replayed, Object body) {
        ctx.status(replayed ? 200 : 201);
        if (replayed) ctx.header("Idempotent-Replayed", "true");
        ctx.json(body);
    }

    private static Map<String, Object> paymentJson(PaymentService.Payment p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.id());
        m.put("customerId", p.customerId());
        m.put("merchantId", p.merchantId());
        m.put("amount", p.amount());
        m.put("currency", p.currency());
        m.put("refunded", p.refunded());
        m.put("status", p.status());
        m.put("created", p.created());
        return m;
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "7070"));
        String webhookUrl = System.getenv("WEBHOOK_URL");
        String webhookSecret = System.getenv().getOrDefault("WEBHOOK_SECRET", "whsec_dev_only");

        PaymentService service;
        if (webhookUrl == null || webhookUrl.isBlank()) {
            service = new PaymentService(new Ledger());
        } else {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            WebhookDispatcher dispatcher = new WebhookDispatcher(
                    (url, body, headers) -> {
                        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                                .timeout(Duration.ofSeconds(5))
                                .POST(HttpRequest.BodyPublishers.ofString(body));
                        headers.forEach(rb::header);
                        try {
                            return client.send(rb.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException(e);
                        }
                    },
                    webhookSecret, 5, 500, ms -> {
                        try {
                            Thread.sleep(ms);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
            ExecutorService pool = Executors.newFixedThreadPool(4);
            service = new PaymentService(new Ledger(), (type, data) -> pool.submit(() -> {
                try {
                    String payload = MAPPER.writeValueAsString(Map.of("type", type, "data", data));
                    dispatcher.deliver(webhookUrl, payload, Instant.now().getEpochSecond());
                } catch (IOException e) {
                    // serialisation failure: nothing to deliver
                }
            }));
        }
        create(service).start(port);
    }
}
