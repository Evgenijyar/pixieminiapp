package ru.pixie.miniapp.security;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

@Service
public class TelegramInitDataVerifier {

    public record MiniAppPrincipal(
            long userId,
            long workspaceId,
            long companyId,
            String displayName,
            String tgUsername,
            Long telegramUserId
    ) {
        public MiniAppPrincipal(long userId, long workspaceId, long companyId, String displayName, String tgUsername) {
            this(userId, workspaceId, companyId, displayName, tgUsername, null);
        }
    }
    public record VerifiedTelegramUser(long telegramId, String fullName, String username, String startParam) {}

    private static final Logger log = LoggerFactory.getLogger(TelegramInitDataVerifier.class);
    public static final String JWT_ISSUER = "pixie-miniapp";
    private final byte[] jwtSecret;
    private final String botToken;
    private final ObjectMapper mapper = new ObjectMapper();

    public TelegramInitDataVerifier(
            @Value("${pixie.auth.jwt-secret:}") String configuredSecret,
            @Value("${pixie.telegram.bot-token:}") String botToken
    ) {
        if (configuredSecret != null && configuredSecret.trim().length() >= 32) {
            this.jwtSecret = configuredSecret.trim().getBytes(StandardCharsets.UTF_8);
        } else {
            byte[] rnd = new byte[32];
            new SecureRandom().nextBytes(rnd);
            this.jwtSecret = rnd;
            log.warn("pixie.auth.jwt-secret not configured or < 32 chars — using ephemeral HS256 key for Mini App (set JWT_SECRET in production!)");
        }
        this.botToken = botToken == null ? "" : botToken.trim();
    }

    /**
     * Verifies Telegram WebApp initData per official spec:
     * secret_key = HMAC_SHA256("WebAppData", bot_token), hash = hex(HMAC_SHA256(secret_key, data_check_string)).
     */
    public Optional<VerifiedTelegramUser> verifyInitData(String rawInitData) {
        if (rawInitData == null || rawInitData.isBlank() || botToken.isEmpty()) return Optional.empty();
        try {
            Map<String, String> params = new TreeMap<>();
            String hash = null;
            for (String pair : rawInitData.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                if ("hash".equals(k)) hash = v;
                else params.put(k, v);
            }
            if (hash == null || hash.isBlank()) return Optional.empty();
            long authDate = Long.parseLong(params.getOrDefault("auth_date", "0"));
            if (Math.abs(Instant.now().getEpochSecond() - authDate) > 3600L) return Optional.empty();

            StringBuilder checkStr = new StringBuilder();
            boolean first = true;
            for (var e : params.entrySet()) {
                if (!first) checkStr.append('\n');
                checkStr.append(e.getKey()).append('=').append(e.getValue());
                first = false;
            }
            byte[] secretKey = hmacSha256("WebAppData".getBytes(StandardCharsets.UTF_8), botToken.getBytes(StandardCharsets.UTF_8));
            String computed = toHex(hmacSha256(secretKey, checkStr.toString().getBytes(StandardCharsets.UTF_8)));
            if (!MessageDigest.isEqual(computed.getBytes(StandardCharsets.US_ASCII), hash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII))) {
                return Optional.empty();
            }
            JsonNode userNode = mapper.readTree(params.getOrDefault("user", "{}"));
            long tgId = userNode.path("id").asLong(0);
            if (tgId <= 0) return Optional.empty();
            String fn = userNode.path("first_name").asText("");
            String ln = userNode.path("last_name").asText("");
            String un = userNode.path("username").asText("");
            String fullName = (fn + " " + ln).trim();
            return Optional.of(new VerifiedTelegramUser(tgId, fullName.isEmpty() ? un : fullName, un, params.getOrDefault("start_param", "")));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public String issueJwt(MiniAppPrincipal p) {
        try {
            long now = Instant.now().getEpochSecond();
            String h = b64(mapper.writeValueAsBytes(Map.of("alg", "HS256", "typ", "JWT")));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("iss", JWT_ISSUER);
            body.put("uid", p.userId());
            body.put("wid", p.workspaceId());
            body.put("cid", p.companyId());
            body.put("name", p.displayName());
            body.put("tg", p.tgUsername());
            if (p.telegramUserId() != null && p.telegramUserId() > 0) {
                body.put("tgid", p.telegramUserId());
            }
            body.put("iat", now);
            body.put("exp", now + 7200L);
            String pl = b64(mapper.writeValueAsBytes(body));
            String sig = b64(hmacSha256(jwtSecret, (h + "." + pl).getBytes(StandardCharsets.UTF_8)));
            return h + "." + pl + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException("JWT sign error", e);
        }
    }

    public Optional<MiniAppPrincipal> verifyJwt(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        String[] parts = token.split("\\.");
        if (parts.length != 3) return Optional.empty();
        try {
            byte[] expected = hmacSha256(jwtSecret, (parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
            if (!MessageDigest.isEqual(expected, Base64.getUrlDecoder().decode(parts[2]))) return Optional.empty();
            JsonNode hdr = mapper.readTree(Base64.getUrlDecoder().decode(parts[0]));
            if (!"HS256".equals(hdr.path("alg").asText(""))) return Optional.empty();
            JsonNode n = mapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
            String iss = n.path("iss").asText("");
            if (!iss.isEmpty() && !JWT_ISSUER.equals(iss)) return Optional.empty();
            if (n.path("exp").asLong(0) < Instant.now().getEpochSecond()) return Optional.empty();
            long uid = n.path("uid").asLong(0);
            long wid = n.path("wid").asLong(0);
            long cid = n.path("cid").asLong(0);
            if (uid <= 0 || wid <= 0 || cid <= 0) return Optional.empty();
            Long tgid = n.has("tgid") && !n.path("tgid").isNull() && n.path("tgid").asLong(0) > 0
                    ? n.path("tgid").asLong() : null;
            return Optional.of(new MiniAppPrincipal(
                    uid, wid, cid,
                    n.path("name").asText(""), n.path("tg").asText(""), tgid
            ));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Issues a short-lived (5-minute) HS256-signed download token scoped strictly to {@code workspaceId},
     * enabling native Telegram WebView downloads via {@code tg.downloadFile} / {@code tg.openLink}.
     */
    public String issueDownloadToken(long workspaceId) {
        if (workspaceId <= 0) throw new IllegalArgumentException("Invalid workspaceId");
        try {
            long exp = Instant.now().getEpochSecond() + 300L;
            String payload = "dl:" + workspaceId + ":" + exp;
            String pl = b64(payload.getBytes(StandardCharsets.UTF_8));
            String sig = b64(hmacSha256(jwtSecret, pl.getBytes(StandardCharsets.UTF_8)));
            return pl + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException("Download token sign error", e);
        }
    }

    public Optional<Long> verifyDownloadToken(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        String[] parts = token.trim().split("\\.");
        if (parts.length != 2) return Optional.empty();
        try {
            byte[] expected = hmacSha256(jwtSecret, parts[0].getBytes(StandardCharsets.UTF_8));
            byte[] actual = Base64.getUrlDecoder().decode(parts[1]);
            if (!MessageDigest.isEqual(expected, actual)) return Optional.empty();
            String decoded = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            String[] segs = decoded.split(":");
            if (segs.length != 3 || !"dl".equals(segs[0])) return Optional.empty();
            long wid = Long.parseLong(segs[1]);
            long exp = Long.parseLong(segs[2]);
            if (wid <= 0 || exp < Instant.now().getEpochSecond()) return Optional.empty();
            return Optional.of(wid);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
