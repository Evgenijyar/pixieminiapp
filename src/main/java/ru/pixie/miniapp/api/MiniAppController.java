package ru.pixie.miniapp.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.pixie.miniapp.security.MiniAppLaunchTokenVerifier;
import ru.pixie.miniapp.security.TelegramInitDataVerifier;
import ru.pixie.miniapp.security.TelegramInitDataVerifier.MiniAppPrincipal;
import ru.pixie.miniapp.service.MiniAppService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/miniapp")
public class MiniAppController {

    public record TelegramAuthReq(String initData, String launchToken) {}
    public record DevAuthReq(Long companyId, String tariffCode) {}
    public record SaveCompsReq(List<Long> companyIds) {}
    public record SaveSvcsReq(List<Long> serviceIds, List<String> canonicalCodes) {}
    public record SaveScheduleReq(Integer reportDayOfWeek, Integer reportHour, String timezone) {}
    public record TariffReq(String tariffCode) {}
    public record TestResetReq(Long companyId, Long telegramChatId) {}

    private final TelegramInitDataVerifier verifier;
    private final MiniAppLaunchTokenVerifier launchVerifier;
    private final MiniAppService service;
    private final boolean devMode;
    private final String publicMiniAppBaseUrl;
    private final String internalWebhookSecret;

    public MiniAppController(
            TelegramInitDataVerifier verifier,
            MiniAppLaunchTokenVerifier launchVerifier,
            MiniAppService service,
            @Value("${pixie.miniapp.dev-mode:true}") boolean devMode,
            @Value("${pixie.miniapp.public-url:${PIXIE_MINIAPP_URL:http://127.0.0.1:8083/miniapp}}") String publicMiniAppBaseUrl,
            @Value("${pixie.lineflow.webhook-secret:}") String internalWebhookSecret
    ) {
        this.verifier = verifier;
        this.launchVerifier = launchVerifier;
        this.service = service;
        this.devMode = devMode;
        this.publicMiniAppBaseUrl = (publicMiniAppBaseUrl == null ? "http://127.0.0.1:8083/miniapp" : publicMiniAppBaseUrl.trim()).replaceAll("/+$", "");
        this.internalWebhookSecret = internalWebhookSecret == null ? "" : internalWebhookSecret.trim();
    }

