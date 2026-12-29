package ru.pixie.miniapp;

import org.junit.jupiter.api.Test;
import ru.pixie.miniapp.security.MiniAppLaunchTokenVerifier;
import ru.pixie.miniapp.security.TelegramInitDataVerifier;
import ru.pixie.miniapp.security.TelegramInitDataVerifier.MiniAppPrincipal;
import ru.pixie.miniapp.service.MiniAppService;

import static org.junit.jupiter.api.Assertions.*;

class MiniAppLaunchAndPlansTest {

    @Test
    void verifiesSignedLaunchTokenAndRejectsTampering() {
        String secret = "super-secret-miniapp-launch-key-32-bytes";
        MiniAppLaunchTokenVerifier verifier = new MiniAppLaunchTokenVerifier(secret);

        String token = verifier.sign(302904L, 42L, 555111222L, "rhythm", 3600L);
        var parsed = verifier.verify(token);
        assertTrue(parsed.isPresent());
        assertEquals(302904L, parsed.get().companyId());
        assertEquals(42L, parsed.get().lineflowContactId());
        assertEquals(555111222L, parsed.get().telegramUserId());
        assertEquals("rhythm", parsed.get().tariffCode());

        // Tampered signature must fail
        String tampered = token.substring(0, token.length() - 2) + "xx";
        assertTrue(verifier.verify(tampered).isEmpty());

        // Different secret must fail
        MiniAppLaunchTokenVerifier wrongVerifier = new MiniAppLaunchTokenVerifier("another-completely-different-secret-key");
        assertTrue(wrongVerifier.verify(token).isEmpty());
    }

    @Test
    void syncsTariffLimitsAndTimezonesAndPreservesTelegramIdInJwt() {
        assertEquals(3, MiniAppService.resolvePlan("pulse").compLimit());
        assertEquals(5, MiniAppService.resolvePlan("pulse").servicesLimit());
        assertFalse(MiniAppService.resolvePlan("pulse").isDaily());

        assertEquals(5, MiniAppService.resolvePlan("rhythm").compLimit());
        assertEquals(10, MiniAppService.resolvePlan("rhythm").servicesLimit());
        assertFalse(MiniAppService.resolvePlan("rhythm").isDaily());

        assertEquals(10, MiniAppService.resolvePlan("horizon").compLimit());
        assertEquals(25, MiniAppService.resolvePlan("horizon").servicesLimit());
        assertTrue(MiniAppService.resolvePlan("horizon").isDaily());

        assertEquals("Europe/Moscow", MiniAppService.guessTimezoneForCity("краснодар"));
        assertEquals("Asia/Yekaterinburg", MiniAppService.guessTimezoneForCity("Екатеринбург"));
        assertEquals("Asia/Vladivostok", MiniAppService.guessTimezoneForCity("Владивосток"));
        assertEquals("Europe/Moscow", MiniAppService.normalizeTimezone("Invalid/Zone"));
        assertEquals("Asia/Krasnoyarsk", MiniAppService.normalizeTimezone("Asia/Krasnoyarsk"));

        TelegramInitDataVerifier v = new TelegramInitDataVerifier("0123456789abcdef0123456789abcdef", "999:TOK");
        String jwt = v.issueJwt(new MiniAppPrincipal(1L, 2L, 302904L, "Malina", "elena", 555111222L));
        var decoded = v.verifyJwt(jwt);
        assertTrue(decoded.isPresent());
        assertEquals(555111222L, decoded.get().telegramUserId());
    }
}
