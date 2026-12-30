package ru.pixie.miniapp;

import org.junit.jupiter.api.Test;
import ru.pixie.miniapp.security.TelegramInitDataVerifier;
import ru.pixie.miniapp.security.TelegramInitDataVerifier.MiniAppPrincipal;
import ru.pixie.miniapp.service.MiniAppService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class TelegramInitDataVerifierTest {

    @Test
    void verifiesOfficialTelegramWebAppInitDataAndJwt() throws Exception {
        String botToken = "999999:TEST_MINIAPP_TOKEN";
        TelegramInitDataVerifier v = new TelegramInitDataVerifier("0123456789abcdef0123456789abcdef", botToken);

        String authDate = String.valueOf(Instant.now().getEpochSecond());
        String userJson = "{\"id\":555111,\"first_name\":\"Елена\",\"username\":\"elena_krd\"}";
        String checkString = "auth_date=" + authDate + "\nstart_param=salon_302904\nuser=" + userJson;

        Mac m1 = Mac.getInstance("HmacSHA256");
        m1.init(new SecretKeySpec("WebAppData".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] secretKey = m1.doFinal(botToken.getBytes(StandardCharsets.UTF_8));

        Mac m2 = Mac.getInstance("HmacSHA256");
        m2.init(new SecretKeySpec(secretKey, "HmacSHA256"));
        byte[] digest = m2.doFinal(checkString.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format("%02x", b));

        String raw = "auth_date=" + authDate
                + "&start_param=salon_302904"
                + "&user=" + URLEncoder.encode(userJson, StandardCharsets.UTF_8)
                + "&hash=" + hex;

        var verified = v.verifyInitData(raw);
        assertTrue(verified.isPresent());
        assertEquals(555111L, verified.get().telegramId());
        assertEquals("salon_302904", verified.get().startParam());

        String tok = v.issueJwt(new MiniAppPrincipal(1, 2, 302904, "Malina_epill", "elena_krd"));
        assertTrue(v.verifyJwt(tok).isPresent());
        assertEquals("Пульс", MiniAppService.resolvePlan("pulse").nameRu());
        assertEquals("Ритм", MiniAppService.resolvePlan("rhythm").nameRu());
        assertEquals("Горизонт", MiniAppService.resolvePlan("horizon").nameRu());
    }

    @Test
    void rejectsCrossServiceIssuerAndInvalidIds() throws Exception {
        String secret = "0123456789abcdef0123456789abcdef";
        TelegramInitDataVerifier v = new TelegramInitDataVerifier(secret, "999999:TEST_MINIAPP_TOKEN");

        // Token signed with same secret but issuer = "pixie-app" must be rejected by MiniApp
        long exp = Instant.now().getEpochSecond() + 3600;
        String hdr = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payCross = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"iss\":\"pixie-app\",\"uid\":1,\"wid\":2,\"cid\":302904,\"exp\":" + exp + "}")
                        .getBytes(StandardCharsets.UTF_8));
        String sigCross = hmac(hdr + "." + payCross, secret);
        assertTrue(v.verifyJwt(hdr + "." + payCross + "." + sigCross).isEmpty());

        // Token with uid <= 0 must be rejected
        String payBadUid = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"iss\":\"pixie-miniapp\",\"uid\":0,\"wid\":2,\"cid\":302904,\"exp\":" + exp + "}")
                        .getBytes(StandardCharsets.UTF_8));
        String sigBadUid = hmac(hdr + "." + payBadUid, secret);
        assertTrue(v.verifyJwt(hdr + "." + payBadUid + "." + sigBadUid).isEmpty());

        // Strict plan lookup rejects unknown tariff code
        assertNull(MiniAppService.findExactPlan("unknown_plan"));
        assertNotNull(MiniAppService.findExactPlan("rhythm"));
    }

    private static String hmac(String data, String secret) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(m.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }
}
