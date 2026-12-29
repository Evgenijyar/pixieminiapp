package ru.pixie.miniapp.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Durable outbox dispatcher that reliably delivers signed {@code onboarding-complete} webhooks
 * from PixieMiniApp to LineFlow ({@code POST /api/webhooks/pixie-miniapp/onboarding-complete}).
 * Defers HTTP dispatch until {@code afterCommit()} and uses {@code FOR UPDATE SKIP LOCKED} leases
 * in the sweeper so concurrent ticks never double-deliver in-flight events.
 */
@Service
public class OnboardingWebhookDispatcher {

    private static final Logger log = LoggerFactory.getLogger(OnboardingWebhookDispatcher.class);
    private static final int MAX_ATTEMPTS = 12;

    private final JdbcTemplate jdbc;
    private final String lineflowBaseUrl;
    private final String webhookSecret;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();
    private volatile Boolean outboxTableExists;

    public OnboardingWebhookDispatcher(
            JdbcTemplate jdbc,
            @Value("${pixie.lineflow.base-url:http://127.0.0.1:8090}") String lineflowBaseUrl,
            @Value("${pixie.lineflow.webhook-secret:}") String webhookSecret
    ) {
        this.jdbc = jdbc;
        this.lineflowBaseUrl = (lineflowBaseUrl == null ? "" : lineflowBaseUrl.trim()).replaceAll("/+$", "");
        this.webhookSecret = webhookSecret == null ? "" : webhookSecret.trim();
    }

    private boolean hasOutboxTable() {
        Boolean v = outboxTableExists;
        if (v == null) {
            Integer cnt = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.tables
                    WHERE table_schema = 'saas' AND table_name = 'onboarding_dispatch_outbox'
                    """, Integer.class);
            v = cnt != null && cnt > 0;
            outboxTableExists = v;
        }
        return v;
    }

    public void enqueueAndDispatchAsync(String eventId, long workspaceId, Map<String, Object> payload) {
        String json;
        try {
            json = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize onboarding webhook payload", e);
        }

        if (!hasOutboxTable()) {
            Runnable fire = () -> Thread.startVirtualThread(() -> sendOnceBestEffort(eventId, json));
            runAfterCommitOrNow(fire);
            return;
        }

        // Insert with an initial 30s lease so the 10s sweeper won't race with the immediate afterCommit dispatch
        Timestamp leaseUntil = Timestamp.from(Instant.now().plusSeconds(30));
        int inserted = jdbc.update("""
                INSERT INTO saas.onboarding_dispatch_outbox (event_id, workspace_id, payload_json, status, attempts, next_retry_at)
                VALUES (?, ?, ?::jsonb, 'PENDING', 0, ?)
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, workspaceId, json, leaseUntil);
        if (inserted == 0) {
            // Event already enqueued/sent (idempotent duplicate)
            return;
        }

        runAfterCommitOrNow(() -> Thread.startVirtualThread(() -> deliverRow(eventId, json, 0)));
    }

    private static void runAfterCommitOrNow(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    @Scheduled(fixedDelay = 10_000L, initialDelay = 15_000L)
    public void sweepPending() {
        if (lineflowBaseUrl.isEmpty() || !hasOutboxTable()) return;
        List<Map<String, Object>> claimed;
        try {
            // Atomically claim due rows with a 60s lease so concurrent sweeps never double-deliver
            claimed = jdbc.queryForList("""
                    UPDATE saas.onboarding_dispatch_outbox
                    SET next_retry_at = clock_timestamp() + INTERVAL '60 seconds'
                    WHERE event_id IN (
                        SELECT event_id
                        FROM saas.onboarding_dispatch_outbox
                        WHERE status = 'PENDING' AND next_retry_at <= clock_timestamp()
                        ORDER BY created_at ASC
                        LIMIT 10
                        FOR UPDATE SKIP LOCKED
                    )
                    RETURNING event_id, payload_json::text AS payload_text, attempts
                    """);
        } catch (Exception ex) {
            log.debug("Onboarding outbox sweep skipped: {}", ex.getMessage());
            return;
        }
        for (Map<String, Object> row : claimed) {
            String eventId = String.valueOf(row.get("event_id"));
            String json = String.valueOf(row.get("payload_text"));
            int attempts = row.get("attempts") instanceof Number n ? n.intValue() : 0;
            deliverRow(eventId, json, attempts);
        }
    }

    private void deliverRow(String eventId, String json, int prevAttempts) {
        if (lineflowBaseUrl.isEmpty()) return;
        int nextAttempt = prevAttempts + 1;
        String url = lineflowBaseUrl + "/api/webhooks/pixie-miniapp/onboarding-complete";
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            if (!webhookSecret.isEmpty()) {
                rb.header("X-Webhook-Secret", webhookSecret);
            }
            HttpResponse<String> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                jdbc.update("""
                        UPDATE saas.onboarding_dispatch_outbox
                        SET status = 'SENT', attempts = ?, sent_at = clock_timestamp(), last_error = NULL
                        WHERE event_id = ?
                        """, nextAttempt, eventId);
                log.info("Delivered onboarding-complete webhook {} to LineFlow (HTTP {})", eventId, resp.statusCode());
                return;
            }
            recordFailure(eventId, nextAttempt, "HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 240));
        } catch (Exception ex) {
            recordFailure(eventId, nextAttempt, ex.getClass().getSimpleName() + ": " + truncate(ex.getMessage(), 240));
        }
    }

    private void recordFailure(String eventId, int attempts, String err) {
        boolean dead = attempts >= MAX_ATTEMPTS;
        long backoffSec = Math.min(300L, 10L * (1L << Math.min(attempts - 1, 5)));
        Timestamp nextRetry = Timestamp.from(Instant.now().plusSeconds(backoffSec));
        try {
            jdbc.update("""
                    UPDATE saas.onboarding_dispatch_outbox
                    SET status = ?, attempts = ?, last_error = ?, next_retry_at = ?
                    WHERE event_id = ?
                    """, dead ? "FAILED" : "PENDING", attempts, err, nextRetry, eventId);
        } catch (Exception ignored) {}
        log.warn("Failed delivering onboarding webhook {} (attempt {}/{}): {}", eventId, attempts, MAX_ATTEMPTS, err);
    }

    private void sendOnceBestEffort(String eventId, String json) {
        if (lineflowBaseUrl.isEmpty()) return;
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(lineflowBaseUrl + "/api/webhooks/pixie-miniapp/onboarding-complete"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            if (!webhookSecret.isEmpty()) {
                rb.header("X-Webhook-Secret", webhookSecret);
            }
            HttpResponse<String> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            log.info("Best-effort onboarding webhook {} -> HTTP {}", eventId, resp.statusCode());
        } catch (Exception ex) {
            log.warn("Best-effort onboarding webhook {} failed: {}", eventId, ex.getMessage());
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
