package com.sitemonitor.service;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.AuditLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.AuditLogRepository;
import com.sitemonitor.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * System Health "Kullanıcı / Oturum İzleme" akordiyonu için toplulaştırma servisi.
 *
 * <p>Veri kaynağı: {@code audit_log} (LOGIN / LOGIN_FAILED; outcome SUCCESS/FAILURE/BLOCKED) +
 * {@code app_users.active_session_id} (tek-oturum). Şema değişikliği YOK — tek 7 günlük pencere
 * çekilip zaman kümeleme Java'da {@link #ZONE} (Europe/Istanbul) saatine göre yapılır. event_time
 * UTC ISO string olduğundan grafik {@code ts}'leri yerel kova başlangıcının UTC ISO karşılığıdır
 * (MiniChart {@code new Date(ts+'Z')} ile tarayıcı yerel saatine çevirir → tutarlı).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserActivityService {

    private final AuditLogRepository auditLogRepo;
    private final AppUserRepository  userRepo;
    private final TeamRepository     teamRepo;
    private final UserService        userService;
    private final PageUsageService   pageUsage;      // sayfa kullanımı (#1)
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;   // anomali onayı (#3)
    private final AppSettingsService appSettings;    // oturum zaman aşımı (#2)

    /** Mesai saatleri (AuditService ile aynı anahtarlar) — ısı haritası mesai dışını gölgeler (#6). */
    @org.springframework.beans.factory.annotation.Value("${site.monitor.audit.office-start-hour:8}")
    private int officeStartHour = 8;
    @org.springframework.beans.factory.annotation.Value("${site.monitor.audit.office-end-hour:20}")
    private int officeEndHour = 20;

    /** Proje TZ'si: Europe/Istanbul (UTC+3, DST yok). */
    private static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final List<String> LOGIN_TYPES = List.of("LOGIN", "LOGIN_FAILED");
    private static final List<String> ANOMALY_KINDS =
            List.of("OFF_HOURS", "UNUSUAL_IP", "GEO_VELOCITY", "BRUTE_FORCE", "RATE_LIMITED");
    private static final int TOP_N = 10;
    private static final int DORMANT_DAYS = 30;        // atıl hesap eşiği (#5)
    private static final int DORMANT_LONG_DAYS = 90;
    private static final int USAGE_DAYS = 7;           // sayfa kullanımı penceresi (#1)
    private static final int RECENT_ANOMALIES = 20;
    /** Kullanıcı zaman çizelgesinde okunan en fazla satır (en yeni önce; aşılırsa yanıtta {@code truncated}). */
    static final int TIMELINE_MAX_ROWS = 5_000;
    private static final int HEATMAP_CELL_CAP = 200;   // hücre başına en fazla login detayı
    private static final int DETAIL_CAP = 500;         // KPI drill-down liste üst sınırı
    /** Atıl hesaplar TAM liste tavanı (2026-10-09, {@link #getDormantAccounts}): istatistikler listeden türetilir.
     *  Toplu pasife alma aracının tavanıyla aynı (5000); aşılırsa {@code meta.truncated}. Yoklanan özet DETAIL_CAP'te. */
    static final int DORMANT_CAP = 5000;
    /** Tam atıl listesi belleği — bütün görüntüleyicilerce paylaşılır (tek anahtar). */
    private final com.sitemonitor.util.TtlMemo<Map<String, Object>> dormantMemo = new com.sitemonitor.util.TtlMemo<>(1);
    @org.springframework.beans.factory.annotation.Value("${site.monitor.user-activity.dormant-cache-ms:30000}")
    private long dormantCacheMs = 30_000;
    private static final long MAX_RANGE_DAYS = 31;     // esnek seri sorgusu üst sınırı
    private static final long DAY_SECONDS = 86_400L;

    private enum Gran { DAY, HOUR, MINUTE }

    /** Tek payload — frontend tek çağrı yapar, mevcut 30 sn yenilemeye bağlanır.
     *  60 sn cache: 7 günlük audit login penceresini + Java-tarafı agregasyonu her ~30sn açılışta
     *  yeniden çalıştırmaz (audit_log ölçeklenince önemli). Auth SystemController'da kalır. */
    @org.springframework.cache.annotation.Cacheable("user-activity-overview")
    public Map<String, Object> getOverview() {
        // A5 D-2 (2026-09-29): pencere = günlük serinin İLK kovasının başlangıcı (İstanbul takvim günü) — kayan "şimdi − 7 gün"
        // ile kova toplamı ≠ özet toplamı oluyordu (ilk kovadan önceki saatler özete giriyor, seriden düşüyordu).
        String since7d = tsOf(bucketStarts(Gran.DAY).get(0));
        // 2026-12-24 perf: 7 günlük pencere ve 4 haftalık ısı haritaları ayrı ayrı TAM varlık okuyordu (aynı satırlar iki
        // kez, detail TEXT dahil). Artık en eski sınırdan TEK dar okuma; pencere Java'da aynı kuralla (eventTime >= sınır)
        // süzülür. Isı haritası penceresi (bu haftanın Pazartesi'si − 3 hafta) her zaman 7 günden eskidir.
        String sinceHeat = heatmapSince();
        String readSince = sinceHeat.compareTo(since7d) < 0 ? sinceHeat : since7d;
        List<AuditLog> rows = loginRowsSince(readSince);
        List<AuditLog> window = new ArrayList<>();
        for (AuditLog a : rows) {
            String t = a.getEventTime();
            if (t != null && t.compareTo(since7d) >= 0) window.add(a);
        }
        Map<Long, String> teamNames = teamNameMap();
        List<AppUser> allUsers = activityUsers();
        Map<String, AppUser> usersByName = byName(allUsers);   // username → AppUser (ad/soyad/resim drill-down için)

        List<Map<String, Object>> activeUsers = buildActiveUsers(allUsers, teamNames);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary",      buildSummary(window, activeUsers.size(), usersByName));
        out.put("active_users", activeUsers);
        out.put("login_status", buildLoginStatus(usersByName, teamNames));   // ek sorgu yok (usersByName zaten yüklü)
        out.put("series",       buildSeries(window));
        out.put("top_users",    buildTopUsers(window, usersByName));
        out.put("top_sources",  buildTopSources(window));
        out.put("anomalies",    buildAnomalies(window, usersByName, teamNames));
        out.put("role_team",    buildRoleTeam(window, teamNames, usersByName));
        out.put("heatmaps",     buildWeeklyHeatmaps(rows));   // bu hafta + 3 önceki (her biri from/to'lu)
        out.put("details",      buildKpiDetails(window, usersByName, teamNames)); // KPI drill-down listeleri
        out.put("usage",        buildUsage(usersByName, teamNames));   // #1: sayfa kullanımı (7 gün)
        out.put("generated_at", ISO.format(Instant.now()));
        out.put("window_days",  7);
        out.put("office_hours", Map.of("start", officeStartHour, "end", officeEndHour));   // #6 ısı haritası gölgesi
        return out;
    }

    /** Esnek aralık + granülarite login serisi (grafik aralık seçimi / gün-navigasyonu / zoom).
     *  from/to UTC ISO; granularity = day|hour|minute. Aralık MAX_RANGE_DAYS ile sınırlanır. */
    public Map<String, Object> getLoginSeries(String fromIso, String toIso, String granularity) {
        Instant from = parse(fromIso);
        Instant to   = parse(toIso);
        if (from == null || to == null || !from.isBefore(to)) {
            return Map.of("buckets", List.of(), "granularity", "day");
        }
        if (Duration.between(from, to).toDays() > MAX_RANGE_DAYS) {
            from = to.minusSeconds(MAX_RANGE_DAYS * DAY_SECONDS);   // aralığı kırp
        }
        Gran g = switch (granularity == null ? "" : granularity.toLowerCase()) {
            case "minute" -> Gran.MINUTE;
            case "hour"   -> Gran.HOUR;
            default       -> Gran.DAY;
        };
        String fromKey = ISO.format(from), toKey = ISO.format(to);
        // 2026-12-24: satır (entity) taşınmaz — UTC saat / dakika × sonuç sayıları veritabanında gruplanır; İstanbul tam
        // saat farkında olduğu için kovalar satır satır hesapla birebir aynıdır (eskiden 31 güne kadar tüm satırlar yükleniyordu).
        List<Object[]> counts = g == Gran.MINUTE
                ? auditLogRepo.countLoginOutcomesByMinuteBetween(LOGIN_TYPES, fromKey, toKey)
                : auditLogRepo.countLoginOutcomesByHourBetween(LOGIN_TYPES, fromKey, toKey);
        List<Map<String, Object>> buckets = fillSeriesCounts(bucketRange(from, to, g), g, counts);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("buckets", buckets);
        out.put("granularity", g.name().toLowerCase());
        out.put("from", fromKey);
        out.put("to", toKey);
        return out;
    }

    /** Verilen [from,to] aralığını granülariteye göre kova başlangıçlarına böler (Europe/Istanbul). */
    private List<ZonedDateTime> bucketRange(Instant from, Instant to, Gran g) {
        List<ZonedDateTime> list = new ArrayList<>();
        ZonedDateTime cur = bucketStart(from.atZone(ZONE), g);
        int guard = 0;
        while (!cur.toInstant().isAfter(to) && guard < 100_000) {
            list.add(cur);
            cur = switch (g) {
                case DAY    -> cur.plusDays(1);
                case HOUR   -> cur.plusHours(1);
                case MINUTE -> cur.plusMinutes(1);
            };
            guard++;
        }
        return list;
    }

    // ── Summary ────────────────────────────────────────────────────────────────
    private Map<String, Object> buildSummary(List<AuditLog> window, int activeCount, Map<String, AppUser> usersByName) {
        String s24 = tsOf(bucketStarts(Gran.HOUR).get(0));   // A5 D-2: 24 saatlik özet = saatlik serinin ilk kovasından
        long s24Logins = 0, s24Failed = 0, s24Anom = 0;
        long d7Logins = 0, d7Failed = 0, d7Anom = 0;
        Set<String> users24 = new HashSet<>();
        Set<String> users7d = new HashSet<>();

        for (AuditLog a : window) {
            boolean success = "SUCCESS".equals(a.getOutcome());
            boolean anom = a.getAnomalyFlags() != null && !a.getAnomalyFlags().isBlank();
            if (success) { d7Logins++; if (a.getActor() != null) users7d.add(a.getActor()); }
            else d7Failed++;
            if (anom) d7Anom++;

            if (a.getEventTime() != null && a.getEventTime().compareTo(s24) >= 0) {
                if (success) { s24Logins++; if (a.getActor() != null) users24.add(a.getActor()); }
                else s24Failed++;
                if (anom) s24Anom++;
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("active_count",      activeCount);
        m.put("logins_24h",        s24Logins);
        m.put("failed_24h",        s24Failed);
        m.put("anomalies_24h",     s24Anom);
        m.put("unique_users_24h",  users24.size());
        m.put("logins_7d",         d7Logins);
        m.put("failed_7d",         d7Failed);
        m.put("anomalies_7d",      d7Anom);
        m.put("unique_users_7d",   users7d.size());
        // #5: atıl hesaplar — son giriş ≥30/90 gün önce ya da hiç; yalnız aktif hesaplar (pasifler zaten kapalı)
        String d30 = ISO.format(Instant.now().minusSeconds(DORMANT_DAYS * DAY_SECONDS));
        String d90 = ISO.format(Instant.now().minusSeconds(DORMANT_LONG_DAYS * DAY_SECONDS));
        long dormant30 = 0, dormant90 = 0, never = 0, total = 0;
        for (AppUser u : usersByName.values()) {
            if (!Boolean.TRUE.equals(u.getActive())) continue;
            total++;
            String ll = u.getLastLoginAt();
            if (ll == null || ll.isBlank()) { never++; dormant30++; dormant90++; continue; }
            if (ll.compareTo(d30) < 0) dormant30++;
            if (ll.compareTo(d90) < 0) dormant90++;
        }
        m.put("total_users",       total);
        m.put("dormant_30d",       dormant30);
        m.put("dormant_90d",       dormant90);
        m.put("never_logged_in",   never);
        m.put("tour",              TourStateService.summarize(usersByName.values()));   // ürün turu: tamamladı/kapattı/hiç görmedi (2026-09-13)
        return m;
    }

    // ── KPI drill-down (son 24 saat) — kartlara tıklayınca detay listeleri ──────
    private Map<String, Object> buildKpiDetails(List<AuditLog> window, Map<String, AppUser> usersByName,
                                                Map<Long, String> teamNames) {
        String s24 = ISO.format(Instant.now().minusSeconds(DAY_SECONDS));
        List<AuditLog> logins = new ArrayList<>();
        List<AuditLog> failed = new ArrayList<>();
        List<AuditLog> anoms  = new ArrayList<>();
        Map<String, long[]> userAgg = new LinkedHashMap<>();
        Map<String, String> userLast = new LinkedHashMap<>();
        for (AuditLog a : window) {
            if (a.getEventTime() == null || a.getEventTime().compareTo(s24) < 0) continue;
            if ("SUCCESS".equals(a.getOutcome())) {
                logins.add(a);
                if (a.getActor() != null) {
                    userAgg.computeIfAbsent(a.getActor(), k -> new long[1])[0]++;
                    userLast.merge(a.getActor(), a.getEventTime(), (c, n) -> n.compareTo(c) > 0 ? n : c);
                }
            } else {
                failed.add(a);
            }
            if (a.getAnomalyFlags() != null && !a.getAnomalyFlags().isBlank()) anoms.add(a);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("logins", eventRows(logins, usersByName, teamNames));
        out.put("failed", eventRows(failed, usersByName, teamNames));
        out.put("anomalies", eventRows(anoms, usersByName, teamNames));
        out.put("unique_users", userAgg.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]))
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("username", e.getKey());
                    m.put("logins", e.getValue()[0]);
                    m.put("last_login", userLast.get(e.getKey()));
                    return m;
                }).toList());
        // #5: atıl hesaplar — en uzun süredir girmeyen önce; hiç girmemişler en başta. YOKLANAN özet (Sistem Sağlığı'nın
        // her bölümünde 30 sn'de bir) ESKİ tavanda (DETAIL_CAP) kalır — tam liste ayrı uçtan, pencere açılınca
        // (getDormantAccounts). dormant_meta gerçek toplamı taşır: panel listenin kırpıldığını bilir.
        Map<String, Object> dormant = dormantSection(usersByName, teamNames, DETAIL_CAP);
        out.put("dormant", dormant.get("rows"));
        out.put("dormant_meta", dormant.get("meta"));
        return out;
    }

    /**
     * Atıl hesaplar görünümünün TAM listesi (2026-10-09): {@code GET /api/admin/system/user-activity/dormant} — yalnız
     * pencere açılınca / pencerenin Yenile düğmesiyle istenir, YOKLANMAZ. Satırlar özetle aynı kurucudan
     * ({@link #dormantRow}), tavan {@link #DORMANT_CAP}. Ek DB yükü yok denecek kadar: özetin yüklediği iki tablo
     * ({@code app_users}, {@code teams}) aynen okunur ve sonuç {@code dormantCacheMs} (varsayılan 30 sn) bütün
     * görüntüleyicilerce PAYLAŞILIR (TtlMemo — eşzamanlı ıskalamalar tek hesabı bekler). Paylaşılan nesne değiştirilmez;
     * kimlik maskesi denetleyicide kopya üzerinde.
     */
    public Map<String, Object> getDormantAccounts() {
        return dormantMemo.get("all", dormantCacheMs, false, () -> {
            Map<String, Object> section = dormantSection(usersByName(), teamNameMap(), DORMANT_CAP);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("rows", section.get("rows"));
            out.put("meta", section.get("meta"));
            out.put("generated_at", ISO.format(Instant.now()));
            return out;
        });
    }

    /** Atıl hesaplar (aktif hesaplar arasında 30+ gündür girmeyen ya da hiç girmemiş; en eski önce): {@code rows} en çok
     *  {@code cap} satır, {@code meta} = {total (gerçek), cap, truncated, threshold_days}. Özet ve tam liste ORTAK kural. */
    private Map<String, Object> dormantSection(Map<String, AppUser> usersByName, Map<Long, String> teamNames, int cap) {
        Instant now = Instant.now();
        String d30 = ISO.format(now.minusSeconds(DORMANT_DAYS * DAY_SECONDS));
        List<AppUser> dormant = usersByName.values().stream()
                .filter(u -> Boolean.TRUE.equals(u.getActive()))
                .filter(u -> u.getLastLoginAt() == null || u.getLastLoginAt().isBlank() || u.getLastLoginAt().compareTo(d30) < 0)
                .sorted(Comparator.comparing((AppUser u) -> nullSafe(u.getLastLoginAt())))
                .toList();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("total", dormant.size());
        meta.put("cap", cap);
        meta.put("truncated", dormant.size() > cap);
        meta.put("threshold_days", DORMANT_DAYS);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", dormant.stream().limit(cap).map(u -> dormantRow(u, teamNames, now)).toList());
        out.put("meta", meta);
        return out;
    }

    /**
     * Atıl hesap satırı. İlk sekiz alan 2026-09-13'ten beri aynı (adları DEĞİŞMEZ); 2026-10-09 "Atıl hesaplar" görünümü
     * için EKLEMELER: takım kimliği + ek takımlar (takım süzgeci / toplu pasife alma ön doldurması), org rolü, sunucu
     * saatiyle hesaplanmış {@code inactive_days} (son girişten beri tam gün; hiç girmemişse null) ve
     * {@code account_age_days} (oluşturulmadan beri; "yeni hesap, henüz girmedi" ayrımı), {@code has_email} (iletişim
     * kurulabilir mi — adresin kendisi değil), kalıcı kilit, son giriş yöntemi ve {@code has_photo}. Kimlik izi alanı YOK (IP / konum /
     * tarayıcı taşımaz) — IdentityMask kapsamına girecek bir şey eklenmedi; {@code user_id} UserRefWire ile opak olur.
     */
    private static Map<String, Object> dormantRow(AppUser u, Map<Long, String> teamNames, Instant now) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("username", u.getUsername());
        m.put("user_id", u.getId());
        m.put("display_name", displayName(u));
        m.put("system_role", u.getSystemRole());
        m.put("team_name", u.getTeamId() != null ? teamNames.get(u.getTeamId()) : null);
        m.put("auth_source", u.getAuthSource());
        m.put("last_login_at", u.getLastLoginAt());
        m.put("created_at", u.getCreatedAt());
        m.put("team_id", u.getTeamId());
        m.put("team_ids", u.getTeamIds() == null ? List.of() : new ArrayList<>(u.getTeamIds()));
        m.put("org_role", u.getOrgRole());
        m.put("department", u.getDepartment());
        m.put("inactive_days", daysSince(u.getLastLoginAt(), now));
        m.put("account_age_days", daysSince(u.getCreatedAt(), now));
        m.put("has_email", u.getEmail() != null && !u.getEmail().isBlank());
        m.put("permanent_lock", Boolean.TRUE.equals(u.getPermanentLock()));
        m.put("last_login_method", u.getLastLoginMethod());
        // Fotoğraf VAR MI (login_status ile aynı bayrak): avatar fotoğrafsız her atıl hesap için /photo (204) istemesin.
        m.put("has_photo", u.getPhotoBase64() != null && !u.getPhotoBase64().isBlank());
        return m;
    }

    /** UTC ISO zaman damgasından bu yana geçen TAM gün sayısı; boş / çözülemeyen / gelecekteki değer → null / 0. */
    static Long daysSince(String iso, Instant now) {
        if (iso == null || iso.isBlank()) return null;
        Instant at;
        try {
            at = Instant.parse(iso.endsWith("Z") ? iso : iso + "Z");
        } catch (RuntimeException e) {
            return null;
        }
        return Math.max(0L, Duration.between(at, now).toDays());
    }

    /** Olay listesini yeni→eski sırada, cap'li UI satırlarına çevirir (ortak satır şekli). */
    private List<Map<String, Object>> eventRows(List<AuditLog> events) {
        return eventRows(events, Map.of(), Map.of());
    }

    /** Aynı satır şekli + aktörün adı / rolü / takımı (2026-09-20: giriş ve anomali listelerinde takım görünsün). */
    private List<Map<String, Object>> eventRows(List<AuditLog> events, Map<String, AppUser> usersByName, Map<Long, String> teamNames) {
        return events.stream()
                .sorted((x, y) -> nullSafe(y.getEventTime()).compareTo(nullSafe(x.getEventTime())))
                .limit(DETAIL_CAP)
                .map(a -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("time", a.getEventTime());
                    m.put("actor", a.getActor());
                    AppUser au = a.getActor() != null ? usersByName.get(lc(a.getActor())) : null;
                    if (au == null && a.getActor() != null) au = usersByName.get(a.getActor());
                    m.put("display_name", au != null ? displayName(au) : null);
                    m.put("user_id", au != null ? au.getId() : null);
                    m.put("system_role", au != null ? au.getSystemRole() : null);
                    m.put("team_id", au != null ? au.getTeamId() : null);
                    m.put("team_name", au != null && au.getTeamId() != null ? teamNames.get(au.getTeamId()) : null);
                    m.put("auth_source", au != null ? au.getAuthSource() : null);
                    m.put("ip", a.getIpAddress());
                    m.put("country", a.getIpCountry());
                    m.put("city", a.getIpCity());
                    m.put("outcome", a.getOutcome());
                    m.put("flags", a.getAnomalyFlags());
                    m.put("reason", a.getFailureReason());
                    // 2026-09-20: giriş listesi zenginleştirmesi — kimlik, olay türü, kuruluş, tarayıcı
                    m.put("id", a.getId());
                    m.put("event_type", a.getEventType());
                    m.put("org", a.getIpOrg());
                    m.put("user_agent", a.getUserAgent());
                    return m;
                }).toList();
    }

    // ── Aktif kullanıcılar ───────────────────────────────────────────────────────
    private List<Map<String, Object>> buildActiveUsers(List<AppUser> allUsers, Map<Long, String> teamNames) {
        List<Map<String, Object>> rows = new ArrayList<>();
        Instant now = Instant.now();
        // 2026-12-24 perf: aktif kullanıcılar ayrıca tam varlık (fotoğraf dahil) okunmaz — zaten yüklü dar satırlardan,
        // eski sorgunun kuralıyla (oturum kimliği var ve TERMINATED işareti değil) ve aynı sırayla (kullanıcı adı).
        List<AppUser> live = new ArrayList<>();
        for (AppUser u : allUsers) {
            String sid = u.getActiveSessionId();
            if (sid == null || sid.startsWith(UserService.SESSION_TERMINATED_PREFIX)) continue;
            // Yalnız CANLI oturumlar: son ping tazelik penceresinde olmalı. Logout'suz kapatılan/ölen
            // oturumlar (ping durmuş) sayımdan ve listeden otomatik düşer.
            if (!userService.hasLiveSession(u)) continue;
            live.add(u);
        }
        // Ad sırası (inceleme 2026-12-24): eski sorgu veritabanı harmanlamasıyla sıralıyordu — büyük / küçük harf
        // ayrımı yapılmaz, eşitlikte doğal sıra (karar verici sabit kalsın).
        live.sort(Comparator.comparing(AppUser::getUsername, Comparator.nullsLast(
                String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder()))));
        Map<String, AuditLog> sessionLogins = sessionLoginRows(live);
        for (AppUser u : live) {
            // Oturuma ait audit satırı → login zamanı + IP/konum/tarayıcı. Fallback: son başarılı LOGIN.
            // Önce oturumun LOGIN satırı (süre = login'den beri; hepsi tek toplu sorguda); yoksa oturumun herhangi bir
            // satırı; o da yoksa son LOGIN (yalnız eşleşmeyenler için kişi başı sorgu).
            AuditLog found = sessionLogins.get(sessionKey(u.getUsername(), u.getActiveSessionId()));
            AuditLog ev = found != null ? found : auditLogRepo
                    .findTopByActorAndSessionIdOrderByEventTimeDesc(u.getUsername(), u.getActiveSessionId())
                    .orElseGet(() -> auditLogRepo
                            .findTopByActorAndEventTypeAndOutcomeOrderByEventTimeDesc(
                                    u.getUsername(), "LOGIN", "SUCCESS")
                            .orElse(null));
            String loginAt = ev != null ? ev.getEventTime() : null;
            Instant loginInstant = parse(loginAt);
            long durationMin = loginInstant != null
                    ? Math.max(0, java.time.Duration.between(loginInstant, now).toMinutes()) : 0;

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("username",     u.getUsername());
            m.put("display_name", u.getDisplayName());
            m.put("email",        u.getEmail());
            m.put("employee_id",  u.getEmployeeId());
            m.put("system_role",  u.getSystemRole());
            m.put("org_role",     u.getOrgRole());
            m.put("team_id",      u.getTeamId());
            m.put("team_name",    u.getTeamId() != null ? teamNames.get(u.getTeamId()) : null);
            m.put("login_at",     loginAt);
            m.put("last_seen",    u.getLastSeenAt());
            m.put("duration_min", durationMin);
            m.put("ip",           ev != null ? ev.getIpAddress() : null);
            m.put("country",      ev != null ? ev.getIpCountry() : null);
            m.put("city",         ev != null ? ev.getIpCity() : null);
            m.put("org",          ev != null ? ev.getIpOrg() : null);
            m.put("user_agent",   ev != null ? ev.getUserAgent() : null);
            // #2: boşta süresi + oturum düşme sayacı (hareketsizlik ayarı) + son görülen sekme (#1)
            Instant seen = parse(u.getLastSeenAt());
            long idleSec = seen != null ? Math.max(0, Duration.between(seen, now).getSeconds()) : -1;
            m.put("idle_sec",     idleSec);
            m.put("expires_in_sec", idleSec >= 0 ? Math.max(0, inactivitySeconds() - idleSec) : null);
            String[] lt = pageUsage != null ? pageUsage.lastTabOf(u.getUsername()) : null;
            m.put("last_tab",     lt != null ? lt[0] : null);
            m.put("last_tab_at",  lt != null ? lt[1] : null);
            putLoginStamp(m, u);
            rows.add(m);
        }
        return rows;
    }

    /**
     * Giriş damgası alanları — kullanıcı satırından, audit'ten DEĞİL.
     *
     * <p>Neden ayrı: yukarıdaki {@code login_at} audit'ten gelir ve 180 günlük budamaya tabidir;
     * ayrıca oturum süresi hesabı ona bağlı olduğu için dokunulmadı. Buradaki alanlar kalıcıdır ve
     * "hiç girmemiş" / "şu anda deneniyor" gibi soruları audit penceresinden bağımsız cevaplar.
     * Alan adları {@code login_status} listesiyle BİREBİR aynıdır — aynı detay modalı ikisini de
     * render edebilsin.
     */
    private static void putLoginStamp(Map<String, Object> m, AppUser u) {
        m.put("last_login_at",       u.getLastLoginAt());
        m.put("last_login_ip",       u.getLastLoginIp());
        m.put("last_login_method",   u.getLastLoginMethod());
        m.put("prev_login_at",       u.getPrevLoginAt());
        m.put("prev_login_ip",       u.getPrevLoginIp());
        m.put("last_failed_at",      u.getLastFailedLoginAt());
        m.put("last_failed_ip",      u.getLastFailedLoginIp());
        m.put("last_failed_reason",  u.getLastFailedLoginReason());
        m.put("failed_since_login",  u.getFailedSinceLogin() == null ? 0 : u.getFailedSinceLogin());
        m.put("failed_before_login", u.getFailedBeforeLogin() == null ? 0 : u.getFailedBeforeLogin());
    }

    /**
     * TÜM kullanıcıların giriş durumu (yalnız o an oturumu açık olanlar değil).
     *
     * <p>Ek sorgu YOK: {@code usersByName()} zaten tüm kullanıcıları (dar satır) okuyor. Sıralama son girişe
     * göre azalan, hiç girmemişler sonda — "atıl hesap" ve "parola denenen hesap" aynı ekranda
     * görünür.
     */
    private List<Map<String, Object>> buildLoginStatus(Map<String, AppUser> usersByName,
                                                       Map<Long, String> teamNames) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AppUser u : usersByName.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("username",     u.getUsername());
            m.put("user_id",      u.getId());
            m.put("display_name", u.getDisplayName());
            m.put("system_role",  u.getSystemRole());
            m.put("team_name",    u.getTeamId() != null ? teamNames.get(u.getTeamId()) : null);
            m.put("active",       Boolean.TRUE.equals(u.getActive()));
            m.put("auth_source",  u.getAuthSource());
            // Kullanıcı dizini (2026-09-20, kullanıcı bildirimi): e-posta, org rolü, takım id + ek takımlar, sicil
            // (denetleyici global admin dışı için siler), oluşturulma, son görülme, tur durumu, kilit, ünvan/departman.
            m.put("email",        u.getEmail());
            m.put("org_role",     u.getOrgRole());
            m.put("team_id",      u.getTeamId());
            m.put("team_ids",     u.getTeamIds() == null ? List.of() : new ArrayList<>(u.getTeamIds()));
            m.put("employee_id",  u.getEmployeeId());
            m.put("created_at",   u.getCreatedAt());
            m.put("last_seen_at", u.getLastSeenAt());
            m.put("permanent_lock", Boolean.TRUE.equals(u.getPermanentLock()));
            m.put("title",        u.getTitle());
            m.put("department",   u.getDepartment());
            // Fotoğrafın kendisi değil, VAR MI bayrağı (2026-09-28; TeamDirectory ile aynı): dizin fotoğrafı olmayan
            // her avatar için boşuna /api/users/{id}/photo (204) isteği atıyordu. dar satırdaki VAR MI bayrağı (fotoğrafın kendisi okunmaz).
            m.put("has_photo",    u.getPhotoBase64() != null && !u.getPhotoBase64().isBlank());
            Map<String, Object> ts = TourStateService.parse(u.getTourState());
            String tourStatus = ts == null ? null : String.valueOf(ts.get("status"));
            m.put("tour_status",  tourStatus == null || "null".equals(tourStatus) ? "none" : tourStatus);
            m.put("tour_at",      ts == null ? null : ts.get("updated_at"));
            putLoginStamp(m, u);
            rows.add(m);
        }
        rows.sort((a, b) -> {
            String x = (String) a.get("last_login_at");
            String y = (String) b.get("last_login_at");
            if (x == null && y == null) return 0;
            if (x == null) return 1;      // hiç girmemişler sonda
            if (y == null) return -1;
            return y.compareTo(x);        // ISO-UTC sabit genişlikte → leksikografik = kronolojik
        });
        return rows;
    }

    // ── Zaman serileri (gün/saat/dakika) ─────────────────────────────────────────
    private Map<String, Object> buildSeries(List<AuditLog> window) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("day",    fillSeries(bucketStarts(Gran.DAY),    Gran.DAY,    window));
        m.put("hour",   fillSeries(bucketStarts(Gran.HOUR),   Gran.HOUR,   window));
        m.put("minute", fillSeries(bucketStarts(Gran.MINUTE), Gran.MINUTE, window));
        return m;
    }

    private List<ZonedDateTime> bucketStarts(Gran g) {
        ZonedDateTime now = ZonedDateTime.now(ZONE);
        List<ZonedDateTime> list = new ArrayList<>();
        switch (g) {
            case DAY -> {
                ZonedDateTime base = now.toLocalDate().atStartOfDay(ZONE);
                for (int i = 6; i >= 0; i--) list.add(base.minusDays(i));
            }
            case HOUR -> {
                ZonedDateTime base = now.withMinute(0).withSecond(0).withNano(0);
                for (int i = 23; i >= 0; i--) list.add(base.minusHours(i));
            }
            case MINUTE -> {
                ZonedDateTime base = now.withSecond(0).withNano(0);
                for (int i = 59; i >= 0; i--) list.add(base.minusMinutes(i));
            }
        }
        return list;
    }

    private List<Map<String, Object>> fillSeries(List<ZonedDateTime> starts, Gran g, List<AuditLog> window) {
        LinkedHashMap<String, long[]> buckets = emptyBuckets(starts);
        for (AuditLog a : window) {
            Instant t = parse(a.getEventTime());
            if (t == null) continue;
            long[] c = buckets.get(tsOf(bucketStart(t.atZone(ZONE), g)));
            if (c != null) c[outcomeIdx(a.getOutcome())]++;
        }
        return seriesRows(buckets);
    }

    /**
     * {@link #fillSeries}'in gruplanmış sayılarla eşi: satır {@code [UTC kova anahtarı (yyyy-MM-ddTHH | …:mm), outcome,
     * count]}. Anahtar kovanın başlangıcına tamamlanıp aynı İstanbul kovasına yerleştirilir; okunamayan anahtar atlanır
     * (satır satır yolda okunamayan zaman da atlanıyordu).
     */
    private List<Map<String, Object>> fillSeriesCounts(List<ZonedDateTime> starts, Gran g, List<Object[]> counts) {
        LinkedHashMap<String, long[]> buckets = emptyBuckets(starts);
        for (Object[] r : counts) {
            if (r == null || r.length < 3 || r[0] == null) continue;
            String key = r[0].toString();
            Instant t = parse(key.length() == 13 ? key + ":00:00" : key.length() == 16 ? key + ":00" : key);
            if (t == null) continue;
            long[] c = buckets.get(tsOf(bucketStart(t.atZone(ZONE), g)));
            if (c != null) c[outcomeIdx(r[1] == null ? null : r[1].toString())] += r[2] instanceof Number n ? n.longValue() : 0L;
        }
        return seriesRows(buckets);
    }

    private LinkedHashMap<String, long[]> emptyBuckets(List<ZonedDateTime> starts) {
        LinkedHashMap<String, long[]> buckets = new LinkedHashMap<>();
        for (ZonedDateTime z : starts) buckets.put(tsOf(z), new long[3]); // [success, failed, blocked]
        return buckets;
    }

    private List<Map<String, Object>> seriesRows(LinkedHashMap<String, long[]> buckets) {
        List<Map<String, Object>> out = new ArrayList<>(buckets.size());
        for (var e : buckets.entrySet()) {
            long[] c = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ts", e.getKey());
            m.put("success", c[0]);
            m.put("failed",  c[1]);
            m.put("blocked", c[2]);
            m.put("total",   c[0] + c[1] + c[2]);
            out.add(m);
        }
        return out;
    }

    private ZonedDateTime bucketStart(ZonedDateTime z, Gran g) {
        return switch (g) {
            case DAY    -> z.toLocalDate().atStartOfDay(ZONE);
            case HOUR   -> z.withMinute(0).withSecond(0).withNano(0);
            case MINUTE -> z.withSecond(0).withNano(0);
        };
    }

    // ── Top kullanıcılar / kaynaklar ─────────────────────────────────────────────
    private List<Map<String, Object>> buildTopUsers(List<AuditLog> window, Map<String, AppUser> usersByName) {
        Map<String, long[]> agg = new LinkedHashMap<>();   // actor → [logins]
        Map<String, String> last = new LinkedHashMap<>();  // actor → last login ts
        for (AuditLog a : window) {
            if (!"SUCCESS".equals(a.getOutcome()) || a.getActor() == null) continue;
            agg.computeIfAbsent(a.getActor(), k -> new long[1])[0]++;
            last.merge(a.getActor(), a.getEventTime(),
                    (cur, nw) -> nw != null && nw.compareTo(cur) > 0 ? nw : cur);
        }
        return agg.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]))
                .limit(TOP_N)
                .map(e -> {
                    AppUser u = usersByName.get(lc(e.getKey()));   // case-insensitive (actor küçük/büyük harf olabilir)
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("username",     e.getKey());
                    m.put("user_id",      u != null ? u.getId() : null);   // /api/admin/users/{id}/photo için
                    m.put("display_name", displayName(u));
                    m.put("logins",       e.getValue()[0]);
                    m.put("last_login",   last.get(e.getKey()));
                    return m;
                })
                .toList();
    }

    private List<Map<String, Object>> buildTopSources(List<AuditLog> window) {
        Map<String, long[]> agg = new LinkedHashMap<>();    // ip → [total, success, failed]
        Map<String, String[]> geo = new LinkedHashMap<>();  // ip → [country, city]
        Map<String, String> hosts = new LinkedHashMap<>();  // ip → reverse-DNS host (login anında kaydedilmiş)
        Map<String, String[]> seen = new LinkedHashMap<>();  // ip → [first_seen, last_seen] (#8)
        Map<String, Set<String>> actors = new LinkedHashMap<>(); // ip → arkasındaki kullanıcılar (#8)
        Map<String, String> orgs = new LinkedHashMap<>();
        for (AuditLog a : window) {
            String ip = a.getIpAddress();
            if (ip == null || ip.isBlank()) continue;
            long[] c = agg.computeIfAbsent(ip, k -> new long[3]);
            c[0]++;
            if ("SUCCESS".equals(a.getOutcome())) c[1]++; else c[2]++;
            geo.computeIfAbsent(ip, k -> new String[]{a.getIpCountry(), a.getIpCity()});
            if (a.getIpReverseHost() != null && !hosts.containsKey(ip)) hosts.put(ip, a.getIpReverseHost());
            if (a.getIpOrg() != null && !orgs.containsKey(ip)) orgs.put(ip, a.getIpOrg());
            String t = nullSafe(a.getEventTime());
            String[] fl = seen.computeIfAbsent(ip, k -> new String[]{t, t});
            if (t.compareTo(fl[0]) < 0) fl[0] = t;
            if (t.compareTo(fl[1]) > 0) fl[1] = t;
            if (a.getActor() != null) actors.computeIfAbsent(ip, k -> new LinkedHashSet<>()).add(a.getActor());
        }
        String weekAgo = ISO.format(Instant.now().minusSeconds(7 * DAY_SECONDS));
        return agg.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]))
                .limit(TOP_N)
                .map(e -> {
                    long[] c = e.getValue();
                    String[] g = geo.getOrDefault(e.getKey(), new String[]{null, null});
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("ip",          e.getKey());
                    m.put("total",       c[0]);
                    m.put("success",     c[1]);
                    m.put("failed",      c[2]);
                    m.put("country",     g[0]);
                    m.put("city",        g[1]);
                    m.put("reverse_dns", hosts.get(e.getKey()));
                    String[] fl = seen.get(e.getKey());
                    m.put("first_seen",  fl != null ? fl[0] : null);
                    m.put("last_seen",   fl != null ? fl[1] : null);
                    m.put("new_this_week", fl != null && fl[0].compareTo(weekAgo) >= 0);   // pencere 7 gün: ilk görülme = pencere içi
                    m.put("org",         orgs.get(e.getKey()));
                    Set<String> us = actors.getOrDefault(e.getKey(), Set.of());
                    m.put("user_count",  us.size());
                    m.put("users",       us.stream().limit(8).toList());
                    return m;
                })
                .toList();
    }

    // ── Anomaliler ───────────────────────────────────────────────────────────────
    private Map<String, Object> buildAnomalies(List<AuditLog> window, Map<String, AppUser> usersByName, Map<Long, String> teamNames) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String k : ANOMALY_KINDS) counts.put(k, 0L);
        List<AuditLog> flagged = new ArrayList<>();
        for (AuditLog a : window) {
            if (a.getAnomalyFlags() == null || a.getAnomalyFlags().isBlank()) continue;
            flagged.add(a);
            for (String f : a.getAnomalyFlags().split(",")) {
                String key = f.trim();
                if (counts.containsKey(key)) counts.merge(key, 1L, Long::sum);
            }
        }
        List<Map<String, Object>> recent = flagged.stream()
                .sorted((x, y) -> nullSafe(y.getEventTime()).compareTo(nullSafe(x.getEventTime())))
                .limit(RECENT_ANOMALIES)
                .map(a -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id",      a.getId());
                    m.put("time",    a.getEventTime());
                    m.put("actor",   a.getActor());
                    // 2026-09-20: anomali satırında kim / hangi takım / hangi rol görünsün
                    AppUser au = a.getActor() != null ? usersByName.get(lc(a.getActor())) : null;
                    if (au == null && a.getActor() != null) au = usersByName.get(a.getActor());
                    m.put("display_name", au != null ? displayName(au) : null);
                    m.put("user_id",      au != null ? au.getId() : null);
                    m.put("system_role",  au != null ? au.getSystemRole() : null);
                    m.put("team_id",      au != null ? au.getTeamId() : null);
                    m.put("team_name",    au != null && au.getTeamId() != null ? teamNames.get(au.getTeamId()) : null);
                    m.put("auth_source",  au != null ? au.getAuthSource() : null);
                    m.put("ip",      a.getIpAddress());
                    m.put("country", a.getIpCountry());
                    m.put("city",    a.getIpCity());
                    m.put("outcome", a.getOutcome());
                    m.put("flags",   a.getAnomalyFlags());
                    m.put("reason",  a.getFailureReason());
                    return m;
                })
                .toList();
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        // #3: onay damgaları (gördüm/inceledim) — satırlara eklenir, sayaç "açık" olanı verir
        Map<Long, Map<String, Object>> acks = ackMap(recent.stream().map(r -> (Long) r.get("id")).filter(Objects::nonNull).toList());
        long unacked = 0;
        for (Map<String, Object> r : recent) {
            Map<String, Object> ack = acks.get((Long) r.get("id"));
            r.put("ack", ack);
            if (ack == null) unacked++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("counts", counts);
        out.put("unacked_recent", unacked);
        out.put("total",  total);
        out.put("recent", recent);
        return out;
    }

    // ── Rol / Takım kırılımı (her rol/takım altında kimler login oldu — drill-down) ──
    private Map<String, Object> buildRoleTeam(List<AuditLog> window, Map<Long, String> teamNames,
                                              Map<String, AppUser> usersByName) {
        Map<String, Long> byRole = new LinkedHashMap<>();
        Map<Long, Long> byTeam = new LinkedHashMap<>();
        Map<String, Map<String, Long>> roleActors = new LinkedHashMap<>();  // role → actor → count
        Map<Long, Map<String, Long>> teamActors = new LinkedHashMap<>();    // teamId → actor → count
        Map<String, Long> nullTeamActors = new LinkedHashMap<>();
        long[] nullTeamCount = {0};
        for (AuditLog a : window) {
            if (!"SUCCESS".equals(a.getOutcome())) continue;
            String role = a.getActorRole() != null ? a.getActorRole() : "—";
            byRole.merge(role, 1L, Long::sum);
            if (a.getActor() != null)
                roleActors.computeIfAbsent(role, k -> new LinkedHashMap<>()).merge(a.getActor(), 1L, Long::sum);
            if (a.getActorTeamId() != null) {
                byTeam.merge(a.getActorTeamId(), 1L, Long::sum);
                if (a.getActor() != null)
                    teamActors.computeIfAbsent(a.getActorTeamId(), k -> new LinkedHashMap<>()).merge(a.getActor(), 1L, Long::sum);
            } else {
                nullTeamCount[0]++;
                if (a.getActor() != null) nullTeamActors.merge(a.getActor(), 1L, Long::sum);
            }
        }
        List<Map<String, Object>> roles = byRole.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue(), x.getValue()))
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("role",  e.getKey());
                    m.put("count", e.getValue());
                    m.put("users", actorList(roleActors.get(e.getKey()), usersByName));
                    return m;
                })
                .toList();
        // #7: takım üyeleri (birincil takım) — pencerede hiç giriş yapmayanlar
        Map<Long, List<AppUser>> members = new LinkedHashMap<>();
        for (AppUser u : usersByName.values())
            if (u.getTeamId() != null && Boolean.TRUE.equals(u.getActive())) members.computeIfAbsent(u.getTeamId(), k -> new ArrayList<>()).add(u);
        Map<Long, Long> byTeamAll = new LinkedHashMap<>(byTeam);
        for (Long tid : members.keySet()) byTeamAll.putIfAbsent(tid, 0L);   // hiç girişi olmayan takımlar da listelensin
        List<Map<String, Object>> teams = new ArrayList<>(byTeamAll.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue(), x.getValue()))
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("team_id",   e.getKey());
                    m.put("team_name", teamNames.get(e.getKey()));
                    m.put("count",     e.getValue());
                    m.put("users",     actorList(teamActors.get(e.getKey()), usersByName));
                    Set<String> loggedLc = new HashSet<>();
                    for (String a : teamActors.getOrDefault(e.getKey(), Map.of()).keySet()) loggedLc.add(lc(a));
                    List<AppUser> mem = members.getOrDefault(e.getKey(), List.of());
                    m.put("member_count", mem.size());
                    m.put("never_logged", mem.stream().filter(u -> !loggedLc.contains(lc(u.getUsername())))
                            .map(u -> { Map<String, Object> x = new LinkedHashMap<>(); x.put("username", u.getUsername()); x.put("user_id", u.getId()); x.put("display_name", displayName(u)); x.put("last_login_at", u.getLastLoginAt()); return x; })
                            .toList());
                    return m;
                })
                .toList());
        if (nullTeamCount[0] > 0) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("team_id", null);
            m.put("team_name", null);
            m.put("count", nullTeamCount[0]);
            m.put("users", actorList(nullTeamActors, usersByName));
            teams.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("by_role", roles);
        out.put("by_team", teams);
        return out;
    }

    /** username(küçük harf) → AppUser. Audit actor login'de yazıldığı gibi saklanır (örn. küçük harf
     *  "n34567"); AppUser.username ise kanonik olabilir (büyük harf "N34567"). Login case-insensitive
     *  eşleştiği için her iki yazım da giriş yapabilir → eşleştirmeyi de case-insensitive yapmalıyız,
     *  aksi halde küçük-harf login eden kullanıcının resmi/adı top-user & rol/takım listesinde çıkmaz. */
    private Map<String, AppUser> usersByName() {
        return byName(activityUsers());
    }

    /** Geçici kullanıcı listesi → küçük harf ad anahtarlı harita (eşleştirme case-insensitive). */
    private static Map<String, AppUser> byName(List<AppUser> users) {
        Map<String, AppUser> m = new HashMap<>();
        for (AppUser u : users) {
            if (u.getUsername() != null) m.put(lc(u.getUsername()), u);
        }
        return m;
    }

    /** Bütün kullanıcılar, dar satırdan kurulan geçici nesneler olarak (aktif kullanıcı listesi de bundan süzülür). */
    private List<AppUser> activityUsers() {
        // 2026-11-17 perf: Sistem Sağlığı bu ucu 30 sn'de bir yoklar — findAll() her kullanıcının AD fotoğrafını (base64 TEXT)
        // yüklüyordu. Dar satırdan KAYDEDİLMEYEN geçici kullanıcı nesneleri kurulur (yalnız bu servisin okuduğu alanlar;
        // kapı UserActivityProjectionGateTest), ek takımlar tek sorguyla. Fotoğrafın kendisi değil VAR MI bayrağı taşınır.
        Map<Long, Set<Long>> extraTeams = new HashMap<>();
        for (Object[] p : userRepo.findAllTeamMembershipPairs()) {
            if (p != null && p.length >= 2 && p[0] instanceof Number id && p[1] instanceof Number t) {
                extraTeams.computeIfAbsent(id.longValue(), k -> new HashSet<>()).add(t.longValue());
            }
        }
        List<AppUser> out = new ArrayList<>();
        for (Object[] r : userRepo.findActivityRows()) {
            AppUser u = activityUser(r, extraTeams);
            if (u != null && u.getUsername() != null) out.add(u);
        }
        return out;
    }

    /** {@code AuditLogRepository#findLoginRowsSince} sütun sayısı — sorgu ile aynı sıra. */
    static final int LOGIN_ROW_COLUMNS = 15;

    /** Login satırları dar sütunlarla (tam varlık değil) — özetin okuduğu alanlarla doldurulmuş geçici nesneler. */
    private List<AuditLog> loginRowsSince(String since) {
        List<AuditLog> out = new ArrayList<>();
        for (Object[] r : auditLogRepo.findLoginRowsSince(LOGIN_TYPES, since)) {
            AuditLog a = loginRow(r);
            if (a != null) out.add(a);
        }
        return out;
    }

    /** Dar login satırı → geçici (kaydedilmeyen) denetim nesnesi. Kapı: UserActivityLoginRowGateTest. */
    static AuditLog loginRow(Object[] r) {
        if (r == null || r.length < LOGIN_ROW_COLUMNS) return null;
        AuditLog a = new AuditLog();
        a.setId(r[0] instanceof Number n ? n.longValue() : null);
        a.setEventTime((String) r[1]);
        a.setEventType((String) r[2]);
        a.setActor((String) r[3]);
        a.setActorTeamId(r[4] instanceof Number n ? n.longValue() : null);
        a.setActorRole((String) r[5]);
        a.setIpAddress((String) r[6]);
        a.setIpCountry((String) r[7]);
        a.setIpCity((String) r[8]);
        a.setIpOrg((String) r[9]);
        a.setIpReverseHost((String) r[10]);
        a.setUserAgent((String) r[11]);
        a.setOutcome((String) r[12]);
        a.setFailureReason((String) r[13]);
        a.setAnomalyFlags((String) r[14]);
        return a;
    }

    /** {@code findSessionLoginRows} parça boyutu (aktör ve oturum listeleri IN içinde). */
    static final int SESSION_LOGIN_CHUNK = 500;

    /** (aktör, oturum) → o oturumun en yeni LOGIN satırı; aktif kullanıcılar için TEK (parça başına bir) sorgu. */
    private Map<String, AuditLog> sessionLoginRows(List<AppUser> live) {
        Map<String, AuditLog> out = new HashMap<>();
        for (int i = 0; i < live.size(); i += SESSION_LOGIN_CHUNK) {
            List<AppUser> part = live.subList(i, Math.min(live.size(), i + SESSION_LOGIN_CHUNK));
            Set<String> actors = new LinkedHashSet<>();
            Set<String> sids = new LinkedHashSet<>();
            for (AppUser u : part) {
                if (u.getUsername() != null && u.getActiveSessionId() != null) {
                    actors.add(u.getUsername());
                    sids.add(u.getActiveSessionId());
                }
            }
            if (actors.isEmpty()) continue;
            for (Object[] r : auditLogRepo.findSessionLoginRows(actors, sids)) {
                AuditLog a = sessionLoginRow(r);
                if (a == null) continue;
                String key = sessionKey(a.getActor(), a.getSessionId());
                out.merge(key, a, (x, y) -> newer(y, x) ? y : x);
            }
        }
        return out;
    }

    /** {@code findSessionLoginRows} satırı: [0 actor, 1 sessionId, 2 eventTime, 3 id, 4 ip, 5 ülke, 6 şehir, 7 org, 8 UA]. */
    static AuditLog sessionLoginRow(Object[] r) {
        if (r == null || r.length < 9 || r[0] == null || r[1] == null) return null;
        AuditLog a = new AuditLog();
        a.setActor((String) r[0]);
        a.setSessionId((String) r[1]);
        a.setEventTime((String) r[2]);
        a.setId(r[3] instanceof Number n ? n.longValue() : null);
        a.setEventType("LOGIN");
        a.setIpAddress((String) r[4]);
        a.setIpCountry((String) r[5]);
        a.setIpCity((String) r[6]);
        a.setIpOrg((String) r[7]);
        a.setUserAgent((String) r[8]);
        return a;
    }

    /** a, b'den daha yeni mi (eventTime, eşitlikte büyük id). */
    private static boolean newer(AuditLog a, AuditLog b) {
        String ta = a.getEventTime() == null ? "" : a.getEventTime();
        String tb = b.getEventTime() == null ? "" : b.getEventTime();
        int c = ta.compareTo(tb);
        if (c != 0) return c > 0;
        long ia = a.getId() == null ? Long.MIN_VALUE : a.getId();
        long ib = b.getId() == null ? Long.MIN_VALUE : b.getId();
        return ia > ib;
    }

    private static String sessionKey(String actor, String sessionId) {
        return actor + '\u0000' + sessionId;
    }

    /** {@code findActivityRows} satırı: [0 id … 28 activeSessionId, 29 hasPhoto] — sorgu ile aynı sıra. */
    static final int ACTIVITY_COLUMNS = 30;

    /**
     * Fotoğraf VAR işareti (geçici nesne): {@code has_photo} kontrolleri ({@code photo != null && !isBlank()}) aynen çalışsın diye
     * fotoğrafın kendisi yerine konur; nesne kaydedilmez ve yanıta konmaz (yalnız bayrak türetilir).
     */
    static final String PHOTO_PRESENT = "1";

    /** Dar satır → geçici (kaydedilmeyen) kullanıcı; ek takımlar Hibernate'in yüklediği gibi {@code HashSet} (sıra anlamsız). */
    static AppUser activityUser(Object[] r, Map<Long, Set<Long>> extraTeams) {
        if (r == null || r.length < ACTIVITY_COLUMNS) return null;
        AppUser u = new AppUser();
        u.setId(r[0] instanceof Number n ? n.longValue() : null);
        u.setUsername((String) r[1]);
        u.setDisplayName((String) r[2]);
        u.setFirstName((String) r[3]);
        u.setLastName((String) r[4]);
        u.setEmail((String) r[5]);
        u.setActive((Boolean) r[6]);
        u.setTeamId(r[7] instanceof Number n ? n.longValue() : null);
        u.setSystemRole((String) r[8]);
        u.setOrgRole((String) r[9]);
        u.setAuthSource((String) r[10]);
        u.setCreatedAt((String) r[11]);
        u.setLastLoginAt((String) r[12]);
        u.setLastLoginIp((String) r[13]);
        u.setLastLoginMethod((String) r[14]);
        u.setLastSeenAt((String) r[15]);
        u.setPrevLoginAt((String) r[16]);
        u.setPrevLoginIp((String) r[17]);
        u.setFailedBeforeLogin(r[18] instanceof Number n ? n.intValue() : null);
        u.setFailedSinceLogin(r[19] instanceof Number n ? n.intValue() : null);
        u.setLastFailedLoginAt((String) r[20]);
        u.setLastFailedLoginIp((String) r[21]);
        u.setLastFailedLoginReason((String) r[22]);
        u.setPermanentLock((Boolean) r[23]);
        u.setDepartment((String) r[24]);
        u.setEmployeeId((String) r[25]);
        u.setTitle((String) r[26]);
        u.setTourState((String) r[27]);
        u.setActiveSessionId((String) r[28]);
        u.setPhotoBase64(Boolean.TRUE.equals(r[29]) ? PHOTO_PRESENT : null);
        Set<Long> extra = u.getId() == null ? null : extraTeams.get(u.getId());
        u.setTeamIds(extra == null ? new HashSet<>() : extra);
        return u;
    }

    /** Case-insensitive eşleştirme anahtarı (Locale.ROOT — Türkçe i/ı tuzağından kaçınmak için). */
    private static String lc(String s) { return s == null ? null : s.toLowerCase(Locale.ROOT); }

    /** displayName → yoksa "Ad Soyad" → yoksa null. */
    private static String displayName(AppUser u) {
        if (u == null) return null;
        if (u.getDisplayName() != null && !u.getDisplayName().isBlank()) return u.getDisplayName();
        String full = ((u.getFirstName() != null ? u.getFirstName() : "") + " "
                     + (u.getLastName() != null ? u.getLastName() : "")).trim();
        return full.isEmpty() ? null : full;
    }

    /** actor→count haritasını [{username, user_id, display_name, count}] listesine (azalan) çevirir. */
    private List<Map<String, Object>> actorList(Map<String, Long> actors, Map<String, AppUser> usersByName) {
        if (actors == null || actors.isEmpty()) return List.of();
        return actors.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue(), x.getValue()))
                .map(e -> {
                    AppUser u = usersByName.get(lc(e.getKey()));   // case-insensitive (actor küçük/büyük harf olabilir)
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("username",     e.getKey());
                    m.put("user_id",      u != null ? u.getId() : null);
                    m.put("display_name", displayName(u));
                    m.put("count",        e.getValue());
                    return m;
                })
                .toList();
    }

    // ── Peak ısı haritaları: bu hafta + 1 önceki + 2 önceki (her biri from/to + matrix/max/cells) ──
    // Pencereler YEREL gün sınırına hizalı (her biri 7 ayrı gün) — rolling olsa sınır günü aynı
    // hafta-gününü iki kez sayardı. week0 = bugün + önceki 6 gün; week1/2 = ondan önceki 7'şer gün.
    /** Isı haritalarının en eski sınırı: bu haftanın Pazartesi'si (İstanbul) − 3 hafta. */
    private static String heatmapSince() {
        return ISO.format(mondayThisWeek().minusWeeks(3).toInstant());
    }

    /** ISO hafta: Pazartesi başlangıç → bu haftanın Pazartesi'si 00:00 İstanbul (bugün dahil geriye en yakın Pzt). */
    private static ZonedDateTime mondayThisWeek() {
        ZonedDateTime todayStart = ZonedDateTime.now(ZONE).toLocalDate().atStartOfDay(ZONE);
        return todayStart.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
    }

    /** @param all en az {@link #heatmapSince()}'tan beri login satırları (getOverview'un tek okuması). */
    private List<Map<String, Object>> buildWeeklyHeatmaps(List<AuditLog> all) {
        ZonedDateTime todayStart = ZonedDateTime.now(ZONE).toLocalDate().atStartOfDay(ZONE);
        ZonedDateTime mondayThisWeek = mondayThisWeek();
        int todayDow = todayStart.getDayOfWeek().getValue() - 1;   // bugünün hafta-günü 0(Pzt)..6(Paz)
        List<Map<String, Object>> out = new ArrayList<>(4);
        for (int w = 0; w < 4; w++) {   // bu hafta + 3 önceki = 4 hafta
            ZonedDateTime fromZ = mondayThisWeek.minusWeeks(w);    // o haftanın Pazartesi 00:00
            ZonedDateTime toZ   = fromZ.plusWeeks(1);              // sonraki Pazartesi (exclusive)
            String fromK = ISO.format(fromZ.toInstant());
            String toK   = ISO.format(toZ.toInstant());
            List<AuditLog> wk = new ArrayList<>();
            for (AuditLog a : all) {
                String t = a.getEventTime();
                if (t != null && t.compareTo(fromK) >= 0 && t.compareTo(toK) < 0) wk.add(a);
            }
            Map<String, Object> hm = buildHeatmap(wk);   // matrix / max / cells / totals
            hm.put("from", fromK);
            hm.put("to", toK);
            hm.put("today_dow", w == 0 ? todayDow : -1);   // yalnız bu hafta bugünü vurgula
            out.add(hm);
        }
        return out;
    }

    // ── Peak ısı haritası (hafta-günü × saat) ────────────────────────────────────
    private Map<String, Object> buildHeatmap(List<AuditLog> window) {
        long[][] grid   = new long[7][24]; // toplam login [weekday 0=Pzt..6=Paz][hour 0..23]
        long[][] failed = new long[7][24]; // başarısız (SUCCESS olmayan) login sayısı — hücreyi kırmızı yapar
        // Hücre detayları: "dow-hour" → o kovadaki login olayları (tıklayınca kullanıcıları göster).
        Map<String, List<Map<String, Object>>> cells = new LinkedHashMap<>();
        long max = 0;
        for (AuditLog a : window) {
            Instant t = parse(a.getEventTime());
            if (t == null) continue;
            ZonedDateTime z = t.atZone(ZONE);
            int dow = z.getDayOfWeek().getValue() - 1; // 1(Mon)..7(Sun) → 0..6
            int hour = z.getHour();
            long v = ++grid[dow][hour];
            if (v > max) max = v;
            if (!"SUCCESS".equals(a.getOutcome())) failed[dow][hour]++;
            List<Map<String, Object>> lst = cells.computeIfAbsent(dow + "-" + hour, k -> new ArrayList<>());
            if (lst.size() < HEATMAP_CELL_CAP) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("time",    a.getEventTime());
                m.put("actor",   a.getActor());
                m.put("ip",      a.getIpAddress());
                m.put("country", a.getIpCountry());
                m.put("city",    a.getIpCity());
                m.put("outcome", a.getOutcome());
                m.put("reason",  a.getFailureReason());
                lst.add(m);
            }
        }
        long[] rowTotals = new long[7];    // gün başına toplam
        long[] colTotals = new long[24];   // saat başına toplam
        long total = 0;
        for (int d = 0; d < 7; d++)
            for (int h = 0; h < 24; h++) { rowTotals[d] += grid[d][h]; colTotals[h] += grid[d][h]; total += grid[d][h]; }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("matrix", toMatrix(grid));
        out.put("failed", toMatrix(failed));
        out.put("max", max);
        out.put("cells", cells);
        out.put("row_totals", toLongList(rowTotals));   // gün başına toplam login (gün sonu)
        out.put("col_totals", toLongList(colTotals));   // saat başına toplam login
        out.put("total", total);                        // hafta toplamı
        return out;
    }

    private static List<Long> toLongList(long[] arr) {
        List<Long> l = new ArrayList<>(arr.length);
        for (long v : arr) l.add(v);
        return l;
    }

    private List<List<Long>> toMatrix(long[][] grid) {
        List<List<Long>> matrix = new ArrayList<>(grid.length);
        for (long[] row : grid) {
            List<Long> r = new ArrayList<>(row.length);
            for (long v : row) r.add(v);
            matrix.add(r);
        }
        return matrix;
    }

    // ── Anomali onayı (#3) ────────────────────────────────────────────────────────
    private Map<Long, Map<String, Object>> ackMap(List<Long> ids) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (ids.isEmpty() || jdbc == null) return out;
        try {
            String in = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
            jdbc.query("SELECT audit_id, acked_by, acked_at, note FROM login_anomaly_ack WHERE audit_id IN (" + in + ")", rs -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("by", rs.getString("acked_by")); m.put("at", rs.getString("acked_at")); m.put("note", rs.getString("note"));
                out.put(rs.getLong("audit_id"), m);
            }, ids.toArray());
        } catch (Exception e) { log.debug("login_anomaly_ack okunamadı: {}", e.toString()); }
        return out;
    }

    /** Anomaliyi onayla / onayı kaldır. Dönüş: yeni onay damgası (kaldırmada null). */
    @org.springframework.cache.annotation.CacheEvict(value = "user-activity-overview", allEntries = true)
    public Map<String, Object> acknowledgeAnomaly(long auditId, String actor, String note, boolean acknowledge) {
        if (!acknowledge) { jdbc.update("DELETE FROM login_anomaly_ack WHERE audit_id = ?", auditId); return null; }
        String at = ISO.format(Instant.now());
        String n = note == null ? null : note.trim().substring(0, Math.min(500, note.trim().length()));
        int upd = jdbc.update("UPDATE login_anomaly_ack SET acked_by = ?, acked_at = ?, note = ? WHERE audit_id = ?", actor, at, n, auditId);
        if (upd == 0) jdbc.update("INSERT INTO login_anomaly_ack(audit_id, acked_by, acked_at, note) VALUES (?,?,?,?)", auditId, actor, at, n);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("by", actor); m.put("at", at); m.put("note", n);
        return m;
    }

    /** Kullanıcı zaman çizelgesi (#3): son 30 günün login/başarısız/anomali olayları — detay modalı. */
    public Map<String, Object> userTimeline(String username, int limit) {
        String since = ISO.format(Instant.now().minusSeconds(30 * DAY_SECONDS));
        String want = lc(username);
        // 2026-12-24: YALNIZ bu kişinin satırları, en yeni önce, ≤ TIMELINE_MAX_ROWS (+1 = kesildi mi?). Eskiden 30 günün
        // TÜM kullanıcı login satırları entity olarak yüklenip Java'da süzülüyordu (her detay açılışında). Toplamlar
        // (başarılı / başarısız / farklı IP) satır sınırından bağımsız sayım sorgularıyla kesin kalır.
        List<AuditLog> loaded = want == null ? List.of()
                : auditLogRepo.findLoginEventsForActorSince(LOGIN_TYPES, since, want, TIMELINE_MAX_ROWS + 1);
        boolean truncated = loaded.size() > TIMELINE_MAX_ROWS;
        // Java süzgeci güvenlik ağı (harf katlaması veritabanınınkinden farklıysa yabancı satır girmesin)
        List<AuditLog> mine = loaded.stream().limit(TIMELINE_MAX_ROWS)
                .filter(a -> a.getActor() != null && lc(a.getActor()).equals(want)).toList();
        List<Map<String, Object>> events = eventRows(mine).stream().limit(Math.max(1, limit)).toList();
        // Giriş KANALI (2026-10-03, Giriş Yöntemleri → İstatistikler ile TEK kural — LoginEventClassifier): satır başına kanal
        // rozeti + kanal özeti. Yöntemsiz eski satır bu kişinin BUGÜNKÜ hesap kaynağıyla tahmin edilir (channel_estimated).
        String ownerSource = ownerSource(username);
        java.util.function.Function<String, String> src = actor -> ownerSource;
        Map<String, long[]> byChannel = new LinkedHashMap<>();
        for (AuditLog a : mine) {
            var r = com.sitemonitor.service.loginstats.LoginEventClassifier.classify(a.getEventType(), a.getActor(),
                    a.getFailureReason(), a.getDetail(), src);
            if (r.channel() == null) continue;
            long[] c = byChannel.computeIfAbsent(r.channel().name(), k -> new long[2]);
            if (r.kind() == com.sitemonitor.service.loginstats.LoginEventClassifier.Kind.SUCCESS) c[0]++; else c[1]++;
        }
        List<AuditLog> shown = mine.stream()
                .sorted((x, y) -> nullSafe(y.getEventTime()).compareTo(nullSafe(x.getEventTime())))
                .limit(Math.max(1, limit)).toList();
        // Onay damgaları yalnız GÖSTERİLEN satırlar için (eskiden 30 günün tüm satırları IN (…) ile — on binlerce parametre)
        Map<Long, Map<String, Object>> acks = ackMap(shown.stream().map(AuditLog::getId).filter(Objects::nonNull).toList());
        List<Map<String, Object>> withId = new ArrayList<>();
        for (AuditLog a : shown) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId()); m.put("time", a.getEventTime()); m.put("ip", a.getIpAddress());
            m.put("country", a.getIpCountry()); m.put("city", a.getIpCity()); m.put("outcome", a.getOutcome());
            m.put("flags", a.getAnomalyFlags()); m.put("reason", a.getFailureReason()); m.put("user_agent", a.getUserAgent());
            m.put("ack", acks.get(a.getId()));
            var r = com.sitemonitor.service.loginstats.LoginEventClassifier.classify(a.getEventType(), a.getActor(),
                    a.getFailureReason(), a.getDetail(), src);
            m.put("channel", r.channel() == null ? null : r.channel().name());
            m.put("channel_estimated", r.estimated());
            withId.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("username", username);
        out.put("events", withId.isEmpty() ? events : withId);
        out.put("anomalies", withId.stream().filter(e -> e.get("flags") != null && !String.valueOf(e.get("flags")).isBlank()).toList());
        long logins = 0, failed = 0;
        long distinctIps;
        if (want == null) {
            distinctIps = 0;
        } else {
            for (Object[] r : auditLogRepo.countLoginOutcomesForActorSince(LOGIN_TYPES, since, want)) {
                long n = r != null && r.length > 1 && r[1] instanceof Number num ? num.longValue() : 0L;
                if (r != null && "SUCCESS".equals(r[0])) logins += n; else failed += n;
            }
            distinctIps = auditLogRepo.countDistinctIpsForActorSince(LOGIN_TYPES, since, want);
        }
        out.put("logins", logins);
        out.put("failed", failed);
        out.put("distinct_ips", distinctIps);
        out.put("since", since);
        // Satır sınırı aşıldıysa (eklenti): olay listesi ve kanal özeti en yeni TIMELINE_MAX_ROWS satırdan — toplamlar kesin
        if (truncated) {
            out.put("truncated", true);
            out.put("max_rows", TIMELINE_MAX_ROWS);
        }
        // 2026-10-03: kanal özeti (30 gün) — {LDAP: {success, failed}, …}; bilinmeyen / kanalsız satırlar sayılmaz
        Map<String, Object> channels = new LinkedHashMap<>();
        byChannel.forEach((ch, c) -> channels.put(ch, Map.of("success", c[0], "failed", c[1])));
        out.put("channels", channels);
        return out;
    }

    /** Kullanıcının hesap kaynağı ("LOCAL" / "LDAP") — kanal tahmini için; hesap yoksa null. */
    private String ownerSource(String username) {
        try {
            return userRepo.findByUsername(username)
                    .map(u -> com.sitemonitor.service.loginstats.LoginChannel.ofAccountSource(u.getAuthSource()).name())
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    // ── Sayfa kullanımı (#1): 7 gün, kullanıcı×sekme×gün ping sayısı → sayfa/kullanıcı/takım özetleri ──
    private Map<String, Object> buildUsage(Map<String, AppUser> usersByName, Map<Long, String> teamNames) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", USAGE_DAYS);
        out.put("ping_seconds", PageUsageService.PING_SECONDS);
        List<Map<String, Object>> rows = pageUsage != null ? pageUsage.rowsSince(USAGE_DAYS) : List.of();
        Map<String, long[]> byTab = new LinkedHashMap<>();            // tab → [pings]
        Map<String, Set<String>> tabUsers = new LinkedHashMap<>();    // tab → kullanıcılar
        Map<String, String> tabLast = new LinkedHashMap<>();          // tab → son görülme
        Map<String, Map<String, long[]>> userTabs = new LinkedHashMap<>(); // user → tab → [pings]
        Map<Long, Map<String, Set<String>>> teamTabUsers = new LinkedHashMap<>(); // team → tab → kullanıcılar
        Map<String, Map<String, long[]>> dayTab = new LinkedHashMap<>(); // day → tab → [pings] (trend)
        for (Map<String, Object> r : rows) {
            String tab = String.valueOf(r.get("tab")), user = String.valueOf(r.get("username")), day = String.valueOf(r.get("day"));
            long pings = r.get("pings") == null ? 0 : ((Number) r.get("pings")).longValue();
            String last = r.get("last_seen") == null ? "" : String.valueOf(r.get("last_seen"));
            byTab.computeIfAbsent(tab, k -> new long[1])[0] += pings;
            tabUsers.computeIfAbsent(tab, k -> new LinkedHashSet<>()).add(user);
            tabLast.merge(tab, last, (a, b) -> b.compareTo(a) > 0 ? b : a);
            userTabs.computeIfAbsent(user, k -> new LinkedHashMap<>()).computeIfAbsent(tab, k -> new long[1])[0] += pings;
            dayTab.computeIfAbsent(day, k -> new LinkedHashMap<>()).computeIfAbsent(tab, k -> new long[1])[0] += pings;
            AppUser u = usersByName.get(lc(user));
            if (u != null && u.getTeamId() != null)
                teamTabUsers.computeIfAbsent(u.getTeamId(), k -> new LinkedHashMap<>()).computeIfAbsent(tab, k -> new LinkedHashSet<>()).add(user);
        }
        long totalPings = byTab.values().stream().mapToLong(a -> a[0]).sum();
        out.put("total_minutes", totalPings * PageUsageService.PING_SECONDS / 60);
        out.put("pages", byTab.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]))
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("tab", e.getKey());
                    m.put("minutes", e.getValue()[0] * PageUsageService.PING_SECONDS / 60);
                    m.put("users", tabUsers.getOrDefault(e.getKey(), Set.of()).size());
                    m.put("share", totalPings == 0 ? 0 : Math.round(e.getValue()[0] * 1000.0 / totalPings) / 10.0);
                    m.put("last_seen", tabLast.get(e.getKey()));
                    return m;
                }).toList());
        out.put("users", userTabs.entrySet().stream()
                .map(e -> {
                    long tot = e.getValue().values().stream().mapToLong(a -> a[0]).sum();
                    String top = e.getValue().entrySet().stream().max(Comparator.comparingLong(x -> x.getValue()[0])).map(Map.Entry::getKey).orElse(null);
                    AppUser u = usersByName.get(lc(e.getKey()));
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("username", e.getKey());
                    m.put("user_id", u != null ? u.getId() : null);
                    m.put("display_name", displayName(u));
                    m.put("team_name", u != null && u.getTeamId() != null ? teamNames.get(u.getTeamId()) : null);
                    m.put("minutes", tot * PageUsageService.PING_SECONDS / 60);
                    m.put("pages", e.getValue().size());
                    m.put("top_tab", top);
                    return m;
                })
                .sorted((x, y) -> Long.compare((Long) y.get("minutes"), (Long) x.get("minutes")))
                .limit(TOP_N)
                .toList());
        out.put("teams", teamTabUsers.entrySet().stream()
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("team_id", e.getKey());
                    m.put("team_name", teamNames.get(e.getKey()));
                    Map<String, Integer> tabs = new LinkedHashMap<>();
                    e.getValue().forEach((tab, us) -> tabs.put(tab, us.size()));
                    m.put("tabs", tabs);   // sekme → o takımdan kaç kişi açtı
                    return m;
                }).toList());
        out.put("trend", dayTab.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("day", e.getKey());
                    long tot = e.getValue().values().stream().mapToLong(a -> a[0]).sum();
                    m.put("minutes", tot * PageUsageService.PING_SECONDS / 60);
                    return m;
                }).toList());
        return out;
    }

    /** Hareketsizlik zaman aşımı (sn) — AuthController ile aynı ayar ve sınırlar. */
    private long inactivitySeconds() {
        int v = appSettings != null ? appSettings.getInt("site.monitor.ui.inactivity-minutes", 60) : 60;
        return Math.max(1, Math.min(v, 24 * 60)) * 60L;
    }

    // ── Yardımcılar ───────────────────────────────────────────────────────────────
    private Map<Long, String> teamNameMap() {
        Map<Long, String> m = new LinkedHashMap<>();
        for (Team t : teamRepo.findAll()) m.put(t.getId(), t.getName());
        return m;
    }

    private Map<String, Object> entryMap(String keyName, String keyVal, long count) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(keyName, keyVal);
        m.put("count", count);
        return m;
    }

    /** SUCCESS=0, BLOCKED=2, diğer (FAILURE/null)=1. */
    private int outcomeIdx(String o) {
        if ("SUCCESS".equals(o)) return 0;
        if ("BLOCKED".equals(o)) return 2;
        return 1;
    }

    private String tsOf(ZonedDateTime z) {
        return ISO.format(z.toInstant());
    }

    private String nullSafe(String s) {
        return s != null ? s : "";
    }

    private Instant parse(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return Instant.parse(iso.endsWith("Z") ? iso : iso + "Z");
        } catch (Exception e) {
            return null;
        }
    }
}
