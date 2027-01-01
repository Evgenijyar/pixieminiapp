package ru.pixie.miniapp.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.pixie.miniapp.security.TelegramInitDataVerifier.MiniAppPrincipal;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class MiniAppService {

    private static final Logger log = LoggerFactory.getLogger(MiniAppService.class);
    public static final long DEFAULT_COMPANY_ID = 302904L; // Malina_epill (dev mode only)
    private static final String SVC_ROW_PREFIX = "SVC:";
    private static final Set<String> TRIVIAL_CODES = Set.of(
            "000000", "111111", "222222", "333333", "444444",
            "555555", "666666", "777777", "888888", "999999",
            "123456", "654321", "012345", "543210"
    );

    private final JdbcTemplate jdbc;
    private final OnboardingWebhookDispatcher webhookDispatcher;
    private final PixieCoreMatchingClient matchingClient;
    private final TransactionTemplate txTemplate;
    private final String cabinetBaseUrl;
    private final SecureRandom random = new SecureRandom();
    private final Set<Long> manualServicesSavedWs = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final String MID_PRICE_SQL = """
            CASE WHEN COALESCE(price_min, 0) > 0 AND COALESCE(price_max, 0) > COALESCE(price_min, 0)
                 THEN (price_min + price_max) / 2.0
                 ELSE COALESCE(NULLIF(GREATEST(price_min, 0), 0), NULLIF(GREATEST(price_max, 0), 0)) END
            """;

    // Cached V30 schema feature probes (never try/catch failed SQL inside @Transactional!)
    private volatile Boolean hasWsV30Cols;
    private volatile Boolean hasOwnServiceIdCol;
    private volatile Boolean hasNotifTimezoneCol;
    private volatile Boolean hasRecipientTgChatCol;
    private volatile Boolean hasAuthChallengesTable;
    private volatile Boolean hasV31MatchingSchema;

    @Autowired
    public MiniAppService(
            JdbcTemplate jdbc,
            OnboardingWebhookDispatcher webhookDispatcher,
            @Autowired(required = false) PixieCoreMatchingClient matchingClient,
            @Autowired(required = false) PlatformTransactionManager txManager,
            @Value("${pixie.cabinet.base-url:http://127.0.0.1:8082}") String cabinetBaseUrl
    ) {
        this.jdbc = jdbc;
        this.webhookDispatcher = webhookDispatcher;
        this.matchingClient = matchingClient;
        this.txTemplate = txManager != null ? new TransactionTemplate(txManager) : null;
        this.cabinetBaseUrl = cabinetBaseUrl.replaceAll("/+$", "");
    }

    private void runInTx(Runnable action) {
        if (txTemplate != null) {
            txTemplate.executeWithoutResult(st -> action.run());
        } else {
            action.run();
        }
    }

    private boolean probeColumn(String table, String col) {
        Integer cnt = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = 'saas' AND table_name = ? AND column_name = ?
                """, Integer.class, table, col);
        return cnt != null && cnt > 0;
    }

    private boolean probeTable(String table) {
        Integer cnt = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = 'saas' AND table_name = ?
                """, Integer.class, table);
        return cnt != null && cnt > 0;
    }

    private boolean supportsWsV30() {
        if (Boolean.TRUE.equals(hasWsV30Cols)) return true;
        boolean ok = probeColumn("workspaces", "first_report_status");
        if (ok) hasWsV30Cols = true;
        return ok;
    }

    private boolean supportsOwnServiceId() {
        if (Boolean.TRUE.equals(hasOwnServiceIdCol)) return true;
        boolean ok = probeColumn("tracked_services", "own_service_id");
        if (ok) hasOwnServiceIdCol = true;
        return ok;
    }

    private boolean supportsNotifTimezone() {
        if (Boolean.TRUE.equals(hasNotifTimezoneCol)) return true;
        boolean ok = probeColumn("notification_settings", "timezone");
        if (ok) hasNotifTimezoneCol = true;
        return ok;
    }

    private boolean supportsRecipientTgChat() {
        if (Boolean.TRUE.equals(hasRecipientTgChatCol)) return true;
        boolean ok = probeColumn("workspace_recipients", "telegram_chat_id");
        if (ok) hasRecipientTgChatCol = true;
        return ok;
    }

    private boolean supportsAuthChallenges() {
        if (Boolean.TRUE.equals(hasAuthChallengesTable)) return true;
        boolean ok = probeTable("cabinet_auth_challenges");
        if (ok) hasAuthChallengesTable = true;
        return ok;
    }

    private boolean supportsV31Matching() {
        if (Boolean.TRUE.equals(hasV31MatchingSchema)) return true;
        boolean ok = probeColumn("workspaces", "rematch_needed") && probeTable("workspace_service_ranks");
        if (ok) hasV31MatchingSchema = true;
        return ok;
    }

    private void markRematchNeededInTx(long workspaceId) {
        if (supportsV31Matching()) {
            jdbc.update("UPDATE saas.workspaces SET rematch_needed = true, updated_at = clock_timestamp() WHERE id = ?", workspaceId);
        }
    }

    private boolean ensureWorkspaceMatchesFresh(long workspaceId, List<Long> activeCompIds) {
        if (!supportsV31Matching()) return true;
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT rematch_needed, rematched_at, COALESCE(matched_competitors_sig, '') AS sig
                FROM saas.workspaces WHERE id = ?
                """, workspaceId);
        if (rows.isEmpty()) return true;
        Map<String, Object> r = rows.get(0);
        String curSig = activeCompIds == null ? "" : activeCompIds.stream()
                .filter(id -> id != null && id > 0)
                .distinct()
                .sorted()
                .map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        boolean stale = Boolean.TRUE.equals(r.get("rematch_needed"))
                || r.get("rematched_at") == null
                || !curSig.equals(String.valueOf(r.get("sig")));
        if (!stale) return true;
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            log.warn("Skipped synchronous PixieCore rematch inside active write transaction for workspace={}", workspaceId);
            return false;
        }
        if (matchingClient == null) return false;
        return matchingClient.requestRematch(workspaceId, false);
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private void markManualServicesSaved(long workspaceId) {
        if (manualServicesSavedWs.size() > 5_000) {
            manualServicesSavedWs.clear();
        }
        manualServicesSavedWs.add(workspaceId);
    }

    public record PlanInfo(
            String code,
            String nameRu,
            String tagline,
            int priceRub,
            int compLimit,
            int servicesLimit,
            boolean isDaily,
            String mascot
    ) {}

    public static final List<PlanInfo> PLANS = List.of(
            new PlanInfo("pulse", "Пульс", "Раз в 2 недели · 3 конкурента · 5 услуг", 470, 3, 5, false, "/assets/pixie/pixie_tier1_intern.png"),
            new PlanInfo("rhythm", "Ритм", "Раз в неделю · 5 конкурентов · 10 услуг", 1470, 5, 10, false, "/assets/pixie/pixie_tier2_assistant.png"),
            new PlanInfo("horizon", "Горизонт", "Каждый день · 10 конкурентов · 25 услуг", 4750, 10, 25, true, "/assets/pixie/pixie_tier3_advisor.png")
    );

    public static PlanInfo findExactPlan(String code) {
        if (code == null || code.isBlank()) return null;
        String c = code.trim().toLowerCase(Locale.ROOT);
        for (PlanInfo p : PLANS) {
            if (p.code().equals(c)) return p;
        }
        return null;
    }

    public static PlanInfo resolvePlan(String code) {
        if (code == null || code.isBlank()) return PLANS.get(1);
        PlanInfo exact = findExactPlan(code);
        if (exact != null) return exact;
        String c = code.trim().toLowerCase(Locale.ROOT);
        if (c.contains("espresso") || c.contains("intern") || c.contains("start")) return PLANS.get(0);
        if (c.contains("cold") || c.contains("advisor") || c.contains("pro")) return PLANS.get(2);
        return PLANS.get(1);
    }

    /**
     * Resolves an existing workspace owned by a returning active Telegram user (without a launch token).
     */
    @Transactional
    public Optional<MiniAppPrincipal> resolveExistingByTelegramUser(long tgUserId, String displayName, String tgUsername) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT u.id AS uid, w.id AS wid, w.company_id AS cid,
                       COALESCE(NULLIF(u.full_name, ''), w.name, 'Ваш салон') AS dname,
                       COALESCE(u.telegram_username, '') AS tgu
                FROM saas.users u
                JOIN saas.workspaces w ON w.owner_user_id = u.id
                WHERE u.telegram_chat_id = ? AND u.is_active = TRUE AND w.company_id IS NOT NULL
                ORDER BY w.updated_at DESC, w.id DESC
                LIMIT 1
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("uid", rs.getLong("uid"));
            m.put("wid", rs.getLong("wid"));
            m.put("cid", rs.getLong("cid"));
            m.put("dname", rs.getString("dname"));
            m.put("tgu", rs.getString("tgu"));
            return m;
        }, tgUserId);
        if (rows.isEmpty()) return Optional.empty();
        Map<String, Object> r = rows.get(0);
        long uid = ((Number) r.get("uid")).longValue();
        jdbc.update("""
                UPDATE saas.users
                SET last_login_at = clock_timestamp(),
                    telegram_username = COALESCE(NULLIF(?, ''), telegram_username),
                    full_name = COALESCE(NULLIF(?, ''), full_name),
                    updated_at = clock_timestamp()
                WHERE id = ?
                """, cleanUsername(tgUsername), displayName == null ? "" : displayName.trim(), uid);
        return Optional.of(new MiniAppPrincipal(
                uid,
                ((Number) r.get("wid")).longValue(),
                ((Number) r.get("cid")).longValue(),
                String.valueOf(r.get("dname")),
                String.valueOf(r.get("tgu")),
                tgUserId
        ));
    }

    public MiniAppPrincipal resolveOrProvision(long companyId, Long tgUserId, String displayName, String tgUsername) {
        return resolveOrProvisionForLaunch(companyId, null, tgUserId, displayName, tgUsername, null);
    }

    private record LaunchTxOutcome(MiniAppPrincipal principal, boolean shouldReseedServices) {}

    public MiniAppPrincipal resolveOrProvisionForLaunch(
            long companyId,
            Long lineflowContactId,
            Long tgUserId,
            String displayName,
            String tgUsername,
            String paidTariffCode
    ) {
        LaunchTxOutcome out = txTemplate != null
                ? txTemplate.execute(st -> resolveOrProvisionInTx(companyId, lineflowContactId, tgUserId, displayName, tgUsername, paidTariffCode))
                : resolveOrProvisionInTx(companyId, lineflowContactId, tgUserId, displayName, tgUsername, paidTariffCode);
        if (out != null && matchingClient != null && out.shouldReseedServices()) {
            matchingClient.requestRematch(out.principal().workspaceId(), true);
        }
        return out == null ? null : out.principal();
    }

    private LaunchTxOutcome resolveOrProvisionInTx(
            long companyId,
            Long lineflowContactId,
            Long tgUserId,
            String displayName,
            String tgUsername,
            String paidTariffCode
    ) {
        List<Map<String, Object>> salons = jdbc.query(
                "SELECT id, COALESCE(name, 'Салон #' || id) AS name, COALESCE(city, 'краснодар') AS city FROM app.platform_companies WHERE id = ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("name", rs.getString("name"));
                    m.put("city", rs.getString("city"));
                    return m;
                },
                companyId
        );
        if (salons.isEmpty()) throw new IllegalArgumentException("Салон #" + companyId + " не найден");
        String salonName = String.valueOf(salons.get(0).get("name"));
        String city = String.valueOf(salons.get(0).get("city"));

        // Serialize concurrent launches for the same companyId / telegramUserId to prevent duplicate workspace split-brain
        jdbc.execute("SELECT pg_advisory_xact_lock(" + (41_000_000_000L + companyId) + ")");
        if (tgUserId != null && tgUserId > 0) {
            jdbc.execute("SELECT pg_advisory_xact_lock(" + (42_000_000_000L + tgUserId) + ")");
        }

        String uname = tgUserId != null ? "tg_" + tgUserId : "salon_" + companyId;
        String realTgUsername = cleanUsername(tgUsername);
        String safeTg = !realTgUsername.isEmpty() ? realTgUsername : "";
        String safeName = (displayName != null && !displayName.isBlank()) ? displayName.trim() : salonName;

        Long uid = tgUserId != null
                ? jdbc.query("SELECT id FROM saas.users WHERE telegram_chat_id = ? OR username = ? ORDER BY id ASC LIMIT 1",
                        rs -> rs.next() ? rs.getLong("id") : null, tgUserId, uname)
                : jdbc.query("SELECT id FROM saas.users WHERE username = ? ORDER BY id ASC LIMIT 1",
                        rs -> rs.next() ? rs.getLong("id") : null, uname);
        if (uid == null) {
            uid = jdbc.queryForObject("""
                    INSERT INTO saas.users (username, full_name, password_hash, role, is_active, telegram_chat_id, telegram_username, last_login_at)
                    VALUES (?, ?, 'TELEGRAM_MINIAPP', 'CLIENT', true, ?, NULLIF(?, ''), clock_timestamp())
                    RETURNING id
                    """, Long.class, uname, safeName, tgUserId, realTgUsername);
        } else {
            jdbc.update("""
                    UPDATE saas.users
                    SET last_login_at = clock_timestamp(),
                        telegram_chat_id = COALESCE(?, telegram_chat_id),
                        telegram_username = COALESCE(NULLIF(?, ''), telegram_username),
                        full_name = COALESCE(NULLIF(?, ''), full_name),
                        updated_at = clock_timestamp()
                    WHERE id = ?
                    """, tgUserId, realTgUsername, safeName, uid);
        }

        PlanInfo plan = (paidTariffCode != null && !paidTariffCode.isBlank())
                ? resolvePlan(paidTariffCode) : PLANS.get(1);

        List<Map<String, Object>> existingWs = jdbc.query("""
                SELECT w.id, w.owner_user_id, COALESCE(w.onboarding_completed, false) AS onb, u.telegram_chat_id AS owner_tg_id
                FROM saas.workspaces w
                LEFT JOIN saas.users u ON u.id = w.owner_user_id
                WHERE w.company_id = ?
                ORDER BY w.id ASC
                LIMIT 1
                """,
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    long own = rs.getLong("owner_user_id");
                    m.put("ownerUserId", rs.wasNull() ? null : own);
                    m.put("onb", rs.getBoolean("onb"));
                    long tg = rs.getLong("owner_tg_id");
                    m.put("ownerTgId", rs.wasNull() ? null : tg);
                    return m;
                },
                companyId
        );
        Timestamp paidUntil = Timestamp.from(Instant.now().plus(30, ChronoUnit.DAYS));
        boolean wsV30 = supportsWsV30();
        long wid;
        boolean shouldReseedServices = false;
        if (existingWs.isEmpty()) {
            if (wsV30) {
                wid = jdbc.queryForObject("""
                        INSERT INTO saas.workspaces (
                            owner_user_id, name, tariff_code, city, status, company_id,
                            lineflow_contact_id, onboarding_completed, first_report_status, paid_until, auto_renew
                        ) VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?, false, 'NONE', ?, true)
                        RETURNING id
                        """, Long.class, uid, salonName, plan.code(), city, companyId, lineflowContactId, paidUntil);
            } else {
                wid = jdbc.queryForObject("""
                        INSERT INTO saas.workspaces (
                            owner_user_id, name, tariff_code, city, status, company_id,
                            onboarding_completed, paid_until, auto_renew
                        ) VALUES (?, ?, ?, ?, 'ACTIVE', ?, false, ?, true)
                        RETURNING id
                        """, Long.class, uid, salonName, plan.code(), city, companyId, paidUntil);
            }
            seedDefaults(wid, companyId, plan.compLimit(), plan.servicesLimit(), city, safeTg, tgUserId);
            markRematchNeededInTx(wid);
            shouldReseedServices = true;
        } else {
            wid = ((Number) existingWs.get(0).get("id")).longValue();
            Long existingOwnerId = existingWs.get(0).get("ownerUserId") instanceof Number n ? n.longValue() : null;
            Long existingOwnerTgId = existingWs.get(0).get("ownerTgId") instanceof Number n ? n.longValue() : null;
            boolean alreadyOnboarded = Boolean.TRUE.equals(existingWs.get(0).get("onb"));
            if (alreadyOnboarded && tgUserId != null && existingOwnerTgId != null && !existingOwnerTgId.equals(tgUserId)) {
                throw new SecurityException("Кабинет этого салона уже привязан к другому Telegram-аккаунту");
            }
            if (tgUserId != null && existingOwnerTgId == null && (existingOwnerId == null || !existingOwnerId.equals(uid))) {
                jdbc.update("UPDATE saas.workspaces SET owner_user_id = ?, updated_at = clock_timestamp() WHERE id = ?", uid, wid);
            }
            // Apply paidTariffCode / paid_until ONLY during initial pre-onboarding post-payment launch
            // (prevents re-clicking a settings WebApp button from infinitely extending paid_until or undoing cancel)
            if (!alreadyOnboarded && paidTariffCode != null && !paidTariffCode.isBlank()) {
                if (wsV30) {
                    jdbc.update("""
                            UPDATE saas.workspaces
                            SET owner_user_id = ?,
                                tariff_code = ?,
                                status = 'ACTIVE',
                                paid_until = GREATEST(COALESCE(paid_until, clock_timestamp()), ?),
                                lineflow_contact_id = COALESCE(?, lineflow_contact_id),
                                updated_at = clock_timestamp()
                            WHERE id = ?
                            """, uid, plan.code(), paidUntil, lineflowContactId, wid);
                } else {
                    jdbc.update("""
                            UPDATE saas.workspaces
                            SET owner_user_id = ?, tariff_code = ?, status = 'ACTIVE', updated_at = clock_timestamp()
                            WHERE id = ?
                            """, uid, plan.code(), wid);
                }
                // Re-seed initial competitors to match the newly paid tariff limits; PixieCore reseeds services right after commit
                reseedInitialCompetitors(wid, companyId, plan.compLimit());
                markRematchNeededInTx(wid);
                shouldReseedServices = true;
            } else if (wsV30 && lineflowContactId != null && lineflowContactId > 0) {
                jdbc.update("""
                        UPDATE saas.workspaces
                        SET lineflow_contact_id = COALESCE(?, lineflow_contact_id),
                            owner_user_id = COALESCE(owner_user_id, ?)
                        WHERE id = ?
                        """, lineflowContactId, uid, wid);
            }
            ensureScheduleAndRecipient(wid, city, safeTg, tgUserId);
        }
        return new LaunchTxOutcome(new MiniAppPrincipal(uid, wid, companyId, safeName, safeTg, tgUserId), shouldReseedServices);
    }

    public Map<String, Object> getState(long workspaceId) {
        Map<String, Object> ws = supportsWsV30()
                ? jdbc.queryForObject("""
                        SELECT id, company_id, COALESCE(name, 'Ваш салон') AS name, COALESCE(city, 'краснодар') AS city,
                               COALESCE(tariff_code, 'rhythm') AS tariff_code,
                               COALESCE(extra_competitors_slots, 0) AS extra_comp,
                               COALESCE(extra_recipients_slots, 0) AS extra_rec,
                               COALESCE(onboarding_completed, false) AS onb,
                               COALESCE(first_report_sent, false) AS first_sent,
                               COALESCE(first_report_status, 'NONE') AS first_status,
                               COALESCE(auto_renew, true) AS auto_renew
                        FROM saas.workspaces WHERE id = ?
                        """, (rs, i) -> mapWorkspaceRow(rs, rs.getString("first_status")), workspaceId)
                : jdbc.queryForObject("""
                        SELECT id, company_id, COALESCE(name, 'Ваш салон') AS name, COALESCE(city, 'краснодар') AS city,
                               COALESCE(tariff_code, 'rhythm') AS tariff_code,
                               COALESCE(extra_competitors_slots, 0) AS extra_comp,
                               COALESCE(extra_recipients_slots, 0) AS extra_rec,
                               COALESCE(onboarding_completed, false) AS onb,
                               COALESCE(first_report_sent, false) AS first_sent,
                               COALESCE(auto_renew, true) AS auto_renew
                        FROM saas.workspaces WHERE id = ?
                        """, (rs, i) -> mapWorkspaceRow(rs, "NONE"), workspaceId);

        long companyId = ((Number) ws.get("companyId")).longValue();
        String city = String.valueOf(ws.get("city"));
        PlanInfo plan = resolvePlan(String.valueOf(ws.get("tariffCode")));

        Integer reportCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM saas.report_archive WHERE workspace_id = ?",
                Integer.class, workspaceId);
        ws.put("hasLatestReport", reportCnt != null && reportCnt > 0);

        // 1. Competitors (selected + top 15 nearest from graph)
        Set<Long> selectedCompIds = new LinkedHashSet<>(jdbc.query("""
                SELECT company_id FROM saas.tracked_salons
                WHERE workspace_id = ? AND role = 'COMPETITOR' AND is_active = TRUE
                ORDER BY sort_order ASC, id ASC
                """, (rs, i) -> rs.getLong("company_id"), workspaceId));

        Map<Long, Map<String, Object>> compCandidates = new LinkedHashMap<>();
        if (!selectedCompIds.isEmpty()) {
            String in = String.join(",", Collections.nCopies(selectedCompIds.size(), "?"));
            jdbc.query("""
                    SELECT id, COALESCE(name, 'Салон #' || id) AS name, address, yandex_rating, two_gis_rating
                    FROM app.platform_companies WHERE id IN (""" + in + ") AND is_active = TRUE", rs -> {
                long id = rs.getLong("id");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("companyId", id);
                m.put("name", rs.getString("name"));
                m.put("address", Optional.ofNullable(rs.getString("address")).orElse(""));
                m.put("yandexRating", rs.getObject("yandex_rating"));
                m.put("twoGisRating", rs.getObject("two_gis_rating"));
                m.put("distanceHuman", "выбран");
                m.put("selected", true);
                compCandidates.put(id, m);
            }, selectedCompIds.toArray());
        }
        jdbc.query("""
                SELECT c.id, COALESCE(c.name, 'Салон #' || c.id) AS name, c.address, c.yandex_rating, c.two_gis_rating, l.distance_km
                FROM collect.salon_competitor_edges l
                JOIN app.platform_companies c ON c.id = l.target_company_id
                WHERE l.source_company_id = ? AND c.is_active = TRUE
                ORDER BY l.service_overlap_pct DESC NULLS LAST,
                         l.shared_codes_count DESC NULLS LAST,
                         l.distance_km ASC NULLS LAST,
                         l.rank_order ASC,
                         l.target_company_id ASC
                LIMIT 15
                """, rs -> {
            long id = rs.getLong("id");
            double dkm = rs.getDouble("distance_km");
            String dStr = rs.wasNull() ? "рядом" : (dkm < 1.0 ? Math.round(dkm * 1000) + " м" : String.format(Locale.forLanguageTag("ru-RU"), "%.1f км", dkm));
            if (compCandidates.containsKey(id)) {
                compCandidates.get(id).put("distanceHuman", dStr);
            } else {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("companyId", id);
                m.put("name", rs.getString("name"));
                m.put("address", Optional.ofNullable(rs.getString("address")).orElse(""));
                m.put("yandexRating", rs.getObject("yandex_rating"));
                m.put("twoGisRating", rs.getObject("two_gis_rating"));
                m.put("distanceHuman", dStr);
                m.put("selected", false);
                compCandidates.put(id, m);
            }
        }, companyId);

        // Enforce tariff limit on pre-selected competitors; during initial onboarding auto-select up to full tariff limit
        int compLimit = ((Number) ws.get("competitorsLimit")).intValue();
        boolean onboardingDone = Boolean.TRUE.equals(ws.get("onboardingCompleted"));
        int compSelCount = 0;
        for (Map<String, Object> m : compCandidates.values()) {
            if (Boolean.TRUE.equals(m.get("selected"))) {
                if (compSelCount < compLimit) {
                    compSelCount++;
                } else {
                    m.put("selected", false);
                }
            }
        }
        // Only auto-select defaults if workspace has NO saved competitors yet (never override user's explicit partial save!)
        if (!onboardingDone && selectedCompIds.isEmpty() && compSelCount < compLimit) {
            for (Map<String, Object> m : compCandidates.values()) {
                if (compSelCount >= compLimit) break;
                if (!Boolean.TRUE.equals(m.get("selected"))) {
                    m.put("selected", true);
                    compSelCount++;
                }
            }
        }

        // 2. Services (unified own_service_id + SVC:<id> + legacy canonical_code fallback)
        // Collect the active selected competitor IDs (after applying tariff limit above) for unified service match ranking
        List<Long> activeCompIds = new ArrayList<>();
        for (Map<String, Object> m : compCandidates.values()) {
            if (Boolean.TRUE.equals(m.get("selected"))) {
                activeCompIds.add(((Number) m.get("companyId")).longValue());
            }
        }

        // Ensure PixieCore (Single Matching Authority) has materialized ranks & initial tracked services BEFORE reading tracked_services
        boolean matchingPending = !ensureWorkspaceMatchesFresh(workspaceId, activeCompIds);

        Set<Long> selectedSvcIds = new LinkedHashSet<>();
        Set<String> selectedLegacyCodes = new LinkedHashSet<>();
        if (supportsOwnServiceId()) {
            jdbc.query("""
                    SELECT canonical_code, own_service_id FROM saas.tracked_services
                    WHERE workspace_id = ? AND is_active = TRUE
                    ORDER BY sort_order ASC, id ASC
                    """, rs -> {
                long oid = rs.getLong("own_service_id");
                if (!rs.wasNull() && oid > 0) {
                    selectedSvcIds.add(oid);
                    return;
                }
                String code = rs.getString("canonical_code");
                if (code != null && code.startsWith(SVC_ROW_PREFIX)) {
                    try { selectedSvcIds.add(Long.parseLong(code.substring(SVC_ROW_PREFIX.length()))); } catch (NumberFormatException ignored) {}
                } else if (code != null && !code.isBlank()) {
                    selectedLegacyCodes.add(code);
                }
            }, workspaceId);
        } else {
            jdbc.query("""
                    SELECT canonical_code FROM saas.tracked_services
                    WHERE workspace_id = ? AND is_active = TRUE
                    ORDER BY sort_order ASC, id ASC
                    """, rs -> {
                String code = rs.getString("canonical_code");
                if (code != null && code.startsWith(SVC_ROW_PREFIX)) {
                    try { selectedSvcIds.add(Long.parseLong(code.substring(SVC_ROW_PREFIX.length()))); } catch (NumberFormatException ignored) {}
                } else if (code != null && !code.isBlank()) {
                    selectedLegacyCodes.add(code);
                }
            }, workspaceId);
        }

        int svcLimit = ((Number) ws.get("servicesLimit")).intValue();

        record RankedRow(long serviceId, String name, String canonicalCode, long price, int matchedComps, boolean recommended, boolean primaryGrade, String dedupKey) {}
        List<RankedRow> rankedOwn = new ArrayList<>();
        if (supportsV31Matching()) {
            jdbc.query("""
                    SELECT r.own_service_id, s.name, COALESCE(s.canonical_code, '') AS cc,
                           """ + MID_PRICE_SQL + """
                           AS price,
                           r.matched_comps_count, r.is_recommended,
                           COALESCE(r.is_primary_grade, true) AS is_primary_grade,
                           COALESCE(r.dedup_key, '') AS dedup_key
                    FROM saas.workspace_service_ranks r
                    JOIN collect.salon_services s ON s.id = r.own_service_id
                    WHERE r.workspace_id = ?
                      AND s.company_id = ?
                      AND s.is_active = TRUE
                      AND (COALESCE(s.price_min, 0) > 0 OR COALESCE(s.price_max, 0) > 0)
                    ORDER BY r.is_primary_grade DESC, r.rank_order ASC, r.own_service_id ASC
                    """, rs -> {
                double prVal = rs.getDouble("price");
                if (rs.wasNull() || prVal <= 0) return;
                rankedOwn.add(new RankedRow(
                        rs.getLong("own_service_id"),
                        rs.getString("name"),
                        rs.getString("cc"),
                        Math.round(prVal),
                        rs.getInt("matched_comps_count"),
                        rs.getBoolean("is_recommended"),
                        rs.getBoolean("is_primary_grade"),
                        rs.getString("dedup_key")
                ));
            }, workspaceId, companyId);
        }
        if (rankedOwn.isEmpty()) {
            // Graceful fallback when PixieCore is temporarily offline on initial load
            jdbc.query("""
                    SELECT id, name, COALESCE(canonical_code, '') AS cc,
                           """ + MID_PRICE_SQL + """
                           AS price
                    FROM collect.salon_services
                    WHERE company_id = ? AND is_active = TRUE
                      AND (COALESCE(price_min, 0) > 0 OR COALESCE(price_max, 0) > 0)
                    ORDER BY COALESCE(display_order, 9999) ASC, id ASC
                    LIMIT 60
                    """, rs -> {
                double prVal = rs.getDouble("price");
                if (rs.wasNull() || prVal <= 0) return;
                long sid = rs.getLong("id");
                String nm = rs.getString("name");
                rankedOwn.add(new RankedRow(sid, nm, rs.getString("cc"), Math.round(prVal), 0, false, true, "RAW:" + sid));
            }, companyId);
        }

        Map<Long, RankedRow> rankedById = new LinkedHashMap<>();
        List<Long> recommendedOrder = new ArrayList<>();
        Set<Long> priorityIds = new HashSet<>();
        for (RankedRow r : rankedOwn) {
            rankedById.put(r.serviceId(), r);
            if (r.primaryGrade() && r.recommended()) {
                recommendedOrder.add(r.serviceId());
                priorityIds.add(r.serviceId());
            }
        }

        Map<Long, Map<String, Object>> svcMap = new LinkedHashMap<>();
        Set<String> addedDedupKeys = new HashSet<>();
        if (!selectedSvcIds.isEmpty()) {
            String sIn = String.join(",", Collections.nCopies(selectedSvcIds.size(), "?"));
            Map<Long, Map<String, Object>> loadedSelected = new HashMap<>();
            Map<Long, String> loadedDedupKeys = new HashMap<>();
            jdbc.query("""
                    SELECT s.id, s.name, COALESCE(s.canonical_code, '') AS cc,
                           """ + MID_PRICE_SQL + """
                           AS price
                    FROM collect.salon_services s
                    WHERE s.id IN (""" + sIn + """
                    ) AND s.company_id = ? AND s.is_active = TRUE
                      AND (COALESCE(s.price_min, 0) > 0 OR COALESCE(s.price_max, 0) > 0)
                    """, rs -> {
                long sid = rs.getLong("id");
                double prVal = rs.getDouble("price");
                if (rs.wasNull() || prVal <= 0) return;
                RankedRow rInfo = rankedById.get(sid);
                String dKey = (rInfo != null && !rInfo.dedupKey().isEmpty()) ? rInfo.dedupKey() : ("ID:" + sid);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("serviceId", sid);
                m.put("code", SVC_ROW_PREFIX + sid);
                m.put("canonicalCode", rs.getString("cc"));
                m.put("title", cleanServiceTitle(rs.getString("name")));
                m.put("price", Math.round(prVal));
                m.put("matchedCompetitors", rInfo == null ? 0 : rInfo.matchedComps());
                m.put("selected", true);
                loadedSelected.put(sid, m);
                loadedDedupKeys.put(sid, dKey);
            }, appendArg(selectedSvcIds, companyId));
            for (long sid : selectedSvcIds) {
                Map<String, Object> m = loadedSelected.get(sid);
                if (m != null) {
                    svcMap.put(sid, m);
                    String dk = loadedDedupKeys.get(sid);
                    if (dk != null) addedDedupKeys.add(dk);
                }
            }
        }

        Set<String> matchedLegacyCodes = new HashSet<>();
        int addedFromRanked = 0;
        for (RankedRow r : rankedOwn) {
            if (!r.primaryGrade()) continue;
            long sid = r.serviceId();
            if (svcMap.containsKey(sid)) continue;
            String cc = r.canonicalCode();
            boolean isLegacySel = selectedSvcIds.isEmpty() && cc != null && !cc.isEmpty()
                    && selectedLegacyCodes.contains(cc) && !matchedLegacyCodes.contains(cc);
            boolean isPriority = priorityIds.contains(sid) || isLegacySel;
            if (addedFromRanked >= 45 && !isPriority) continue;
            String dKey = !r.dedupKey().isEmpty() ? r.dedupKey() : ("ID:" + sid);
            if (addedDedupKeys.contains(dKey)) continue;
            boolean sel = selectedSvcIds.contains(sid);
            if (!sel && isLegacySel && matchedLegacyCodes.add(cc)) {
                sel = true;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("serviceId", sid);
            m.put("code", SVC_ROW_PREFIX + sid);
            m.put("canonicalCode", cc == null ? "" : cc);
            m.put("title", cleanServiceTitle(r.name()));
            m.put("price", r.price());
            m.put("matchedCompetitors", r.matchedComps());
            m.put("selected", sel);
            svcMap.put(sid, m);
            addedDedupKeys.add(dKey);
            addedFromRanked++;
        }

        int svcSelCount = 0;
        for (Map<String, Object> m : svcMap.values()) {
            if (Boolean.TRUE.equals(m.get("selected"))) {
                if (svcSelCount < svcLimit) {
                    svcSelCount++;
                } else {
                    m.put("selected", false);
                }
            }
        }
        // Only auto-select defaults if workspace has NO saved services yet (never override user's explicit partial save!)
        if (!onboardingDone && selectedSvcIds.isEmpty() && selectedLegacyCodes.isEmpty() && svcSelCount < svcLimit) {
            for (long recId : recommendedOrder) {
                if (svcSelCount >= svcLimit) break;
                Map<String, Object> m = svcMap.get(recId);
                if (m != null && !Boolean.TRUE.equals(m.get("selected"))) {
                    m.put("selected", true);
                    svcSelCount++;
                }
            }
            for (Map<String, Object> m : svcMap.values()) {
                if (svcSelCount >= svcLimit) break;
                if (!Boolean.TRUE.equals(m.get("selected"))) {
                    m.put("selected", true);
                    svcSelCount++;
                }
            }
        }
        ws.put("matchingPending", matchingPending);

        Map<String, Object> schedule = loadSchedule(workspaceId, city, plan.isDaily());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workspace", ws);
        out.put("competitorCandidates", new ArrayList<>(compCandidates.values()));
        out.put("services", new ArrayList<>(svcMap.values()));
        out.put("schedule", schedule);
        out.put("plans", PLANS);
        out.put("faq", List.of(
                Map.of("q", "Как поменять конкурента?", "a", "На вкладке «Настройка» откройте выбор конкурентов, снимите галочку с любого салона и добавьте новый из списка рядом или через поиск по всему городу."),
                Map.of("q", "Нужно ли вручную сопоставлять услуги у конкурентов?", "a", "Нет, Пикси сопоставляет выбранные услуги с прайсами конкурентов автоматически. При желании пары можно уточнить в полном кабинете на компьютере."),
                Map.of("q", "Как войти в полный кабинет на компьютере?", "a", "Откройте сайт кабинета на компьютере и введите 6-значный код из Telegram-бота или из этого Mini App. Сессия на компьютере сохранится на 60 дней."),
                Map.of("q", "Как изменить день и время получения отчёта?", "a", "На вкладке «Настройка» выберите «Расписание отчёта» и задайте удобный день недели и час доставки."),
                Map.of("q", "Как сменить или отключить тариф?", "a", "На вкладке «Тарифы» выберите план («Пульс», «Ритм» или «Горизонт») или нажмите «Отключить автопродление».")
        ));
        return out;
    }

    public List<Map<String, Object>> searchCompetitors(long workspaceId, String q) {
        if (q == null || q.trim().length() < 2) return List.of();
        Map<String, Object> ws = jdbc.queryForMap("SELECT company_id, COALESCE(city,'краснодар') AS city FROM saas.workspaces WHERE id = ?", workspaceId);
        long cid = ((Number) ws.get("company_id")).longValue();
        String city = String.valueOf(ws.get("city"));
        List<String> clusters = jdbc.queryForList("""
                SELECT cluster_code FROM collect.salon_services
                WHERE company_id = ? AND is_active = TRUE AND cluster_code IS NOT NULL AND cluster_code <> 'OTHER'
                GROUP BY cluster_code ORDER BY COUNT(*) DESC LIMIT 3
                """, String.class, cid);
        String like = "%" + escapeLike(q.trim().toLowerCase(Locale.ROOT)) + "%";

        String sql;
        Object[] args;
        if (!clusters.isEmpty()) {
            String clIn = String.join(",", Collections.nCopies(clusters.size(), "?"));
            sql = """
                SELECT c.id, COALESCE(c.name, 'Салон #' || c.id) AS name, c.address, c.yandex_rating, c.two_gis_rating
                FROM app.platform_companies c
                WHERE LOWER(TRIM(c.city)) = LOWER(TRIM(?)) AND c.is_active = TRUE AND c.id <> ?
                  AND (LOWER(c.name) LIKE ? ESCAPE '\\' OR LOWER(COALESCE(c.address,'')) LIKE ? ESCAPE '\\')
                  AND EXISTS (SELECT 1 FROM collect.salon_services s WHERE s.company_id = c.id AND s.is_active = TRUE AND s.cluster_code IN (""" + clIn + """
                  ))
                ORDER BY COALESCE(c.yandex_review_count,0) + COALESCE(c.two_gis_review_count,0) DESC LIMIT 12
                """;
            args = new Object[4 + clusters.size()];
            args[0] = city;
            args[1] = cid;
            args[2] = like;
            args[3] = like;
            for (int i = 0; i < clusters.size(); i++) args[4 + i] = clusters.get(i);
        } else {
            sql = """
                SELECT c.id, COALESCE(c.name, 'Салон #' || c.id) AS name, c.address, c.yandex_rating, c.two_gis_rating
                FROM app.platform_companies c
                WHERE LOWER(TRIM(c.city)) = LOWER(TRIM(?)) AND c.is_active = TRUE AND c.id <> ?
                  AND (LOWER(c.name) LIKE ? ESCAPE '\\' OR LOWER(COALESCE(c.address,'')) LIKE ? ESCAPE '\\')
                ORDER BY COALESCE(c.yandex_review_count,0) + COALESCE(c.two_gis_review_count,0) DESC LIMIT 12
                """;
            args = new Object[]{city, cid, like, like};
        }
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("companyId", rs.getLong("id"));
            m.put("name", rs.getString("name"));
            m.put("address", Optional.ofNullable(rs.getString("address")).orElse(""));
            m.put("yandexRating", rs.getObject("yandex_rating"));
            m.put("twoGisRating", rs.getObject("two_gis_rating"));
            m.put("distanceHuman", "в городе");
            return m;
        }, args);
    }

    public List<Map<String, Object>> searchOwnServices(long workspaceId, String q) {
        if (q == null || q.trim().length() < 2) return List.of();
        long cid = jdbc.queryForObject("SELECT company_id FROM saas.workspaces WHERE id = ?", Long.class, workspaceId);
        String like = "%" + escapeLike(q.trim().toLowerCase(Locale.ROOT)) + "%";
        return jdbc.query("""
                SELECT id, name, canonical_code,
                       """ + MID_PRICE_SQL + """
                       AS price
                FROM collect.salon_services
                WHERE company_id = ? AND is_active = TRUE
                  AND (COALESCE(price_min, 0) > 0 OR COALESCE(price_max, 0) > 0)
                  AND LOWER(name) LIKE ? ESCAPE '\\'
                ORDER BY id ASC
                LIMIT 20
                """, (rs, i) -> {
            long sid = rs.getLong("id");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("serviceId", sid);
            m.put("code", SVC_ROW_PREFIX + sid);
            m.put("canonicalCode", Optional.ofNullable(rs.getString("canonical_code")).orElse(""));
            m.put("title", cleanServiceTitle(rs.getString("name")));
            m.put("price", Math.round(rs.getDouble("price")));
            return m;
        }, cid, like);
    }

    public Map<String, Object> saveCompetitors(long workspaceId, List<Long> companyIds) {
        boolean[] shouldReseed = {false};
        runInTx(() -> {
            jdbc.queryForObject("SELECT id FROM saas.workspaces WHERE id = ? FOR UPDATE", Long.class, workspaceId);
            Map<String, Object> ws = jdbc.queryForMap(
                    "SELECT company_id, COALESCE(tariff_code,'rhythm') AS tc, COALESCE(extra_competitors_slots,0) AS ex, COALESCE(onboarding_completed, false) AS onb FROM saas.workspaces WHERE id = ?",
                    workspaceId);
            long ownId = ((Number) ws.get("company_id")).longValue();
            var plan = resolvePlan(String.valueOf(ws.get("tc")));
            int limit = plan.compLimit() + ((Number) ws.get("ex")).intValue();
            boolean onboardingDone = Boolean.TRUE.equals(ws.get("onb"));
            List<Long> clean = companyIds == null ? List.of() : companyIds.stream().filter(id -> id != null && id > 0 && id != ownId).distinct().toList();
            if (clean.isEmpty()) throw new IllegalArgumentException("Выберите хотя бы одного конкурента");
            if (clean.size() > limit) throw new IllegalArgumentException("Лимит вашего тарифа: " + limit + " конкурентов");

            String in = String.join(",", Collections.nCopies(clean.size(), "?"));
            Set<Long> validIds = new LinkedHashSet<>(jdbc.query(
                    "SELECT id FROM app.platform_companies WHERE id IN (" + in + ") AND is_active = TRUE",
                    (rs, i) -> rs.getLong("id"), clean.toArray()));
            List<Long> orderedValid = clean.stream().filter(validIds::contains).toList();
            if (orderedValid.isEmpty()) throw new IllegalArgumentException("Выбранные конкуренты не найдены в базе");

            Map<Long, Integer> distByComp = new HashMap<>();
            String vIn = String.join(",", Collections.nCopies(orderedValid.size(), "?"));
            Object[] distArgs = new Object[orderedValid.size() + 1];
            distArgs[0] = ownId;
            for (int i = 0; i < orderedValid.size(); i++) distArgs[i + 1] = orderedValid.get(i);
            jdbc.query("""
                    SELECT target_company_id, MIN(COALESCE(ROUND(distance_km * 1000), 0))::int AS dist_m
                    FROM collect.salon_competitor_edges
                    WHERE source_company_id = ? AND target_company_id IN (""" + vIn + """
                    ) GROUP BY target_company_id
                    """, rs -> {
                distByComp.put(rs.getLong("target_company_id"), rs.getInt("dist_m"));
            }, distArgs);

            jdbc.update("DELETE FROM saas.tracked_salons WHERE workspace_id = ? AND role = 'COMPETITOR'", workspaceId);
            int ord = 1;
            for (long id : orderedValid) {
                int distM = distByComp.getOrDefault(id, 0);
                jdbc.update("""
                        INSERT INTO saas.tracked_salons (workspace_id, company_id, role, distance_m, sort_order, source, is_active)
                        VALUES (?, ?, 'COMPETITOR', ?, ?, 'MANUAL', true)
                        ON CONFLICT (workspace_id, company_id) DO UPDATE
                        SET is_active = true, sort_order = EXCLUDED.sort_order, distance_m = EXCLUDED.distance_m, source = 'MANUAL'
                        """, workspaceId, id, distM, ord++);
            }
            markRematchNeededInTx(workspaceId);
            shouldReseed[0] = !onboardingDone && !manualServicesSavedWs.contains(workspaceId);
        });
        if (matchingClient != null) {
            matchingClient.requestRematch(workspaceId, shouldReseed[0]);
        }
        return getState(workspaceId);
    }

    public Map<String, Object> saveServices(long workspaceId, List<Long> serviceIds, List<String> canonicalCodes) {
        runInTx(() -> saveServicesInTx(workspaceId, serviceIds, canonicalCodes));
        if (matchingClient != null) {
            matchingClient.requestRematch(workspaceId, false);
        }
        return getState(workspaceId);
    }

    private void saveServicesInTx(long workspaceId, List<Long> serviceIds, List<String> canonicalCodes) {
        jdbc.queryForObject("SELECT id FROM saas.workspaces WHERE id = ? FOR UPDATE", Long.class, workspaceId);
        Map<String, Object> ws = jdbc.queryForMap(
                "SELECT company_id, COALESCE(tariff_code,'rhythm') AS tc FROM saas.workspaces WHERE id = ?",
                workspaceId);
        long ownCompanyId = ((Number) ws.get("company_id")).longValue();
        int svcLimit = resolvePlan(String.valueOf(ws.get("tc"))).servicesLimit();

        List<Long> cleanIds = new ArrayList<>();
        if (serviceIds != null) {
            for (Long id : serviceIds) {
                if (id != null && id > 0 && !cleanIds.contains(id)) cleanIds.add(id);
            }
        }
        List<String> pureCodes = new ArrayList<>();
        if (canonicalCodes != null) {
            for (String code : canonicalCodes) {
                if (code == null || code.isBlank()) continue;
                String t = code.trim();
                if (t.startsWith(SVC_ROW_PREFIX)) {
                    try {
                        long id = Long.parseLong(t.substring(SVC_ROW_PREFIX.length()));
                        if (id > 0 && !cleanIds.contains(id)) cleanIds.add(id);
                    } catch (NumberFormatException ignored) {}
                } else if (t.length() <= 80 && !pureCodes.contains(t)) {
                    pureCodes.add(t);
                }
            }
        }

        if (!cleanIds.isEmpty()) {
            if (cleanIds.size() > svcLimit) {
                throw new IllegalArgumentException("Лимит вашего тарифа: " + svcLimit + " услуг");
            }
            String in = String.join(",", Collections.nCopies(cleanIds.size(), "?"));
            Map<Long, String> titleById = new HashMap<>();
            jdbc.query("""
                    SELECT id, name FROM collect.salon_services
                    WHERE id IN (""" + in + """
                    ) AND company_id = ? AND is_active = TRUE
                      AND (COALESCE(price_min, 0) > 0 OR COALESCE(price_max, 0) > 0)
                    """, rs -> {
                titleById.put(rs.getLong("id"), cleanServiceTitle(rs.getString("name")));
            }, appendArg(cleanIds, ownCompanyId));
            List<Long> validIds = cleanIds.stream().filter(titleById::containsKey).toList();
            if (validIds.isEmpty()) {
                throw new IllegalArgumentException("Выберите хотя бы одну услугу вашего салона");
            }
            boolean hasOwnCol = supportsOwnServiceId();
            jdbc.update("DELETE FROM saas.tracked_services WHERE workspace_id = ?", workspaceId);
            int ord = 1;
            for (long sid : validIds) {
                String rowKey = SVC_ROW_PREFIX + sid;
                String title = titleById.get(sid);
                if (hasOwnCol) {
                    jdbc.update("""
                            INSERT INTO saas.tracked_services (workspace_id, canonical_code, own_service_id, title_ru, sort_order, is_active)
                            VALUES (?, ?, ?, ?, ?, true)
                            """, workspaceId, rowKey, sid, title, ord++);
                } else {
                    jdbc.update("""
                            INSERT INTO saas.tracked_services (workspace_id, canonical_code, title_ru, sort_order, is_active)
                            VALUES (?, ?, ?, ?, true)
                            """, workspaceId, rowKey, title, ord++);
                }
            }
            markManualServicesSaved(workspaceId);
            markRematchNeededInTx(workspaceId);
            return;
        }

        if (pureCodes.isEmpty()) {
            throw new IllegalArgumentException("Выберите хотя бы одну услугу");
        }
        if (pureCodes.size() > svcLimit) {
            throw new IllegalArgumentException("Лимит вашего тарифа: " + svcLimit + " услуг");
        }
        jdbc.update("DELETE FROM saas.tracked_services WHERE workspace_id = ?", workspaceId);
        int ord = 1;
        for (String code : pureCodes) {
            String title = jdbc.query(
                    "SELECT COALESCE(MIN(title_ru), ?) FROM collect.service_taxonomy WHERE canonical_code = ?",
                    rs -> rs.next() ? cleanServiceTitle(rs.getString(1)) : code, code, code);
            jdbc.update("""
                    INSERT INTO saas.tracked_services (workspace_id, canonical_code, title_ru, sort_order, is_active)
                    VALUES (?, ?, ?, ?, true)
                    """, workspaceId, code, title, ord++);
        }
        markManualServicesSaved(workspaceId);
        markRematchNeededInTx(workspaceId);
    }

    public Map<String, Object> saveSchedule(long workspaceId, int reportDayOfWeek, int reportHour, String timezone, Long tgUserId, String tgUsername) {
        runInTx(() -> {
            int dow = Math.max(1, Math.min(7, reportDayOfWeek));
            int hour = Math.max(0, Math.min(23, reportHour));
            String tz = normalizeTimezone(timezone);
            if (supportsNotifTimezone()) {
                jdbc.update("""
                        INSERT INTO saas.notification_settings (workspace_id, report_day_of_week, report_hour, timezone, channel_telegram, updated_at)
                        VALUES (?, ?, ?, ?, true, clock_timestamp())
                        ON CONFLICT (workspace_id) DO UPDATE SET
                            report_day_of_week = EXCLUDED.report_day_of_week,
                            report_hour = EXCLUDED.report_hour,
                            timezone = EXCLUDED.timezone,
                            channel_telegram = true,
                            updated_at = clock_timestamp()
                        """, workspaceId, dow, hour, tz);
            } else {
                jdbc.update("""
                        INSERT INTO saas.notification_settings (workspace_id, report_day_of_week, report_hour, channel_telegram, updated_at)
                        VALUES (?, ?, ?, true, clock_timestamp())
                        ON CONFLICT (workspace_id) DO UPDATE SET
                            report_day_of_week = EXCLUDED.report_day_of_week,
                            report_hour = EXCLUDED.report_hour,
                            channel_telegram = true,
                            updated_at = clock_timestamp()
                        """, workspaceId, dow, hour);
            }
            if (tgUserId != null && tgUserId > 0) {
                upsertPrimaryTelegramRecipient(workspaceId, tgUserId, tgUsername);
            }
        });
        return getState(workspaceId);
    }

    public Map<String, Object> completeOnboarding(MiniAppPrincipal principal) {
        long workspaceId = principal.workspaceId();
        Map<String, Object> authAccess = txTemplate != null
                ? txTemplate.execute(st -> completeOnboardingInTx(principal))
                : completeOnboardingInTx(principal);
        // Call getState strictly AFTER commit so any PixieCore rematch never deadlocks on FOR UPDATE
        Map<String, Object> state = getState(workspaceId);
        Map<String, Object> resp = new LinkedHashMap<>(state);
        resp.put("cabinetAccess", authAccess);
        return resp;
    }

    private Map<String, Object> completeOnboardingInTx(MiniAppPrincipal principal) {
        long workspaceId = principal.workspaceId();
        boolean wsV30 = supportsWsV30();

        // Lock workspace row FOR UPDATE to prevent double-tap duplicate webhooks / duplicate PDFs
        Map<String, Object> wsLock = wsV30
                ? jdbc.queryForMap("""
                        SELECT COALESCE(onboarding_completed, false) AS onb,
                               COALESCE(first_report_status, 'NONE') AS frs,
                               COALESCE(tariff_code, 'rhythm') AS tc,
                               COALESCE(city, 'краснодар') AS city
                        FROM saas.workspaces WHERE id = ? FOR UPDATE
                        """, workspaceId)
                : jdbc.queryForMap("""
                        SELECT COALESCE(onboarding_completed, false) AS onb,
                               'NONE' AS frs,
                               COALESCE(tariff_code, 'rhythm') AS tc,
                               COALESCE(city, 'краснодар') AS city
                        FROM saas.workspaces WHERE id = ? FOR UPDATE
                        """, workspaceId);
        boolean wasAlreadyOnboarded = Boolean.TRUE.equals(wsLock.get("onb"));
        String prevReportStatus = String.valueOf(wsLock.get("frs"));
        PlanInfo plan = resolvePlan(String.valueOf(wsLock.get("tc")));
        String city = String.valueOf(wsLock.get("city"));

        Integer compCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM saas.tracked_salons WHERE workspace_id = ? AND role = 'COMPETITOR' AND is_active = TRUE",
                Integer.class, workspaceId);
        if (compCnt == null || compCnt == 0) {
            throw new IllegalArgumentException("Выберите хотя бы одного конкурента перед запуском");
        }
        Integer svcCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM saas.tracked_services WHERE workspace_id = ? AND is_active = TRUE",
                Integer.class, workspaceId);
        if (svcCnt == null || svcCnt == 0) {
            throw new IllegalArgumentException("Выберите хотя бы одну услугу перед запуском");
        }

        if (wasAlreadyOnboarded && ("QUEUED".equals(prevReportStatus) || "GENERATING".equals(prevReportStatus) || "READY".equals(prevReportStatus))) {
            // Idempotent return on double-tap / retry — do NOT emit duplicate webhook or expire active 6-digit code
            return reuseOrIssueCabinetAuthAccess(principal.userId(), workspaceId, principal.telegramUserId());
        }
        manualServicesSavedWs.remove(workspaceId);

        if (wsV30) {
            jdbc.update("""
                    UPDATE saas.workspaces
                    SET onboarding_completed = true,
                        first_report_status = CASE WHEN first_report_sent = true THEN 'READY' ELSE 'QUEUED' END,
                        updated_at = clock_timestamp()
                    WHERE id = ?
                    """, workspaceId);
        } else {
            jdbc.update("UPDATE saas.workspaces SET onboarding_completed = true, updated_at = clock_timestamp() WHERE id = ?", workspaceId);
        }

        if (principal.telegramUserId() != null && principal.telegramUserId() > 0) {
            upsertPrimaryTelegramRecipient(workspaceId, principal.telegramUserId(), principal.tgUsername());
        }

        Map<String, Object> authAccess = issueCabinetAuthAccess(principal.userId(), workspaceId, principal.telegramUserId());
        Map<String, Object> schedMap = loadSchedule(workspaceId, city, plan.isDaily());

        Long lineflowContactId = loadLineflowContactId(workspaceId);
        Long tgChatId = principal.telegramUserId() != null ? principal.telegramUserId() : loadOwnerTelegramChatId(workspaceId);

        String eventId = "onb_" + workspaceId + "_" + Instant.now().toEpochMilli();
        Map<String, Object> webhookPayload = new LinkedHashMap<>();
        webhookPayload.put("eventId", eventId);
        webhookPayload.put("workspaceId", workspaceId);
        webhookPayload.put("companyId", principal.companyId());
        webhookPayload.put("lineflowContactId", lineflowContactId);
        webhookPayload.put("telegramUserId", tgChatId);
        webhookPayload.put("tariffCode", plan.code());
        webhookPayload.put("competitorsCount", compCnt);
        webhookPayload.put("servicesCount", svcCnt);
        webhookPayload.put("reportDayOfWeek", schedMap.get("reportDayOfWeek"));
        webhookPayload.put("reportHour", schedMap.get("reportHour"));
        webhookPayload.put("timezone", schedMap.get("timezone"));
        webhookPayload.put("cabinetCode", authAccess.get("code"));
        webhookPayload.put("cabinetFormattedCode", authAccess.get("formattedCode"));
        webhookPayload.put("cabinetUrl", cabinetBaseUrl);
        webhookPayload.put("cabinetMagicLinkUrl", authAccess.get("magicLinkUrl"));
        webhookDispatcher.enqueueAndDispatchAsync(eventId, workspaceId, webhookPayload);

        return authAccess;
    }

    public Map<String, Object> resetOnboarding(long workspaceId) {
        runInTx(() -> {
            manualServicesSavedWs.remove(workspaceId);
            if (supportsWsV30()) {
                jdbc.update("""
                        UPDATE saas.workspaces
                        SET onboarding_completed = false, first_report_sent = false, first_report_status = 'NONE', updated_at = clock_timestamp()
                        WHERE id = ?
                        """, workspaceId);
            } else {
                jdbc.update("UPDATE saas.workspaces SET onboarding_completed = false, updated_at = clock_timestamp() WHERE id = ?", workspaceId);
            }
        });
        return getState(workspaceId);
    }

    public String createCabinetMagicLink(long userId, long workspaceId) {
        byte[] buf = new byte[24];
        random.nextBytes(buf);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
        Timestamp exp = Timestamp.from(Instant.now().plus(15, ChronoUnit.MINUTES));
        jdbc.update("INSERT INTO saas.magic_links (token, user_id, workspace_id, expires_at) VALUES (?, ?, ?, ?)",
                token, userId, workspaceId, exp);
        return cabinetBaseUrl + "/auth/magic?token=" + token;
    }

    @Transactional
    public Map<String, Object> reuseOrIssueCabinetAuthAccess(long userId, long workspaceId, Long telegramChatId) {
        if (supportsAuthChallenges()) {
            List<String> existing = jdbc.query("""
                    SELECT short_code FROM saas.cabinet_auth_challenges
                    WHERE mode = 'BOT_CODE' AND status = 'PENDING'
                      AND user_id = ? AND workspace_id = ? AND expires_at > clock_timestamp() + INTERVAL '2 minutes'
                    ORDER BY id DESC LIMIT 1
                    """, (rs, i) -> rs.getString("short_code"), userId, workspaceId);
            if (!existing.isEmpty() && existing.get(0) != null && existing.get(0).length() == 6) {
                String code = existing.get(0);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("cabinetUrl", cabinetBaseUrl);
                out.put("magicLinkUrl", createCabinetMagicLink(userId, workspaceId));
                out.put("code", code);
                out.put("formattedCode", code.substring(0, 3) + " " + code.substring(3));
                out.put("expiresInMinutes", 10);
                return out;
            }
        }
        return issueCabinetAuthAccess(userId, workspaceId, telegramChatId);
    }

    /**
     * Issues a globally unique Variant 2A 6-digit login code (backed by partial UNIQUE index)
     * plus a 15-minute 1-click Magic Link (for Desktop Telegram).
     */
    @Transactional
    public Map<String, Object> issueCabinetAuthAccess(long userId, long workspaceId, Long telegramChatId) {
        String magicUrl = createCabinetMagicLink(userId, workspaceId);
        String code = null;
        if (supportsAuthChallenges()) {
            // Scope expiry strictly to this user to prevent cross-tenant lock contention/deadlocks
            jdbc.update("""
                    UPDATE saas.cabinet_auth_challenges
                    SET status = 'EXPIRED'
                    WHERE mode = 'BOT_CODE' AND status = 'PENDING' AND user_id = ?
                    """, userId);
            Timestamp exp = Timestamp.from(Instant.now().plus(10, ChronoUnit.MINUTES));
            for (int attempt = 0; attempt < 16; attempt++) {
                String candidate = String.format("%06d", random.nextInt(1_000_000));
                if (TRIVIAL_CODES.contains(candidate)) continue;
                byte[] cBuf = new byte[18];
                random.nextBytes(cBuf);
                String chlToken = "chl_" + Base64.getUrlEncoder().withoutPadding().encodeToString(cBuf);
                int ins = jdbc.update("""
                        INSERT INTO saas.cabinet_auth_challenges (
                            challenge_token, short_code, mode, status,
                            user_id, workspace_id, telegram_chat_id, expires_at
                        ) VALUES (?, ?, 'BOT_CODE', 'PENDING', ?, ?, ?, ?)
                        ON CONFLICT (short_code) WHERE mode = 'BOT_CODE' AND status = 'PENDING' AND short_code IS NOT NULL
                        DO NOTHING
                        """, chlToken, candidate, userId, workspaceId, telegramChatId, exp);
                if (ins == 1) {
                    code = candidate;
                    break;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cabinetUrl", cabinetBaseUrl);
        out.put("magicLinkUrl", magicUrl);
        if (code != null) {
            out.put("code", code);
            out.put("formattedCode", code.substring(0, 3) + " " + code.substring(3));
            out.put("expiresInMinutes", 10);
        }
        return out;
    }

    public String getLatestReportFileName(long workspaceId) {
        List<String> rows = jdbc.query("""
                SELECT COALESCE(file_name, 'Pixie_Report.pdf') AS file_name
                FROM saas.report_archive
                WHERE workspace_id = ? AND pdf_bytes IS NOT NULL
                ORDER BY created_at DESC, id DESC
                LIMIT 1
                """, (rs, i) -> rs.getString("file_name"), workspaceId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> getLatestReportPdf(long workspaceId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT COALESCE(file_name, 'Pixie_Report.pdf') AS file_name, pdf_bytes
                FROM saas.report_archive
                WHERE workspace_id = ? AND pdf_bytes IS NOT NULL
                ORDER BY created_at DESC, id DESC
                LIMIT 1
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("fileName", rs.getString("file_name"));
            m.put("bytes", rs.getBytes("pdf_bytes"));
            return m;
        }, workspaceId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> switchTariff(long workspaceId, String code) {
        runInTx(() -> {
            jdbc.queryForObject("SELECT id FROM saas.workspaces WHERE id = ? FOR UPDATE", Long.class, workspaceId);
            PlanInfo p = findExactPlan(code);
            if (p == null) {
                throw new IllegalArgumentException("Неизвестный тариф: " + code);
            }
            jdbc.update("UPDATE saas.workspaces SET tariff_code = ?, auto_renew = true, status = 'ACTIVE', updated_at = clock_timestamp() WHERE id = ?",
                    p.code(), workspaceId);
            Integer extraComp = jdbc.queryForObject(
                    "SELECT COALESCE(extra_competitors_slots, 0) FROM saas.workspaces WHERE id = ?",
                    Integer.class, workspaceId);
            int maxComps = p.compLimit() + (extraComp == null ? 0 : extraComp);
            jdbc.update("""
                    UPDATE saas.tracked_salons SET is_active = FALSE
                    WHERE id IN (
                        SELECT id FROM saas.tracked_salons
                        WHERE workspace_id = ? AND role = 'COMPETITOR' AND is_active = TRUE
                        ORDER BY sort_order ASC, id ASC
                        OFFSET ?
                    )
                    """, workspaceId, maxComps);
            jdbc.update("""
                    UPDATE saas.tracked_services SET is_active = FALSE
                    WHERE id IN (
                        SELECT id FROM saas.tracked_services
                        WHERE workspace_id = ? AND is_active = TRUE
                        ORDER BY sort_order ASC, id ASC
                        OFFSET ?
                    )
                    """, workspaceId, p.servicesLimit());
            markRematchNeededInTx(workspaceId);
        });
        if (matchingClient != null) {
            matchingClient.requestRematch(workspaceId, false);
        }
        return getState(workspaceId);
    }

    public Map<String, Object> cancelSubscription(long workspaceId) {
        runInTx(() -> {
            jdbc.queryForObject("SELECT id FROM saas.workspaces WHERE id = ? FOR UPDATE", Long.class, workspaceId);
            jdbc.update("""
                    UPDATE saas.workspaces
                    SET auto_renew = false,
                        status = CASE WHEN status = 'ACTIVE' THEN 'CANCELLED_AT_PERIOD_END' ELSE status END,
                        updated_at = clock_timestamp()
                    WHERE id = ?
                    """, workspaceId);
        });
        return getState(workspaceId);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private Map<String, Object> mapWorkspaceRow(java.sql.ResultSet rs, String firstStatus) throws java.sql.SQLException {
        PlanInfo plan = resolvePlan(rs.getString("tariff_code"));
        int limit = plan.compLimit() + rs.getInt("extra_comp");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("workspaceId", rs.getLong("id"));
        m.put("companyId", rs.getLong("company_id"));
        m.put("salonName", rs.getString("name"));
        m.put("city", rs.getString("city"));
        m.put("tariffCode", plan.code());
        m.put("tariffName", plan.nameRu());
        m.put("tariffTagline", plan.tagline());
        m.put("tariffPriceRub", plan.priceRub());
        m.put("mascotAsset", plan.mascot());
        m.put("competitorsLimit", limit);
        m.put("servicesLimit", plan.servicesLimit());
        m.put("isDaily", plan.isDaily());
        m.put("onboardingCompleted", rs.getBoolean("onb"));
        m.put("firstReportSent", rs.getBoolean("first_sent"));
        m.put("firstReportStatus", firstStatus);
        m.put("autoRenew", rs.getBoolean("auto_renew"));
        return m;
    }

    private Map<String, Object> loadSchedule(long workspaceId, String city, boolean isDaily) {
        String defaultTz = guessTimezoneForCity(city);
        List<Map<String, Object>> rows = supportsNotifTimezone()
                ? jdbc.query("""
                        SELECT report_day_of_week, report_hour, COALESCE(timezone, ?) AS tz
                        FROM saas.notification_settings
                        WHERE workspace_id = ?
                        """, (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("reportDayOfWeek", rs.getInt("report_day_of_week"));
                    m.put("reportHour", rs.getInt("report_hour"));
                    m.put("timezone", rs.getString("tz"));
                    m.put("isDaily", isDaily);
                    return m;
                }, defaultTz, workspaceId)
                : jdbc.query("""
                        SELECT report_day_of_week, report_hour
                        FROM saas.notification_settings
                        WHERE workspace_id = ?
                        """, (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("reportDayOfWeek", rs.getInt("report_day_of_week"));
                    m.put("reportHour", rs.getInt("report_hour"));
                    m.put("timezone", defaultTz);
                    m.put("isDaily", isDaily);
                    return m;
                }, workspaceId);
        if (!rows.isEmpty()) return rows.get(0);
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("reportDayOfWeek", 1);
        def.put("reportHour", 9);
        def.put("timezone", defaultTz);
        def.put("isDaily", isDaily);
        return def;
    }

    private void seedDefaults(long workspaceId, long companyId, int compLimit, int svcLimit, String city, String safeTg, Long tgUserId) {
        reseedInitialCompetitors(workspaceId, companyId, compLimit);
        ensureScheduleAndRecipient(workspaceId, city, safeTg, tgUserId);
    }

    private void reseedInitialCompetitors(long workspaceId, long companyId, int compLimit) {
        manualServicesSavedWs.remove(workspaceId);
        jdbc.update("""
                INSERT INTO saas.tracked_salons (workspace_id, company_id, role, distance_m, sort_order, source, is_active)
                VALUES (?, ?, 'OWN', 0, 0, 'AUTO', true) ON CONFLICT DO NOTHING
                """, workspaceId, companyId);
        jdbc.update("DELETE FROM saas.tracked_salons WHERE workspace_id = ? AND role = 'COMPETITOR'", workspaceId);
        List<long[]> comps = jdbc.query("""
                SELECT e.target_company_id, COALESCE(ROUND(e.distance_km * 1000), 0)::int AS dist_m
                FROM collect.salon_competitor_edges e
                JOIN app.platform_companies c ON c.id = e.target_company_id
                WHERE e.source_company_id = ? AND c.is_active = TRUE
                ORDER BY e.service_overlap_pct DESC NULLS LAST,
                         e.shared_codes_count DESC NULLS LAST,
                         e.distance_km ASC NULLS LAST,
                         e.rank_order ASC,
                         e.target_company_id ASC
                LIMIT ?
                """, (rs, i) -> new long[]{rs.getLong("target_company_id"), rs.getInt("dist_m")}, companyId, compLimit);
        int ord = 1;
        for (long[] c : comps) {
            jdbc.update("""
                    INSERT INTO saas.tracked_salons (workspace_id, company_id, role, distance_m, sort_order, source, is_active)
                    VALUES (?, ?, 'COMPETITOR', ?, ?, 'AUTO', true) ON CONFLICT DO NOTHING
                    """, workspaceId, c[0], (int) c[1], ord++);
        }
    }

    private void ensureScheduleAndRecipient(long workspaceId, String city, String safeTg, Long tgUserId) {
        String tz = guessTimezoneForCity(city);
        if (supportsNotifTimezone()) {
            jdbc.update("""
                    INSERT INTO saas.notification_settings (workspace_id, report_day_of_week, report_hour, timezone, channel_telegram)
                    VALUES (?, 1, 9, ?, true)
                    ON CONFLICT (workspace_id) DO NOTHING
                    """, workspaceId, tz);
        } else {
            jdbc.update("""
                    INSERT INTO saas.notification_settings (workspace_id, report_day_of_week, report_hour, channel_telegram)
                    VALUES (?, 1, 9, true)
                    ON CONFLICT (workspace_id) DO NOTHING
                    """, workspaceId);
        }
        if (tgUserId != null && tgUserId > 0) {
            upsertPrimaryTelegramRecipient(workspaceId, tgUserId, safeTg);
        }
    }

    private void upsertPrimaryTelegramRecipient(long workspaceId, long tgUserId, String tgUsername) {
        String ref = !cleanUsername(tgUsername).isEmpty() ? "@" + cleanUsername(tgUsername) : "tg:" + tgUserId;
        if (supportsRecipientTgChat()) {
            jdbc.update("""
                    INSERT INTO saas.workspace_recipients (workspace_id, channel, recipient_ref, label, telegram_chat_id, is_active)
                    VALUES (?, 'TELEGRAM', ?, 'Основной аккаунт владельца', ?, true)
                    ON CONFLICT (workspace_id, channel, recipient_ref) DO UPDATE
                    SET telegram_chat_id = EXCLUDED.telegram_chat_id, is_active = true
                    """, workspaceId, ref, tgUserId);
        } else {
            jdbc.update("""
                    INSERT INTO saas.workspace_recipients (workspace_id, channel, recipient_ref, label, is_active)
                    VALUES (?, 'TELEGRAM', ?, 'Основной аккаунт владельца', true)
                    ON CONFLICT (workspace_id, channel, recipient_ref) DO NOTHING
                    """, workspaceId, ref);
        }
    }

    private Long loadLineflowContactId(long workspaceId) {
        if (!supportsWsV30()) return null;
        return jdbc.query("SELECT lineflow_contact_id FROM saas.workspaces WHERE id = ?",
                rs -> {
                    if (!rs.next()) return null;
                    long v = rs.getLong(1);
                    return rs.wasNull() ? null : v;
                }, workspaceId);
    }

    private Long loadOwnerTelegramChatId(long workspaceId) {
        return jdbc.query("""
                SELECT u.telegram_chat_id
                FROM saas.workspaces w
                JOIN saas.users u ON u.id = w.owner_user_id
                WHERE w.id = ?
                """, rs -> {
            if (!rs.next()) return null;
            long v = rs.getLong(1);
            return rs.wasNull() ? null : v;
        }, workspaceId);
    }

    public static String guessTimezoneForCity(String city) {
        if (city == null || city.isBlank()) return "Europe/Moscow";
        String c = city.trim().toLowerCase(Locale.ROOT);
        if (c.contains("калининград")) return "Europe/Kaliningrad";
        if (c.contains("самар") || c.contains("тольятт") || c.contains("ижевск") || c.contains("ульяновск") || c.contains("саратов") || c.contains("астрахан")) return "Europe/Samara";
        if (c.contains("екатеринбург") || c.contains("челябинск") || c.contains("перм") || c.contains("уфа") || c.contains("тюмен") || c.contains("сургут") || c.contains("оренбург")) return "Asia/Yekaterinburg";
        if (c.contains("омск")) return "Asia/Omsk";
        if (c.contains("новосибирск") || c.contains("красноярск") || c.contains("томск") || c.contains("барнаул") || c.contains("кемеров") || c.contains("новокузнецк")) return "Asia/Krasnoyarsk";
        if (c.contains("иркутск") || c.contains("улан-удэ")) return "Asia/Irkutsk";
        if (c.contains("якутск") || c.contains("чита")) return "Asia/Yakutsk";
        if (c.contains("владивосток") || c.contains("хабаровск")) return "Asia/Vladivostok";
        return "Europe/Moscow";
    }

    public static String normalizeTimezone(String tz) {
        if (tz == null || tz.isBlank()) return "Europe/Moscow";
        try {
            return ZoneId.of(tz.trim()).getId();
        } catch (Exception ignored) {
            return "Europe/Moscow";
        }
    }

    private static String cleanServiceTitle(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s+", " ").trim();
    }

    private static String cleanUsername(String s) {
        if (s == null) return "";
        return s.trim().replaceFirst("^@", "");
    }

    private static Object[] appendArg(Collection<Long> ids, long extra) {
        Object[] args = new Object[ids.size() + 1];
        int idx = 0;
        for (Long id : ids) args[idx++] = id;
        args[idx] = extra;
        return args;
    }

    /**
     * Resets a test workspace back to unpaid / pre-onboarding state so the post-payment Telegram flow
     * can be re-tested cleanly from scratch.
     */
    @Transactional
    public int resetTestWorkspace(Long companyId, Long telegramChatId) {
        List<Long> wsIds = new ArrayList<>();
        if (companyId != null && companyId > 0 && telegramChatId != null && telegramChatId > 0) {
            // When both companyId and telegramChatId are provided, prefer workspaces owned by that telegramChatId
            wsIds.addAll(jdbc.queryForList("""
                    SELECT w.id FROM saas.workspaces w
                    LEFT JOIN saas.users u ON u.id = w.owner_user_id
                    WHERE w.company_id = ? AND (u.telegram_chat_id = ? OR u.telegram_chat_id IS NULL)
                    """, Long.class, companyId, telegramChatId));
        } else if (companyId != null && companyId > 0) {
            wsIds.addAll(jdbc.queryForList(
                    "SELECT id FROM saas.workspaces WHERE company_id = ?", Long.class, companyId));
        }
        if (wsIds.isEmpty() && telegramChatId != null && telegramChatId > 0) {
            wsIds.addAll(jdbc.queryForList("""
                    SELECT w.id FROM saas.workspaces w
                    JOIN saas.users u ON u.id = w.owner_user_id
                    WHERE u.telegram_chat_id = ?
                    """, Long.class, telegramChatId));
        }
        if (wsIds.isEmpty()) return 0;

        int updated = 0;
        for (Long wid : wsIds) {
            manualServicesSavedWs.remove(wid);
            jdbc.update("DELETE FROM saas.tracked_salons WHERE workspace_id = ? AND role = 'COMPETITOR'", wid);
            jdbc.update("DELETE FROM saas.tracked_services WHERE workspace_id = ?", wid);
            jdbc.update("DELETE FROM saas.anchor_pairs WHERE workspace_id = ?", wid);
            if (supportsV31Matching()) {
                jdbc.update("DELETE FROM saas.workspace_service_ranks WHERE workspace_id = ?", wid);
                jdbc.update("UPDATE saas.workspaces SET rematch_needed = TRUE, rematched_at = NULL, matched_competitors_sig = NULL WHERE id = ?", wid);
            }
            jdbc.update("UPDATE saas.magic_links SET used_at = clock_timestamp() WHERE workspace_id = ? AND used_at IS NULL", wid);
            if (supportsWsV30()) {
                updated += jdbc.update("""
                        UPDATE saas.workspaces
                        SET onboarding_completed = FALSE,
                            first_report_sent = FALSE,
                            first_report_status = 'NONE',
                            paid_until = NULL,
                            auto_renew = FALSE,
                            status = 'TRIAL',
                            updated_at = clock_timestamp()
                        WHERE id = ?
                        """, wid);
                jdbc.update("DELETE FROM saas.onboarding_dispatch_outbox WHERE workspace_id = ?", wid);
                jdbc.update("UPDATE saas.cabinet_sessions SET revoked_at = clock_timestamp() WHERE workspace_id = ? AND revoked_at IS NULL", wid);
                if (supportsAuthChallenges()) {
                    jdbc.update("UPDATE saas.cabinet_auth_challenges SET status = 'EXPIRED' WHERE workspace_id = ? AND status IN ('PENDING', 'APPROVED')", wid);
                }
            } else {
                updated += jdbc.update("""
                        UPDATE saas.workspaces
                        SET onboarding_completed = FALSE,
                            first_report_sent = FALSE,
                            paid_until = NULL,
                            auto_renew = FALSE,
                            status = 'TRIAL',
                            updated_at = clock_timestamp()
                        WHERE id = ?
                        """, wid);
            }
        }
        return updated;
    }
}
