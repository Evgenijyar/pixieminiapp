package ru.pixie.miniapp.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Thin HTTP client delegating workspace service matching to the Single Matching Authority in PixieCore
 * ({@code POST /api/integration/v1/workspaces/{workspaceId}/rematch}).
 * <p>
 * Coalesces concurrent rematch requests per workspace (single-flight) and degrades gracefully if PixieCore
 * is temporarily unreachable (leaving {@code saas.workspaces.rematch_needed = true} for PixieCore's sweeper).
 */
@Service
public class PixieCoreMatchingClient {

    private static final Logger log = LoggerFactory.getLogger(PixieCoreMatchingClient.class);

    private final String coreBaseUrl;
    private final String integrationApiKey;
    private final HttpClient httpClient;
    private final ConcurrentHashMap<String, CompletableFuture<Boolean>> inFlight = new ConcurrentHashMap<>();

    public PixieCoreMatchingClient(
            @Value("${pixie.core.base-url:http://127.0.0.1:8080}") String coreBaseUrl,
            @Value("${pixie.integration.api-key:}") String integrationApiKey
    ) {
        this.coreBaseUrl = (coreBaseUrl == null ? "" : coreBaseUrl.trim()).replaceAll("/+$", "");
        this.integrationApiKey = integrationApiKey == null ? "" : integrationApiKey.trim();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    /**
     * Requests synchronous materialization of {@code saas.workspace_service_ranks} and {@code AUTO} rows
     * in {@code saas.anchor_pairs} from PixieCore. MUST be called OUTSIDE any open write transaction
     * holding a lock on {@code saas.workspaces}.
     */
    public boolean requestRematch(long workspaceId, boolean reseedServices) {
        if (workspaceId <= 0 || coreBaseUrl.isBlank()) return false;
        String key = workspaceId + ":" + reseedServices;
        CompletableFuture<Boolean> promise = new CompletableFuture<>();
        CompletableFuture<Boolean> existing = inFlight.putIfAbsent(key, promise);
        if (existing != null) {
            try {
                return Boolean.TRUE.equals(existing.get(8, TimeUnit.SECONDS));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception ignored) {
                return false;
            }
        }
        try {
            boolean ok = doRematchCall(workspaceId, reseedServices);
            promise.complete(ok);
            return ok;
        } catch (Throwable t) {
            promise.complete(false);
            return false;
        } finally {
            inFlight.remove(key, promise);
        }
    }

    private boolean doRematchCall(long workspaceId, boolean reseedServices) {
        try {
            String url = coreBaseUrl + "/api/integration/v1/workspaces/" + workspaceId + "/rematch";
            String body = "{\"reseedServices\":" + reseedServices + "}";
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(6))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (!integrationApiKey.isEmpty()) {
                rb.header("X-Pixie-Api-Key", integrationApiKey);
            }
            HttpResponse<String> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                return true;
            }
            log.warn("PixieCore rematch returned HTTP {} for workspace={}", resp.statusCode(), workspaceId);
            return false;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception ex) {
            log.warn("PixieCore rematch unreachable for workspace={} (will be picked up by background sweeper): {}",
                    workspaceId, ex.getMessage());
            return false;
        }
    }

    @PreDestroy
    void shutdown() {
        try {
            httpClient.close();
        } catch (Exception ignored) {}
    }
}
