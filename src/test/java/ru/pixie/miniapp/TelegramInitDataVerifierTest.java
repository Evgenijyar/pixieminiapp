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
}
