package com.sitemonitor.service;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.EscalationContact;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.model.WeeklyReportImage;
import com.sitemonitor.model.WeeklyReportMail;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.WeeklyReportImageRepository;
import com.sitemonitor.repository.WeeklyReportMailRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.WeekFields;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Haftalık rapor iş mantığı: durum makinesi (DRAFT → PENDING_APPROVAL →
 * APPROVED/REJECTED), şablon kopyalama, yetki kontrolleri ve mail tetikleme.
 *
 * Yetki modeli (not sistemindeki requireAdminOrTeamAdmin'den BİLİNÇLİ sapma):
 * - Düzenleme/silme: ADMIN her takım, her durum, her hafta (onaylanıp müdüre
 *   gönderilmiş raporun düzeltilmesi dahil). USER/TEAM_ADMIN yalnız kendi
 *   takımının DRAFT/REJECTED raporunu ve yalnız içinde bulunulan + bir önceki
 *   ISO haftasını düzenler (önceki hafta: PO iadesi hafta sınırını aşabilsin).
 * - Onay/iade: ADMIN; aynı takımın TEAM_ADMIN'i; ya da orgRole=PO olan aynı
 *   takım kullanıcısı (session'da orgRole yok — DB'den okunur).
 * - Self-approval serbest: raporu düzenleyen PO kendi raporunu onaylayabilir.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WeeklyReportService {

    private final WeeklyReportRepository reportRepo;
    private final WeeklyReportImageRepository imageRepo;
    private final WeeklyReportMailRepository mailRepo;
    private final TeamRepository teamRepo;
    private final AppUserRepository userRepo;
    private final EscalationContactRepository contactRepo;
    private final EmailNotificationService emailService;
    private final ObjectMapper objectMapper;
    private final AppSettingsService appSettings;
    private final PermissionService permissionService;
    private final WeeklyReportKpiService kpiService;   // e-posta hero KPI özeti (read-only, durum makinesinden bağımsız)
    private final MonitoringWeeklyStatsService monitoringStatsService;   // e-posta izleme göstergeleri (read-only)
    // Alan adı koruma özeti (kara liste / transfer kilidi) — salt okuma, iki basit depo.
    private final com.sitemonitor.repository.DomainMonitorRepository domainMonitorRepo;
    private final com.sitemonitor.repository.DomainCheckRepository domainCheckRepo;
    /** Yorum dizisi (2026-09-13, ikinci tur). Alan enjeksiyonu: yapıcı imzası değişmesin (testler konumsal kurar);
     *  null ise (eski testler) sistem yorumları sessizce atlanır. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.WeeklyReportCommentRepository commentRepo;
    /** Onay → takıma push (2026-09-13, kullanıcı isteği): "rapor onaylandı, müdüre gönderildi". Alan enjeksiyonu
     *  aynı gerekçeyle; null ise (eski testler) sessizce atlanır. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private UserPushService userPushService;
    /** Pasif kullanıcı süzgeci (2026-10-02, kullanıcı kararı): pasif kullanıcıya bağlı PO / MANAGER kişisi alıcı olmaz —
     *  müdür kişisi pasifse onay postası AD müdürüne düşer (mevcut yedek). Alan enjeksiyonu; null ise liste aynen. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private InactiveRecipientGuard inactiveGuard;

    void setInactiveGuard(InactiveRecipientGuard guard) { this.inactiveGuard = guard; }

    /** Kullanıcı adı ön eki kuralı (2026-10-21 inceleme): girişe kapalı hesabın (ör. MP…) adresine giden onay bağlantısı
     *  karar veremez — {@link #approverPrefixRefused}. Alan enjeksiyonu; null ise (eski testler) kural yok sayılır. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.loginpolicy.UsernamePrefixPolicy usernamePrefix;

    void setUsernamePrefix(com.sitemonitor.service.loginpolicy.UsernamePrefixPolicy p) { this.usernamePrefix = p; }

    private List<EscalationContact> reachable(List<EscalationContact> contacts, String where) {
        return inactiveGuard == null ? contacts : inactiveGuard.withoutInactive(contacts, where);
    }

    /** static resetTemplate için paylaşılan, thread-safe mapper — her çağrıda
     *  yeni ObjectMapper kurma maliyetini önler (Jackson 3 mapper'ları yeniden
     *  kullanım için tasarlıdır). */
    private static final ObjectMapper TEMPLATE_MAPPER = new ObjectMapper();

    @Value("${site.monitor.weekly-report.image-max-bytes:2097152}")
    private long imageMaxBytes;

    /** E-posta onay linkleri için uygulamanın dış URL'i (reminder ile aynı ayar). */
    @Value("${site.monitor.app.base-url:http://localhost:5173}")
    private String appBaseUrl;

    /** Onay token'ı geçerlilik süresi (gün). */
    private static final long APPROVAL_TOKEN_TTL_DAYS = 7;
    private static final java.security.SecureRandom TOKEN_RNG = new java.security.SecureRandom();

    private String newApprovalToken() {
        byte[] b = new byte[24];
        TOKEN_RNG.nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private String approveUrl(String token) {
        // Canlı okunur (Genel Ayarlar'dan değişebilir); @Value yalnız fallback varsayılan.
        String url = appSettings.getString("site.monitor.app.base-url", appBaseUrl);
        String base = (url != null && !url.isBlank()) ? url.replaceAll("/+$", "") : "";
        return base + "/api/weekly-reports/approve-link?token=" + token;
    }

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** "Bugün/bu hafta" kararları kullanıcının takvimine göre verilir. Konteynerde JVM saat dilimi GMT
     *  olduğu için zone'suz LocalDate.now(), 00:00–03:00 arasında yıl/ISO-hafta'yı bir gün geri gösteriyordu
     *  (kardeş servisler — WeeklyReportKpiService, MonitoringWeeklyStatsService — zaten explicit IST kullanıyor). */
    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");

    /** Servisin "bugün"ü — testler de BUNU kullanmalı. Test tarafında çıplak LocalDate.now()
     *  kullanmak, JVM saat dilimi IST değilken (CI runner'ı UTC) hafta sınırında sahte
     *  başarısızlık üretiyordu: Pazar 21:00–24:00 UTC'de burası zaten Pazartesi olduğu için
     *  servis ile testin ISO haftaları ayrışıyordu. */
    static LocalDate today() {
        return LocalDate.now(IST);
    }

    private static final Set<String> ALLOWED_IMAGE_TYPES =
            Set.of("image/png", "image/jpeg", "image/gif", "image/webp", "image/bmp");

    private static final int MAX_CONTENT_BYTES = 200 * 1024;
    private static final int MAX_CHANNELS = 20;

    /**
     * Madde 1 kayıtlarının DURUM DAĞILIMI (2026-09-27, kullanıcı isteği: tek "Durum" seçimi hep "Çalışılıyor" kalıyordu,
     * anlamsızdı — her durumda kaç kayıt olduğu girilir). İçerik JSON'unda {@code item1.status_counts} = bu dört anahtar;
     * negatif olmayan tamsayı, {@link #STATUS_COUNT_MAX} ile sınırlı. Eski {@code item1.status_text} okunur (geriye
     * uyum: dağılım boşsa okuma görünümleri onu gösterir) ama yeni şablonlara taşınmaz.
     */
    public static final List<String> STATUS_COUNT_KEYS = List.of("working", "planned", "on_hold", "done");
    static final int STATUS_COUNT_MAX = 100_000;

    /** Yumuşak kilit bayatlama eşiği — heartbeat 45 sn'de bir tazelenir,
     *  4 kaçırılmış vuruş sonrası kilit serbest sayılır. */
    private static final long LOCK_STALE_SECONDS = 180;

    private static final Pattern IMAGE_REF =
            Pattern.compile("/api/weekly-reports/images/(\\d+)");

    static final String DEFAULT_TEMPLATE_JSON = """
            {"version":1,
             "item1":{"total":0,"urgent":0,"high":0,"medium":0,"low":0,"status_counts":{"working":0,"planned":0,"on_hold":0,"done":0},"tracking_url":"","notes_md":""},
             "item2":{"open_incidents":0,"problem_records":0,"postmortems":0,"incidents_url":"","problems_url":"","postmortems_url":"","notes_md":""},
             "item3":{"notes_md":""},
             "item4":{"channels":[
               {"id":"c-1","name":"İnternet","notes_md":""},
               {"id":"c-2","name":"Çağrı Merkezi","notes_md":""},
               {"id":"c-3","name":"Web Kanalı","notes_md":""}]}}
            """;

    /** Controller session'dan kurar — servis testleri MockHttpSession istemez. */
    public record Actor(Long userId, String username, String displayName,
                        Long teamId, String systemRole, boolean globalAdmin) {
        /** Geriye uyumlu 5-arg kurucu: rol ADMIN ise GLOBAL sayılır (servis testleri / eski çağrılar). */
        public Actor(Long userId, String username, String displayName, Long teamId, String systemRole) {
            this(userId, username, displayName, teamId, systemRole, "ADMIN".equals(systemRole));
        }
        /**
         * Sınırsız yönetici mi? Rol dizesi tek başına YETMEZ: AD-kaynaklı müdür de "ADMIN" rolüyle
         * gelir ama takım kapsamlıdır (SessionScope.isGlobalAdmin false). Eskiden yalnız rol
         * karşılaştırılıyordu → müdür başka takımın haftalık raporunu okuyor, düzenliyor,
         * onaylıyor, siliyor ve TRANSFER edebiliyordu. Kapsamlı müdür artık kendi takımının
         * kullanıcısı gibi davranır (takım eşleşmesi + düzenleme penceresi).
         */
        public boolean isAdmin() { return globalAdmin && "ADMIN".equals(systemRole); }
        /**
         * ADMIN ROLÜ (global ya da takım-kapsamlı müdür): Haftalık Raporlar modül bayrağına TAKILMAZ
         * (2026-09-25 kullanıcı kararı: "ADMIN yetkisine sahip bir user her zaman haftalık raporu görmeli").
         * Veri KAPSAMI değişmez — o {@link #isAdmin()}'in işi: kapsamlı müdür yine yalnız kendi takımını görür.
         */
        public boolean hasAdminRole() { return "ADMIN".equals(systemRole); }
        public boolean isAudit() { return "AUDIT".equals(systemRole); }
        public boolean isTeamAdmin() { return "TEAM_ADMIN".equals(systemRole); }
        public String display() {
            return displayName != null && !displayName.isBlank() ? displayName : username;
        }
    }

    // ── Listeleme / okuma ─────────────────────────────────────────────────────

    // ── Modül görünürlüğü (2026-09-16): takım bazlı açık/kapalı ───────────────
    //
    // Varsayılan KAPALI. Kapalı takım: sayfayı görmez (arayüz), uçlar 403 (SecurityException),
    // pano/şerit/hatırlatma o takımı saymaz. Yönetici Ayarlar → Haftalık Raporlar'dan açar.
    // İSTİSNA (2026-09-25): ADMIN ROLÜ bayrağa takılmaz — menüyü her zaman görür, kapalı takımın raporunu
    // okur/listeler/açar (kendi kapsamı içinde). Eskiden "yönetici de görmez" kuralı, modül hiçbir takımda
    // açık değilken menüyü adminden de gizliyordu: raporlar duruyor ama admin nereden açılacağını bile
    // göremiyordu. AUDIT ve diğer roller için "kapalı" hâlâ tek anlama gelir. Pano/şerit/hatırlatma
    // değişmedi — onlar "rapor BEKLENEN takımlar" kümesidir, kapalı takımdan rapor beklenmez.

    /** Takıma açık mı? (null takım = kapalı) */
    public boolean featureEnabled(Long teamId) {
        return teamId != null && teamRepo.findById(teamId)
                .map(t -> Boolean.TRUE.equals(t.getWeeklyReportsEnabled())).orElse(false);
    }

    /** Modülü açık olan AKTİF takımların kimlikleri (pano/şerit/liste kapsamı). */
    public java.util.Set<Long> enabledTeamIds() {
        java.util.Set<Long> out = new java.util.LinkedHashSet<>();
        for (Team t : teamRepo.findByActiveTrueOrderByNameAsc())
            if (Boolean.TRUE.equals(t.getWeeklyReportsEnabled())) out.add(t.getId());
        return out;
    }

    /** Kullanıcı modülü görebilir mi? Kendi takımlarından biri açıksa evet; yönetici/denetçi için
     *  en az bir takım açıksa evet (yönetim ekranları boş sayfaya düşmesin). */
    public boolean visibleFor(java.util.Collection<Long> teamIds, boolean adminOrAudit) {
        return visibleFor(teamIds, adminOrAudit, false);
    }

    /** {@code adminRole}: ADMIN rolü (global ya da kapsamlı) — bayraktan bağımsız HER ZAMAN görür (2026-09-25). */
    public boolean visibleFor(java.util.Collection<Long> teamIds, boolean adminOrAudit, boolean adminRole) {
        if (adminRole) return true;
        java.util.Set<Long> enabled = enabledTeamIds();
        if (enabled.isEmpty()) return false;
        if (adminOrAudit) return true;
        if (teamIds == null) return false;
        for (Long id : teamIds) if (id != null && enabled.contains(id)) return true;
        return false;
    }

    /** Takım → rapor sayısı (ayar ekranında "bu takımda kaç rapor var" bilgisi). */
    public Map<Long, Long> reportCountsByTeam() {
        Map<Long, Long> out = new java.util.HashMap<>();
        for (Object[] row : reportRepo.countByTeam()) out.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
        return out;
    }

    /** Modülü takımda aç/kapat. Veri SİLİNMEZ — kapalı takımın raporları durur, yalnız görünmez olur. */
    @Transactional
    public Team setFeatureEnabled(Long teamId, boolean enabled) {
        Team t = teamRepo.findById(teamId)
                .orElseThrow(() -> new NoSuchElementException("Team not found: " + teamId));
        t.setWeeklyReportsEnabled(enabled);
        teamRepo.save(t);
        log.info("Haftalık Raporlar modülü {}: team={} ({})", enabled ? "AÇILDI" : "KAPATILDI", t.getName(), teamId);
        return t;
    }

    /** Kapalı takım için erişim reddi (controller 403'e çevirir). ADMIN rolü bayrağa takılmaz (2026-09-25). */
    void requireFeature(Long teamId, Actor actor) {
        if (actor != null && actor.hasAdminRole()) return;
        if (!featureEnabled(teamId)) throw new SecurityException("WEEKLY_REPORTS_DISABLED");
    }

    public List<WeeklyReport> list(Long requestedTeamId, Integer year, Actor actor) {
        int y = year != null ? year : today().getYear();
        Long teamId = actor.isAdmin() || actor.isAudit()
                ? requestedTeamId
                : actor.teamId(); // non-ADMIN kendi takımına zorlanır
        if (teamId == null) {
            if (actor.isAdmin()) return reportRepo.findByReportYearOrderByTeamIdAscWeekNoDesc(y);   // bayrak süzmez
            java.util.Set<Long> enabled = enabledTeamIds();
            return actor.isAudit()
                    ? reportRepo.findByReportYearOrderByTeamIdAscWeekNoDesc(y).stream()
                            .filter(r -> enabled.contains(r.getTeamId())).toList()
                    : List.of();
        }
        if (!actor.hasAdminRole() && !featureEnabled(teamId)) return List.of();
        return reportRepo.findByTeamIdAndReportYearOrderByWeekNoDesc(teamId, y);
    }

    /**
     * Takım tamamlama panosu (2026-09-12, #21): takım × hafta durum matrisi. Yalnız global admin / AUDIT
     * (tüm takımlar); diğerleri boş liste alır (kendi takımı zaten listede). Haftalar 1..bugünkü ISO haftası
     * (geçmiş yıl için 52/53); hafta bugünden ileriyse hücre yok. Durum: MISSING | DRAFT | PENDING_APPROVAL |
     * APPROVED | REJECTED. Yalnız aktif ve hatırlatması açık olan takımlar sayılır ("rapor beklenen" küme).
     */
    public Map<String, Object> completion(Integer year, Actor actor) {
        int y = year != null ? year : today().getYear();
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        java.time.LocalDate today = today();
        int isoYear = today.get(java.time.temporal.WeekFields.ISO.weekBasedYear());
        int currentWeek = today.get(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear());
        int lastWeek = y < isoYear ? (int) java.time.LocalDate.of(y, 12, 28).get(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear())
                     : y > isoYear ? 0 : currentWeek;
        out.put("year", y); out.put("weeks", lastWeek); out.put("current_week", y == isoYear ? currentWeek : null);
        List<Map<String, Object>> teams = new java.util.ArrayList<>();
        if (!(actor.isAdmin() || actor.isAudit())) { out.put("teams", teams); return out; }
        Map<Long, Map<Integer, WeeklyReport>> byTeam = new java.util.HashMap<>();
        for (WeeklyReport r : reportRepo.findByReportYearOrderByTeamIdAscWeekNoDesc(y))
            byTeam.computeIfAbsent(r.getTeamId(), k -> new java.util.HashMap<>()).put(r.getWeekNo(), r);
        int totalMissing = 0;
        for (Team t : teamRepo.findByActiveTrueOrderByNameAsc()) {
            if (!Boolean.TRUE.equals(t.getWeeklyReportsEnabled())) continue;   // modül kapalı takım panoda yok (2026-09-16)
            if (!Boolean.TRUE.equals(t.getWeeklyReminderEnabled()) && !byTeam.containsKey(t.getId())) continue;
            Map<Integer, WeeklyReport> rows = byTeam.getOrDefault(t.getId(), Map.of());
            List<Map<String, Object>> cells = new java.util.ArrayList<>();
            int approved = 0, missing = 0;
            for (int w = 1; w <= lastWeek; w++) {
                WeeklyReport r = rows.get(w);
                String status = r == null ? "MISSING" : r.getStatus();
                if ("APPROVED".equals(status)) approved++;
                if ("MISSING".equals(status) || "DRAFT".equals(status) || "REJECTED".equals(status)) missing++;
                Map<String, Object> c = new java.util.LinkedHashMap<>();
                c.put("week", w); c.put("status", status); c.put("report_id", r == null ? null : r.getId());
                c.put("score", r == null ? null : r.getScore());   // yıl özeti (2026-09-13)
                cells.add(c);
            }
            totalMissing += missing;
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("team_id", t.getId()); m.put("team_name", t.getName()); m.put("reminder", Boolean.TRUE.equals(t.getWeeklyReminderEnabled()));
            m.put("approved", approved); m.put("missing", missing); m.put("cells", cells);
            // Yıl özeti (2026-09-27): takımın o yıldaki EN SON raporunun Madde 1 durum dağılımı (anlık görüntü) —
            // yalnız en son rapor ayrıştırılır (tek pod; hücre başına içerik okunmaz).
            rows.keySet().stream().max(Integer::compare).ifPresent(w -> {
                m.put("latest_week", w);
                m.put("status_counts", statusCountsOf(rows.get(w).getContentJson()));
            });
            teams.add(m);
        }
        teams.sort((a, b) -> Integer.compare((int) b.get("missing"), (int) a.get("missing")));   // en eksik üstte
        out.put("teams", teams); out.put("total_missing", totalMissing);
        return out;
    }

    /** Yıl dropdown'ı: rapor bulunan yıllar (takım scoping'i list() ile aynı);
     *  içinde bulunulan ISO yılı yoksa başa eklenir — dropdown boş kalmaz. */
    /** Modül kapalı takımda yıl listesi de boştur (liste/derin bağlantı sızmasın). */
    public List<Integer> years(Long requestedTeamId, Actor actor) {
        Long teamId = actor.isAdmin() || actor.isAudit() ? requestedTeamId : actor.teamId();
        int current = today().get(WeekFields.ISO.weekBasedYear());
        if (!actor.isAdmin() && !actor.isAudit() && teamId == null) {
            return List.of(current);
        }
        List<Integer> years = new ArrayList<>(reportRepo.findDistinctYears(teamId));
        if (!years.contains(current)) years.add(0, current);
        return years;
    }

    public WeeklyReport get(Long id, Actor actor) {
        WeeklyReport r = reportRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Weekly report not found: " + id));
        requireCanRead(r, actor);
        return r;
    }

    /** Meta-only liste (byte[] data YÜKLENMEZ) — heap baskısını önler. */
    public List<com.sitemonitor.repository.WeeklyReportImageMetaView> imagesMeta(Long reportId) {
        return imageRepo.findProjectedByReportIdOrderByIdAsc(reportId);
    }

    public boolean managerContactMissing(Long teamId) {
        return reachable(contactRepo.findByTeamIdAndRoleAndActiveTrue(teamId, "MANAGER"), "haftalık rapor takım " + teamId)
                .stream().noneMatch(c -> c.getEmail() != null && !c.getEmail().isBlank());
    }

    // ── Düzenleme / onay görünürlüğü (2026-11-26, P1 / P3 / P4) ──────────────────────────────────────────────────

    /** İade edilen raporun takımca düzeltilebileceği gün (0–60) — canlı ayar; okunamazsa 0 (bugünkü kural, temkinli). */
    public int rejectedEditDays() {
        try {
            return WeeklyReportEditRule.clampDays(appSettings.getInt(WeeklyReportEditRule.KEY, WeeklyReportEditRule.DEFAULT_DAYS));
        } catch (Exception e) {
            log.warn("Haftalık rapor iade süresi okunamadı — yalnız hafta penceresi uygulanıyor: {}", e.toString());
            return 0;
        }
    }

    /**
     * Bir aktörün liste / detay bayrakları — TEK değerlendirme (P1 / P3 / P4). Onay yetkisi kişinin BİRİNCİL takımı için bir
     * kez okunur ({@link #accessView}); kalan kurallar saf (satır başına sorgu yok). Kurallar {@link #requireCanModify},
     * {@link #requireCanApprove} ve {@link #requireCanWithdraw} ile birebir aynıdır — istisna atmadan değerlendirir.
     *
     * @param ownTeamApprover aktör kendi birincil takımının onaylayıcısı mı (matris izni ya da org rolü PO)
     * @param crudAllowed     rolün {@code weekly_reports.crud/edit} matris izni (inceleme D6) — düzenle / geri çek / sil
     *                        uçları bunu ister; kapalıysa bu bayraklar false (buton görünüp 403 vermesin)
     */
    public record AccessView(Actor actor, int graceDays, Instant now, boolean ownTeamApprover, boolean crudAllowed) {
        /** Eski 4 bileşenli biçim (testler / çağıranlar) — yazma izni var sayılır. */
        public AccessView(Actor actor, int graceDays, Instant now, boolean ownTeamApprover) {
            this(actor, graceDays, now, ownTeamApprover, true);
        }

        /**
         * Onay YETKİSİ (duruma bakmaz): global yönetici her takım; diğerleri yalnız birincil takımı. Onay ucunun kapısıyla aynı:
         * {@code weekly_reports.approve} matris izni VEYA org rolü PO ({@link #isTeamManager}).
         */
        public boolean canApprove(WeeklyReport r) {
            return actor.isAdmin() || (ownTeamApprover && actor.teamId() != null && Objects.equals(actor.teamId(), r.getTeamId()));
        }

        /** Zaman kuralı: hafta penceresi ∨ iade süresi — süre yalnız iade SON kararsa ({@link WeeklyReportEditRule}, D3). */
        public boolean timeAllows(WeeklyReport r) {
            return WeeklyReportEditRule.timeAllows(r.getReportYear(), r.getWeekNo(), graceStamp(r), graceDays, now);
        }

        private boolean teamWriter(WeeklyReport r) {
            return crudAllowed && !actor.isAudit() && actor.teamId() != null && Objects.equals(actor.teamId(), r.getTeamId())
                    && timeAllows(r);
        }

        /** Kaydet / görsel / onaya gönder: global yönetici her zaman; takım üyesi DRAFT / REJECTED + zaman kuralı + yazma izni. */
        public boolean canEdit(WeeklyReport r) {
            if (actor.isAdmin()) return crudAllowed;
            return teamWriter(r) && ("DRAFT".equals(r.getStatus()) || "REJECTED".equals(r.getStatus()));
        }

        /** Onaydan geri çekme: yalnız PENDING_APPROVAL; global yönetici ya da zaman kuralındaki takım üyesi (+ yazma izni). */
        public boolean canWithdraw(WeeklyReport r) {
            if (!"PENDING_APPROVAL".equals(r.getStatus())) return false;
            if (actor.isAdmin()) return crudAllowed;
            return teamWriter(r);
        }

        /**
         * Silme ({@link #requireCanDelete} ile aynı kural): global yönetici her rapor; takımın TEAM_ADMIN'i kendi takımının
         * hafta penceresi içindeki DRAFT / REJECTED raporu — iade süresi silmeyi AÇMAZ (P4). USER / PO / AUDIT / kapsamlı
         * müdür asla. Silme ucu {@code weekly_reports.crud/edit} ister (D6).
         */
        public boolean canDelete(WeeklyReport r) {
            if (!crudAllowed) return false;
            if (actor.isAdmin()) return true;
            if (!actor.isTeamAdmin() || actor.teamId() == null || !Objects.equals(actor.teamId(), r.getTeamId())) return false;
            if (r.getReportYear() == null || r.getWeekNo() == null) return false;
            LocalDate today = now == null ? null : now.atZone(IST).toLocalDate();
            if (!WeeklyReportEditRule.inEditWindow(r.getReportYear(), r.getWeekNo(), today)) return false;
            return "DRAFT".equals(r.getStatus()) || "REJECTED".equals(r.getStatus());
        }

        /** İade süresinin bitişi (UTC ISO) — YALNIZ süre bu raporda gerçekten geçerliyse (iade son karar, D3) ve sürüyorsa. */
        public String editUntil(WeeklyReport r) {
            Instant until = WeeklyReportEditRule.graceUntil(graceStamp(r), graceDays);
            return until == null || now.isAfter(until) ? null : ISO.format(until);
        }
    }

    /** İade süresinin dayanağı (D3): iade raporun son kararıysa iade anı, değilse null ({@link WeeklyReportEditRule#graceRejectedAt}). */
    static String graceStamp(WeeklyReport r) {
        return r == null ? null
                : WeeklyReportEditRule.graceRejectedAt(r.getStatus(), r.getRejectedAt(), r.getSubmittedAt(), r.getApprovedAt());
    }

    /**
     * Aktörün bayrak görünümü — onay yetkisi için en çok BİR dar okuma (yalnız org rolü); okunamazsa onay yetkisi yok sayılır.
     * Yazma izni ({@code weekly_reports.crud/edit}) matris belleğinden okunur (sorgu yok).
     */
    public AccessView accessView(Actor a) {
        boolean approver = false;
        if (a != null && !a.isAdmin() && a.teamId() != null) {
            try {
                approver = isTeamManager(a.teamId(), a);
            } catch (Exception e) {
                log.warn("Haftalık rapor onay yetkisi okunamadı (user={}): {}", a.userId(), e.toString());
            }
        }
        return new AccessView(a, rejectedEditDays(), Instant.now(), approver, crudAllowed(a));
    }

    /** Rolün {@code weekly_reports.crud/edit} izni (D6). ADMIN izinleri kaldırılamaz; okunamazsa izin yok sayılır. */
    private boolean crudAllowed(Actor a) {
        if (a == null) return false;
        if (a.isAdmin()) return true;
        try {
            return permissionService.allows(a.systemRole(), "weekly_reports.crud", "edit");
        } catch (Exception e) {
            log.warn("Haftalık rapor yazma izni okunamadı (user={}): {}", a.userId(), e.toString());
            return false;
        }
    }

    /** Onay yetkisi (P1, istisna atmaz) — {@link #requireCanApprove} ile TEK kural. */
    public boolean canApprove(WeeklyReport r, Actor a) {
        return a.isAdmin() || isTeamManager(r.getTeamId(), a);
    }

    /** Kişinin kendi birincil takımında onaylayıcı olup olmadığı (bildirim kutusu, P5) — global yönetici dahil. */
    public boolean approverOfOwnTeam(Actor a) {
        if (a == null) return false;
        if (a.isAdmin()) return true;
        return a.teamId() != null && isTeamManager(a.teamId(), a);
    }

    /**
     * Onaylayıcı (P1): görünen ad (PO kişisinde boş olabilir) + tür: {@code po | po_contact | team_admin}. ({@code role} türü
     * 2026-11-26 inceleme D7'den beri üretilmez — global / kapsamlı yöneticiler takım onaylayıcısı olarak listelenmez.)
     */
    public record Approver(String name, String kind) { }

    /** Onaylayıcı listesi + kırpmadan önceki toplam. */
    public record Approvers(List<Approver> items, int total) { }

    static final int APPROVERS_MAX = 20;
    /** Takımın birincil üyelerinden okunan aday tavanı — büyük takımda da sorgu sınırlı. */
    static final int APPROVER_CANDIDATES_MAX = 500;

    /**
     * Raporun takımının onaylayıcıları (P1, ad listesi — kimlik / adres YOK; inceleme D7): birincil üye AKTİF kullanıcılardan
     * org rolü PO olanlar ve TEAM_ADMIN'ler (rolün {@code weekly_reports.approve} matris izni açıksa — {@link #isTeamManager}
     * kuralı), artı takımın PO eskalasyon kişileri (e-posta bağlantısıyla onaylar). ADMIN rolündeki hesaplar (global ya da
     * kapsamlı yönetici) ve matristen izin almış diğer roller takım onaylayıcısı olarak LİSTELENMEZ (her takımı ya da kendi
     * kapsamını onaylarlar; listede PO gibi görünmesinler). Kullanıcı adı ön eki kuralıyla girişe kapalı hesap ve yalnız pasife
     * ait PO adresi listelenmez. Aynı kişi (e-posta ya da ad) bir kez. Okuma hatası FIRLAR — çağıran "okunamadı" der.
     */
    public Approvers approvers(Long teamId) {
        List<Approver> out = new ArrayList<>();
        if (teamId == null) return new Approvers(out, 0);
        Set<String> seen = new HashSet<>();
        Map<String, Boolean> roleAllows = new HashMap<>();
        boolean prefixActive = false;
        try {
            prefixActive = usernamePrefix != null && usernamePrefix.active();
        } catch (Exception e) {
            log.debug("Haftalık rapor onaylayıcıları: ön ek kuralı okunamadı — süzülmüyor: {}", e.toString());
        }
        for (Object[] row : userRepo.findActiveApproverRowsByTeam(teamId,
                org.springframework.data.domain.PageRequest.of(0, APPROVER_CANDIDATES_MAX))) {
            String username = str(row, 1);
            String orgRole = str(row, 6);
            String systemRole = str(row, 7);
            String kind;
            if ("PO".equals(orgRole)) {
                kind = "po";
            } else if ("TEAM_ADMIN".equals(systemRole) && roleAllows.computeIfAbsent(systemRole,
                    sr -> permissionService.allows(sr, "weekly_reports.approve", "execute"))) {
                kind = "team_admin";
            } else {
                continue;   // ADMIN (global / kapsamlı) ve matristen izin almış diğer roller listelenmez (D7)
            }
            if (prefixActive && username != null && !usernamePrefix.allows(username)) continue;
            String name = personName(str(row, 2), str(row, 3), str(row, 4), username);
            String email = str(row, 5);
            String key = email != null && !email.isBlank() ? "e:" + email.trim().toLowerCase(Locale.ROOT)
                    : "n:" + (name == null ? "" : name.toLowerCase(Locale.ROOT));
            if (!seen.add(key)) continue;
            out.add(new Approver(name, kind));
        }
        for (EscalationContact c : reachable(contactRepo.findByTeamIdAndRoleAndActiveTrue(teamId, "PO"),
                "haftalık rapor onaylayıcı listesi takım " + teamId)) {
            if (c.getEmail() == null || c.getEmail().isBlank()) continue;   // bağlantı postası gidemez → bağlantıyla onaylayamaz
            String email = c.getEmail().trim();
            if (passiveOnlyAddress(email)) continue;
            if (!seen.add("e:" + email.toLowerCase(Locale.ROOT))) continue;
            String name = c.getName() != null && !c.getName().isBlank() ? c.getName().trim() : null;
            out.add(new Approver(name, "po_contact"));
        }
        out.sort(Comparator.comparingInt(a -> APPROVER_KIND_ORDER.indexOf(a.kind())));   // kararlı: tür içi sıra korunur
        int total = out.size();
        return new Approvers(out.size() > APPROVERS_MAX ? new ArrayList<>(out.subList(0, APPROVERS_MAX)) : out, total);
    }

    private static final List<String> APPROVER_KIND_ORDER = List.of("po", "po_contact", "team_admin");

    private static String str(Object[] row, int i) {
        return row != null && row.length > i && row[i] != null ? row[i].toString() : null;
    }

    /** Görünen ad → ad + soyad → kullanıcı adı. */
    private static String personName(String displayName, String first, String last, String username) {
        if (displayName != null && !displayName.isBlank()) return displayName.trim();
        String full = ((first == null ? "" : first.trim()) + " " + (last == null ? "" : last.trim())).trim();
        return !full.isEmpty() ? full : username;
    }

    /** Adres yalnız pasif kullanıcılara mı ait (gönderimde düşer)? Süzgeç yoksa ya da okunamazsa hayır. */
    private boolean passiveOnlyAddress(String email) {
        if (inactiveGuard == null || email == null || email.isBlank()) return false;
        try {
            return inactiveGuard.isInactiveOnlyEmail(email.trim());
        } catch (Exception e) {
            return false;
        }
    }

    // ── Alıcı önizlemesi (2026-11-26, P12) ─────────────────────────────────────────────────────────────────────

    /** Posta alıcısı: ad (boş olabilir) + adres. Seçim kuralı gönderimle ORTAK ({@link #poRecipients},
     *  {@link #managerCandidates}). */
    record Recipient(String name, String email) { }

    /**
     * Onaya gönder / onayla / iade postalarının alıcıları (P12) — HİÇBİR ŞEY YAZMAZ, rapor okuma kapısı dışında istisna atmaz.
     * Seçim gönderimle aynı; yalnız pasif kullanıcılara ait adresler listelenmez ({@code passive_hidden} sayar). Bir blok
     * okunamazsa {@code unreadable: true} + {@code *_UNREADABLE} kodu — asla "alıcı yok".
     */
    public Map<String, Object> recipients(Long id, Actor actor) {
        WeeklyReport r = get(id, actor);
        Long teamId = r.getTeamId();
        Set<String> problems = new LinkedHashSet<>();
        Team team = null;
        boolean teamUnreadable = false;
        try {
            team = teamRepo.findById(teamId).orElse(null);
        } catch (Exception e) {
            teamUnreadable = true;
            log.warn("Haftalık rapor alıcı önizlemesi: takım okunamadı (report={}): {}", id, e.toString());
        }
        String teamEmail = team != null && team.getEmail() != null && !team.getEmail().isBlank() ? team.getEmail().trim() : null;
        String teamName = team != null ? team.getName() : null;

        Map<String, Object> submit = new LinkedHashMap<>();
        try {
            List<Recipient> po = poRecipients(teamId);
            int hidden = putRecipients(submit, "to", po);
            submit.put("cc", List.of());
            submit.put("passive_hidden", hidden);
            if (po.isEmpty()) problems.add("PO_CONTACT_MISSING");
            else if (hidden == po.size()) problems.add("PO_RECIPIENTS_PASSIVE");
        } catch (Exception e) {
            unreadableBlock(submit, true);
            problems.add("SUBMIT_UNREADABLE");
            log.warn("Haftalık rapor alıcı önizlemesi: PO alıcıları okunamadı (report={}): {}", id, e.toString());
        }

        Map<String, Object> approve = new LinkedHashMap<>();
        if (teamUnreadable) {
            unreadableBlock(approve, true);
            problems.add("APPROVE_UNREADABLE");
        } else {
            try {
                List<Recipient> managers = managerCandidates(teamId);
                int hidden = putRecipients(approve, "to", managers);
                List<Recipient> cc = teamEmail == null ? List.of() : List.of(new Recipient(teamName, teamEmail));
                hidden += putRecipients(approve, "cc", cc);
                approve.put("passive_hidden", hidden);
                if (managers.isEmpty()) problems.add("MANAGER_CONTACT_MISSING");
                else if (((List<?>) approve.get("to")).isEmpty()) problems.add("MANAGER_RECIPIENTS_PASSIVE");
                teamEmailProblems(problems, teamEmail);
            } catch (Exception e) {
                unreadableBlock(approve, true);
                problems.add("APPROVE_UNREADABLE");
                log.warn("Haftalık rapor alıcı önizlemesi: müdür alıcıları okunamadı (report={}): {}", id, e.toString());
            }
        }

        Map<String, Object> reject = new LinkedHashMap<>();
        if (teamUnreadable) {
            unreadableBlock(reject, false);
            problems.add("REJECT_UNREADABLE");
        } else {
            List<Recipient> to = teamEmail == null ? List.of() : List.of(new Recipient(teamName, teamEmail));
            reject.put("passive_hidden", putRecipients(reject, "to", to));
            teamEmailProblems(problems, teamEmail);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("submit", submit);
        out.put("approve", approve);
        out.put("reject", reject);
        out.put("problems", new ArrayList<>(problems));
        return out;
    }

    /** Takım e-postası kodları — onay CC'si ve iade alıcısı aynı adres: kod bir kez yazılır (küme). */
    private void teamEmailProblems(Set<String> problems, String teamEmail) {
        if (teamEmail == null) problems.add("TEAM_EMAIL_MISSING");
        else if (passiveOnlyAddress(teamEmail)) problems.add("TEAM_EMAIL_PASSIVE");
    }

    /** Pasif olmayan alıcıları {@code [{name, email}]} olarak yazar; gizlenen (pasif) sayısını döner. */
    private int putRecipients(Map<String, Object> block, String key, List<Recipient> list) {
        List<Map<String, Object>> shown = new ArrayList<>();
        int hidden = 0;
        Set<String> seen = new HashSet<>();
        for (Recipient rc : list) {
            if (rc.email() == null || rc.email().isBlank()) continue;
            if (!seen.add(rc.email().trim().toLowerCase(Locale.ROOT))) continue;
            if (passiveOnlyAddress(rc.email())) { hidden++; continue; }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", rc.name() == null || rc.name().isBlank() ? null : rc.name().trim());
            m.put("email", rc.email().trim());
            shown.add(m);
        }
        block.put(key, shown);
        return hidden;
    }

    private static void unreadableBlock(Map<String, Object> block, boolean withCc) {
        block.clear();
        block.put("to", List.of());
        if (withCc) block.put("cc", List.of());
        block.put("passive_hidden", 0);
        block.put("unreadable", true);
    }

    // ── Oluşturma — şablon kopyalama ──────────────────────────────────────────

    public WeeklyReport create(Long requestedTeamId, int year, int weekNo, Actor actor) {
        return create(requestedTeamId, year, weekNo, actor, false);
    }

    /**
     * @param carryNotes true → geçen haftanın notları "Geçen haftadan devam" başlığıyla taşınır (sayılar sıfır);
     *                   false → yalnız yapı (kanallar, takip URL'leri) kalıtılır (2026-09-13).
     */
    public WeeklyReport create(Long requestedTeamId, int year, int weekNo, Actor actor, boolean carryNotes) {
        return createWithInfo(requestedTeamId, year, weekNo, actor, carryNotes).report();
    }

    /** Oluşturulan rapor + "geçen haftadan devam" ile metne çevrilen başka-rapor görseli sayısı (inceleme M2). */
    public record Created(WeeklyReport report, int carryImagesRemoved) { }

    /**
     * {@link #create(Long, int, int, Actor, boolean)} + taşımada metne çevrilen görsel sayısı (yanıtta
     * {@code carry_images_removed}). Yeni raporun henüz görseli yoktur: taşınan notlardaki her rapor görseli eski
     * rapora aittir ve "[Görsel kopyalanmadı: <ad>]" olur ({@link #carryTemplateCounted}).
     */
    public Created createWithInfo(Long requestedTeamId, int year, int weekNo, Actor actor, boolean carryNotes) {
        // Başka takım istenirse SESSİZCE kendi takıma çevrilmez (2026-10-22, WR-2): kapsamlı müdür B'yi seçip "Yeni rapor"
        // dediğinde rapor A'da açılıyor (ya da A'nın haftası doluysa DUPLICATE_WEEK) ve kullanıcı bunu fark etmiyordu.
        // Global yönetici dışındaki aktör yalnız kendi (birincil) takımına rapor açar → alan hatası (400 VALIDATION_FAILED).
        if (!actor.isAdmin() && requestedTeamId != null && !Objects.equals(requestedTeamId, actor.teamId())) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("team_id",
                    com.sitemonitor.util.Msg.t(
                            "Haftalık rapor yalnız kendi takımınız için açılabilir; başka bir takımın raporunu o takımın üyesi ya da bir global yönetici açar.",
                            "You can only open a weekly report for your own team; a member of that team or a global administrator opens another team's report."));
        }
        Long teamId = actor.isAdmin() ? requestedTeamId : actor.teamId();
        if (teamId == null) throw new IllegalArgumentException("Takım belirlenemedi");
        if (weekNo < 1 || weekNo > 53) throw new IllegalArgumentException("Geçersiz hafta numarası: " + weekNo);
        Team team = teamRepo.findById(teamId)
                .orElseThrow(() -> new NoSuchElementException("Team not found: " + teamId));
        requireFeature(teamId, actor);   // modül kapalı takıma rapor açılamaz (2026-09-16) — ADMIN rolü hariç (2026-09-25)
        if (!actor.isAdmin() && !Objects.equals(actor.teamId(), teamId)) {
            throw new SecurityException("Başka takım için rapor oluşturulamaz");
        }
        if (reportRepo.findByTeamIdAndReportYearAndWeekNo(teamId, year, weekNo).isPresent()) {
            throw new IllegalStateException("DUPLICATE_WEEK");
        }
        // Geç giriş (2026-11-26, P4): global yönetici OLMAYAN biri düzenleme penceresi dışındaki haftaya rapor açamaz —
        // eskiden açılabiliyordu ama takım o raporu ne düzenleyebiliyor ne silebiliyordu (takılı taslak).
        if (!actor.isAdmin() && !inEditWindow(year, weekNo)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("week",
                    com.sitemonitor.util.Msg.t(
                            "Bu hafta için rapor yalnız global yönetici açabilir: ekip yalnız içinde bulunulan ve bir önceki ISO haftanın raporunu oluşturur.",
                            "Only a global administrator can open a report for this week: a team can only create the report of the current or the previous ISO week."));
        }

        // Şablon: takımın en güncel raporunun yapısı (kanallar + takip URL'leri); istenirse notlar da taşınır — başka
        // raporun görselleri metne çevrilerek (inceleme M2; yeni raporun henüz görseli yok)
        Carried carried = reportRepo.findFirstByTeamIdOrderByReportYearDescWeekNoDesc(teamId)
                .map(prev -> carryNotes ? carryTemplateCounted(prev.getContentJson(), prev.getWeekLabel(), Set.of())
                        : new Carried(resetTemplate(prev.getContentJson()), 0))
                .orElseGet(() -> new Carried(templateForTeam(team), 0));   // ilk rapor: takım kanal şablonu (2026-09-13) ya da varsayılan
        String content = carried.json();

        String now = now();
        WeeklyReport r = new WeeklyReport();
        r.setTeamId(teamId);
        r.setReportYear(year);
        r.setWeekNo(weekNo);
        r.setWeekLabel(computeWeekLabel(year, weekNo));
        r.setStatus("DRAFT");
        r.setContentJson(content);
        r.setCreatedBy(actor.display());
        r.setCreatedAt(now);
        r.setUpdatedBy(actor.display());
        r.setUpdatedAt(now);
        return new Created(reportRepo.save(r), carried.imagesRemoved());
    }

    // ── Takım transferi (toplu / tekil) ──────────────────────────────────────

    /**
     * Seçilen raporların sahibi takımı {@code targetTeamId}'ye taşır (YALNIZ ADMIN).
     * Hedef takımda aynı (yıl, hafta) raporu zaten varsa o rapor UNIQUE çakışması
     * nedeniyle atlanır; aynı takıma transfer ve bulunamayan id'ler de atlanır.
     * Raporun görsellerinin takım izolasyonu da güncellenir.
     * Sonuç: {@code {transferred:int, skipped:[{id, week_label, year, week_no, reason}]}}.
     */
    @Transactional
    /** Hedef takımda modül kapalıysa transfer edilmez (rapor görünmez bir takıma taşınmasın). */
    public Map<String, Object> transfer(List<Long> ids, Long targetTeamId, Actor actor) {
        if (!actor.isAdmin()) throw new SecurityException("Transfer yetkisi yok — ADMIN gerekir");
        if (targetTeamId == null) throw new IllegalArgumentException("Hedef takım seçilmeli");
        if (!teamRepo.existsById(targetTeamId)) throw new IllegalArgumentException("Hedef takım bulunamadı: " + targetTeamId);
        if (ids == null || ids.isEmpty()) throw new IllegalArgumentException("Aktarılacak rapor seçilmeli");

        String now = now();
        int transferred = 0;
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (Long id : ids) {
            WeeklyReport r = reportRepo.findById(id).orElse(null);
            if (r == null) { skipped.add(skipEntry(id, null, "not_found")); continue; }
            if (Objects.equals(r.getTeamId(), targetTeamId)) { skipped.add(skipEntry(id, r, "same_team")); continue; }
            if (reportRepo.findByTeamIdAndReportYearAndWeekNo(targetTeamId, r.getReportYear(), r.getWeekNo()).isPresent()) {
                skipped.add(skipEntry(id, r, "conflict"));
                continue;
            }
            r.setTeamId(targetTeamId);
            r.setUpdatedBy(actor.display());
            r.setUpdatedAt(now);
            reportRepo.save(r);
            // Gönderim anı gösterge görüntüsü ESKİ takımın sayılarıydı (inceleme D2) — temizlenir; yeni takım canlı sayıyla
            // gösterilir (müdür postası / önizleme / tekrar gönderim). Hedefli tek kolon (varlık kaydı bu kolona yazmaz).
            reportRepo.clearKpiSnapshot(id);
            r.setKpiSnapshot(null);
            // Görsellerin takım izolasyonunu da hedef takıma taşı
            imageRepo.findByReportIdOrderByIdAsc(id).forEach(img -> {
                img.setTeamId(targetTeamId);
                imageRepo.save(img);
            });
            transferred++;
            log.info("Weekly report transferred id={} → team={} by={}", id, targetTeamId, actor.display());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("transferred", transferred);
        out.put("skipped", skipped);
        return out;
    }

    private Map<String, Object> skipEntry(Long id, WeeklyReport r, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("week_label", r != null ? r.getWeekLabel() : null);
        m.put("year", r != null ? r.getReportYear() : null);
        m.put("week_no", r != null ? r.getWeekNo() : null);
        m.put("reason", reason);
        return m;
    }

    // ── Düzenleme kilidi (yumuşak) ───────────────────────────────────────────

    /** Kilit taze mi? (heartbeat LOCK_STALE_SECONDS içinde) */
    public boolean lockFresh(WeeklyReport r) {
        if (r.getEditingUserId() == null || r.getEditingHeartbeat() == null) return false;
        try {
            Instant hb = Instant.from(ISO.parse(r.getEditingHeartbeat()));
            return hb.isAfter(Instant.now().minusSeconds(LOCK_STALE_SECONDS));
        } catch (Exception e) {
            return false;
        }
    }

    /** Logout / oturum sonu: kullanıcının tuttuğu tüm rapor düzenleme kilitlerini bırakır.
     *  Böylece kullanıcı çıkınca başkaları "X düzenliyor" ipucunu görmeye devam etmez. */
    @Transactional
    public void releaseLocksForUser(Long userId) {
        if (userId == null) return;
        int n = reportRepo.clearLocksByUser(userId);
        if (n > 0) log.info("Oturum sonu: {} haftalık rapor düzenleme kilidi serbest bırakıldı (userId={})", n, userId);
    }

    public boolean lockHeldByOther(WeeklyReport r, Actor a) {
        return r.getEditingUserId() != null
                && !Objects.equals(r.getEditingUserId(), a.userId())
                && lockFresh(r);
    }

    /** Kilidi al/tazele. Boş, kendine ait veya bayat kilit alınır; başkasında
     *  ve tazeyse yalnız ADMIN force ile devralır. */
    public Map<String, Object> acquireLock(Long id, boolean force, Actor actor) {
        WeeklyReport r = get(id, actor);
        requireCanModify(r, actor);
        if (lockHeldByOther(r, actor) && !(force && actor.isAdmin())) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("acquired", false);
            out.put("editing_by", r.getEditingBy());
            out.put("heartbeat_at", r.getEditingHeartbeat());
            return out;
        }
        // Yalnız kilit kolonları yazılır (2026-10-21, MP-39): 45 sn'lik kalp atışı tam varlık kaydıyla eş zamanlı bir
        // "onaya gönder"i geri alıyordu (durum DRAFT'a, belirteç null'a döner, PO'nun bağlantısı ölür).
        String at = now();
        reportRepo.setEditingLock(id, actor.userId(), actor.display(), at);
        r.setEditingUserId(actor.userId());
        r.setEditingBy(actor.display());
        r.setEditingHeartbeat(at);
        return Map.of("acquired", true);
    }

    /** Yalnız kendi kilidini bırakır — başkasının kilidine dokunmaz (sessiz). */
    public void releaseLock(Long id, Actor actor) {
        WeeklyReport r = reportRepo.findById(id).orElse(null);
        if (r == null || !Objects.equals(r.getEditingUserId(), actor.userId())) return;
        if (actor.userId() != null) reportRepo.releaseEditingLock(id, actor.userId());   // koşullu, yalnız kilit kolonları
        r.setEditingUserId(null);
        r.setEditingBy(null);
        r.setEditingHeartbeat(null);
    }

    private static void clearLock(WeeklyReport r) {
        r.setEditingUserId(null);
        r.setEditingBy(null);
        r.setEditingHeartbeat(null);
    }

    // ── İçerik kaydetme ───────────────────────────────────────────────────────

    public WeeklyReport saveContent(Long id, String contentJson, Long clientVersion, Actor actor) {
        WeeklyReport r = get(id, actor);
        requireCanModify(r, actor);
        // İyimser kilitleme: istemcinin yüklediği sürüm eskiyse kayıt reddedilir (409)
        if (clientVersion != null && r.getVersion() != clientVersion.intValue()) {
            throw new IllegalStateException("VERSION_CONFLICT: rapor " + r.getUpdatedBy()
                    + " tarafından " + r.getUpdatedAt() + " tarihinde güncellendi");
        }
        String content = validateAndNormalizeContent(contentJson);
        // iade sonrası düzenleme draft'a döndürür; rejectNote korunur
        String status = "REJECTED".equals(r.getStatus()) ? "DRAFT" : r.getStatus();
        int readVersion = r.getVersion();
        String at = now();
        // Koşullu kayıt (2026-10-21, MP-39): okunan sürüm hâlâ geçerliyse yazılır. Her durum geçişi sürümü artırdığından
        // eş zamanlı bir "onaya gönder / onayla" sonrası bayat kayıt raporu taslağa GERİ ÇEVİREMEZ (ve PO bağlantısını
        // silemez) — 409 VERSION_CONFLICT alır. Eskiden tam varlık kaydı kazananın durumunu sessizce eziyordu.
        if (reportRepo.updateContent(id, readVersion, content, status, actor.display(), at) == 0) {
            WeeklyReport cur = reportRepo.findById(id).orElse(r);
            throw new IllegalStateException("VERSION_CONFLICT: rapor " + cur.getUpdatedBy()
                    + " tarafından " + cur.getUpdatedAt() + " tarihinde güncellendi");
        }
        r.setContentJson(content);
        r.setStatus(status);
        r.setVersion(readVersion + 1);
        r.setUpdatedBy(actor.display());
        r.setUpdatedAt(at);
        if (actor.userId() != null && Objects.equals(r.getEditingUserId(), actor.userId())
                && reportRepo.touchEditingLock(id, actor.userId(), at) > 0) {
            r.setEditingHeartbeat(at); // kayıt = aktivite
        }
        return r;
    }

    // ── Durum makinesi + mailler ──────────────────────────────────────────────

    /**
     * DRAFT → PENDING_APPROVAL; PO'ya bilgilendirme maili (yoksa SKIPPED).
     *
     * <p>Çok pod / çift tık (2026-10-21, MP-39): durum ÖNCE {@link WeeklyReportRepository#claimSubmit} ile alınır; posta
     * yalnız kazanana gider. İkinci istek {@link StateChangedException} (409, güncel durum) alır — PO'ya ikinci posta ve
     * ikinci belirteç (ilk postanın bağlantısını öldüren) üretilmez. Posta düşerse rapor onay bekler kalır, deneme
     * {@code SUBMIT_PO} kaydına {@code FAILED: …} olarak yazılır (bugünkü davranış: durum geri alınmaz).
     */
    public Map<String, Object> submit(Long id, Actor actor) {
        WeeklyReport r = get(id, actor);
        requireCanModify(r, actor);
        requireStatus(r, "DRAFT"); // ADMIN dahil: yalnız taslak onaya gönderilir
        // Gönderim anı skoru (2026-09-13): liste sütunu için anlık görüntü; KPI hesabı düşerse gönderim durmaz
        Integer score = r.getScore();
        try {
            var k = kpiService.compute(r.getTeamId(), r.getReportYear(), r.getWeekNo());
            if (k != null && k.summary() != null && k.summary().score() != null) score = k.summary().score().value();
        } catch (Exception e) {
            log.warn("Haftalık rapor skoru hesaplanamadı (id={}): {}", r.getId(), e.toString());
        }
        // E-posta ile hızlı onay token'ı (tek-kullanımlık, süreli)
        String token = newApprovalToken();
        String expiresAt = ISO.format(Instant.now().plus(java.time.Duration.ofDays(APPROVAL_TOKEN_TTL_DAYS)));
        String at = now();
        final Integer claimScore = score;
        if (claim(id, "DRAFT", () -> reportRepo.claimSubmit(id, actor.display(), at, token, expiresAt, claimScore)) == 0) {
            throw lostTransition(id, "submit");
        }
        r.setStatus("PENDING_APPROVAL");
        r.setVersion(r.getVersion() + 1);
        clearLock(r); // düzenleme bitti
        r.setSubmittedBy(actor.display());
        r.setSubmittedAt(at);
        r.setUpdatedBy(actor.display());
        r.setUpdatedAt(at);
        r.setScore(claimScore);
        r.setApprovalToken(token);
        r.setApprovalTokenExpiresAt(expiresAt);
        r = afterClaim(r);
        systemComment(r, "SUBMIT", actor, null);
        // Gönderim anı gösterge görüntüsü (2026-11-26, P16): PO postasındaki sayılar müdür postasında / önizlemede / tekrar
        // gönderimde de aynı kalsın. Sahiplenmeden SONRA kendi koşullu UPDATE'iyle; yazılamazsa canlı sayıya düşülür.
        Map<String, Object> kpi = emailKpiSummary(r);
        writeKpiSnapshot(r, at, token, kpi);   // bu gönderime bağlı: an + bu gönderimin tekil belirteci (D11)

        String teamName = "Takım";
        List<String> poEmails = List.of();
        String poSubject = null;
        String poHtml = null;
        String poMail;
        try {
            Team team = teamRepo.findById(r.getTeamId()).orElse(null);
            teamName = team != null ? team.getName() : "Takım";
            poEmails = resolvePoEmails(r.getTeamId());
            poSubject = "[Site Monitor] " + teamName + " — " + r.getWeekLabel() + " raporu onayınızı bekliyor";
            // PO mailine raporun TAMAMI gömülür + "Onayla" CTA'sı: PO maili açıp raporu görür
            // ve maildeki linkten (login'siz) onaylayabilir. Görseller inline gider.
            List<EmailNotificationService.InlineImage> inline = collectInlineImages(r);
            poHtml = emailService.buildWeeklyReportHtml(
                    teamName, r.getWeekLabel(), resolvePoDisplayName(r.getTeamId()),
                    r.getContentJson(), true, imageDisplayWidths(inline),
                    null, null, null, approveUrl(token), kpi);
            if (poEmails.isEmpty()) {
                poMail = "SKIPPED_NO_CONTACT";
                log.warn("Haftalık rapor onaya gönderildi ama PO kontağı yok: team={} report={}", teamName, id);
            } else {
                poMail = emailService.sendHtml(poEmails.toArray(new String[0]), null, poSubject, poHtml, inline);
            }
        } catch (Exception e) {
            // Sahiplenmeden SONRA: durum geri alınmaz (onay bekler), deneme kaydı başarısızlığı söyler.
            poMail = failedStatus(e);
            log.warn("Haftalık rapor PO postası hazırlanamadı/gönderilemedi (rapor onaya gönderildi): id={} err={}",
                    id, e.toString());
        }
        if (poSubject == null) poSubject = "[Site Monitor] " + teamName + " — " + r.getWeekLabel() + " raporu onayınızı bekliyor";
        recordMail(r, "SUBMIT_PO", poEmails, null, poSubject, poHtml, poMail, actor);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", r);
        out.put("po_mail", poMail);
        return out;
    }

    /**
     * PENDING → APPROVED; müdüre tam rapor maili (To=MANAGER, CC=Team.email) + takım / müdür push'u.
     *
     * <p>Sıra (2026-10-21, MP-39): yetki + durum → müdür alıcıları (yoksa 409 {@code MANAGER_CONTACT_MISSING}, durum
     * DEĞİŞMEZ — bugünkü sözleşme) → durum {@link WeeklyReportRepository#claimApprove} ile alınır → YALNIZ kazanan
     * postayı ve push'u gönderir. Kaybeden (çift tık, iki sekme, iki pod, e-posta bağlantısıyla yarış) 409
     * {@link StateChangedException} alır; müdüre ikinci posta / ikinci push gitmez. Posta düşerse rapor ONAYLI kalır,
     * {@code APPROVE_MANAGER} kaydı {@code FAILED: …} olur ve push "e-posta başarısız" der (bugünkü davranış) — yeniden
     * gönderim "Tekrar gönder" ile.
     */
    public Map<String, Object> approve(Long id, Actor actor) {
        return approve(id, actor, null);
    }

    /**
     * {@link #approve(Long, Actor)} + PO'nun açtığı SÜRÜM (2026-11-26, inceleme O1). {@code version} verilirse karar YALNIZ o
     * sürüme verilir: rapor siz açtıktan sonra değiştiyse (geri çekilip düzenlenip yeniden gönderildi) 409
     * {@code WEEKLY_REPORT_STATE_CHANGED} + "rapor değişti, yenileyin" — görülmemiş içerik onaylanamaz. {@code null} (eski
     * istemci) = bugünkü davranış.
     */
    public Map<String, Object> approve(Long id, Actor actor, Integer version) {
        WeeklyReport r = get(id, actor);
        requireCanApprove(r, actor);
        requireOpenedVersion(r, version, "approve");
        requireStatus(r, "PENDING_APPROVAL");
        ManagerRecipients managers = resolveManagerRecipients(r); // MANAGER yoksa 409 fırlatır — durum değişmeden

        String at = now();
        java.util.function.IntSupplier op = version == null
                ? () -> reportRepo.claimApprove(id, actor.display(), at)
                : () -> reportRepo.claimApproveAtVersion(id, version, actor.display(), at);
        if (claim(id, "PENDING_APPROVAL", op) == 0) {
            throw lostTransitionAtVersion(id, "approve", version);
        }
        mirrorApproved(r, actor.display(), at);
        r = afterClaim(r);
        systemComment(r, "APPROVE", actor, null);

        String mailStatus = sendApprovalMail(r, actor, managers);
        markSentIfDelivered(r, mailStatus);
        pushTeamApproval(r, mailStatus, false);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", r);
        out.put("mail_status", mailStatus);
        return out;
    }

    // ── Durum geçişi sahiplenmesi (2026-10-21, çok pod MP-39) ───────────────────────────────────────────────────────

    /**
     * Durum geçişini KAYBEDEN isteğin yanıtı: 409 + {@code code=WEEKLY_REPORT_STATE_CHANGED} + {@code current_status}.
     * Kazanan isteğin postası / push'u zaten gitti; bu istek hiçbir şey göndermedi. {@link IllegalStateException} alt
     * sınıfı: eski yakalayıcılar (e-posta bağlantısı sayfası dahil) aynı 409'u görmeye devam eder.
     */
    public static class StateChangedException extends com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException {
        public static final String CODE = "WEEKLY_REPORT_STATE_CHANGED";
        private final String currentStatus;

        public StateChangedException(String message, String currentStatus) {
            super(CODE, message, currentStatus == null ? null : Map.of("current_status", currentStatus));
            this.currentStatus = currentStatus;
        }

        /** Raporun şimdiki durumu; rapor bu arada silindiyse null. */
        public String currentStatus() { return currentStatus; }
    }

    /**
     * Koşullu geçişi koşturur. Sorgu bir veri erişim hatasıyla düşerse (satır kilidi çakışması — H2'nin "eş zamanlı
     * güncelleme" hatası, PostgreSQL kilit beklemesi / serileştirme) satır yeniden okunur: durum GERÇEKTEN değiştiyse
     * (başka istek kazandı) kaybeden gibi 0 döner; durum hâlâ beklenen değerse istisna aynen yükselir (GlobalExceptionHandler
     * — kilit çakışması 503 LOCK_CONFLICT "birkaç saniye sonra tekrar deneyin"). Hiçbir durumda posta gönderilmez.
     */
    private int claim(Long id, String expectedStatus, java.util.function.IntSupplier op) {
        try {
            return op.getAsInt();
        } catch (org.springframework.dao.DataAccessException e) {
            WeeklyReport now = reportRepo.findById(id).orElse(null);
            if (now != null && expectedStatus.equals(now.getStatus())) throw e;
            log.info("Haftalık rapor durum geçişi eşzamanlı istekle çakıştı (kaybedildi): id={} beklenen={} güncel={}",
                    id, expectedStatus, now == null ? null : now.getStatus());
            return 0;
        }
    }

    /** Sahiplenmeden sonra satırı yeniden okur (sürüm / içerik / onay damgası gerçek değerleriyle); okunamazsa yansıtılmış kopya. */
    private WeeklyReport afterClaim(WeeklyReport mirrored) {
        try {
            return reportRepo.findById(mirrored.getId()).orElse(mirrored);
        } catch (Exception e) {
            log.warn("Haftalık rapor geçiş sonrası yeniden okunamadı (id={}): {}", mirrored.getId(), e.toString());
            return mirrored;
        }
    }

    private static void mirrorApproved(WeeklyReport r, String by, String at) {
        r.setStatus("APPROVED");
        r.setVersion(r.getVersion() + 1);
        clearLock(r);
        r.setApprovalToken(null);
        r.setApprovalTokenExpiresAt(null);
        r.setApprovedBy(by);
        r.setApprovedAt(at);
        r.setRejectNote(null);
        r.setUpdatedBy(by);
        r.setUpdatedAt(at);
    }

    private static void mirrorRejected(WeeklyReport r, String note, String by, String at) {
        r.setStatus("REJECTED");
        r.setVersion(r.getVersion() + 1);
        r.setApprovalToken(null);
        r.setApprovalTokenExpiresAt(null);
        r.setRejectNote(note);
        r.setRejectedBy(by);
        r.setRejectedAt(at);
        r.setUpdatedBy(by);
        r.setUpdatedAt(at);
    }

    /** Müdür postası gittiyse (SENT / QUEUED_RETRY) gönderim anını YALNIZ aynı onay döngüsüne yazar. */
    private void markSentIfDelivered(WeeklyReport r, String mailStatus) {
        if (!mailSent(mailStatus)) return;
        String at = now();
        try {
            String cycle = r.getApprovedAt() != null ? r.getApprovedAt() : "-";   // eski onaylı satır: onay anı yok
            if (reportRepo.markSent(r.getId(), cycle, at) > 0) {
                r.setSentAt(at);
            } else {
                // Rapor bu arada revize edildi (başka onay döngüsü) — gönderim anı o döngüye yazılmaz.
                log.info("Haftalık rapor gönderim anı yazılmadı — rapor bu arada değişti (id={})", r.getId());
            }
        } catch (Exception e) {
            log.warn("Haftalık rapor gönderim anı yazılamadı (id={}): {}", r.getId(), e.toString());
        }
    }

    /** Posta hazırlama / gönderim istisnası → deneme kaydının durumu (istisna metni sızmaz, yalnız sınıf adı). */
    private static String failedStatus(Exception e) {
        return "FAILED: " + e.getClass().getSimpleName();
    }

    /** Kaybeden istek için güncel durumu okuyup açıklayıcı 409'u kurar. */
    private StateChangedException lostTransition(Long id, String action) {
        return lostTransitionAtVersion(id, action, null);
    }

    /**
     * {@link #lostTransition(Long, String)} + sürüme bağlı sahiplenme (inceleme O1 / D1): sürüm verilmiş ve rapor HÂLÂ onay
     * bekliyorsa yalnız sürüm değişmiştir (geri çekilip yeniden gönderildi / düzenlendi) → "rapor değişti, yenileyin".
     */
    private StateChangedException lostTransitionAtVersion(Long id, String action, Integer version) {
        WeeklyReport cur = null;
        try {
            cur = reportRepo.findById(id).orElse(null);
        } catch (Exception e) {
            log.warn("Haftalık rapor güncel durumu okunamadı (id={}): {}", id, e.toString());
        }
        String st = cur == null ? null : cur.getStatus();
        log.info("Haftalık rapor durum geçişi başka bir istekte (posta gönderilmedi): id={} işlem={} güncel={}", id, action, st);
        if (version != null && "PENDING_APPROVAL".equals(st)) {
            return new StateChangedException(versionChangedMessage(action), st);
        }
        return new StateChangedException(lostText(action, cur), st);
    }

    /** {@link #lostMessage} + geri çekmede hiç gönderilmemiş / revizyona açılmış taslak ayrımı (inceleme D5). */
    private static String lostText(String action, WeeklyReport cur) {
        String st = cur == null ? null : cur.getStatus();
        if ("DRAFT".equals(st) && cur.getApprovalToken() == null) {
            // Belirteçsiz taslak geri çekilmiş DEĞİL (geri çekme belirteci bırakır): hiç gönderilmemiş, iade sonrası kaydedilmiş
            // ya da revizyona açılmış rapor — "takım geri çekti" / "zaten geri çekilmiş" demeyiz (D5).
            if ("withdraw".equals(action)) return notInApprovalMessage();
            if ("approve".equals(action) || "reject".equals(action)) return lostMessage("change", st);
        }
        return lostMessage(action, st);
    }

    /**
     * Sürüme bağlı istek, açılan sürümle eşleşmiyor (O1 / D1) — istek bu sürüme ait değil: rapor siz açtıktan sonra değişti.
     * Önce durum (onay bekliyor mu) denetlenir; bekliyorsa ve sürüm farklıysa 409 "rapor değişti". {@code version} null →
     * hiçbir şey yapılmaz (eski istemci).
     */
    private static void requireOpenedVersion(WeeklyReport r, Integer version, String action) {
        if (version == null) return;
        if (!"PENDING_APPROVAL".equals(r.getStatus())) {
            throw new StateChangedException(lostText(action, r), r.getStatus());
        }
        if (r.getVersion() != version) {
            throw new StateChangedException(versionChangedMessage(action), r.getStatus());
        }
    }

    /** Açılan sürüm artık güncel değil (O1 / D1) — karar / geri çekme yapılmadı. */
    static String versionChangedMessage(String action) {
        if ("withdraw".equals(action)) {
            return com.sitemonitor.util.Msg.t(
                    "Rapor siz açtıktan sonra değişti (yeniden onaya gönderilmiş ya da düzenlenmiş olabilir); onaydan geri çekilmedi. Sayfayı yenileyip raporun son hâline bakın.",
                    "The report changed after you opened it (it may have been submitted again or edited); it was not withdrawn. Reload the page and look at the latest version.");
        }
        return com.sitemonitor.util.Msg.t(
                "Rapor siz açtıktan sonra değişti (geri çekilip düzenlenmiş ve yeniden onaya gönderilmiş olabilir); karar verilmedi ve e-posta gönderilmedi. Sayfayı yenileyip raporun son hâlini inceleyin.",
                "The report changed after you opened it (it may have been withdrawn, edited and submitted again); no decision was made and no e-mail was sent. Reload the page and review the latest version.");
    }

    /** Geri çekme: rapor onayda değil — hiç gönderilmemiş, iade edilmiş ya da revizyona açılmış taslak (inceleme D5). */
    static String notInApprovalMessage() {
        return com.sitemonitor.util.Msg.t(
                "Rapor onayda değil; onaydan geri çekilecek bir gönderim yok. Sayfayı yenileyin.",
                "The report is not pending approval; there is no submission to withdraw. Refresh the page.");
    }

    /**
     * Bağlantı yolunun kaybı (P3): rapor bu arada GERİ ÇEKİLDİYSE (DRAFT ve aynı belirteç hâlâ satırda — belirteç ve DRAFT
     * yalnız geri çekmeden sonra birlikte olur) "takım geri çekti" denir; aksi hâlde {@link #lostMessage} kuralı.
     */
    private StateChangedException lostTransition(Long id, String action, String token) {
        WeeklyReport cur = null;
        try {
            cur = reportRepo.findById(id).orElse(null);
        } catch (Exception e) {
            log.warn("Haftalık rapor güncel durumu okunamadı (id={}): {}", id, e.toString());
        }
        String st = cur == null ? null : cur.getStatus();
        log.info("Haftalık rapor durum geçişi başka bir istekte (posta gönderilmedi): id={} işlem={} güncel={}", id, action, st);
        if (cur != null && "DRAFT".equals(st) && token != null && token.equals(cur.getApprovalToken())) {
            return new StateChangedException(withdrawnLinkMessage(), st);
        }
        return new StateChangedException(lostMessage(action, st), st);
    }

    /** Takım raporu onaydan geri çekti (P3) — e-posta bağlantısının nötr sayfası ve kaybeden bağlantı isteği için. */
    public static String withdrawnLinkMessage() {
        return com.sitemonitor.util.Msg.t(
                "Bu rapor takım tarafından onaydan geri çekildi; bu bağlantı artık kullanılamaz. Takım raporu yeniden onaya gönderdiğinde yeni bir e-posta alırsınız.",
                "The team withdrew this report from approval; this link can no longer be used. You will get a new e-mail when the team submits the report for approval again.");
    }

    /**
     * Eski bağlantı (inceleme D4): rapor bu arada geri çekilip YENİDEN onaya gönderildi, belirteç yenilendi. Nötr sayfa —
     * güvenlik olayı değil (meşru eski posta); karar verilmez.
     */
    public static String supersededLinkMessage() {
        return com.sitemonitor.util.Msg.t(
                "Bu bağlantı artık kullanılmıyor: rapor bu arada yeniden onaya gönderildi (raporun daha yeni bir sürümü onayınızı bekliyor). En son gelen onay e-postasındaki bağlantıyı kullanın; dilerseniz raporu Site Monitor'de açıp oradan da karar verebilirsiniz.",
                "This link is no longer used: the report was submitted for approval again in the meantime (a newer version of the report is waiting for your approval). Use the link in the most recent approval e-mail; you can also open the report in Site Monitor and decide there.");
    }

    /** Yerini yenisine bırakmış belirtecin raporu; yoksa ya da okunamazsa null (bugünkü "bulunamadı" yoluna düşer). */
    private WeeklyReport supersededReport(String token) {
        if (token == null || token.isBlank()) return null;
        try {
            return reportRepo.findFirstBySupersededApprovalToken(token.trim()).orElse(null);
        } catch (Exception e) {
            log.warn("Haftalık rapor eski onay bağlantısı denetlenemedi: {}", e.toString());
            return null;
        }
    }

    /**
     * Belirteç bulunamadı: yerini yenisine bırakmışsa nötr {@link StateChangedException} (sayfa nötr, güvenlik olayı YOK —
     * D4), değilse bugünkü {@link IllegalArgumentException} (geçersiz bağlantı — güvenlik olayı yazılır).
     */
    private RuntimeException unknownOrSuperseded(String tok, boolean approve) {
        WeeklyReport s = supersededReport(tok);
        if (s != null) {
            log.info("Haftalık rapor eski onay bağlantısı kullanıldı (yeniden gönderilmiş rapor): id={} durum={}", s.getId(), s.getStatus());
            return new StateChangedException(supersededLinkMessage(), s.getStatus());
        }
        return new IllegalArgumentException(invalidLinkMessage(approve));
    }

    /** Belirteç bulunamadı (geçersiz / kullanılmış) — bağlantı sayfası metni. Türkçe metin önceki sürümle aynı. */
    static String invalidLinkMessage(boolean approve) {
        return approve
                ? com.sitemonitor.util.Msg.t("Onay bağlantısı geçersiz veya kullanılmış",
                        "The approval link is invalid or has already been used")
                : com.sitemonitor.util.Msg.t("İade bağlantısı geçersiz veya kullanılmış",
                        "The return link is invalid or has already been used");
    }

    /** Belirtecin süresi doldu — takımın ne yapacağını da söyler (geri çekip yeniden gönderme yeni bağlantı üretir). */
    static String expiredLinkMessage() {
        return com.sitemonitor.util.Msg.t(
                "Onay bağlantısının süresi dolmuş. Takım raporu onaydan geri çekip yeniden onaya gönderdiğinde yeni bir bağlantı gelir; dilerseniz raporu Site Monitor'de açıp oradan da karar verebilirsiniz.",
                "The approval link has expired. When the team withdraws the report and submits it again you get a new link; you can also open the report in Site Monitor and decide there.");
    }

    /** Rapor onay beklemiyor (bağlantı yolu). Türkçe metinler önceki sürümle aynı. */
    static String notPendingLinkMessage(String status) {
        return "APPROVED".equals(status)
                ? com.sitemonitor.util.Msg.t("Bu rapor zaten onaylanmış", "This report has already been approved")
                : com.sitemonitor.util.Msg.t("Rapor onay bekleme durumunda değil", "The report is not pending approval");
    }

    /**
     * Bağlantıyla verilen kararın yorum dizisindeki yazarı (P2): PO'nun adı + " (e-posta bağlantısı)"; kullanıcı kimliği YOK
     * (oturum yok — yorum, kişinin kendi yorumu gibi düzenlenebilir / silinebilir olmamalı).
     */
    static Actor linkCommentActor(String name, Long teamId) {
        // PO kullanıcısı yoksa onaylayan adı zaten "PO (e-posta onayı)" — yorumda çift parantez yazılmaz
        String base = name == null || name.isBlank() || PO_LINK_FALLBACK.equals(name.trim()) ? "PO" : name.trim();
        String suffix = " (e-posta bağlantısı)";
        String label = base + suffix;
        if (label.length() > 120) label = base.substring(0, Math.max(1, 120 - suffix.length())) + suffix;
        return new Actor(null, "email-approval", label, teamId, "ADMIN");
    }

    /** PO kullanıcısı yokken bağlantıyla karar verenin adı (önceki sürümle aynı — {@code approvedBy} / {@code rejectedBy}). */
    static final String PO_LINK_FALLBACK = "PO (e-posta onayı)";

    public static String lostMessage(String action, String status) {
        if (action.endsWith("_link")) {
            // E-posta bağlantısı: rapor hâlâ onay bekliyorsa bağlantı (belirteç) bu arada yenilendi — yeniden onaya gönderildi.
            if ("PENDING_APPROVAL".equals(status)) {
                return com.sitemonitor.util.Msg.t("Bu bağlantı artık geçerli değil: rapor bu arada yeniden onaya gönderildi. En son gelen e-postadaki bağlantıyı kullanın.",
                        "This link is no longer valid: the report was submitted for approval again in the meantime. Use the link in the most recent e-mail.");
            }
            action = action.substring(0, action.length() - "_link".length());
        }
        if (status == null) {
            return com.sitemonitor.util.Msg.t("Rapor bu arada silindi; işlem yapılmadı.",
                    "The report was deleted in the meantime; nothing was done.");
        }
        if ("approve".equals(action) && "APPROVED".equals(status)) {
            return com.sitemonitor.util.Msg.t("Bu rapor zaten onaylanmış — müdüre ikinci bir e-posta gönderilmedi. Ek bir işlem gerekmiyor.",
                    "This report has already been approved — no second e-mail was sent to the manager. Nothing else is needed.");
        }
        if ("reject".equals(action) && "REJECTED".equals(status)) {
            return com.sitemonitor.util.Msg.t("Bu rapor zaten iade edilmiş — ekibe ikinci bir e-posta gönderilmedi.",
                    "This report has already been returned — no second e-mail was sent to the team.");
        }
        if ("submit".equals(action) && "PENDING_APPROVAL".equals(status)) {
            return com.sitemonitor.util.Msg.t("Rapor zaten onaya gönderilmiş — PO'ya ikinci bir e-posta gönderilmedi. Sayfayı yenileyin.",
                    "The report has already been submitted for approval — no second e-mail was sent to the PO. Refresh the page.");
        }
        if ("reopen".equals(action) && "DRAFT".equals(status)) {
            return com.sitemonitor.util.Msg.t("Rapor zaten revizyona açılmış. Sayfayı yenileyin.",
                    "The report has already been reopened for revision. Refresh the page.");
        }
        // Onay / iade isteği bir geri çekmeyle yarıştı (P3): PENDING_APPROVAL → DRAFT yalnız geri çekmeyle olur.
        if (("approve".equals(action) || "reject".equals(action)) && "DRAFT".equals(status)) {
            return com.sitemonitor.util.Msg.t("Rapor bu arada takım tarafından onaydan geri çekildi; karar verilmedi ve e-posta gönderilmedi. Sayfayı yenileyin.",
                    "The team withdrew the report from approval in the meantime; no decision was made and no e-mail was sent. Refresh the page.");
        }
        if ("withdraw".equals(action)) {
            if ("DRAFT".equals(status)) {
                return com.sitemonitor.util.Msg.t("Rapor zaten onaydan geri çekilmiş. Sayfayı yenileyin.",
                        "The report has already been withdrawn from approval. Refresh the page.");
            }
            if ("APPROVED".equals(status)) {
                return com.sitemonitor.util.Msg.t("Rapor bu arada onaylandı; onaydan geri çekilemez. Değişiklik gerekiyorsa raporu revizyona açın.",
                        "The report was approved in the meantime and can no longer be withdrawn. Reopen it for revision if a change is needed.");
            }
            if ("REJECTED".equals(status)) {
                return com.sitemonitor.util.Msg.t("Rapor bu arada iade edildi; geri çekmeye gerek yok — düzenleyip yeniden onaya gönderebilirsiniz.",
                        "The report was returned in the meantime; there is no need to withdraw it — edit it and submit it for approval again.");
            }
        }
        if ("resend".equals(action) && "APPROVED".equals(status)) {
            return com.sitemonitor.util.Msg.t("Rapor şu an başka bir istekle müdüre yeniden gönderildi ya da bu arada değişti — ikinci bir e-posta gönderilmedi. Sayfayı yenileyip gerekirse tekrar deneyin.",
                    "The report was just re-sent to the manager by another request or changed in the meantime — no second e-mail was sent. Refresh the page and try again if needed.");
        }
        return com.sitemonitor.util.Msg.t(
                "Rapor bu arada başka bir işlemle değişti (şimdiki durum: " + statusLabel(status, false) + "); işlem yapılmadı ve e-posta gönderilmedi. Sayfayı yenileyip tekrar deneyin.",
                "The report was changed by another action in the meantime (current status: " + statusLabel(status, true) + "); nothing was done and no e-mail was sent. Refresh the page and try again.");
    }

    private static String statusLabel(String status, boolean en) {
        return switch (status) {
            case "DRAFT" -> en ? "draft" : "taslak";
            case "PENDING_APPROVAL" -> en ? "pending approval" : "onay bekliyor";
            case "APPROVED" -> en ? "approved" : "onaylandı";
            case "REJECTED" -> en ? "returned" : "iade edildi";
            default -> status;
        };
    }

    /**
     * Takıma push (2026-09-13): onay/yeniden gönderim sonrası takım üyelerine "haftalık rapor onaylandı, müdüre
     * gönderildi" bildirimi. Alıcılar UserPushRecipientResolver kurallarıyla (rol grubu / asgari seviye / opt-out)
     * çözülür; seviye WARNING — uzman/PO grupları alır, yönetici grubu (HIGH+) zaten e-postanın alıcısıdır.
     * E-posta gidememişse metin bunu söyler (takım "gönderildi" sanmasın). Tekilleştirme rapor id + sürüm
     * (yeniden açılıp tekrar onaylanınca yeni bildirim). Push hatası onayı DURDURMAZ.
     */
    void pushTeamApproval(WeeklyReport r, String mailStatus, boolean resend) {
        if (userPushService == null || r == null || r.getTeamId() == null) return;
        try {
            Team team = teamRepo.findById(r.getTeamId()).orElse(null);
            String teamName = team != null && team.getName() != null ? team.getName() : "Takım";
            String head = "[Haftalık rapor] " + teamName + " " + r.getWeekLabel();
            String who = r.getApprovedBy() == null ? "" : " Onaylayan: " + r.getApprovedBy() + ".";
            boolean sent = mailSent(mailStatus);
            String fail = " BAŞARISIZ (" + (mailStatus == null ? "-" : mailStatus) + ")";
            // İngilizce eşler (2026-10-04, öneri 5) — push kişinin dilinde; Türkçe metinler bugünküyle aynı.
            String headEn = "[Weekly report] " + (team != null && team.getName() != null ? team.getName() : "Team") + " " + r.getWeekLabel();
            String whoEn = r.getApprovedBy() == null ? "" : " Approved by: " + r.getApprovedBy() + ".";
            String failEn = " FAILED (" + (mailStatus == null ? "-" : mailStatus) + ")";
            String key = (resend ? "WR_RESENT:" : "WR_APPROVED:") + r.getId() + ":" + r.getVersion();
            String name = teamName + " " + r.getWeekLabel();
            // 1) Müdür — doğrudan (e-postanın alıcısı; Webhook ayarı: weekly.manager-enabled). ÖNCE gider:
            //    aynı kişi takım grubunda da olabilir (PO=müdür) — takım bildiriminden düşülür (QA ISSUE-001).
            java.util.Set<String> notified = new java.util.HashSet<>();
            if (userPushService.weeklyManagerEnabled()) {
                String text = sent
                        ? head + (resend ? " size yeniden gönderildi." : " onaylandı; rapor e-postanıza gönderildi.") + who
                        : head + " onaylandı ama e-posta" + fail + ". Raporu uygulamadan görüntüleyin." + who;
                String textEn = sent
                        ? headEn + (resend ? " was re-sent to you." : " was approved; the report was e-mailed to you.") + whoEn
                        : headEn + " was approved but the e-mail" + failEn + ". View the report in the app." + whoEn;
                Map<String, Object> res = userPushService.enqueueDirectLocalized(resolveManagerPushRecipients(team, r.getTeamId()), r.getTeamId(),
                        "WEEKLY_REPORT", "WARNING", "WEEKLY_REPORT", name, new UserPushService.LocalizedText(text, textEn), key + ":MGR");
                if (res != null && res.get("usernames") instanceof List<?> us) for (Object u : us) if (u != null) notified.add(u.toString());
            }
            // 2) Takım üyeleri — rol grubu / asgari seviye kuralıyla (Webhook ayarı: weekly.team-enabled)
            if (userPushService.weeklyTeamEnabled()) {
                String text = sent
                        ? head + (resend ? " müdüre yeniden gönderildi." : " onaylandı ve müdüre gönderildi.") + who
                        : head + (resend ? " yeniden gönderim" : " onaylandı ama müdüre e-posta") + fail + " - Haftalık Raporlar'dan yeniden gönderin.";
                String textEn = sent
                        ? headEn + (resend ? " was re-sent to the manager." : " was approved and sent to the manager.") + whoEn
                        : headEn + (resend ? " re-send" : " was approved but the e-mail to the manager") + failEn + " - re-send it from Weekly Reports.";
                userPushService.enqueueTeamNoticeLocalized(r.getTeamId(), "WEEKLY_REPORT", "WARNING", "WEEKLY_REPORT", name,
                        new UserPushService.LocalizedText(text, textEn), key, notified);
            }
        } catch (Exception e) {
            log.warn("Haftalık rapor push'u kuyruğa alınamadı (id={}): {}", r.getId(), e.toString());
        }
    }

    /**
     * Müdür push alıcıları (2026-09-13) — onay e-postasının alıcısıyla AYNI kişi(ler), uygulama kullanıcısı olarak:
     * 1) Takımda elle atanmış müdür (Team.managerId); 2) MANAGER kademe kontağının e-postasıyla eşleşen aktif
     * kullanıcı; 3) AD zinciri (üyelerin manager_id'si). Tekil, sıra korunur. Hiçbiri yoksa boş (push atlanır).
     */
    List<UserPushService.DirectRecipient> resolveManagerPushRecipients(Team team, Long teamId) {
        java.util.LinkedHashMap<Long, AppUser> found = new java.util.LinkedHashMap<>();
        if (team != null && team.getManagerId() != null) {
            userRepo.findById(team.getManagerId()).filter(u -> Boolean.TRUE.equals(u.getActive())).ifPresent(u -> found.put(u.getId(), u));
        }
        if (found.isEmpty()) {
            java.util.Set<String> emails = new java.util.HashSet<>();
            for (EscalationContact c : contactRepo.findByTeamIdAndRoleAndActiveTrue(teamId, "MANAGER"))
                if (c.getEmail() != null && !c.getEmail().isBlank()) emails.add(c.getEmail().trim().toLowerCase(java.util.Locale.ROOT));
            if (!emails.isEmpty()) for (AppUser u : userRepo.findActiveByEmailsLower(emails)) found.put(u.getId(), u);
        }
        if (found.isEmpty()) for (AppUser u : resolveTeamManagerUsers(teamId)) found.put(u.getId(), u);
        List<UserPushService.DirectRecipient> out = new ArrayList<>();
        for (AppUser u : found.values()) {
            String dn = u.getDisplayName() != null && !u.getDisplayName().isBlank() ? u.getDisplayName() : u.getUsername();
            out.add(new UserPushService.DirectRecipient(u.getUsername(), dn, Boolean.TRUE.equals(u.getPushOptOut()), u.getPushLang()));
        }
        return out;
    }

    // ── E-posta ile hızlı onay (token, login'siz) ────────────────────────────

    /** Token durumunu döner (GET onay sayfası için): valid + rapor özeti. Mutasyon yok. */
    public Map<String, Object> approvalTokenStatus(String token) {
        Map<String, Object> out = new LinkedHashMap<>();
        WeeklyReport r = (token == null || token.isBlank())
                ? null : reportRepo.findByApprovalToken(token.trim()).orElse(null);
        if (r == null) {
            // Yeniden onaya gönderimle yerini yenisine bırakmış belirteç (inceleme D4): meşru eski posta — nötr "yeni sürüm
            // onaya gönderildi" sayfası, güvenlik olayı değil. Bilinmeyen belirteç bugünkü gibi not_found.
            WeeklyReport s = supersededReport(token);
            if (s != null) {
                Team team = teamRepo.findById(s.getTeamId()).orElse(null);
                out.put("team_name", team != null ? team.getName() : "—");
                out.put("week_label", s.getWeekLabel());
                out.put("status", s.getStatus());
                out.put("valid", false);
                out.put("reason", "superseded");
                return out;
            }
            out.put("valid", false);
            out.put("reason", "not_found");
            return out;
        }
        Team team = teamRepo.findById(r.getTeamId()).orElse(null);
        out.put("team_name", team != null ? team.getName() : "—");
        out.put("week_label", r.getWeekLabel());
        out.put("status", r.getStatus());
        // Geri çekilmiş (P3): belirteç + DRAFT yalnız geri çekmeden sonra — süre dolmadan önce söylenir (geri çekme süreyi bitirir).
        if ("DRAFT".equals(r.getStatus())) { out.put("valid", false); out.put("reason", "withdrawn"); return out; }
        if (tokenExpired(r)) { out.put("valid", false); out.put("reason", "expired"); return out; }
        if (!"PENDING_APPROVAL".equals(r.getStatus())) {
            out.put("valid", false);
            out.put("reason", "APPROVED".equals(r.getStatus()) ? "already_approved" : "not_pending");
            return out;
        }
        if (approverInactive(r)) {
            out.put("valid", false);
            out.put("reason", "approver_inactive");
            out.put("report_id", r.getId());
            out.put("team_id", r.getTeamId());
            return out;
        }
        if (approverPrefixRefused(r)) {
            out.put("valid", false);
            out.put("reason", "username_prefix");
            out.put("report_id", r.getId());
            out.put("team_id", r.getTeamId());
            return out;
        }
        out.put("valid", true);
        return out;
    }

    /**
     * Onay bağlantısının sahibi PASİF hesap (2026-10-02, kullanıcı kararı: pasif hesap hiçbir yoldan işlem yapamaz).
     * {@link #approveViaToken} / {@link #rejectViaToken} bunu fırlatır; denetleyici {@code WEEKLY_REPORT_LINK_DENIED}
     * yazar ve ret sayfasını gösterir. {@link IllegalStateException} alt sınıfı: eski yakalayıcılar aynı 409'u görür.
     */
    public static class ApproverInactiveException extends IllegalStateException {
        private final Long reportId;
        private final Long teamId;

        public ApproverInactiveException(String message, Long reportId, Long teamId) {
            super(message);
            this.reportId = reportId;
            this.teamId = teamId;
        }

        public Long reportId() { return reportId; }
        public Long teamId() { return teamId; }
        /** Denetim / sayfa sebebi. */
        public String reason() { return "approver_inactive"; }
    }

    /**
     * Bağlantının sahibi kullanıcı adı ön eki kuralıyla girişe KAPALI (2026-10-21 inceleme) — pasif hesapla aynı yol (rapor
     * değişmez, bağlantı tüketilmez, {@code WEEKLY_REPORT_LINK_DENIED}); yalnız sebep ve metin farklı.
     */
    public static class ApproverUsernamePrefixException extends ApproverInactiveException {
        public ApproverUsernamePrefixException(Long reportId, Long teamId) {
            super(approverPrefixMessage(), reportId, teamId);
        }

        @Override
        public String reason() { return "username_prefix"; }
    }

    public static String approverInactiveMessage() {
        return com.sitemonitor.util.Msg.t(
                "Bu onay bağlantısının sahibi olan hesap pasif durumda; onay verilemez.",
                "The account that owns this approval link is inactive; it can't be used to approve.");
    }

    public static String approverPrefixMessage() {
        return com.sitemonitor.util.Msg.t(
                "Bu onay bağlantısının gönderildiği hesabın kullanıcı adıyla Site Monitor'e giriş şu an kapalı (yalnız izinli ön ekle başlayan hesaplar girebilir); bu bağlantıyla karar verilemez. Girişe açık hesabınızla Site Monitor'de karar verin ya da yöneticinize başvurun.",
                "Signing in to Site Monitor with the username of the account this approval link was sent to is currently turned off (only accounts that start with an allowed prefix can sign in), so this link can't be used to decide. Decide in Site Monitor with your account that can sign in, or contact your administrator.");
    }

    /**
     * Bağlantının sahibi pasif mi (2026-10-02)? Belirteç bir KİŞİYE değil rapora bağlıdır; sahibi, raporun son
     * {@code SUBMIT_PO} postasının ALICILARIDIR (belirteç her onaya gönderimde yenilenir ve aynı anda o postaya gömülür).
     * Alıcı adreslerinin HEPSİ pasif ise bağlantı kullanılamaz; adres pasif sayılır:
     * <ul>
     *   <li>yalnız pasif kullanıcılara aitse ({@link InactiveRecipientGuard#isInactiveOnlyEmail} — aynı adresi aktif biri
     *       de kullanıyorsa pasif DEĞİL), ya da</li>
     *   <li>takımın bu adresi taşıyan PO kişisi pasif bir kullanıcıya bağlıysa ({@code user_id}) ve adres hiçbir aktif
     *       kullanıcıya ait değilse.</li>
     * </ul>
     * Kullanıcıya ait olmayan bir adres (takım kutusu, grup adresi) ya da en az bir aktif alıcı bağlantıyı açık tutar —
     * kimin tıkladığı bilinemez. Alıcı kaydı yoksa (eski rapor / gönderilmemiş posta) ya da süzgeç yoksa davranış aynıdır.
     */
    boolean approverInactive(WeeklyReport r) {
        if (inactiveGuard == null || r == null || r.getId() == null) return false;
        try {
            List<String> to = submitPoAddresses(r);
            if (to.isEmpty()) return false;
            List<List<EscalationContact>> poContacts = new ArrayList<>(1);
            for (String addr : to) {
                if (!passiveAddress(r, addr, poContacts)) return false;
            }
            log.warn("Haftalık rapor onay bağlantısının sahibi pasif hesap: report={} team={} alıcı_sayısı={}",
                    r.getId(), r.getTeamId(), to.size());
            return true;
        } catch (Exception e) {
            // Okuma hatası bağlantıyı KİLİTLEMEZ (fail-open, InactiveRecipientGuard ile aynı ilke).
            log.warn("Onay bağlantısı sahibi denetlenemedi (report={}): {}", r.getId(), e.toString());
            return false;
        }
    }

    /** Raporun son {@code SUBMIT_PO} postasının alıcı adresleri (kırpılmış, boşsuz); kayıt yoksa boş. */
    private List<String> submitPoAddresses(WeeklyReport r) {
        List<String> rows = mailRepo.findToAddressesByReportIdAndType(r.getId(), "SUBMIT_PO");
        if (rows == null || rows.isEmpty() || rows.get(0) == null) return List.of();
        return Arrays.stream(rows.get(0).split("[,;]")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /**
     * Adres PASİF sayılır mı ({@link #approverInactive} kuralı): yalnız pasif kullanıcılara aitse ya da takımın bu adresi
     * taşıyan PO kişisi pasif bir kullanıcıya bağlıysa ve adres hiçbir aktif kullanıcıya ait değilse. {@code poContacts}
     * takımın PO kişilerini bir kez okumak için (ilk ihtiyaçta doldurulur).
     */
    private boolean passiveAddress(WeeklyReport r, String addr, List<List<EscalationContact>> poContacts) {
        if (inactiveGuard == null) return false;
        if (inactiveGuard.isInactiveOnlyEmail(addr)) return true;
        if (poContacts.isEmpty()) poContacts.add(contactRepo.findByTeamIdAndRoleAndActiveTrue(r.getTeamId(), "PO"));
        boolean passiveContact = poContacts.get(0).stream().anyMatch(c -> c.getEmail() != null
                && c.getEmail().trim().equalsIgnoreCase(addr) && inactiveGuard.isInactiveContact(c));
        if (!passiveContact) return false;
        List<String> activeOwners = userRepo.findActiveEmailsLowerIn(List.of(addr.toLowerCase(Locale.ROOT)));
        return activeOwners == null || activeOwners.isEmpty();
    }

    /**
     * Bağlantının sahibi kullanıcı adı ön eki kuralıyla girişe KAPALI mı (2026-10-21 inceleme: "giremeyen hesap e-posta
     * bağlantısıyla da karar vermesin")? Pasif kuralıyla aynı ilke: belirteç rapora bağlıdır, sahibi son {@code SUBMIT_PO}
     * postasının alıcılarıdır; HER alıcı adresi işlem yapamıyorsa — en az biri ön ek kuralıyla (adresin AKTİF sahiplerinin
     * hepsi kurala takılıyor), kalanı pasif ({@link #passiveAddress}) — bağlantı karar veremez. Sahibi olmayan adres
     * (takım kutusu, grup) ya da girişe açık bir sahip bağlantıyı açık tutar — kimin tıkladığı bilinemez. Kural kapalıyken
     * sorgu YOK (davranış birebir); okuma hatası kilitlemez (fail-open).
     */
    boolean approverPrefixRefused(WeeklyReport r) {
        if (usernamePrefix == null || r == null || r.getId() == null) return false;
        try {
            if (!usernamePrefix.active()) return false;
            List<String> to = submitPoAddresses(r);
            if (to.isEmpty()) return false;
            List<String> lowered = to.stream().map(a -> a.toLowerCase(Locale.ROOT)).distinct().toList();
            Map<String, List<AppUser>> owners = new HashMap<>();
            for (AppUser u : userRepo.findActiveByEmailsLower(lowered)) {
                if (u.getEmail() == null) continue;
                owners.computeIfAbsent(u.getEmail().trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(u);
            }
            List<List<EscalationContact>> poContacts = new ArrayList<>(1);
            boolean anyRefused = false;
            for (String addr : to) {
                List<AppUser> o = owners.get(addr.toLowerCase(Locale.ROOT));
                if (o != null && !o.isEmpty()) {
                    if (o.stream().anyMatch(u -> usernamePrefix.allows(u.getUsername()))) return false;
                    anyRefused = true;
                    continue;
                }
                if (!passiveAddress(r, addr, poContacts)) return false;
            }
            if (anyRefused) {
                log.warn("Haftalık rapor onay bağlantısının sahibi kullanıcı adı ön eki kuralıyla girişe kapalı: report={} team={}",
                        r.getId(), r.getTeamId());
            }
            return anyRefused;
        } catch (Exception e) {
            log.warn("Onay bağlantısı sahibi (ön ek) denetlenemedi (report={}): {}", r.getId(), e.toString());
            return false;
        }
    }

    /** Token ile onay (login'siz). Geçerli + süresi geçmemiş + PENDING_APPROVAL şart.
     *  Onaylayan, takımın PO'su olarak kaydedilir. Tek-kullanımlık: onaydan sonra token silinir.
     *
     *  <p>2026-10-21 (MP-39): {@code @Transactional} KALDIRILDI — geçiş {@link WeeklyReportRepository#claimApproveByToken}
     *  ile kendi işleminde HEMEN kesinleşir, posta ondan SONRA gider (işlem içinde gönderilseydi sonraki bir hata geçişi
     *  geri alır, gönderilmiş posta yeniden denenebilirdi). Bağlantıya çift tık / uygulama içi onayla yarış: kaybeden
     *  {@link StateChangedException} alır, müdüre ikinci posta gitmez. */
    public Map<String, Object> approveViaToken(String token) {
        if (token == null || token.isBlank()) throw new IllegalArgumentException(invalidLinkMessage(true));
        String tok = token.trim();
        WeeklyReport r = reportRepo.findByApprovalToken(tok).orElse(null);
        if (r == null) throw unknownOrSuperseded(tok, true);
        // Geri çekilmiş rapor (P3): belirteç + DRAFT yalnız geri çekmeden sonra olur — süresi dolmuş sayılmadan ÖNCE söylenir
        // (geri çekme süreyi de bitirir); nötr sayfa, güvenlik olayı değil.
        if ("DRAFT".equals(r.getStatus())) throw new StateChangedException(withdrawnLinkMessage(), r.getStatus());
        if (tokenExpired(r)) throw new IllegalStateException(expiredLinkMessage());
        if (!"PENDING_APPROVAL".equals(r.getStatus())) {
            throw new IllegalStateException(notPendingLinkMessage(r.getStatus()));
        }
        if (approverInactive(r)) throw new ApproverInactiveException(approverInactiveMessage(), r.getId(), r.getTeamId());
        if (approverPrefixRefused(r)) throw new ApproverUsernamePrefixException(r.getId(), r.getTeamId());
        String approver = resolvePoDisplayName(r.getTeamId());
        Actor actor = new Actor(null, "email-approval", approver, r.getTeamId(), "ADMIN");
        ManagerRecipients managers = resolveManagerRecipients(r); // MANAGER yoksa 409 fırlatır — durum değişmeden

        Long id = r.getId();
        String at = now();
        if (claim(id, "PENDING_APPROVAL", () -> reportRepo.claimApproveByToken(id, tok, approver, at)) == 0) {
            throw lostTransition(id, "approve_link", tok);
        }
        mirrorApproved(r, approver, at);
        r = afterClaim(r);
        // Karar izi (2026-11-26, P2): bağlantıyla verilen onay da yorum dizisine yazılır — yalnız kazanan yol.
        systemComment(r, "APPROVE", linkCommentActor(approver, r.getTeamId()), null);

        String mailStatus = sendApprovalMail(r, actor, managers);
        markSentIfDelivered(r, mailStatus);
        log.info("Haftalık rapor e-posta linki ile onaylandı: id={} team={} approver={} mail={}",
                r.getId(), r.getTeamId(), approver, mailStatus);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", r);
        out.put("mail_status", mailStatus);
        return out;
    }

    /** E-posta magic-link ile İADE — {@link #approveViaToken} token akışını, {@link #reject} mutasyon/mail desenini
     *  birleştirir. Token = yetki (requireCanApprove YOK). Session reject'ten farkı: <b>açıklama OPSİYONEL</b>.
     *  2026-10-21 (MP-39): geçiş önce {@link WeeklyReportRepository#claimRejectByToken} ile alınır, posta sonra. */
    public Map<String, Object> rejectViaToken(String token, String note) {
        if (token == null || token.isBlank()) throw new IllegalArgumentException(invalidLinkMessage(false));
        String tok = token.trim();
        WeeklyReport r = reportRepo.findByApprovalToken(tok).orElse(null);
        if (r == null) throw unknownOrSuperseded(tok, false);
        if ("DRAFT".equals(r.getStatus())) throw new StateChangedException(withdrawnLinkMessage(), r.getStatus());   // P3
        if (tokenExpired(r)) throw new IllegalStateException(expiredLinkMessage());
        if (!"PENDING_APPROVAL".equals(r.getStatus())) {
            throw new IllegalStateException(notPendingLinkMessage(r.getStatus()));
        }
        if (approverInactive(r)) throw new ApproverInactiveException(approverInactiveMessage(), r.getId(), r.getTeamId());
        if (approverPrefixRefused(r)) throw new ApproverUsernamePrefixException(r.getId(), r.getTeamId());
        String rejecter = resolvePoDisplayName(r.getTeamId());
        Actor actor = new Actor(null, "email-approval", rejecter, r.getTeamId(), "ADMIN");
        String finalNote = (note != null && !note.isBlank()) ? note.trim() : "İade edildi — neden belirtilmedi (e-posta ile)";

        Long id = r.getId();
        String at = now();
        if (claim(id, "PENDING_APPROVAL", () -> reportRepo.claimRejectByToken(id, tok, finalNote, rejecter, at)) == 0) {
            throw lostTransition(id, "reject_link", tok);
        }
        mirrorRejected(r, finalNote, rejecter, at);
        r = afterClaim(r);
        // Karar izi (P2): iade de yorum dizisine yazılır; not yalnız PO yazdıysa (boş nottaki varsayılan metin yoruma girmez).
        systemComment(r, "REJECT", linkCommentActor(rejecter, r.getTeamId()),
                note != null && !note.isBlank() ? note.trim() : null);

        String rjStatus = sendRejectMail(r, finalNote, rejecter, actor);
        log.info("Haftalık rapor e-posta linki ile İADE edildi: id={} team={} by={} mail={}",
                r.getId(), r.getTeamId(), rejecter, rjStatus);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", r);
        out.put("mail_status", rjStatus);
        return out;
    }

    /** İade postası (Team.email) + deneme kaydı; hazırlama / gönderim istisnası {@code FAILED: …} olur, geçiş geri alınmaz. */
    private String sendRejectMail(WeeklyReport r, String note, String rejecterName, Actor actor) {
        String teamName = "Takım";
        String teamEmail = null;
        String rjHtml = null;
        String rjStatus;
        try {
            Team team = teamRepo.findById(r.getTeamId()).orElse(null);
            teamName = team != null ? team.getName() : "Takım";
            teamEmail = team != null && team.getEmail() != null && !team.getEmail().isBlank()
                    ? team.getEmail().trim() : null;
            // P4: iade postasının son cümlesi takımın raporu gerçekten düzeltip düzeltemeyeceğini söyler (hafta penceresi ∨
            // iade süresi > 0). Eskiden pencere dışı iadede de "güncelleyip tekrar gönderebilirsiniz" yazıyordu.
            boolean teamCanFix = (r.getReportYear() != null && r.getWeekNo() != null && inEditWindow(r.getReportYear(), r.getWeekNo()))
                    || rejectedEditDays() > 0;
            rjHtml = emailService.buildWeeklyReportRejectedHtml(teamName, r.getWeekLabel(), note, rejecterName, teamCanFix);
            if (teamEmail != null) {
                rjStatus = emailService.sendHtml(new String[]{teamEmail}, null,
                        "[Site Monitor] " + teamName + " — " + r.getWeekLabel() + " raporu iade edildi", rjHtml, null);
            } else {
                rjStatus = "SKIPPED_NO_CONTACT";
                log.warn("İade maili atlanıyor — takım email'i yok: team={} report={}", teamName, r.getId());
            }
        } catch (Exception e) {
            rjStatus = failedStatus(e);
            log.warn("Haftalık rapor iade postası hazırlanamadı/gönderilemedi (rapor iade edildi): id={} err={}",
                    r.getId(), e.toString());
        }
        String rjSubject = "[Site Monitor] " + teamName + " — " + r.getWeekLabel() + " raporu iade edildi";
        recordMail(r, "REJECT_TEAM", teamEmail != null ? List.of(teamEmail) : List.of(),
                null, rjSubject, rjHtml, rjStatus, actor);
        return rjStatus;
    }

    private boolean tokenExpired(WeeklyReport r) {
        if (r.getApprovalTokenExpiresAt() == null) return true;
        try {
            return Instant.from(ISO.parse(r.getApprovalTokenExpiresAt())).isBefore(Instant.now());
        } catch (Exception e) {
            return true;
        }
    }

    /** Takımın AD müdür(leri): üyelerin bağlı olduğu distinct manager_id → aktif,
     *  e-postası olan AppUser'lar. MANAGER escalation contact yoksa onay maili için
     *  alıcı olarak kullanılır. */
    private List<AppUser> resolveTeamManagerUsers(Long teamId) {
        java.util.LinkedHashSet<Long> mgrIds = new java.util.LinkedHashSet<>();
        for (AppUser u : userRepo.findByTeamIdOrderByUsernameAsc(teamId)) {
            if (Boolean.TRUE.equals(u.getActive()) && u.getManagerId() != null) {
                mgrIds.add(u.getManagerId());
            }
        }
        List<AppUser> out = new ArrayList<>();
        for (Long id : mgrIds) {
            userRepo.findById(id)
                    .filter(m -> Boolean.TRUE.equals(m.getActive()))
                    .filter(m -> m.getEmail() != null && !m.getEmail().isBlank())
                    .ifPresent(out::add);
        }
        return out;
    }

    /** Onaylayan etiketi: takımın aktif PO'sunun adı; yoksa genel etiket. */
    private String resolvePoDisplayName(Long teamId) {
        return userRepo.findByTeamIdAndOrgRoleAndActiveTrue(teamId, "PO").stream()
                .findFirst()
                .map(u -> {
                    String dn = u.getDisplayName();
                    return (dn != null && !dn.isBlank()) ? dn : u.getUsername();
                })
                .orElse(PO_LINK_FALLBACK);
    }

    /** Onaylanmış raporu (değiştirmeden, yeniden onaysız) müdüre TEKRAR gönderir
     *  — "mail ulaşmadı/sorun oldu" senaryosu. Yetki = onay yetkisi.
     *  2026-10-21 (MP-39): okunan sürüm {@link WeeklyReportRepository#claimResend} ile alınır — eş zamanlı ikinci tık /
     *  ikinci pod 409 alır, müdüre ikinci posta gitmez. Bilinçli, ARDIŞIK yeniden gönderim her zaman çalışır. */
    public Map<String, Object> resend(Long id, Actor actor) {
        WeeklyReport r = get(id, actor);
        requireCanApprove(r, actor);
        requireStatus(r, "APPROVED");
        ManagerRecipients managers = resolveManagerRecipients(r); // MANAGER yoksa 409 fırlatır — durum değişmeden

        int readVersion = r.getVersion();
        String at = now();
        if (claim(id, "APPROVED", () -> reportRepo.claimResend(id, readVersion, actor.display(), at)) == 0) {
            throw lostTransition(id, "resend");
        }
        r.setVersion(readVersion + 1);
        r.setUpdatedBy(actor.display());
        r.setUpdatedAt(at);
        r = afterClaim(r);
        systemComment(r, "RESEND", actor, null);   // P2: yeniden gönderim de karar izine yazılır

        String mailStatus = sendApprovalMail(r, actor, managers);
        markSentIfDelivered(r, mailStatus);
        pushTeamApproval(r, mailStatus, true);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", r);
        out.put("mail_status", mailStatus);
        return out;
    }

    /** Onaylı raporu yeniden düzenlenebilir hale getirir (APPROVED → DRAFT).
     *  ADMIN her hafta; non-admin kendi takımı + düzenleme penceresi.
     *  Onay/gönderim alanları sıfırlanır (taze döngü); geçmiş mailler korunur.
     *  2026-10-21 (MP-39): geçiş {@link WeeklyReportRepository#claimReopen} ile — yarışta ikinci istek 409. */
    public WeeklyReport reopen(Long id, Actor actor) {
        WeeklyReport r = get(id, actor);
        requireStatus(r, "APPROVED");
        if (actor.isAudit()) throw new SecurityException("AUDIT rolü rapor düzenleyemez");
        if (!actor.isAdmin()) {
            if (!Objects.equals(actor.teamId(), r.getTeamId())) {
                throw new SecurityException("Başka takımın raporu revize edilemez");
            }
            if (!inEditWindow(r.getReportYear(), r.getWeekNo())) {
                throw new SecurityException(
                        "Yalnızca içinde bulunulan ve bir önceki haftanın raporları revize edilebilir");
            }
        }
        String at = now();
        if (claim(id, "APPROVED", () -> reportRepo.claimReopen(id, actor.display(), at)) == 0) {
            throw lostTransition(id, "reopen");
        }
        r.setStatus("DRAFT");
        r.setVersion(r.getVersion() + 1);
        r.setSentAt(null);
        r.setApprovedBy(null);
        r.setApprovedAt(null);
        r.setUpdatedBy(actor.display());
        r.setUpdatedAt(at);
        r = afterClaim(r);
        systemComment(r, "REOPEN", actor, null);
        log.info("Haftalık rapor revizyona açıldı (APPROVED→DRAFT): id={} team={} by={}",
                id, r.getTeamId(), actor.display());
        return r;
    }

    /**
     * Onaydan geri çekme (2026-11-26, P3): PENDING_APPROVAL → DRAFT. Takım (kendi raporu, zaman kuralı içinde) ya da global
     * yönetici. Koşullu geçiş {@link WeeklyReportRepository#claimWithdraw} — onay / iade / e-posta bağlantısıyla yarışta
     * yalnız BİRİ kazanır; kaybeden açıklayıcı 409 alır. Onay belirteci SİLİNMEZ (süresi biter): PO'nun elindeki bağlantı
     * "takım raporu geri çekti" der, karar veremez ({@link #approveViaToken}). Posta gönderilmez; yorum dizisine WITHDRAW
     * düşer. Yeniden onaya gönderim yeni belirteç ve yeni PO postası üretir.
     */
    public WeeklyReport withdraw(Long id, Actor actor) {
        return withdraw(id, actor, null);
    }

    /**
     * {@link #withdraw(Long, Actor)} + istemcinin açtığı SÜRÜM (2026-11-26, inceleme D1): eski sekme, kendisinden sonra yapılmış
     * yeniden gönderimi geri çekemez (409 "rapor değişti"). {@code null} = eski istemci, bugünkü davranış.
     */
    public WeeklyReport withdraw(Long id, Actor actor, Integer version) {
        WeeklyReport r = get(id, actor);
        requireCanWithdraw(r, actor);
        if (!"PENDING_APPROVAL".equals(r.getStatus())) {
            throw new StateChangedException(lostText("withdraw", r), r.getStatus());
        }
        requireOpenedVersion(r, version, "withdraw");
        String at = now();
        java.util.function.IntSupplier op = version == null
                ? () -> reportRepo.claimWithdraw(id, actor.display(), at)
                : () -> reportRepo.claimWithdrawAtVersion(id, version, actor.display(), at);
        if (claim(id, "PENDING_APPROVAL", op) == 0) {
            throw lostTransitionAtVersion(id, "withdraw", version);
        }
        r.setStatus("DRAFT");
        r.setVersion(r.getVersion() + 1);
        r.setApprovalTokenExpiresAt(null);
        r.setUpdatedBy(actor.display());
        r.setUpdatedAt(at);
        r = afterClaim(r);
        systemComment(r, "WITHDRAW", actor, null);
        log.info("Haftalık rapor onaydan geri çekildi (PENDING_APPROVAL→DRAFT): id={} team={} by={}",
                id, r.getTeamId(), actor.display());
        return r;
    }

    private static boolean mailSent(String s) {
        return "SENT".equals(s) || (s != null && s.startsWith("QUEUED_RETRY"));
    }

    /** Onay postasının müdür alıcıları — durum geçişinden ÖNCE çözülür (yoksa 409, rapor değişmez). */
    record ManagerRecipients(String[] to, String managerName) { }

    /** MANAGER kontakları (pasifler hariç); yoksa AD müdürleri; ikisi de yoksa MANAGER_CONTACT_MISSING (409). */
    private ManagerRecipients resolveManagerRecipients(WeeklyReport r) {
        List<Recipient> managers = managerCandidates(r.getTeamId());
        if (managers.isEmpty()) {
            throw new IllegalStateException("MANAGER_CONTACT_MISSING");
        }
        return new ManagerRecipients(managers.stream().map(Recipient::email).toArray(String[]::new), managers.get(0).name());
    }

    /**
     * Onay postasının müdür alıcıları — gönderim ({@link #resolveManagerRecipients}) ve önizleme ({@link #recipients}) ORTAK
     * kuralı: MANAGER kontakları (pasif kullanıcıya bağlı olanlar hariç, e-postalı); yoksa AD müdürleri (takım üyelerinin
     * bağlı olduğu aktif, e-postalı müdürler). Adresler kırpılmış.
     */
    private List<Recipient> managerCandidates(Long teamId) {
        List<Recipient> out = new ArrayList<>();
        for (EscalationContact c : reachable(contactRepo.findByTeamIdAndRoleAndActiveTrue(teamId, "MANAGER"),
                "haftalık rapor onayı takım " + teamId)) {
            if (c.getEmail() == null || c.getEmail().isBlank()) continue;
            out.add(new Recipient(c.getName(), c.getEmail().trim()));
        }
        if (!out.isEmpty()) return out;
        // MANAGER escalation contact yoksa AD müdürüne düş: takım üyelerinin bağlı olduğu müdür(ler)in e-postaları — DAR
        // okumalarla (inceleme D10): üyelerin müdür kimlikleri tek kolon, müdürler tek IN sorgusu (müdür başına findById /
        // fotoğraflı üye varlıkları YOK). Sıra üye kullanıcı adı sırasıyla (ilk müdür postanın hitabı).
        List<Long> ids = new ArrayList<>(new LinkedHashSet<>(userRepo.findActiveMemberManagerIds(teamId,
                org.springframework.data.domain.PageRequest.of(0, MEMBER_MANAGER_SCAN_MAX))));
        Map<Long, Recipient> byId = new HashMap<>();
        for (int i = 0; i < ids.size(); i += MANAGER_ROWS_CHUNK) {
            for (Object[] row : userRepo.findActiveContactRowsByIds(ids.subList(i, Math.min(i + MANAGER_ROWS_CHUNK, ids.size())))) {
                Long mid = row != null && row.length > 0 && row[0] instanceof Number n ? n.longValue() : null;
                String email = str(row, 3);
                if (mid == null || email == null || email.isBlank()) continue;
                String dn = str(row, 2);
                byId.put(mid, new Recipient(dn != null && !dn.isBlank() ? dn : str(row, 1), email.trim()));
            }
        }
        for (Long mid : ids) {
            Recipient rc = byId.get(mid);
            if (rc != null) out.add(rc);
        }
        return out;
    }

    /** AD müdür zinciri için okunan üye satırı tavanı (tek kolon). */
    static final int MEMBER_MANAGER_SCAN_MAX = 5000;
    /** Müdür satırları IN parçası. */
    static final int MANAGER_ROWS_CHUNK = 500;
    /** PO yedek alıcı satırı tavanı. */
    static final int PO_RECIPIENT_ROWS_MAX = 200;

    /** Müdüre rapor maili gönderir + kaydeder; mailStatus döner. Alıcılar {@link #resolveManagerRecipients} ile önceden
     *  çözülür (approve, e-posta onayı ve resend ortak kullanır). Durum geçişi bu çağrıdan ÖNCE kesinleşmiştir: hazırlama
     *  ya da gönderim istisnası geçişi geri ALMAZ, {@code APPROVE_MANAGER} kaydına {@code FAILED: …} yazılır. */
    private String sendApprovalMail(WeeklyReport r, Actor actor, ManagerRecipients m) {
        String[] to = m.to();
        String teamName = "Takım";
        String teamEmail = null;
        String[] cc = null;
        String html = null;
        String mailStatus;
        try {
            Team team = teamRepo.findById(r.getTeamId()).orElse(null);
            teamName = team != null ? team.getName() : "Takım";
            teamEmail = team != null && team.getEmail() != null && !team.getEmail().isBlank()
                    ? team.getEmail().trim() : null;
            cc = teamEmail != null ? new String[]{teamEmail} : null;

            List<EmailNotificationService.InlineImage> inline = collectInlineImages(r);
            // Footer onay bilgisi: onaylayan + onay anı (geçişle yazıldı); tekrar gönderimde orijinal
            // onaylayan + yeni gönderim zamanı.
            String approver   = r.getApprovedBy() != null ? r.getApprovedBy() : actor.display();
            String approvedAt = r.getApprovedAt() != null ? r.getApprovedAt() : now();
            html = emailService.buildWeeklyReportHtml(
                    teamName, r.getWeekLabel(), m.managerName(), r.getContentJson(), true,
                    imageDisplayWidths(inline), approver, approvedAt, now(), null, kpiFor(r));
            mailStatus = emailService.sendHtml(to, cc, approvalSubject(teamName, r), html, inline);
        } catch (Exception e) {
            mailStatus = failedStatus(e);
            log.warn("Haftalık rapor müdür postası hazırlanamadı/gönderilemedi (durum geçişi korunur): id={} err={}",
                    r.getId(), e.toString());
        }
        // "[Site Monitor]" öneki tüm konularda ortak (gelen kutusu kuralları buna bakar); takım köşeli
        // ayracı KORUNUR — müdürlerin "[Takım] Haftalık Rapor" filtreleri kırılmasın (2026-09-26).
        String subject = approvalSubject(teamName, r);
        recordMail(r, "APPROVE_MANAGER", List.of(to),
                cc != null ? List.of(cc) : null, subject, html, mailStatus, actor);

        log.info("Haftalık rapor müdüre gönderildi: team={} week={} TO=[{}] CC=[{}] status={}",
                teamName, r.getWeekLabel(), SecretMask.maskEmails(to),
                SecretMask.maskEmails(teamEmail), mailStatus);
        return mailStatus;
    }

    private static String approvalSubject(String teamName, WeeklyReport r) {
        return "[Site Monitor] [" + teamName + "] Haftalık Rapor — " + r.getWeekLabel();
    }

    /** PENDING → REJECTED; düzeltme notu Team.email'e mail ile gider.
     *  2026-10-21 (MP-39): geçiş önce {@link WeeklyReportRepository#claimReject} ile alınır, posta yalnız kazanandan. */
    public WeeklyReport reject(Long id, String note, Actor actor) {
        return reject(id, note, actor, null);
    }

    /** {@link #reject(Long, String, Actor)} + PO'nun açtığı SÜRÜM (inceleme O1; {@code null} = eski istemci, bugünkü davranış). */
    public WeeklyReport reject(Long id, String note, Actor actor, Integer version) {
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("İade notu zorunludur");
        }
        WeeklyReport r = get(id, actor);
        requireCanApprove(r, actor);
        requireOpenedVersion(r, version, "reject");
        requireStatus(r, "PENDING_APPROVAL");
        String finalNote = note.trim();
        String at = now();
        java.util.function.IntSupplier op = version == null
                ? () -> reportRepo.claimReject(id, finalNote, actor.display(), at)
                : () -> reportRepo.claimRejectAtVersion(id, version, finalNote, actor.display(), at);
        if (claim(id, "PENDING_APPROVAL", op) == 0) {
            throw lostTransitionAtVersion(id, "reject", version);
        }
        mirrorRejected(r, finalNote, actor.display(), at);
        r = afterClaim(r);
        systemComment(r, "REJECT", actor, finalNote);
        sendRejectMail(r, finalNote, actor.display(), actor);
        return r;
    }

    /** UI mail önizlemesi — görsel URL'leri /api olarak kalır. */
    public String buildPreviewHtml(Long id, Actor actor) {
        WeeklyReport r = get(id, actor);
        Team team = teamRepo.findById(r.getTeamId()).orElse(null);
        String teamName = team != null ? team.getName() : "Takım";
        String managerName = reachable(contactRepo.findByTeamIdAndRoleAndActiveTrue(r.getTeamId(), "MANAGER"),
                        "haftalık rapor önizleme takım " + r.getTeamId()).stream()
                .findFirst().map(EscalationContact::getName).orElse(null);
        // Önizlemede de footer onay bilgisi gösterilir (onaylı raporda maille aynı);
        // DRAFT'ta alanlar null → ilgili satırlar gizlenir.
        return emailService.buildWeeklyReportHtml(teamName, r.getWeekLabel(), managerName,
                r.getContentJson(), false, null,
                r.getApprovedBy(), r.getApprovedAt(), r.getSentAt(), null, kpiFor(r));
    }

    // ── Gönderim anı gösterge görüntüsü (2026-11-26, P16) ─────────────────────────────────────────────────────

    /** Görüntü JSON'u tavanı — aşarsa yazılmaz (canlı sayıya düşülür). */
    static final int KPI_SNAPSHOT_MAX_CHARS = 256 * 1024;

    /**
     * Gösterge haritasını bu gönderim döngüsünün görüntüsü olarak yazar — YALNIZ rapor hâlâ onay bekliyor, {@code submittedAt}
     * bu gönderim anı ve onay belirteci bu gönderimin belirteciyse ({@link WeeklyReportRepository#writeKpiSnapshot};
     * inceleme D11: belirteç her gönderimde yeni ve tekil — aynı saniyedeki geri çek + yeniden gönderim de eski görüntüyü
     * yeni döngüye yazamaz). Hata yutulur (WARN); posta akışını hiçbir koşulda durdurmaz.
     */
    private void writeKpiSnapshot(WeeklyReport r, String submittedAt, String token, Map<String, Object> kpi) {
        if (kpi == null || r == null || r.getId() == null || submittedAt == null || token == null) return;
        try {
            Map<String, Object> snap = new LinkedHashMap<>();
            snap.put("v", 1);
            snap.put("submitted_at", submittedAt);
            snap.put("kpi", kpi);
            String json = objectMapper.writeValueAsString(snap);
            if (json.length() > KPI_SNAPSHOT_MAX_CHARS) {
                log.warn("Haftalık rapor gösterge görüntüsü çok büyük ({} karakter) — yazılmadı, canlı sayılar kullanılacak (id={})",
                        json.length(), r.getId());
                return;
            }
            if (reportRepo.writeKpiSnapshot(r.getId(), submittedAt, token, json) > 0) {
                r.setKpiSnapshot(json);
            } else {
                log.info("Haftalık rapor gösterge görüntüsü yazılmadı — gönderim döngüsü bu arada değişti (id={})", r.getId());
            }
        } catch (Exception e) {
            log.warn("Haftalık rapor gösterge görüntüsü yazılamadı (id={}) — canlı sayılar kullanılacak: {}", r.getId(), e.toString());
        }
    }

    /** Postanın gösterge haritası: bu onay döngüsünün görüntüsü varsa O, yoksa canlı hesap (eski rapor — bugünkü çıktı). */
    private Map<String, Object> kpiFor(WeeklyReport r) {
        Map<String, Object> snap = kpiSnapshotOf(r);
        return snap != null ? snap : emailKpiSummary(r);
    }

    /**
     * Görüntü bu döngüye mi ait (rapor onay bekliyor ya da onaylı VE görüntünün gönderim anı raporun {@code submittedAt}'i)?
     * Geri çekilmiş / revizyona açılmış (DRAFT) raporda, bozuk ya da başka sürüm JSON'da {@code null} → canlı.
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> kpiSnapshotOf(WeeklyReport r) {
        String json = r == null ? null : r.getKpiSnapshot();
        if (json == null || json.isBlank()) return null;
        if (!"PENDING_APPROVAL".equals(r.getStatus()) && !"APPROVED".equals(r.getStatus())) return null;
        try {
            Map<String, Object> m = objectMapper.readValue(json, Map.class);
            if (!(m.get("v") instanceof Number v) || v.intValue() != 1) return null;
            if (r.getSubmittedAt() == null || !r.getSubmittedAt().equals(m.get("submitted_at"))) return null;
            return m.get("kpi") instanceof Map<?, ?> k ? (Map<String, Object>) k : null;
        } catch (Exception e) {
            log.warn("Haftalık rapor gösterge görüntüsü okunamadı (id={}) — canlı sayılar kullanılıyor: {}", r.getId(), e.toString());
            return null;
        }
    }

    /** E-posta hero KPI + executive özet map'i — WeeklyReportKpiService'ten (KPI chip'leri + varsa sağlık skoru,
     *  yönetici paragrafı, aksiyon/14-gün tabloları). Tek map; weeklyKpiBlock + weeklySummaryBlock ayrı anahtar okur.
     *  Hesap hatası → null (mail yine gider). */
    private Map<String, Object> emailKpiSummary(WeeklyReport r) {
        try {
            WeeklyReportKpiService.WeeklyReportKpis k =
                    kpiService.compute(r.getTeamId(), r.getReportYear(), r.getWeekNo());
            WeeklyReportKpiService.KpiSet c = k.current();
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("total_certs", c.totalCerts());
            m.put("expiring",    c.expiringInWindow());
            m.put("alarms",      c.alarmsOpened());
            m.put("critical",    c.criticalCerts() + c.criticalDomains());
            m.put("uptime_pct",  c.uptimePct());
            WeeklyReportKpiService.SummaryBlock s = k.summary();
            if (s != null) {
                if (s.score() != null) { m.put("score", s.score().value()); m.put("score_band", s.score().band()); }
                m.put("manager_text", s.managerText() != null ? s.managerText().getOrDefault("tr", "") : "");
                m.put("actions",   actionMaps(s.actions()));
                m.put("lookahead", actionMaps(s.lookahead()));
            }
            // İzleme göstergeleri — tür başına tek satır (tür/aktif/erişim%/açılan alarm)
            try {
                MonitoringWeeklyStatsService.MonitoringStats mon =
                        monitoringStatsService.compute(r.getTeamId(), r.getReportYear(), r.getWeekNo());
                if (mon != null) {
                    List<Map<String, Object>> rows = new java.util.ArrayList<>();
                    for (MonitoringWeeklyStatsService.TypeStats ts : mon.types()) {
                        Map<String, Object> row = new java.util.LinkedHashMap<>();
                        row.put("type", ts.type());
                        row.put("active", ts.activeMonitors());
                        row.put("success_pct", ts.successRate());
                        row.put("alarms", ts.alarmsOpened());
                        rows.add(row);
                    }
                    m.put("monitoring", rows);
                }
            } catch (Exception e) {
                log.warn("Haftalık rapor e-posta izleme özeti hesaplanamadı: report={} — {}", r.getId(), e.getMessage());
            }
            // Alan adı koruması — tekil alarmları kaçıran ekipler için toplu resim.
            try {
                Map<String, Object> prot = domainProtection(r.getTeamId());
                if (prot != null) m.put("domain_protection", prot);
            } catch (Exception e) {
                log.warn("Haftalık rapor alan adı koruma özeti hesaplanamadı: report={} — {}", r.getId(), e.getMessage());
            }
            return m;
        } catch (Exception e) {
            log.warn("Haftalık rapor e-posta KPI özeti hesaplanamadı: report={} — {}", r.getId(), e.getMessage());
            return null;
        }
    }

    /**
     * Alan adı koruma özeti: kaç domain kara listede, kaçında transfer kilidi YOK.
     *
     * <p>"Doğrulanamadı" olanlar HİÇBİR kovaya girmez ve ayrıca sayılır: kilidi RDAP dışı bir
     * TLD'de doğrulayamamak ile kilidin gerçekten olmaması aynı şey değildir. İkisini
     * birleştirmek raporu yalancı yapardı.
     *
     * @return {@code null} — gösterilecek alan adı izlemesi yoksa (bölüm hiç çizilmez)
     */
    private Map<String, Object> domainProtection(Long teamId) {
        List<com.sitemonitor.model.DomainMonitor> monitors = domainMonitorRepo.findByActiveTrue().stream()
                .filter(m -> teamId == null || teamId.equals(m.getTeamId()))
                .toList();
        if (monitors.isEmpty()) return null;

        java.util.Set<Long> ids = monitors.stream()
                .map(com.sitemonitor.model.DomainMonitor::getId).collect(java.util.stream.Collectors.toSet());
        int listed = 0, unlocked = 0, unverified = 0;
        for (com.sitemonitor.model.DomainCheck c : domainCheckRepo.findLatestPerMonitor()) {
            if (!ids.contains(c.getMonitorId())) continue;
            if ("LISTED".equals(c.getBlacklistStatus())) listed++;
            String lock = c.getTransferLock();
            if ("NONE".equals(lock)) unlocked++;
            else if (lock == null || "UNKNOWN".equals(lock)) unverified++;
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("total", monitors.size());
        out.put("listed", listed);
        out.put("unlocked", unlocked);
        out.put("lock_unverified", unverified);
        return out;
    }

    /** ActionItem listesi → e-posta builder'ının okuduğu sade map listesi. */
    private static List<Map<String, Object>> actionMaps(List<WeeklyReportKpiService.ActionItem> items) {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        if (items != null) for (WeeklyReportKpiService.ActionItem a : items) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("name", a.name()); m.put("type", a.type()); m.put("tier", a.tier());
            m.put("days_left", a.daysLeft()); m.put("has_open_alarm", a.hasOpenAlarm());
            out.add(m);
        }
        return out;
    }

    // ── Görseller ─────────────────────────────────────────────────────────────

    public WeeklyReportImage storeImage(Long reportId, String caption, MultipartFile file, Actor actor) {
        WeeklyReport r = get(reportId, actor);
        requireCanModify(r, actor);
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("Dosya boş");
        if (file.getSize() > imageMaxBytes) {
            throw new IllegalArgumentException("Görsel çok büyük (limit " + (imageMaxBytes / 1024 / 1024) + "MB)");
        }
        String ct = file.getContentType() != null ? file.getContentType().toLowerCase() : "";
        if (!ALLOWED_IMAGE_TYPES.contains(ct)) {
            throw new IllegalArgumentException("Desteklenmeyen görsel tipi: " + ct);
        }
        try {
            WeeklyReportImage img = new WeeklyReportImage();
            img.setReportId(reportId);
            img.setTeamId(r.getTeamId()); // açık takım izolasyonu
            img.setCaption(caption != null ? caption.trim() : null);
            img.setContentType(ct);
            img.setSizeBytes(file.getSize());
            img.setData(file.getBytes());
            img.setCreatedBy(actor.display());
            img.setCreatedAt(now());
            return imageRepo.save(img);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("Dosya okunamadı: " + e.getMessage());
        }
    }

    public WeeklyReportImage getImage(Long imageId, Actor actor) {
        WeeklyReportImage img = imageRepo.findById(imageId)
                .orElseThrow(() -> new NoSuchElementException("Image not found: " + imageId));
        WeeklyReport r = reportRepo.findById(img.getReportId())
                .orElseThrow(() -> new NoSuchElementException("Report not found for image: " + imageId));
        requireCanRead(r, actor);
        return img;
    }

    /**
     * Görseli siler ve <b>silinen görselin künyesini döner</b>.
     *
     * <p>Künye denetim içindir: eskiden uç {@code "{}"} yazıyordu, yani "bir görsel silindi"
     * biliniyor ama HANGİ raporun hangi görseli olduğu hiçbir yerde kalmıyordu. Görsel verisi
     * ({@code data}) bilerek dönmez — denetime yazılacak olan künye, içerik değil.
     */
    public Map<String, Object> deleteImage(Long imageId, Actor actor) {
        WeeklyReportImage img = imageRepo.findById(imageId)
                .orElseThrow(() -> new NoSuchElementException("Image not found: " + imageId));
        WeeklyReport r = reportRepo.findById(img.getReportId())
                .orElseThrow(() -> new NoSuchElementException("Report not found for image: " + imageId));
        requireCanModify(r, actor);
        requireImageNotUsedElsewhere(img, r);   // inceleme M2: eski taşımalarla başka raporda kalmış bağlantı kırılmasın
        imageRepo.delete(img);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("image_id", img.getId());
        meta.put("report_id", img.getReportId());
        meta.put("team_id", img.getTeamId());
        meta.put("week_label", r.getWeekLabel());
        meta.put("caption", img.getCaption());
        meta.put("content_type", img.getContentType());
        meta.put("size_bytes", img.getSizeBytes());
        return meta;
    }

    /** Görsel silme denetimi: sayfa boyu, sayfa tavanı, mesajda adı geçen rapor sayısı, saat kayması payı (sn). */
    static final int IMAGE_REF_PAGE = 50;
    static final int IMAGE_REF_MAX_PAGES = 6;
    static final int IMAGE_REF_SHOWN = 5;
    static final long IMAGE_REF_SLACK_SECONDS = 600;
    /** 409 kodları (kalıcı — ön yüz bunları okur). */
    public static final String IMAGE_IN_USE = "WEEKLY_IMAGE_IN_USE";
    public static final String IMAGE_USE_UNKNOWN = "WEEKLY_IMAGE_USE_UNKNOWN";

    /**
     * Silinecek görsel BAŞKA bir raporun kayıtlı içeriğinde kullanılıyorsa (eski "notları taşı" kopyaları, elle
     * yapıştırılmış bağlantı) 409 {@value #IMAGE_IN_USE} + {@code used_by [{report_id, week_label}]} (≤
     * {@value #IMAGE_REF_SHOWN}) + {@code used_more}; hiçbir şey silinmez. Sorgu dar ve sınırlı
     * ({@link WeeklyReportRepository#findImageReferenceCandidates}: aynı takım, görselin yüklenmesinden — eksi
     * {@value #IMAGE_REF_SLACK_SECONDS} sn pod saat payı — sonra yazılmış içerik, LIKE + tam kimlik sınırı, anahtar kümeli
     * {@value #IMAGE_REF_PAGE}'lik en çok {@value #IMAGE_REF_MAX_PAGES} sayfa, 5 sn zaman aşımı). Tavan dolduysa ve
     * kullanım bulunmadıysa sonuç bilinmez → 409 {@value #IMAGE_USE_UNKNOWN} (güvenli taraf: silinmez). Veritabanı
     * hatası yukarı çıkar (503) — yine hiçbir şey silinmez.
     */
    private void requireImageNotUsedElsewhere(WeeklyReportImage img, WeeklyReport own) {
        Long team = own.getTeamId() != null ? own.getTeamId() : img.getTeamId();
        if (team == null || img.getId() == null) return;
        String since = imageRefSince(img.getCreatedAt());
        String pattern = "%" + IMAGE_PATH + img.getId() + "%";
        List<Map<String, Object>> usedBy = new ArrayList<>();
        boolean more = false;
        boolean complete = false;
        long after = 0L;
        for (int page = 0; page < IMAGE_REF_MAX_PAGES && !complete; page++) {
            List<Object[]> rows = reportRepo.findImageReferenceCandidates(team, own.getId(), after, since, pattern,
                    org.springframework.data.domain.PageRequest.of(0, IMAGE_REF_PAGE));
            if (rows.size() < IMAGE_REF_PAGE) complete = true;
            for (Object[] row : rows) {
                after = ((Number) row[0]).longValue();
                if (!referencesImage(row[2] == null ? null : row[2].toString(), img.getId())) continue;
                if (usedBy.size() >= IMAGE_REF_SHOWN) { more = true; continue; }
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("report_id", after);
                ref.put("week_label", row[1]);
                usedBy.add(ref);
            }
            if (more) break;
        }
        if (!usedBy.isEmpty()) {
            if (!complete) more = true;   // taranmayan aday kaldı: liste alt sınır
            StringBuilder weeks = new StringBuilder();
            for (Map<String, Object> ref : usedBy) {
                if (!weeks.isEmpty()) weeks.append(", ");
                Object label = ref.get("week_label");
                weeks.append(label == null || label.toString().isBlank() ? "#" + ref.get("report_id") : label);
            }
            String tail = more ? com.sitemonitor.util.Msg.t(" ve diğerleri", " and others") : "";
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("used_by", usedBy);
            extra.put("used_more", more);
            throw new com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException(IMAGE_IN_USE,
                    com.sitemonitor.util.Msg.t(
                            "Bu görsel başka bir haftalık raporda da kullanılıyor (" + weeks + tail + ") — silinirse orada"
                                    + " kırık görünür. Görseli yalnız bu rapordan çıkarmak için metindeki bağlantısını silip"
                                    + " kaydetmeniz yeterli.",
                            "This image is also used in another weekly report (" + weeks + tail + ") — deleting it would"
                                    + " break it there. To remove it from this report only, delete its link from the text"
                                    + " and save."),
                    extra);
        }
        if (!complete) {
            log.warn("Haftalık rapor görseli silinmedi: başka raporlarda kullanımı {} adayda denetlenemedi (image={}, team={})",
                    IMAGE_REF_PAGE * IMAGE_REF_MAX_PAGES, img.getId(), team);
            throw new com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException(IMAGE_USE_UNKNOWN,
                    com.sitemonitor.util.Msg.t(
                            "Görselin başka raporlarda kullanılıp kullanılmadığı denetlenemedi; güvenlik için silinmedi."
                                    + " Görseli bu rapordan çıkarmak için metindeki bağlantısını silip kaydetmeniz yeterli.",
                            "Could not check whether the image is used in other reports; it was not deleted for safety."
                                    + " To remove it from this report, delete its link from the text and save."));
        }
    }

    /** Görselin yüklenme anı eksi pod saat payı; okunamazsa "" (alt sınır yok — her rapor aday). */
    static String imageRefSince(String createdAt) {
        if (createdAt == null || createdAt.isBlank()) return "";
        try {
            java.time.LocalDateTime t = java.time.LocalDateTime.parse(createdAt.trim().length() >= 19
                    ? createdAt.trim().substring(0, 19) : createdAt.trim());
            return ISO.format(t.minusSeconds(IMAGE_REF_SLACK_SECONDS).toInstant(ZoneOffset.UTC));
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** Raporu görselleriyle birlikte siler. Silme yetkisi = düzenleme yetkisi:
     *  ADMIN her raporu; USER/TEAM_ADMIN kendi takımının pencere içi
     *  DRAFT/REJECTED raporunu siler. Silinen rapor audit için döner. */
    @Transactional
    public WeeklyReport delete(Long id, Actor actor) {
        WeeklyReport r = get(id, actor);
        requireCanDelete(r, actor);
        imageRepo.deleteByReportId(id);
        mailRepo.deleteByReportId(id);
        if (commentRepo != null) commentRepo.deleteByReportId(id);
        reportRepo.delete(r);
        log.info("Haftalık rapor silindi: id={} team={} week={} by={}",
                id, r.getTeamId(), r.getWeekLabel(), actor.display());
        return r;
    }

    // ── Mail gönderim geçmişi ────────────────────────────────────────────────

    /**
     * E-posta onay / iade bağlantısının belirteci (2026-10-22, WR-1). PO postası {@code …/approve-link?token=…} taşır;
     * gönderim geçmişi ({@code GET /{id}/mails}) bu gövdeyi raporu okuyabilen HERKESE (USER, AUDIT) döndürüyordu — belirteç
     * oturumsuz onay yetkisidir, PO olmayan biri geçmişten alıp raporu "PO adına" onaylayabiliyordu. Belirteç kayda
     * yazılmadan ÖNCE ve geçmiş okunurken (eski satırlar) maskelenir; giden posta DEĞİŞMEZ. Desen doğrusaldır (sabit önek +
     * tek karakter sınıfı; geri izleme yok).
     */
    private static final Pattern APPROVAL_TOKEN_IN_URL =
            Pattern.compile("((?:approve|reject)-link(?:/confirm|/reject)?\\?token=)[A-Za-z0-9_%\\-]+");
    static final String REDACTED_TOKEN = "•••";

    /** Gövdedeki onay / iade bağlantısı belirteçlerini maskeler; null → null. */
    static String redactApprovalTokens(String html) {
        if (html == null || html.indexOf("-link") < 0) return html;
        return APPROVAL_TOKEN_IN_URL.matcher(html).replaceAll("$1" + REDACTED_TOKEN);
    }

    /** Her gönderim DENEMESİNİ kaydeder — kayıt hatası mail akışını bozmaz. */
    private void recordMail(WeeklyReport r, String type, List<String> to, List<String> cc,
                            String subject, String html, String status, Actor actor) {
        try {
            WeeklyReportMail m = new WeeklyReportMail();
            m.setReportId(r.getId());
            m.setMailType(type);
            m.setFromAddress(emailService.fromAddress());
            m.setToAddresses(to != null ? String.join(", ", to) : "");
            m.setCcAddresses(cc != null && !cc.isEmpty() ? String.join(", ", cc) : null);
            m.setSubject(subject);
            // Onay belirteci geçmişe YAZILMAZ (WR-1) — posta zaten gönderildi, kayıt yalnız "ne gitti" izidir.
            m.setBodyHtml(redactApprovalTokens(html));
            m.setStatus(status != null ? status : "UNKNOWN");
            m.setCreatedBy(actor.display());
            m.setCreatedAt(now());
            mailRepo.save(m);
        } catch (Exception e) {
            log.warn("Mail gönderim kaydı yazılamadı: report={} type={} err={}",
                    r.getId(), type, e.getMessage());
        }
    }

    /** Raporun gönderim geçmişi (yeni → eski). Body'deki cid referansları UI
     *  iframe'inin görselleri oturumla yükleyebilmesi için /api'ye çevrilir.
     *  Onay / iade belirteci MASKELENİR (WR-1): bu düzeltmeden önce yazılmış satırlar belirteci hâlâ taşıyabilir.
     *  Satırlar yeni nesneye kopyalanır — okunan varlık hiçbir işlemde değiştirilmez (geçmiş kaydı asla yeniden yazılmaz). */
    public List<WeeklyReportMail> mails(Long reportId, Actor actor) {
        get(reportId, actor); // okuma yetkisi kontrolü
        List<WeeklyReportMail> list = mailRepo.findByReportIdOrderByIdDesc(reportId);
        List<WeeklyReportMail> out = new ArrayList<>(list.size());
        for (WeeklyReportMail src : list) {
            WeeklyReportMail m = new WeeklyReportMail();
            m.setId(src.getId());
            m.setReportId(src.getReportId());
            m.setMailType(src.getMailType());
            m.setFromAddress(src.getFromAddress());
            m.setToAddresses(src.getToAddresses());
            m.setCcAddresses(src.getCcAddresses());
            m.setSubject(src.getSubject());
            m.setStatus(src.getStatus());
            m.setCreatedBy(src.getCreatedBy());
            m.setCreatedAt(src.getCreatedAt());
            String body = src.getBodyHtml();
            if (body != null) {
                body = redactApprovalTokens(body).replaceAll("cid:img(\\d+)", "/api/weekly-reports/images/$1");
            }
            m.setBodyHtml(body);
            out.add(m);
        }
        return out;
    }

    /** Liste rozetleri: rapor başına EN SON gönderim kaydının status'u. */
    public Map<Long, String> lastMailStatuses(List<Long> reportIds) {
        if (reportIds == null || reportIds.isEmpty()) return Map.of();
        Map<Long, WeeklyReportMail> latest = new HashMap<>();
        for (WeeklyReportMail m : mailRepo.findByReportIdIn(reportIds)) {
            WeeklyReportMail cur = latest.get(m.getReportId());
            if (cur == null || m.getId() > cur.getId()) latest.put(m.getReportId(), m);
        }
        Map<Long, String> out = new HashMap<>();
        latest.forEach((reportId, m) -> out.put(reportId, m.getStatus()));
        return out;
    }

    /** Mail görsellerinin DOĞAL genişliği (cid id → px). Bölüm sınırı (taşma
     *  kontrolü) builder'da konuma göre uygulanır; format okunamazsa (ör. webp)
     *  girilmez, builder bölüm tavanını fallback kullanır. */
    private Map<Long, Integer> imageDisplayWidths(List<EmailNotificationService.InlineImage> images) {
        Map<Long, Integer> widths = new LinkedHashMap<>();
        for (EmailNotificationService.InlineImage img : images) {
            try {
                BufferedImage bi = ImageIO.read(new ByteArrayInputStream(img.data()));
                if (bi != null) {
                    widths.put(Long.parseLong(img.cid().substring("img".length())), bi.getWidth());
                }
            } catch (Exception e) {
                log.debug("Görsel boyutu okunamadı: cid={} err={}", img.cid(), e.getMessage());
            }
        }
        return widths;
    }

    /** Onay mailindeki cid:img{id} referansları için raporun markdown'ında
     *  GERÇEKTEN kullanılan görselleri toplar. */
    private List<EmailNotificationService.InlineImage> collectInlineImages(WeeklyReport r) {
        Set<Long> referenced = new LinkedHashSet<>();
        Matcher m = IMAGE_REF.matcher(r.getContentJson() != null ? r.getContentJson() : "");
        while (m.find()) referenced.add(Long.parseLong(m.group(1)));
        List<EmailNotificationService.InlineImage> result = new ArrayList<>();
        for (WeeklyReportImage img : imageRepo.findByReportIdOrderByIdAsc(r.getId())) {
            if (referenced.contains(img.getId())) {
                result.add(new EmailNotificationService.InlineImage(
                        "img" + img.getId(), img.getData(), img.getContentType()));
            }
        }
        return result;
    }

    // ── Yetkiler / doğrulama ─────────────────────────────────────────────────

    private void requireCanRead(WeeklyReport r, Actor a) {
        requireFeature(r.getTeamId(), a);   // modül o takımda kapalıysa ADMIN rolü dışında kimse okuyamaz (2026-09-25)
        if (a.isAdmin() || a.isAudit()) return;
        if (!Objects.equals(a.teamId(), r.getTeamId())) {
            throw new SecurityException("Bu rapora erişim yetkiniz yok");
        }
    }

    /** Düzenleme/silme yetkisi: ADMIN sınırsız (durum + hafta); diğerleri
     *  kendi takımının DRAFT/REJECTED raporunu yalnız mevcut + önceki ISO
     *  haftasında değiştirebilir. */
    private void requireCanModify(WeeklyReport r, Actor a) {
        requireCanModify(r, a, true);
    }

    /**
     * @param allowGrace true → iade süresi de sayılır (P4: iade edilen rapor, pencere dışına düşse de iadeden sonraki N gün
     *                   takımca düzeltilir); false → yalnız hafta penceresi (silme — iade süresi silmeyi açmaz).
     */
    private void requireCanModify(WeeklyReport r, Actor a, boolean allowGrace) {
        if (a.isAdmin()) return;
        if (a.isAudit()) throw new SecurityException(com.sitemonitor.util.Msg.t(
                "AUDIT rolü rapor düzenleyemez", "The AUDIT role cannot edit reports"));
        if (!Objects.equals(a.teamId(), r.getTeamId())) {
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Başka takımın raporu düzenlenemez", "Another team's report cannot be edited"));
        }
        boolean timeOk = allowGrace
                ? WeeklyReportEditRule.timeAllows(r.getReportYear(), r.getWeekNo(), graceStamp(r), rejectedEditDays(), Instant.now())
                : r.getReportYear() != null && r.getWeekNo() != null && inEditWindow(r.getReportYear(), r.getWeekNo());
        if (!timeOk) {
            throw new SecurityException(editWindowMessage(allowGrace));
        }
        requireStatus(r, "DRAFT", "REJECTED");
    }

    /** Düzenleme penceresi metni — Türkçe ilk cümle önceki sürümle aynı; iade süresi açıksa ona da değinir. */
    private String editWindowMessage(boolean allowGrace) {
        int days = allowGrace ? rejectedEditDays() : 0;
        if (days > 0) {
            return com.sitemonitor.util.Msg.t(
                    "Yalnızca içinde bulunulan ve bir önceki haftanın raporları düzenlenebilir (iade edilen rapor iadeden sonraki "
                            + days + " gün içinde de düzeltilebilir). Bu rapor için bir global yöneticiden yardım isteyin.",
                    "Only the reports of the current and the previous week can be edited (a returned report can also be fixed within "
                            + days + " days after it was returned). Ask a global administrator for help with this report.");
        }
        return com.sitemonitor.util.Msg.t(
                "Yalnızca içinde bulunulan ve bir önceki haftanın raporları düzenlenebilir",
                "Only the reports of the current and the previous week can be edited");
    }

    /** Rapor haftası, içinde bulunulan veya bir önceki ISO haftası mı?
     *  weekBasedYear kullanılır — yıl sınırında (1 Ocak / 53. hafta) doğru çalışır. Kural {@link WeeklyReportEditRule}'da. */
    static boolean inEditWindow(int reportYear, int weekNo) {
        return WeeklyReportEditRule.inEditWindow(reportYear, weekNo, today());
    }

    private void requireCanApprove(WeeklyReport r, Actor a) {
        if (canApprove(r, a)) return;
        throw new SecurityException(com.sitemonitor.util.Msg.t(
                "Onay yetkisi yok — takımın PO'su, TEAM_ADMIN'i veya ADMIN gerekir",
                "No approval permission — the team's PO, its TEAM_ADMIN or an ADMIN is required"));
    }

    /**
     * Onaydan geri çekme yetkisi (P3): global yönetici her rapor; diğerleri kendi takımının raporu ve zaman kuralı (hafta
     * penceresi — {@link AccessView#canWithdraw} ile aynı kural). İade süresi onay bekleyen raporu AÇMAZ (D3: iade son karar
     * değil — rapor yeniden gönderilmiş). AUDIT asla.
     */
    private void requireCanWithdraw(WeeklyReport r, Actor a) {
        if (a.isAdmin()) return;
        if (a.isAudit()) throw new SecurityException(com.sitemonitor.util.Msg.t(
                "AUDIT rolü raporu onaydan geri çekemez", "The AUDIT role cannot withdraw a report from approval"));
        if (!Objects.equals(a.teamId(), r.getTeamId())) {
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Başka takımın raporu onaydan geri çekilemez", "Another team's report cannot be withdrawn from approval"));
        }
        if (!WeeklyReportEditRule.timeAllows(r.getReportYear(), r.getWeekNo(), graceStamp(r), rejectedEditDays(), Instant.now())) {
            throw new SecurityException(editWindowMessage(graceStamp(r) != null));
        }
    }

    /**
     * Silme yetkisi düzenlemeden DAR: salt USER rolü (orgRole=PO dahil — PO'nun systemRole'ü
     * USER'dır) raporu silemez. Yalnız ADMIN ya da takımın TEAM_ADMIN'i siler. Oluşturma/düzenleme
     * USER'a açık kalır; PO onaylamaya devam eder. Role ek olarak takım kapsamı + düzenleme
     * penceresi + DRAFT/REJECTED durumu (requireCanModify) korunur — APPROVED rapor yalnız ADMIN'de.
     */
    private void requireCanDelete(WeeklyReport r, Actor a) {
        if (!a.isAdmin() && !a.isTeamAdmin()) {
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Rapor silme yetkisi yok — ADMIN veya takımın TEAM_ADMIN'i gerekir",
                    "No permission to delete the report — an ADMIN or the team's TEAM_ADMIN is required"));
        }
        requireCanModify(r, a, false);   // iade süresi silmeyi açmaz (P4)
    }

    /** Aktör, verilen takımın yöneticisi mi? = takımın TEAM_ADMIN'i ya da orgRole=PO'su.
     *  (PO'nun systemRole'ü USER'dır; orgRole DB'den okunur — session'da yok.) Onay yetkisinde
     *  kullanılır; silme bilinçli olarak PO'yu kapsamaz (yalnız ADMIN/TEAM_ADMIN siler). */
    private boolean isTeamManager(Long teamId, Actor a) {
        // Onay yetkisi = (aynı takım) VE (weekly_reports.approve matris izni VEYA orgRole=PO).
        // Matris izni systemRole'e göre (TEAM_ADMIN varsayılan=true); PO ise systemRole=USER
        // olduğundan bilinçli özel durum (orgRole DB'den). Takım eşleşmesi her iki yolda da şart.
        if (!Objects.equals(a.teamId(), teamId)) return false;
        if (permissionService.allows(a.systemRole(), "weekly_reports.approve", "execute")) return true;
        if (a.userId() != null) {
            // YALNIZ org rolü okunur (inceleme O2) — fotoğraflı tam kullanıcı satırı değil (bildirim kutusu yoklaması da buradan)
            List<String> roles = userRepo.findOrgRoleById(a.userId());
            return roles != null && !roles.isEmpty() && "PO".equals(roles.get(0));
        }
        return false;
    }

    private void requireStatus(WeeklyReport r, String... allowed) {
        for (String s : allowed) {
            if (s.equals(r.getStatus())) return;
        }
        throw new IllegalStateException("Geçersiz durum: " + r.getStatus()
                + " (beklenen: " + String.join("/", allowed) + ")");
    }

    private List<String> resolvePoEmails(Long teamId) {
        return poRecipients(teamId).stream().map(Recipient::email).toList();
    }

    /**
     * PO postasının alıcıları — gönderim ({@link #resolvePoEmails}) ve önizleme ({@link #recipients}) ORTAK kuralı: takımın PO
     * kontakları (pasif kullanıcıya bağlı olanlar hariç, e-postalı); yoksa org rolü PO olan aktif kullanıcılar.
     */
    private List<Recipient> poRecipients(Long teamId) {
        List<Recipient> out = new ArrayList<>();
        for (EscalationContact c : reachable(contactRepo.findByTeamIdAndRoleAndActiveTrue(teamId, "PO"), "haftalık rapor PO takım " + teamId)) {
            if (c.getEmail() == null || c.getEmail().isBlank()) continue;
            out.add(new Recipient(c.getName(), c.getEmail().trim()));
        }
        if (!out.isEmpty()) return out;
        // Fallback: orgRole=PO kullanıcıların email'leri — DAR satırlar (inceleme D10: fotoğraflı varlık okunmaz)
        for (Object[] row : userRepo.findActivePoRecipientRows(teamId,
                org.springframework.data.domain.PageRequest.of(0, PO_RECIPIENT_ROWS_MAX))) {
            String email = str(row, 4);
            if (email == null || email.isBlank()) continue;
            out.add(new Recipient(personName(str(row, 1), str(row, 2), str(row, 3), str(row, 0)), email.trim()));
        }
        return out;
    }

    String validateAndNormalizeContent(String contentJson) {
        if (contentJson == null || contentJson.isBlank()) {
            throw new IllegalArgumentException("İçerik boş olamaz");
        }
        if (contentJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_CONTENT_BYTES) {
            throw new IllegalArgumentException("İçerik çok büyük (limit 200KB) — görselleri yükleme "
                    + "butonuyla ekleyin, base64 gömmeyin");
        }
        try {
            JsonNode root = objectMapper.readTree(contentJson);
            // Madde 1 Toplam türetilir — istemci ne gönderirse göndersin sunucu yeniden hesaplar
            if (root.path("item1").isObject()) {
                ObjectNode i1 = (ObjectNode) root.path("item1");
                int total = 0;
                for (String k : List.of("urgent", "high", "medium", "low")) {
                    total += i1.path(k).asInt(0);
                }
                i1.put("total", total);
                // Durum dağılımı (2026-09-27): varsa dört anahtara indirgenir, negatif/bozuk → 0, tavan STATUS_COUNT_MAX
                if (i1.has("status_counts")) putStatusCounts(i1, statusCounts(i1));
            }
            JsonNode channels = root.path("item4").path("channels");
            if (channels.isArray()) {
                if (channels.size() > MAX_CHANNELS) {
                    throw new IllegalArgumentException("En fazla " + MAX_CHANNELS + " kanal eklenebilir");
                }
                for (JsonNode ch : channels) {
                    if (ch.path("name").asText("").isBlank()) {
                        throw new IllegalArgumentException("Kanal adı boş olamaz");
                    }
                }
            }
            return objectMapper.writeValueAsString(root);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Geçersiz içerik JSON'ı: " + e.getMessage());
        }
    }

    /** ISO hafta etiketi: "2026-W28 (6–12 Temmuz 2026)" — Pzt–Paz (tam hafta) aralığı. */
    public static String computeWeekLabel(int year, int weekNo) {
        LocalDate monday = LocalDate.of(year, 1, 4)
                .with(WeekFields.ISO.weekOfWeekBasedYear(), weekNo)
                .with(DayOfWeek.MONDAY);
        LocalDate sunday = monday.plusDays(6);
        String[] months = {"Ocak", "Şubat", "Mart", "Nisan", "Mayıs", "Haziran",
                           "Temmuz", "Ağustos", "Eylül", "Ekim", "Kasım", "Aralık"};
        String range = monday.getMonthValue() == sunday.getMonthValue()
                ? monday.getDayOfMonth() + "–" + sunday.getDayOfMonth() + " "
                  + months[sunday.getMonthValue() - 1] + " " + sunday.getYear()
                : monday.getDayOfMonth() + " " + months[monday.getMonthValue() - 1]
                  + (monday.getYear() != sunday.getYear() ? " " + monday.getYear() : "") + " – "
                  + sunday.getDayOfMonth() + " " + months[sunday.getMonthValue() - 1] + " " + sunday.getYear();
        return year + "-W" + (weekNo < 10 ? "0" + weekNo : weekNo) + " (" + range + ")";
    }

    /**
     * week_label denormalize cache'i tam-hafta (Pzt–Paz) aralığına geçince eski Pzt–Cum etiketlerini
     * yeniden hesaplayıp DEĞİŞENLERİ kaydeder — mevcut raporlar da yeni gösterime uyar. Idempotent:
     * ilk açılıştan sonra hepsi eşleşir → yazma yok. Başarısızlık raporu engellemez (best-effort).
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void backfillWeekLabels() {
        try {
            int fixed = 0;
            // Dar okuma (2026-12-25): eskiden findAll() her pod açılışında TÜM raporları içerikleriyle (content_json)
            // tek işlemde belleğe alıyordu — açılış ve hazır olma süresi rapor geçmişiyle büyüyordu. Yazım hedefli ve
            // koşullu: yalnız week_label, yalnız farklıysa (iki pod aynı anda açılsa da tek yazım).
            for (Object[] row : reportRepo.findWeekLabelRows()) {
                if (row == null || row.length < 4 || !(row[0] instanceof Number id)
                        || !(row[1] instanceof Number year) || !(row[2] instanceof Number week)) continue;
                String want = computeWeekLabel(year.intValue(), week.intValue());
                if (want.equals(row[3])) continue;
                fixed += reportRepo.updateWeekLabelIfDifferent(id.longValue(), want);
            }
            if (fixed > 0) log.info("Weekly report week_label backfill: {} etiket Pzt–Paz'a güncellendi", fixed);
        } catch (Exception e) {
            log.warn("Weekly report week_label backfill failed: {}", e.getMessage());
        }
    }

    /** Şablon kopyalama: kanal id/ad + takip URL'leri korunur; sayılar
     *  sıfırlanır, notes_md/status_text boşalır. Bozuk JSON → default şablon. */
    /**
     * "Geçen haftadan devam" (2026-09-13): yapı + notlar taşınır, sayılar sıfırlanır. Her dolu not
     * {@code **Geçen haftadan devam (etiket)**} satırıyla açılır — kişi neyin miras olduğunu görsün.
     */
    static String carryTemplate(String prevContentJson, String prevLabel) {
        return carryTemplateCounted(prevContentJson, prevLabel, Set.of()).json();
    }

    /** Taşınan şablon + kaç başka-rapor görselinin metne çevrildiği (inceleme M2). */
    record Carried(String json, int imagesRemoved) { }

    /**
     * {@link #carryTemplate} + başka raporun görselleri (inceleme M2, 2026-11-26): taşınan notlardaki
     * {@code ![alt](/api/weekly-reports/images/<id>)} görseli YALNIZ eski raporundur — onay / müdür postası yalnız raporun
     * KENDİ görsellerini gömer (kırık görsel), eski rapordan silinince bu rapor da kırılırdı. {@code ownIds} dışındaki her
     * rapor görseli "[Görsel kopyalanmadı: <ad>]" metnine döner (ön yüzün {@code weeklyCarry.stripForeignImages} kuralı);
     * sayısı döner. Yeni raporun henüz görseli yoktur ({@code ownIds} boş) — taşınan her rapor görseli metne döner.
     */
    static Carried carryTemplateCounted(String prevContentJson, String prevLabel, Set<Long> ownIds) {
        ObjectMapper om = TEMPLATE_MAPPER;
        try {
            ObjectNode root = (ObjectNode) om.readTree(prevContentJson);
            String head = "**Geçen haftadan devam (" + (prevLabel == null ? "" : prevLabel) + ")**\n\n";
            int[] removed = { 0 };
            ObjectNode i1 = root.withObject("item1");
            for (String k : List.of("total", "urgent", "high", "medium", "low")) i1.put(k, 0);
            resetStatusCounts(i1);   // önem sayılarıyla AYNI kural: yeni haftada sıfırdan (anlık görüntü)
            i1.put("notes_md", carry(i1.path("notes_md").asText(""), head, ownIds, removed));
            ObjectNode i2 = root.withObject("item2");
            for (String k : List.of("open_incidents", "problem_records", "postmortems")) i2.put(k, 0);
            i2.put("notes_md", carry(i2.path("notes_md").asText(""), head, ownIds, removed));
            ObjectNode i3 = root.withObject("item3");
            i3.put("notes_md", carry(i3.path("notes_md").asText(""), head, ownIds, removed));
            JsonNode channels = root.path("item4").path("channels");
            if (channels.isArray()) {
                for (JsonNode ch : channels) {
                    if (ch instanceof ObjectNode chObj) {
                        chObj.put("notes_md", carry(chObj.path("notes_md").asText(""), head, ownIds, removed));
                    }
                }
            }
            return new Carried(om.writeValueAsString(root), removed[0]);
        } catch (Exception e) {
            return new Carried(resetTemplate(prevContentJson), 0);
        }
    }

    private static String carry(String notes, String head, Set<Long> ownIds, int[] removed) {
        if (notes == null || notes.isBlank()) return "";
        Stripped s = stripForeignImages(notes, ownIds, WeeklyReportService::imageNotCopiedText);
        removed[0] += s.removed();
        String text = s.text();
        return text.startsWith("**Geçen haftadan devam") ? text : head + text;
    }

    /** Rapor görseli yolu (düzenleyicinin yüklemede eklediği biçim; ön yüz {@code weeklyCarry.IMAGE_PATH} ile aynı). */
    static final String IMAGE_PATH = "/api/weekly-reports/images/";
    /** Bir görselin alt metni / adres bölümü bu kadar karakteri geçemez (tarama sınırlı kalsın — ön yüzle aynı). */
    static final int MAX_IMAGE_ALT = 500;
    static final int MAX_IMAGE_URL = 2000;
    /** Metin başına incelenen görsel adayı tavanı (ön yüzle aynı); sonrası olduğu gibi kalır. */
    static final int MAX_IMAGE_REFS = 10_000;

    record Stripped(String text, int removed) { }

    /** Taşınmayan görselin yerine yazılan metin (Türkçe / İngilizce — isteğin diline göre). */
    static String imageNotCopiedText(String alt) {
        String name = alt == null || alt.isBlank()
                ? com.sitemonitor.util.Msg.t("Adsız görsel", "Untitled image") : alt.trim();
        return com.sitemonitor.util.Msg.t("[Görsel kopyalanmadı: " + name + "]", "[Image not copied: " + name + "]");
    }

    /**
     * Başka raporun görsel bağlantılarını metinden çıkarır — ön yüzün {@code weeklyCarry.stripForeignImages} kuralının
     * BİREBİR karşılığı: {@code ![alt](…/api/weekly-reports/images/<id>…)} görseli, {@code ownIds} içinde değilse
     * {@code placeholder(alt)} metni olur; {@code ownIds} null ise her rapor görseli başkasınındır. Doğrusal tarama (düzenli
     * ifade yok): her aday için alt metin ≤ {@value #MAX_IMAGE_ALT}, adres ≤ {@value #MAX_IMAGE_URL} karakter ileri okunur;
     * en çok {@value #MAX_IMAGE_REFS} aday; satır sonu bir adayı bitirir; kimlik ≤ 18 rakam.
     */
    static Stripped stripForeignImages(String md, Set<Long> ownIds, java.util.function.Function<String, String> placeholder) {
        String s = md == null ? "" : md;
        if (!s.contains(IMAGE_PATH)) return new Stripped(s, 0);
        StringBuilder out = new StringBuilder();
        int copied = 0, from = 0, removed = 0;
        for (int n = 0; n < MAX_IMAGE_REFS; n++) {
            int bang = s.indexOf("![", from);
            if (bang < 0) break;
            int j = bang + 2;
            int altEnd = Math.min(s.length(), j + MAX_IMAGE_ALT);
            while (j < altEnd && s.charAt(j) != ']' && s.charAt(j) != '\n') j++;
            if (j >= altEnd || s.charAt(j) != ']' || j + 1 >= s.length() || s.charAt(j + 1) != '(') { from = bang + 2; continue; }
            int k = j + 2;
            int urlEnd = Math.min(s.length(), k + MAX_IMAGE_URL);
            while (k < urlEnd && s.charAt(k) != ')' && s.charAt(k) != '\n') k++;
            if (k >= urlEnd || s.charAt(k) != ')') { from = bang + 2; continue; }
            String target = s.substring(j + 2, k);
            int p = target.indexOf(IMAGE_PATH);
            if (p < 0) { from = k + 1; continue; }
            int q = p + IMAGE_PATH.length();
            int digitsStart = q;
            while (q < target.length() && q - digitsStart < 18 && target.charAt(q) >= '0' && target.charAt(q) <= '9') q++;
            if (q == digitsStart) { from = k + 1; continue; }
            long id = Long.parseLong(target.substring(digitsStart, q));
            if (ownIds != null && ownIds.contains(id)) { from = k + 1; continue; }
            out.append(s, copied, bang).append(placeholder.apply(s.substring(bang + 2, j).trim()));
            removed++;
            copied = k + 1;
            from = k + 1;
        }
        if (removed == 0) return new Stripped(s, 0);
        out.append(s, copied, s.length());
        return new Stripped(out.toString(), removed);
    }

    /**
     * Metin {@code imageId} kimlikli rapor görseline bağlantı veriyor mu (yolun ardından rakam gelmez — 12 ≠ 123)? Doğrusal;
     * görsel silme denetiminin (inceleme M2) LIKE adayını doğrular.
     */
    static boolean referencesImage(String content, long imageId) {
        if (content == null) return false;
        String needle = IMAGE_PATH + imageId;
        int from = 0;
        for (int n = 0; n < MAX_IMAGE_REFS; n++) {
            int at = content.indexOf(needle, from);
            if (at < 0) return false;
            int end = at + needle.length();
            if (end >= content.length() || content.charAt(end) < '0' || content.charAt(end) > '9') return true;
            from = end;
        }
        return false;
    }

    /**
     * Bir önceki hafta raporu (aynı takım; yıl sınırını da geçer) — detaydaki Δ rozetleri ve
     * "geçen haftanın notu" paneli için. Yoksa null.
     */
    public WeeklyReport previous(WeeklyReport r) {
        int y = r.getReportYear(), w = r.getWeekNo();
        if (w > 1) return reportRepo.findByTeamIdAndReportYearAndWeekNo(r.getTeamId(), y, w - 1).orElse(null);
        int lastWeekPrevYear = (int) LocalDate.of(y - 1, 12, 28).get(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear());
        return reportRepo.findByTeamIdAndReportYearAndWeekNo(r.getTeamId(), y - 1, lastWeekPrevYear).orElse(null);
    }

    /**
     * "Bu hafta" şeridi (2026-09-13): aktörün kapsamındaki her takım için içinde bulunulan ISO haftanın rapor
     * durumu + son giriş zamanı. Admin/AUDIT: rapor beklenen tüm takımlar (completion ile aynı küme);
     * diğerleri: kendi takımı. {@code due_at} UTC ISO (istemci geri sayımı buradan), {@code is_past} sunucuda.
     */
    public Map<String, Object> thisWeek(Actor actor) {
        LocalDate today = today();
        int isoYear = today.get(java.time.temporal.WeekFields.ISO.weekBasedYear());
        int week = today.get(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear());
        WeeklyReportDeadline d = WeeklyReportDeadline.resolve(appSettings);
        // Haftanın son giriş anı: bu ISO haftanın ilgili günü + saati (IST)
        LocalDate monday = today.with(java.time.temporal.WeekFields.ISO.dayOfWeek(), 1);
        java.time.ZonedDateTime due = monday.plusDays(d.day().getValue() - 1).atTime(d.time()).atZone(IST);
        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(IST);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("year", isoYear); out.put("week", week); out.put("week_label", computeWeekLabel(isoYear, week));
        out.put("due_at", ISO.format(due.withZoneSameInstant(ZoneOffset.UTC)));
        out.put("is_past", nowIst.isAfter(due));
        out.put("deadline_day", d.dayCode()); out.put("deadline_time", d.timeText());
        List<Map<String, Object>> teams = new java.util.ArrayList<>();
        List<Team> scope;
        if (actor.isAdmin() || actor.isAudit()) {
            scope = teamRepo.findByActiveTrueOrderByNameAsc().stream()
                    .filter(t -> Boolean.TRUE.equals(t.getWeeklyReportsEnabled()))
                    .filter(t -> Boolean.TRUE.equals(t.getWeeklyReminderEnabled())).toList();
        } else if (actor.teamId() != null) {
            scope = teamRepo.findById(actor.teamId())
                    .filter(t -> Boolean.TRUE.equals(t.getWeeklyReportsEnabled())).map(List::of).orElse(List.of());
        } else {
            scope = List.of();
        }
        // Önceki ISO hafta (2026-12-25, P-B incelemesi): Kişisel Panom kutusu "geçen hafta"yı da gösterir — tam liste yerine
        // ikisi TEK dar okumada (içerik JSON'u okunmaz). Yıl sınırı: önceki haftanın pazartesisinin ISO yılı / haftası.
        int[] pw = previousIsoWeekOf(today);
        int prevYear = pw[0], prevWeek = pw[1];
        out.put("prev_year", prevYear); out.put("prev_week", prevWeek);
        Map<String, Object[]> rows = weekStripRows(scope, isoYear, week, prevYear, prevWeek);
        for (Team t : scope) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("team_id", t.getId()); m.put("team_name", t.getName());
            Object[] r = rows.get(t.getId() + "|" + isoYear + "|" + week);
            m.put("status", r == null ? "MISSING" : r[4]);
            m.put("report_id", r == null ? null : r[3]);
            m.put("updated_at", r == null ? null : r[5]);
            m.put("sent_at", r == null ? null : r[6]);   // APPROVED + gönderildi → şeritte "Gönderildi"
            m.put("who", stripWho(r));
            Object[] p = rows.get(t.getId() + "|" + prevYear + "|" + prevWeek);
            Map<String, Object> prev = new java.util.LinkedHashMap<>();
            prev.put("status", p == null ? "MISSING" : p[4]);
            prev.put("report_id", p == null ? null : p[3]);
            prev.put("sent_at", p == null ? null : p[6]);
            prev.put("who", stripWho(p));
            m.put("prev", prev);
            teams.add(m);
        }
        out.put("teams", teams);
        return out;
    }

    /** {@code day}'in içinde olduğu ISO haftanın BİR ÖNCEKİ haftası {@code [ISO yılı, hafta]} (yıl sınırı dahil). */
    static int[] previousIsoWeekOf(LocalDate day) {
        LocalDate prevMonday = day.with(java.time.temporal.WeekFields.ISO.dayOfWeek(), 1).minusDays(7);
        return new int[]{ prevMonday.get(java.time.temporal.WeekFields.ISO.weekBasedYear()),
                prevMonday.get(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear()) };
    }

    /** Şerit satırları {@code "takım|yıl|hafta" → [teamId, reportYear, weekNo, id, status, updatedAt, sentAt, submittedBy,
     *  approvedBy, updatedBy, createdBy]} — 500'lük dilimler; okuma hatası çağırana yükselir (uç "okunamadı" der). */
    private Map<String, Object[]> weekStripRows(List<Team> scope, int y1, int w1, int y2, int w2) {
        Map<String, Object[]> out = new java.util.HashMap<>();
        List<Long> ids = scope.stream().map(Team::getId).filter(java.util.Objects::nonNull).distinct().toList();
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
            List<Object[]> found = reportRepo.findWeekStripRows(chunk, y1, w1, y2, w2);
            if (found == null) continue;
            for (Object[] r : found) {
                if (r == null || r.length < 11 || r[0] == null) continue;
                out.put(r[0] + "|" + r[1] + "|" + r[2], r);
            }
        }
        return out;
    }

    /**
     * Raporu kimin ilerlettiği (görünen ad) — şerit satırından: onaylı → onaylayan (yoksa gönderen), onay bekleyen →
     * gönderen, diğerleri → son düzenleyen (yoksa oluşturan); boş → null. İstemcinin eski {@code weeklyWho} kuralı.
     */
    static String stripWho(Object[] r) {
        if (r == null || r.length < 11) return null;
        String status = r[4] == null ? null : String.valueOf(r[4]);
        Object pick = "APPROVED".equals(status) ? firstNonBlank(r[8], r[7])
                : "PENDING_APPROVAL".equals(status) ? firstNonBlank(r[7])
                : firstNonBlank(r[9], r[10]);
        if (pick == null) pick = firstNonBlank(r[9], r[10]);
        return pick == null ? null : String.valueOf(pick).trim();
    }

    private static Object firstNonBlank(Object... values) {
        for (Object v : values) if (v != null && !String.valueOf(v).isBlank()) return v;
        return null;
    }

    // ── Yorum dizisi (2026-09-13, ikinci tur) ─────────────────────────────────

    public static final int COMMENT_MAX = 2000;

    /** Durum geçişi yorumu (SUBMIT/APPROVE/REJECT/REOPEN) — hata durum makinesini durdurmaz. */
    private void systemComment(WeeklyReport r, String kind, Actor actor, String text) {
        if (commentRepo == null || r.getId() == null) return;
        try {
            com.sitemonitor.model.WeeklyReportComment c = new com.sitemonitor.model.WeeklyReportComment();
            c.setReportId(r.getId()); c.setKind(kind); c.setAuthor(actor.display()); c.setAuthorId(actor.userId());
            c.setText(text); c.setCreatedAt(now());
            commentRepo.save(c);
        } catch (Exception e) {
            log.warn("Haftalık rapor sistem yorumu yazılamadı (id={}, kind={}): {}", r.getId(), kind, e.toString());
        }
    }

    /** Raporu görebilen herkes yorumları görür (get ile aynı kapı). */
    public List<com.sitemonitor.model.WeeklyReportComment> comments(Long id, Actor actor) {
        get(id, actor);
        return commentRepo == null ? List.of() : commentRepo.findByReportIdOrderByCreatedAtAsc(id);
    }

    /** Serbest yorum: raporu görebilen (AUDIT hariç) herkes; 1–2000 karakter. */
    public com.sitemonitor.model.WeeklyReportComment addComment(Long id, String text, Actor actor) {
        WeeklyReport r = get(id, actor);
        if (actor.isAudit()) throw new SecurityException("Denetçi yorum yazamaz");
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) throw new IllegalArgumentException("Yorum boş olamaz");
        if (t.length() > COMMENT_MAX) throw new IllegalArgumentException("Yorum en çok " + COMMENT_MAX + " karakter");
        if (commentRepo == null) throw new IllegalStateException("Yorum deposu yok");
        com.sitemonitor.model.WeeklyReportComment c = new com.sitemonitor.model.WeeklyReportComment();
        c.setReportId(r.getId()); c.setKind("COMMENT"); c.setAuthor(actor.display()); c.setAuthorId(actor.userId());
        c.setText(t); c.setCreatedAt(now());
        return commentRepo.save(c);
    }

    /** Liste rozeti: rapor → yorum sayısı. */
    public Map<Long, Long> commentCounts(Collection<Long> ids) {
        Map<Long, Long> out = new java.util.HashMap<>();
        if (commentRepo == null || ids == null || ids.isEmpty()) return out;
        for (Object[] row : commentRepo.countByReportIds(ids)) out.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
        return out;
    }

    // ── Takım kanal şablonu (2026-09-13, ikinci tur) ──────────────────────────

    /** Takımın kanal şablonu (JSON dizi) varsa onunla, yoksa varsayılan şablonla başlar. */
    static String templateForTeam(Team team) {
        List<String> names = channelTemplate(team == null ? null : team.getWeeklyChannels());
        if (names.isEmpty()) return DEFAULT_TEMPLATE_JSON;
        try {
            ObjectNode root = (ObjectNode) TEMPLATE_MAPPER.readTree(DEFAULT_TEMPLATE_JSON);
            var arr = TEMPLATE_MAPPER.createArrayNode();
            int i = 1;
            for (String n : names) { ObjectNode ch = TEMPLATE_MAPPER.createObjectNode(); ch.put("id", "c-" + i++); ch.put("name", n); ch.put("notes_md", ""); arr.add(ch); }
            root.withObject("item4").set("channels", arr);
            return TEMPLATE_MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            return DEFAULT_TEMPLATE_JSON;
        }
    }

    /** JSON dizi → temiz ad listesi (boşlar atılır, tekil, ≤20 × ≤60 karakter). */
    public static List<String> channelTemplate(String json) {
        List<String> out = new ArrayList<>();
        if (json == null || json.isBlank()) return out;
        try {
            JsonNode n = TEMPLATE_MAPPER.readTree(json);
            if (!n.isArray()) return out;
            for (JsonNode x : n) {
                String v = x.asText("").trim();
                if (v.isEmpty() || out.contains(v)) continue;
                out.add(v.length() > 60 ? v.substring(0, 60) : v);
                if (out.size() >= 20) break;
            }
        } catch (Exception e) { /* bozuk şablon → boş */ }
        return out;
    }

    // ── Hatırlatma görünürlüğü (2026-09-13, ikinci tur) ───────────────────────

    /**
     * Zamanlayıcı her gün 09:00 IST koşar ama yalnız son giriş GÜNÜNDE gönderir → bir sonraki gönderim
     * = son giriş gününün bir sonraki gelişi 09:00. Alıcı özeti: hatırlatması açık / e-postası olmayan /
     * bu hafta zaten girmiş takımlar (reminder servisiyle aynı kurallar).
     */
    public Map<String, Object> reminderStatus(boolean enabled) {
        return reminderStatus(enabled, java.time.ZonedDateTime.now(IST));
    }

    /** Saat enjekte edilebilir (test: Cumartesi → sayaçlar gelecek haftaya bakar). */
    Map<String, Object> reminderStatus(boolean enabled, java.time.ZonedDateTime nowIst) {
        WeeklyReportDeadline d = WeeklyReportDeadline.resolve(appSettings);
        java.time.ZonedDateTime next = nowIst.toLocalDate().atTime(9, 0).atZone(IST);
        while (next.getDayOfWeek() != d.day() || !next.isAfter(nowIst)) next = next.plusDays(1);
        // Sayaçlar SONRAKİ KOŞUNUN haftasına göre (QA ISSUE-002): son giriş günü geçtiyse (Cmt/Paz) koşu gelecek
        // haftadadır; bugünün haftasına bakmak "2 takıma gidecek" gibi yanlış bir sayı gösteriyordu.
        LocalDate runDay = next.toLocalDate();
        int year = runDay.get(java.time.temporal.WeekFields.ISO.weekBasedYear());
        int week = runDay.get(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear());
        int optIn = 0, noEmail = 0, done = 0, will = 0;
        List<Map<String, Object>> teams = new ArrayList<>();
        for (Team t : teamRepo.findByActiveTrueOrderByNameAsc()) {
            if (!Boolean.TRUE.equals(t.getWeeklyReportsEnabled())) continue;   // modül kapalı (2026-09-16)
            if (!Boolean.TRUE.equals(t.getWeeklyReminderEnabled())) continue;
            optIn++;
            boolean hasMail = t.getEmail() != null && !t.getEmail().isBlank();
            String st = reportRepo.findByTeamIdAndReportYearAndWeekNo(t.getId(), year, week).map(WeeklyReport::getStatus).orElse("MISSING");
            boolean isDone = "PENDING_APPROVAL".equals(st) || "APPROVED".equals(st);
            if (!hasMail) noEmail++;
            if (isDone) done++;
            if (hasMail && !isDone) will++;
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("team_id", t.getId()); m.put("team_name", t.getName()); m.put("has_email", hasMail); m.put("done", isDone);
            teams.add(m);
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("deadline_day", d.dayCode()); out.put("deadline_time", d.timeText());
        out.put("next_run_at", ISO.format(next.withZoneSameInstant(ZoneOffset.UTC)));
        out.put("run_week", String.format("%d-W%02d", year, week));
        out.put("opt_in_teams", optIn); out.put("no_email", noEmail); out.put("already_done", done); out.put("will_send", will);
        out.put("teams", teams);
        return out;
    }

    /**
     * Madde 1 durum dağılımını okur: eksik / nesne olmayan / bozuk değer → 0; sayısal metin kabul; negatif → 0;
     * {@link #STATUS_COUNT_MAX} üstü kırpılır. Sıra {@link #STATUS_COUNT_KEYS} (her zaman dört anahtar).
     */
    public static Map<String, Integer> statusCounts(JsonNode item1) {
        Map<String, Integer> out = new java.util.LinkedHashMap<>();
        JsonNode sc = item1 == null ? null : item1.path("status_counts");
        for (String k : STATUS_COUNT_KEYS) {
            int v = 0;
            JsonNode n = sc != null && sc.isObject() ? sc.path(k) : null;
            if (n != null && n.isNumber()) {
                v = n.canConvertToLong() ? (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, n.asLong())) : 0;
            } else if (n != null && n.isTextual()) {
                try { v = Integer.parseInt(n.asText().trim()); } catch (NumberFormatException e) { v = 0; }
            }
            out.put(k, Math.max(0, Math.min(STATUS_COUNT_MAX, v)));
        }
        return out;
    }

    /** Rapor içeriğinden (JSON metni) durum dağılımı — liste/pano özetleri için; bozuk içerik → hepsi 0. */
    public Map<String, Integer> statusCountsOf(String contentJson) {
        if (contentJson == null || contentJson.isBlank()) return statusCounts(null);
        try {
            return statusCounts(objectMapper.readTree(contentJson).path("item1"));
        } catch (Exception e) {
            return statusCounts(null);
        }
    }

    private static void putStatusCounts(ObjectNode i1, Map<String, Integer> counts) {
        ObjectNode sc = i1.putObject("status_counts");
        for (String k : STATUS_COUNT_KEYS) sc.put(k, counts.getOrDefault(k, 0));
    }

    /** Yeni hafta şablonu: dağılım sıfırlanır (önem sayılarıyla aynı kural), eski tekil "Durum" taşınmaz. */
    private static void resetStatusCounts(ObjectNode i1) {
        putStatusCounts(i1, Map.of());
        i1.remove("status_text");
    }

    static String resetTemplate(String prevContentJson) {
        ObjectMapper om = TEMPLATE_MAPPER;
        try {
            ObjectNode root = (ObjectNode) om.readTree(prevContentJson);
            ObjectNode i1 = root.withObject("item1");
            for (String k : List.of("total", "urgent", "high", "medium", "low")) i1.put(k, 0);
            resetStatusCounts(i1);   // eski tekil "Durum" (varsayılan "Çalışılıyor") yerine sıfır dağılım (2026-09-27)
            i1.put("notes_md", "");
            ObjectNode i2 = root.withObject("item2");
            for (String k : List.of("open_incidents", "problem_records", "postmortems")) i2.put(k, 0);
            i2.put("notes_md", "");
            root.withObject("item3").put("notes_md", "");
            JsonNode channels = root.path("item4").path("channels");
            if (channels.isArray()) {
                for (JsonNode ch : channels) {
                    if (ch instanceof ObjectNode chObj) chObj.put("notes_md", "");
                }
            }
            root.put("version", 1);
            return om.writeValueAsString(root);
        } catch (Exception e) {
            return DEFAULT_TEMPLATE_JSON;
        }
    }

    private String now() {
        return ISO.format(Instant.now());
    }
}