    @PostMapping("/auth/telegram")
    public ResponseEntity<?> authTelegram(@RequestBody TelegramAuthReq req) {
        var verifiedOpt = verifier.verifyInitData(req == null ? null : req.initData());
        if (verifiedOpt.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "Подпись Telegram WebApp не прошла проверку"));
        }
        var u = verifiedOpt.get();

        // 1. Preferred: cryptographically signed launchToken issued by LineFlow after payment
        String rawLaunch = req.launchToken();
        if (rawLaunch != null && !rawLaunch.isBlank()) {
            var launchOpt = launchVerifier.verify(rawLaunch);
            if (launchOpt.isEmpty()) {
                return ResponseEntity.status(401).body(Map.of("error", "Ссылка запуска устарела или недействительна. Откройте кнопку в Telegram-боте заново."));
            }
            var launch = launchOpt.get();
            if (launch.telegramUserId() != u.telegramId()) {
                return ResponseEntity.status(403).body(Map.of("error", "Эта ссылка настройки предназначена для другого Telegram-аккаунта"));
            }
            MiniAppPrincipal p = service.resolveOrProvisionForLaunch(
                    launch.companyId(),
                    launch.lineflowContactId(),
                    u.telegramId(),
                    u.fullName(),
                    u.username(),
                    launch.tariffCode()
            );
            return ResponseEntity.ok(Map.of("token", verifier.issueJwt(p), "principal", p, "devMode", devMode));
        }

        // 2. Returning user opening Mini App from persistent bot menu without a launch token
        Optional<MiniAppPrincipal> existing = service.resolveExistingByTelegramUser(u.telegramId(), u.fullName(), u.username());
        if (existing.isPresent()) {
            MiniAppPrincipal p = existing.get();
            return ResponseEntity.ok(Map.of("token", verifier.issueJwt(p), "principal", p, "devMode", devMode));
        }

        // 3. Dev-only start_param fallback (never allowed to silently enter showcase salon in prod)
        if (devMode && u.startParam() != null && u.startParam().startsWith("salon_")) {
            try {
                long cid = Long.parseLong(u.startParam().substring(6));
                MiniAppPrincipal p = service.resolveOrProvision(cid, u.telegramId(), u.fullName(), u.username());
                return ResponseEntity.ok(Map.of("token", verifier.issueJwt(p), "principal", p, "devMode", true));
            } catch (NumberFormatException ignored) {}
        }

        return ResponseEntity.status(403).body(Map.of(
                "error", "Подписка для вашего Telegram не найдена. Перейдите по кнопке настройки из Telegram-бота Пикси."
        ));
    }

    @PostMapping("/auth/dev")
    public ResponseEntity<?> authDev(@RequestBody(required = false) DevAuthReq req) {
        if (!devMode) return ResponseEntity.status(403).body(Map.of("error", "Режим разработки отключён"));
        long cid = (req != null && req.companyId() != null && req.companyId() > 0) ? req.companyId() : MiniAppService.DEFAULT_COMPANY_ID;
        String tariff = req != null ? req.tariffCode() : null;
        MiniAppPrincipal p = service.resolveOrProvisionForLaunch(cid, null, null, null, null, tariff);
        return ResponseEntity.ok(Map.of("token", verifier.issueJwt(p), "principal", p, "devMode", true));
    }

    @GetMapping("/state")
    public Map<String, Object> state(@AuthenticationPrincipal MiniAppPrincipal p) {
        return service.getState(p.workspaceId());
    }

    @GetMapping("/competitors/search")
    public List<Map<String, Object>> search(@AuthenticationPrincipal MiniAppPrincipal p, @RequestParam("q") String q) {
        return service.searchCompetitors(p.workspaceId(), q);
    }

    @GetMapping("/services/search")
    public List<Map<String, Object>> searchServices(@AuthenticationPrincipal MiniAppPrincipal p, @RequestParam("q") String q) {
        return service.searchOwnServices(p.workspaceId(), q);
    }

    @PutMapping("/competitors")
    public ResponseEntity<?> saveCompetitors(@AuthenticationPrincipal MiniAppPrincipal p, @RequestBody SaveCompsReq req) {
        try {
            return ResponseEntity.ok(service.saveCompetitors(p.workspaceId(), req == null ? null : req.companyIds()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/services")
    public ResponseEntity<?> saveServices(@AuthenticationPrincipal MiniAppPrincipal p, @RequestBody SaveSvcsReq req) {
        try {
            return ResponseEntity.ok(service.saveServices(
                    p.workspaceId(),
                    req == null ? null : req.serviceIds(),
                    req == null ? null : req.canonicalCodes()
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/schedule")
    public ResponseEntity<?> saveSchedule(@AuthenticationPrincipal MiniAppPrincipal p, @RequestBody SaveScheduleReq req) {
        try {
            int dow = (req != null && req.reportDayOfWeek() != null) ? req.reportDayOfWeek() : 1;
            int hour = (req != null && req.reportHour() != null) ? req.reportHour() : 9;
            String tz = req != null ? req.timezone() : null;
            return ResponseEntity.ok(service.saveSchedule(p.workspaceId(), dow, hour, tz, p.telegramUserId(), p.tgUsername()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/onboarding/complete")
    public ResponseEntity<?> complete(@AuthenticationPrincipal MiniAppPrincipal p) {
        try {
            return ResponseEntity.ok(service.completeOnboarding(p));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/onboarding/reset")
    public ResponseEntity<?> reset(@AuthenticationPrincipal MiniAppPrincipal p) {
        if (!devMode) return ResponseEntity.status(403).body(Map.of("error", "Доступно только в тестовом режиме"));
        return ResponseEntity.ok(service.resetOnboarding(p.workspaceId()));
    }

    @PostMapping("/magic-link")
    public Map<String, Object> magicLink(@AuthenticationPrincipal MiniAppPrincipal p) {
        return Map.of("url", service.createCabinetMagicLink(p.userId(), p.workspaceId()));
    }

    @PostMapping("/auth-code")
    public Map<String, Object> authCode(@AuthenticationPrincipal MiniAppPrincipal p) {
        return service.issueCabinetAuthAccess(p.userId(), p.workspaceId(), p.telegramUserId());
    }

    @PostMapping("/reports/latest/download-url")
    public ResponseEntity<?> latestPdfDownloadUrl(@AuthenticationPrincipal MiniAppPrincipal p) {
        Map<String, Object> pdf = service.getLatestReportPdf(p.workspaceId());
        if (pdf == null) {
            return ResponseEntity.status(404).body(Map.of("error", "Первый отчёт ещё формируется — он скоро придёт в чат бота"));
        }
        String dlToken = verifier.issueDownloadToken(p.workspaceId());
        String fileName = String.valueOf(pdf.get("fileName"));
        String url = publicMiniAppBaseUrl + "/api/miniapp/reports/latest/pdf?dl=" + dlToken;
        return ResponseEntity.ok(Map.of("url", url, "fileName", fileName));
    }

    @GetMapping("/reports/latest/pdf")
    public ResponseEntity<?> latestPdf(
            @AuthenticationPrincipal MiniAppPrincipal p,
            @RequestParam(value = "dl", required = false) String dlToken
    ) {
        Long workspaceId = null;
        if (p != null) {
            workspaceId = p.workspaceId();
        } else if (dlToken != null && !dlToken.isBlank()) {
            workspaceId = verifier.verifyDownloadToken(dlToken).orElse(null);
        }
        if (workspaceId == null || workspaceId <= 0) {
            return ResponseEntity.status(401).body(Map.of("error", "Требуется авторизация для скачивания отчёта"));
        }
        Map<String, Object> pdf = service.getLatestReportPdf(workspaceId);
        if (pdf == null) {
            return ResponseEntity.status(404).body(Map.of("error", "Первый отчёт ещё формируется — он скоро придёт в чат бота"));
        }
        String fileName = String.valueOf(pdf.get("fileName"));
        byte[] bytes = (byte[]) pdf.get("bytes");
        ContentDisposition cd = ContentDisposition.attachment().filename(fileName, StandardCharsets.UTF_8).build();
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, cd.toString())
                .body(bytes);
    }

    @PostMapping("/internal/test-reset")
    public ResponseEntity<?> internalTestReset(
            @RequestHeader(value = "X-Webhook-Secret", required = false) String headerSecret,
            @RequestBody(required = false) TestResetReq req
    ) {
        if (internalWebhookSecret.isEmpty()) {
            return ResponseEntity.status(503).body(Map.of("error", "Webhook secret not configured"));
        }
        byte[] exp = internalWebhookSecret.getBytes(StandardCharsets.UTF_8);
        byte[] got = (headerSecret == null ? "" : headerSecret.trim()).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(exp, got)) {
            return ResponseEntity.status(401).body(Map.of("error", "Invalid secret"));
        }
        if (req == null || ((req.companyId() == null || req.companyId() <= 0) && (req.telegramChatId() == null || req.telegramChatId() <= 0))) {
            return ResponseEntity.badRequest().body(Map.of("error", "companyId or telegramChatId required"));
        }
        int resetCount = service.resetTestWorkspace(req.companyId(), req.telegramChatId());
        return ResponseEntity.ok(Map.of("ok", true, "resetWorkspaces", resetCount));
    }

    @PostMapping("/tariff")
    public ResponseEntity<?> switchTariff(@AuthenticationPrincipal MiniAppPrincipal p, @RequestBody(required = false) TariffReq req) {
        if (!devMode) {
            return ResponseEntity.status(403).body(Map.of("error", "Смена тарифа доступна после подтверждения оплаты в Telegram-боте"));
        }
        if (req == null || req.tariffCode() == null || req.tariffCode().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Укажите код тарифа"));
        }
        return ResponseEntity.ok(service.switchTariff(p.workspaceId(), req.tariffCode()));
    }

    @PostMapping("/cancel")
    public Map<String, Object> cancel(@AuthenticationPrincipal MiniAppPrincipal p) {
        return service.cancelSubscription(p.workspaceId());
    }
}
