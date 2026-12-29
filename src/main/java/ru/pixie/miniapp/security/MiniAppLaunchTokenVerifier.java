package ru.pixie.miniapp.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Verifies HMAC-SHA256 signed launch tokens issued by LineFlow when generating a Telegram WebApp button.
 * Token format: {@code base64url(jsonPayload) + "." + base64url(hmacSha256(secret, base64urlPayload))}.
 * Binds {@code companyId}, {@code lineflowContactId}, {@code telegramUserId}, and {@code tariffCode}
 * so a client cannot tamper with query parameters to access another salon or upgrade tariff for free.
 */
@Service
public class MiniAppLaunchTokenVerifier {

    private static final Logger log = LoggerFactory.getLogger(MiniAppLaunchTokenVerifier.class);

    public record LaunchPayload(
            long companyId,
            Long lineflowContactId,
            long telegramUserId,
            String tariffCode,
            long exp
    ) {}

    private final byte[] secretBytes;
    private final ObjectMapper mapper = new ObjectMapper();

    public MiniAppLaunchTokenVerifier(
            @Value("${pixie.miniapp.launch-secret:}") String launchSecret
    ) {
        String trimmed = launchSecret == null ? "" : launchSecret.trim();
        this.secretBytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (this.secretBytes.length < 16) {
            log.warn("pixie.miniapp.launch-secret is empty or too short (<16 bytes) — signed launch tokens will be rejected");
        }
    }

    public Optional<LaunchPayload> verify(String rawToken) {
        if (rawToken == null || rawToken.isBlank() || secretBytes.length < 16) {
            return Optional.empty();
        }
        String[] parts = rawToken.trim().split("\\.");
        if (parts.length != 2) return Optional.empty();
        try {
            byte[] expectedSig = hmacSha256(secretBytes, parts[0].getBytes(StandardCharsets.UTF_8));
            byte[] actualSig = Base64.getUrlDecoder().decode(parts[1]);
            if (!MessageDigest.isEqual(expectedSig, actualSig)) {
                return Optional.empty();
            }
            byte[] jsonBytes = Base64.getUrlDecoder().decode(parts[0]);
            JsonNode n = mapper.readTree(jsonBytes);
            long cid = n.path("cid").asLong(0);
            long tg = n.path("tg").asLong(0);
            long exp = n.path("exp").asLong(0);
            if (cid <= 0 || tg <= 0 || exp < Instant.now().getEpochSecond()) {
                return Optional.empty();
            }
            Long lfcid = n.has("lfcid") && !n.path("lfcid").isNull() && n.path("lfcid").asLong(0) > 0
                    ? n.path("lfcid").asLong() : null;
            String tariff = n.path("tariff").asText("");
            return Optional.of(new LaunchPayload(cid, lfcid, tg, tariff, exp));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public String sign(long companyId, Long lineflowContactId, long telegramUserId, String tariffCode, long ttlSeconds) {
        if (secretBytes.length < 16) {
            throw new IllegalStateException("launch-secret must be at least 16 bytes");
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("cid", companyId);
            if (lineflowContactId != null && lineflowContactId > 0) {
                body.put("lfcid", lineflowContactId);
            }
            body.put("tg", telegramUserId);
            if (tariffCode != null && !tariffCode.isBlank()) {
                body.put("tariff", tariffCode.trim());
            }
            body.put("exp", Instant.now().getEpochSecond() + Math.max(60L, ttlSeconds));
            String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(body));
            String sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    hmacSha256(secretBytes, payloadB64.getBytes(StandardCharsets.UTF_8)));
            return payloadB64 + "." + sigB64;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign launch token", e);
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }
}
