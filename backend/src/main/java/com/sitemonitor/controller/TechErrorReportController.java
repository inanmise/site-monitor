package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.TechErrorChannel;
import com.sitemonitor.model.TechErrorReport;
import com.sitemonitor.model.TechErrorReportImage;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.TechErrorReportImageRepository;
import com.sitemonitor.repository.TechErrorReportRepository;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.report.TechErrorReportPdfWriter;
import com.sitemonitor.service.techerror.TechErrorAnalyticsService;
import com.sitemonitor.service.techerror.TechErrorApprovalService;
import com.sitemonitor.service.techerror.TechErrorPdfInput;
import com.sitemonitor.service.techerror.TechErrorReportSender;
import com.sitemonitor.service.techerror.TechErrorReportService;
import com.sitemonitor.service.techerror.TechErrorVisibilityService;
import com.sitemonitor.service.techerror.TechErrorTemplate;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorValues;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.slf4j.MDC;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.util.*;

/**
 * Kanal teknik hata raporları (2026-10-13, kullanıcı isteği). Bir takımın BİRDEN ÇOK kanalı olur; her kanalın kendi
 * şablonu vardır ve her ay önceki ayın raporu bu şablondan açılıp PDF olarak takımın e-posta adresine gönderilir.
 *
 * <p><b>Kapılar.</b> İzin matrisi: okuma {@code tech_error_reports.read/view}, yazma {@code tech_error_reports.crud/edit}.
 * Kapsam TAKIM belgesidir (izleme verisi değil — erişim paylaşımı ve 7/24 genişlemesi UYGULANMAZ):
 * <ul>
 *   <li>okuma: kurum geneli görüntüleyici (global yönetici / AUDIT), görüş kapsamı, yönetim kapsamı ya da ÜYELİK;</li>
 *   <li>yazma (kanal, şablon, rapor, görsel, gönderim): global yönetici, yönetim kapsamı ya da ÜYELİK;</li>
 *   <li>kanal silme ve gönderilmiş raporu silme: yönetim kapsamı (TEAM_ADMIN / kapsamlı müdür / global yönetici).</li>
 * </ul>
 * Görülemeyen kayıt kimliğiyle istenirse 404 döner (varlığı sızmaz). Satırlar {@code can_edit} / {@code can_delete}
 * taşır — arayüz yazma düğmesini yalnız sunucu kabul edecekse çizer.
 */
@RestController
@RequestMapping("/api/tech-error-reports")
public class TechErrorReportController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TechErrorReportController.class);

    static final String READ = "tech_error_reports.read";
    static final String CRUD = "tech_error_reports.crud";
    /** PO onayı / reddi (2026-10-17, S6): izin GEREKLİ ama yetmez — uç ayrıca takımın aktif PO üyesi olmayı ister. */
    static final String APPROVE = "tech_error_reports.approve";

    private final TechErrorReportService service;
    private final TechErrorReportSender sender;
    private final TeamRepository teams;
    private final PermissionService permissions;
    private final AuditService auditService;

    /** Olay kaydı bağları (2026-11-20): rapor ayrıntısının {@code incident_links}'i ve çıktıdan önce yetişme (yoksa — dilim testleri — atlanır). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.sitemonitor.service.techerror.TechErrorIncidentSyncService incidentLinks;

    /** Değişiklik / sürüm geçmişi (2026-10-14). Yoksa (dilim testleri) geçmiş yazılmaz, okuma uçları boş döner. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.sitemonitor.service.techerror.TechErrorHistoryService history;

    /** PO onayı (2026-10-17, S6). Yoksa (dilim testleri) onay uçları 409 {@code APPROVAL_UNAVAILABLE} döner. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    TechErrorApprovalService approvals;

    /**
     * Takım şablon kütüphanesi (2026-10-18, D17): yeni kanalın şablonu kütüphaneden ({@code library_template_id}). Yoksa
     * (dilim testleri) bu kaynak 400 ile reddedilir; diğer kaynaklar değişmez.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.sitemonitor.service.techerror.TechErrorTeamTemplateService library;

    /**
     * Kanal notları (2026-11-20): rapor ekranı ve rapor listesi yanıtındaki {@code channel_notes} özeti (tek hafif sorgu,
     * metin / bayt okunmaz). Yoksa (dilim testleri) özet "okunamadı" ({@code unavailable}) döner — asla "not yok".
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.sitemonitor.service.techerror.TechErrorChannelNoteService channelNotes;

    /**
     * Dönem özeti önbelleği (R14 inceleme 2026-10-17): Kişisel Panom paneli her açık sekmede / TV'de 60 sn'de bir sorar;
     * anahtar = dönem + kapsam (kurum geneli "*" ya da sıralı görünür takım kimlikleri). 0 = önbellek yok.
     */
    @org.springframework.beans.factory.annotation.Value("${site.monitor.tech-error-report.summary-cache-ms:30000}")
    long summaryCacheMs = 30_000;
    /** Önbellek tavanı: aşılırsa boşaltılır (kapsam anahtarı kullanıcıdan gelir — sınırsız büyümesin). */
    static final int SUMMARY_MEMO_MAX = 500;
    private final java.util.concurrent.ConcurrentHashMap<String, SummaryMemo> summaryMemo = new java.util.concurrent.ConcurrentHashMap<>();

    private record SummaryMemo(long at, Map<String, Object> data) { }

    /**
     * Kanal satırının şablondan okuduğu dört değer (2026-11-17 perf): genel bakış / kanal listesi her çağrıda HER kanalın
     * {@code template_json}'unu (≤ 64 KB) baştan ayrıştırıyordu. Kanal başına önbellek: anahtar sürüm + JSON uzunluğu + JSON
     * özeti ({@code hashCode}) — şablon değişince (sürüm artmasa bile metin değişince) yeniden ayrıştırılır; ayrıştırma
     * atarsa önbelleğe yazılmaz. {@link TechErrorTemplate#fromStored} bozuk metni sistem şablonuna çevirir (hata değil, sonuç).
     */
    record TemplateSummary(String lang, int sections, int fields, int slots) {
        static TemplateSummary of(Template t) {
            return new TemplateSummary(t.lang(), t.sections().size(), t.allFields().size(), t.allSlots().size());
        }
    }

    /** Kanal kimliği → son ayrıştırılan şablon özeti; ≤ {@link #MAX} kanal (taşarsa boşaltılır). */
    static final class TemplateSummaryCache {
        static final int MAX = 2000;
        private record Entry(int version, int length, int hash, TemplateSummary summary) { }
        private final java.util.function.Function<String, Template> parser;
        private final java.util.concurrent.ConcurrentHashMap<Long, Entry> byChannel = new java.util.concurrent.ConcurrentHashMap<>();

        TemplateSummaryCache(java.util.function.Function<String, Template> parser) { this.parser = parser; }

        TemplateSummary get(Long channelId, int version, String json) {
            int length = json == null ? -1 : json.length();
            int hash = json == null ? 0 : json.hashCode();
            Entry e = channelId == null ? null : byChannel.get(channelId);
            if (e != null && e.version() == version && e.length() == length && e.hash() == hash) return e.summary();
            TemplateSummary summary = TemplateSummary.of(parser.apply(json));   // atarsa önbelleğe yazılmaz
            if (channelId != null) {
                if (byChannel.size() >= MAX && !byChannel.containsKey(channelId)) byChannel.clear();
                byChannel.put(channelId, new Entry(version, length, hash, summary));
            }
            return summary;
        }

        int size() { return byChannel.size(); }
    }

    final TemplateSummaryCache templateSummaries = new TemplateSummaryCache(TechErrorTemplate::fromStored);

    /** Testler için: dönem özeti önbelleğini boşaltır (denetleyici örneği test sınıfının yöntemleri arasında paylaşılır). */
    void resetSummaryCache() {
        summaryMemo.clear();
    }

    /** Kanal başına gönderim günlüğü (R18 / E22). Yoksa (dilim testleri) uç 409 {@code SEND_LOG_UNAVAILABLE} döner. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.sitemonitor.service.techerror.TechErrorSendLogService sendLogs;
    /** Kanallar arası analiz (2026-10-18, R22). Yoksa (dilim testleri) analiz ucu 409 {@code ANALYTICS_UNAVAILABLE} döner. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    TechErrorAnalyticsService analytics;

    public TechErrorReportController(TechErrorReportService service, TechErrorReportSender sender, TeamRepository teams,
                                     PermissionService permissions, AuditService auditService) {
        this.service = service;
        this.sender = sender;
        this.teams = teams;
        this.permissions = permissions;
        this.auditService = auditService;
    }

    // ── Genel bakış: takımlar + kanallar + varsayılan dönemin durumu ────────────────────────────────

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> overview(@RequestParam(value = "team", required = false) String team,
                                                        HttpSession session) {
        requireRead(session);
        boolean writer = permissions.allows(session, CRUD, "edit");
        Set<Long> visible = visibleTeamIds(session);          // null = hepsi
        Map<Long, Team> teamMap = new LinkedHashMap<>();
        for (Team t : visible == null ? teams.findAll() : teams.findAllById(visible)) teamMap.put(t.getId(), t);
        Long teamFilter = team == null || team.isBlank() ? null : parseId(team);
        List<TechErrorChannel> chs = service.channels(visible == null ? null : teamMap.keySet());
        List<TechErrorChannel> shown = new ArrayList<>();
        for (TechErrorChannel ch : chs) {
            if (!teamMap.containsKey(ch.getTeamId())) continue;      // takımı silinmiş (yetim temizliğini bekliyor)
            if (!canRead(session, ch.getTeamId())) continue;         // kapsam dışı / modülü kapalı takım (S6)
            if (teamFilter != null && !teamFilter.equals(ch.getTeamId())) continue;
            shown.add(ch);
        }
        YearMonth period = service.defaultPeriod();
        List<Long> ids = shown.stream().map(TechErrorChannel::getId).toList();
        service.reconcileQueued(ids);                        // kuyruktaki gönderimler sonuçlandıysa durum güncel
        Map<Long, TechErrorReportRepository.Row> periodRows = service.periodRows(ids, period);
        Map<Long, Long> counts = service.reportCounts(ids);
        // Dönem raporunun doluluk ölçüsü (2026-12-25, UX A): toplu, sabit sayıda sorgu; okunamayan raporda alan yok
        Map<Long, com.sitemonitor.service.techerror.TechErrorReadiness.Progress> readiness =
                service.periodReadiness(periodRows, period);

        List<Map<String, Object>> channelRows = new ArrayList<>();
        for (TechErrorChannel ch : shown) {
            Map<String, Object> m = channelDto(ch, teamMap.get(ch.getTeamId()), session, writer);
            m.put("report_count", counts.getOrDefault(ch.getId(), 0L));
            TechErrorReportRepository.Row pr = periodRows.get(ch.getId());
            Map<String, Object> prDto = pr == null ? null : maskSharedPeople(statusDto(pr, service.now()), session, ch.getTeamId());
            if (prDto != null && readiness.get(ch.getId()) != null) prDto.put("readiness", readiness.get(ch.getId()).asMap());
            m.put("period_report", prDto);
            channelRows.add(m);
        }
        // Eksikler penceresi (2026-11-15): onay akışlı (yönetici alıcısı dolu) ETKİN kanalı olan takımlar — yalnız onlar için
        // onaylayıcı sayısı ve "bu kullanıcı onaylayabilir mi" hesaplanır (takım başına bir okuma; kanalı olmayan takımda yok)
        Set<Long> approvalTeams = new HashSet<>();
        for (TechErrorChannel ch : shown) {
            if (ch.isActive() && TechErrorApprovalService.approvalRequired(ch)) approvalTeams.add(ch.getTeamId());
        }
        boolean mayApprove = permissions.allows(session, APPROVE, "execute");
        Long me = userId(session);
        // Yalnız kişinin KENDİ takımları (üyelik + yönetim kapsamı) — eksikler penceresi yalnız onları okur; global izleyicinin
        // kurum geneli genel bakışında takım başına onaylayıcı okuması yapılmaz (takım sayısı kadar sorgu olurdu)
        Set<Long> ownTeams = new HashSet<>(SessionScope.memberTeamIds(session));
        List<Long> managed = SessionScope.manageTeamIds(session);
        if (managed != null) ownTeams.addAll(managed);
        approvalTeams.retainAll(ownTeams);
        // Onaylayıcılar TEK okumada (inceleme 2026-11-17: takım başına bir sorgu yapılıyordu); okunamazsa null = bilinmiyor
        Map<Long, Set<Long>> approverIds = approverIdsOrNull(approvalTeams);
        List<Map<String, Object>> teamRows = new ArrayList<>();
        java.text.Collator col = java.text.Collator.getInstance(Locale.forLanguageTag("tr"));
        List<Team> sortedTeams = new ArrayList<>(teamMap.values());
        sortedTeams.removeIf(t -> Boolean.FALSE.equals(t.getActive()) && shown.stream().noneMatch(c -> c.getTeamId().equals(t.getId())));
        sortedTeams.sort(Comparator.comparing(t -> t.getName() == null ? "" : t.getName(), col));
        for (Team t : sortedTeams) {
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("id", t.getId());
            tm.put("name", t.getName());
            tm.put("active", !Boolean.FALSE.equals(t.getActive()));
            tm.put("has_email", !TechErrorReportSender.recipients(t).isEmpty());
            tm.put("can_edit", writer && canWriteOwn(session, t.getId()));          // kanal açılabilen takımlar (paylaşım değil)
            tm.put("can_manage", writer && SessionScope.canManage(session, t.getId()));
            // Takım şablon kütüphanesi (D17) takımın kendi kapsamıyla okunur — paylaşımla görülen takımda yok
            tm.put("library_read", TechErrorTeamTemplateController.canReadLibrary(session, t.getId()));
            if (approvalTeams.contains(t.getId())) putApprovers(tm, approverIds == null ? null : approverIds.get(t.getId()), me, mayApprove);
            teamRows.add(tm);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("period", Map.of("year", period.getYear(), "month", period.getMonthValue()));
        data.put("teams", teamRows);
        data.put("channels", channelRows);
        data.put("can_create", writer && teamRows.stream().anyMatch(t -> Boolean.TRUE.equals(t.get("can_edit"))));
        return ok(data);
    }

    /**
     * Dönem özeti (R14 inceleme 2026-10-17): Kişisel Panom'un "Dönem raporu eksik kanal" paneli için yalnız SAYILAR —
     * {@code {period:{year,month}, active, sent, open, missing, inactive}}. Okuma kapsamı ve modül görünürlüğü genel bakışla
     * AYNI (aynı 403), sayım anlamı genel bakış listesinin {@code channelCounts}'u ile aynı
     * ({@link TechErrorReportService#periodSummary}). Genel bakıştan farkı: şablon ayrıştırılmaz, kuyruk sonuçlandırılmaz,
     * kapsam başına {@code summaryCacheMs} (30 sn) önbellek.
     */
    @GetMapping("/period-summary")
    public ResponseEntity<Map<String, Object>> periodSummary(HttpSession session) {
        requireRead(session);
        Set<Long> visible = visibleTeamIds(session);          // null = hepsi (kurum geneli görüntüleyici)
        YearMonth period = service.defaultPeriod();
        String key = period + "|" + (visible == null ? "*"
                : visible.stream().sorted().map(String::valueOf).collect(java.util.stream.Collectors.joining(",")));
        long nowMs = System.currentTimeMillis();
        SummaryMemo memo = summaryCacheMs > 0 ? summaryMemo.get(key) : null;
        if (memo != null && nowMs - memo.at() >= 0 && nowMs - memo.at() < summaryCacheMs) return ok(memo.data());
        Set<Long> teamIds = new LinkedHashSet<>();
        for (Team t : visible == null ? teams.findAll() : teams.findAllById(visible)) teamIds.add(t.getId());
        TechErrorReportService.PeriodSummary s = service.periodSummary(teamIds, period);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("period", Map.of("year", period.getYear(), "month", period.getMonthValue()));
        data.put("active", s.active());
        data.put("sent", s.sent());
        data.put("open", s.open());
        data.put("missing", s.missing());
        data.put("inactive", s.inactive());
        Map<String, Object> frozen = Collections.unmodifiableMap(data);
        if (summaryCacheMs > 0) {
            if (summaryMemo.size() >= SUMMARY_MEMO_MAX) summaryMemo.clear();
            summaryMemo.put(key, new SummaryMemo(nowMs, frozen));
        }
        return ok(frozen);
    }

    // ── Kanallar arası analiz (2026-10-18, R22) ──────────────────────────────────────────────────────

    /**
     * Takımın (ya da okunabilen bütün takımların) kanallarında aynı kimlikli sayı / yüzde alanlarının son 6 / 12 / 24 BİTMİŞ
     * ayı (önceki takvim ayıyla biter, İstanbul): aktif kanallar her zaman, pasif kanallar yalnız penceresinde raporu varsa
     * (aktiflerin ardından, satırda {@code active: false}; 2026-10-18 kullanıcı kararı). Okuma kapsamı modülünkü (erişim paylaşımı VIEW de okur, modül
     * görünürlüğü uygulanır); okunamayan takım 404. Değerler raporların KENDİ şablonundan, aynı kimlik ve aynı türle;
     * muaf / tür farkı / rapor yok → null (0 değil). Hesaplanan alanlar (oran / değişim) rapor ekranı ve PDF gibi CANLI
     * hesaplanır (geçen ay düzeltildiyse analiz de güncel). {@code fresh=1} (Yenile) belleği en fazla 5 sn'de bir atlar.
     * İstenen alanların hiçbiri kapsamda yoksa varsayılan alanlar döner ({@code fields_fallback}, {@code dropped_fields}).
     * Kişi verisi yok (kanal ve takım adları, değerler). Yazma yok.
     */
    @GetMapping("/analytics")
    public ResponseEntity<Map<String, Object>> analytics(@RequestParam(value = "team", required = false) String team,
                                                         @RequestParam(value = "months", required = false) String months,
                                                         @RequestParam(value = "fields", required = false) String fields,
                                                         @RequestParam(value = "fresh", required = false) String fresh,
                                                         HttpSession session) {
        requireRead(session);
        int m = analyticsMonths(months);
        List<String> requested = analyticsFields(fields);
        if (analytics == null) {
            throw new CodedConflictException("ANALYTICS_UNAVAILABLE", Msg.t(
                    "Kanal analizi bu sunucuda kullanılamıyor. Sayfayı yenileyin; sürerse sistem yöneticisine bildirin.",
                    "Channel analysis is not available on this server. Reload the page; if it persists, tell a system administrator."));
        }
        Set<Long> visible = visibleTeamIds(session);          // null = hepsi (kurum geneli görüntüleyici)
        Map<Long, Team> teamMap = new LinkedHashMap<>();
        for (Team t : visible == null ? teams.findAll() : teams.findAllById(visible)) {
            if (t != null && t.getId() != null && canRead(session, t.getId())) teamMap.put(t.getId(), t);
        }
        Long teamFilter = null;
        if (team != null && !team.isBlank() && !"all".equals(team.trim())) {
            teamFilter = parseId(team);
            if (teamFilter == null || !teamMap.containsKey(teamFilter)) {
                throw new NoSuchElementException(Msg.t(
                        "Takım bulunamadı ya da bu takımın raporlarını göremezsiniz. Listeden başka bir takım seçin.",
                        "The team wasn't found, or you can't see its reports. Pick another team from the list."));
            }
        }
        Map<Long, String> names = new HashMap<>();
        teamMap.forEach((id, t) -> names.put(id, t.getName() == null ? "" : t.getName()));
        YearMonth end = service.defaultPeriod();
        boolean refresh = "1".equals(fresh) || "true".equalsIgnoreCase(fresh);
        TechErrorAnalyticsService.Result res = analytics.analytics(teamMap.keySet(), teamFilter, m, requested, end, names, refresh);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("team", teamFilter == null ? "all" : String.valueOf(teamFilter));
        // Seçili takımın adı (inceleme 2026-10-18, 2. tur): seçici aktif kanalı olmayan takımı da adıyla gösterir — çıplak
        // "#kimlik" değil; okunabilen takımlardan (kapsam denetimi yukarıda)
        if (teamFilter != null) data.put("team_name", names.get(teamFilter));
        data.put("months_requested", res.monthsRequested());
        List<Map<String, Object>> monthRows = new ArrayList<>();
        for (YearMonth ym : res.months()) monthRows.add(Map.of("year", ym.getYear(), "month", ym.getMonthValue()));
        data.put("months", monthRows);
        data.put("end", Map.of("year", end.getYear(), "month", end.getMonthValue()));
        List<Map<String, Object>> fieldRows = new ArrayList<>();
        for (TechErrorAnalyticsService.FieldRef f : res.fields()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("id", f.id());
            fm.put("label", f.label());
            fm.put("type", f.type());
            // Alanı GÜNCEL şablonunda başka türle tanımlayan kanallar (arayüz "yalnız aynı türdeki aylar" der — o kanalın
            // referans türdeki eski raporları değer verir)
            fm.put("type_mismatch", f.typeMismatch() == null ? List.of() : f.typeMismatch());
            fieldRows.add(fm);
        }
        data.put("fields", fieldRows);
        data.put("dropped_fields", res.dropped() == null ? List.of() : res.dropped());
        data.put("fields_fallback", res.fieldsFallback());
        List<Map<String, Object>> options = new ArrayList<>();
        for (TechErrorAnalyticsService.FieldOption o : res.available()) {
            Map<String, Object> om = new LinkedHashMap<>();
            om.put("id", o.id());
            om.put("label", o.label());
            om.put("type", o.type());
            om.put("channels", o.channels());
            options.add(om);
        }
        data.put("available_fields", options);
        List<Map<String, Object>> chRows = new ArrayList<>();
        for (TechErrorAnalyticsService.ChannelSeries s : res.channels()) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("id", s.id());
            cm.put("name", s.name());
            cm.put("team_id", s.teamId());
            cm.put("team_name", names.get(s.teamId()));
            // Pasif kanal (2026-10-18, kullanıcı kararı): yalnız penceresinde raporu varsa listelenir, aktiflerin ardından —
            // arayüz "Pasif" rozeti gösterir (eski sunucuda alan yok → aktif sayılır)
            cm.put("active", s.active());
            cm.put("points", new LinkedHashMap<>(s.values()));
            List<Map<String, Object>> reps = new ArrayList<>();
            for (TechErrorAnalyticsService.ReportRef rr : s.reports()) {
                if (rr == null) { reps.add(null); continue; }
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("id", rr.id());
                rm.put("sent", rr.sent());
                // Hiç gönderilmemiş, gönderimi posta kuyruğunda (sonuç bilinmiyor) — "gönderilmedi" değil
                if (rr.queued()) rm.put("queued", true);
                reps.add(rm);
            }
            cm.put("reports", reps);
            chRows.add(cm);
        }
        data.put("channels", chRows);
        data.put("channel_count", res.channelCount());
        // `truncated` yalnız AYLAR kesildiğinde; pasif kanallar ayı asla kısaltmaz — sığmayanlar sıranın sonundan düşer ve
        // ayrı işaretlenir (inceleme 2026-10-18)
        data.put("truncated", res.truncated());
        data.put("channels_truncated", res.channelsTruncated());
        data.put("inactive_omitted", res.inactiveOmitted());
        data.put("active_count", res.activeCount());
        data.put("active_omitted", res.activeOmitted());
        List<Map<String, Object>> teamRows = new ArrayList<>();
        // Takım seçici: aktif kanalı ya da İSTENEN pencerede raporu olan pasif kanalı bulunan okunabilen takımlar; seçili takım
        // listede değilse o da eklenir (seçim boş görünmesin)
        List<Long> pickable = new ArrayList<>(res.teamsWithChannels());
        if (teamFilter != null && !pickable.contains(teamFilter)) pickable.add(teamFilter);
        for (Long id : pickable) {
            Team t = teamMap.get(id);
            if (t == null) continue;
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("id", t.getId());
            tm.put("name", t.getName());
            teamRows.add(tm);
        }
        data.put("teams", teamRows);
        data.put("month_choices", TechErrorAnalyticsService.MONTH_CHOICES);
        data.put("max_fields", TechErrorAnalyticsService.MAX_FIELDS);
        return ok(data);
    }

    /** {@code months}: boş = 12; yalnız 6 / 12 / 24 — başka değer 400 {@code VALIDATION_FAILED} (alan {@code months}). */
    static int analyticsMonths(String raw) {
        if (raw == null || raw.isBlank()) return TechErrorAnalyticsService.DEFAULT_MONTHS;
        String s = raw.trim();
        if (s.length() <= 3) {
            try {
                int v = Integer.parseInt(s);
                if (TechErrorAnalyticsService.MONTH_CHOICES.contains(v)) return v;
            } catch (NumberFormatException ignored) { /* aşağıda */ }
        }
        throw new FieldValidationException("months", Msg.t(
                "Dönem 6, 12 ya da 24 ay olabilir. Listeden birini seçip yeniden deneyin.",
                "The period can be 6, 12 or 24 months. Pick one from the list and try again."));
    }

    /**
     * {@code fields}: virgülle ayrılmış alan kimlikleri (boş = varsayılan). Kimlik kuralı şablonla aynı; tekrarlar düşer;
     * en çok {@value TechErrorAnalyticsService#MAX_FIELDS} — aşan ya da bozuk kimlik 400 {@code VALIDATION_FAILED}.
     * Uzunluk düzenli ifadeden ÖNCE denetlenir.
     */
    static List<String> analyticsFields(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        if (raw.length() > 400) throw tooManyFields();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String id = part.trim();
            if (id.isEmpty()) continue;
            if (id.length() > 40 || !TechErrorAnalyticsService.FIELD_ID.matcher(id).matches()) {
                throw new FieldValidationException("fields", Msg.t(
                        "Seçilen alanlardan biri okunamadı. Alanları listeden yeniden seçin.",
                        "One of the chosen fields couldn't be read. Pick the fields from the list again."));
            }
            out.add(id);
        }
        if (out.size() > TechErrorAnalyticsService.MAX_FIELDS) throw tooManyFields();
        return List.copyOf(out);
    }

    private static FieldValidationException tooManyFields() {
        return new FieldValidationException("fields", Msg.t(
                "En çok " + TechErrorAnalyticsService.MAX_FIELDS + " alan birlikte incelenebilir. Bir alanı kaldırıp yeniden deneyin.",
                "At most " + TechErrorAnalyticsService.MAX_FIELDS + " fields can be compared together. Remove one and try again."));
    }

    // ── Kanallar ─────────────────────────────────────────────────────────────────────────────────────

    @PostMapping("/channels")
    public ResponseEntity<Map<String, Object>> createChannel(@RequestBody Map<String, Object> body, HttpSession session,
                                                             HttpServletRequest request) {
        requireWrite(session);
        Map<String, Object> b = body == null ? Map.of() : body;
        Long teamId = b.get("team_id") == null ? null : parseId(String.valueOf(b.get("team_id")));
        if (teamId == null) throw new FieldValidationException("team_id", Msg.t("Kanalın takımını seçin.", "Choose the channel's team."));
        Team team = teams.findById(teamId).orElse(null);
        if (team != null && Boolean.FALSE.equals(team.getActive())) {
            throw new FieldValidationException("team_id", Msg.t(
                    "Bu takım pasif; pasif takıma kanal açılamaz.", "This team is inactive; you can't open a channel for it."));
        }
        if (team == null || !canWriteOwn(session, teamId)) {
            throw new FieldValidationException("team_id", Msg.t(
                    "Bu takım için kanal açamazsınız: üyesi ya da yöneticisi değilsiniz.",
                    "You can't open a channel for this team: you're not a member or manager of it."));
        }
        Template template;
        Object copyFrom = b.get("copy_from");
        Object libraryRef = b.get("library_template_id");
        boolean fromLibrary = libraryRef != null && !String.valueOf(libraryRef).isBlank();
        boolean fromCopy = copyFrom != null && !String.valueOf(copyFrom).isBlank();
        TechErrorReportService.TemplateSource source;
        String libraryName = null;
        if (fromLibrary && fromCopy) {
            throw new FieldValidationException("library_template_id", Msg.t(
                    "Şablon için tek bir kaynak seçin: takım kütüphanesi ya da başka bir kanalın kopyası.",
                    "Choose one template source: the team library or a copy of another channel."));
        }
        if (fromLibrary) {
            // Takım kütüphanesi (2026-10-18, D17): kayıt AÇILAN kanalın takımına ait olmalı; hoşgörülü okunur, sonra katı
            // yeniden doğrulanır (kanal şablonu kaydıyla aynı kural)
            Long libId = parseId(String.valueOf(libraryRef));
            var entry = libId == null || library == null ? java.util.Optional.<com.sitemonitor.model.TechErrorTeamTemplate>empty()
                    : library.find(teamId, libId);
            if (entry.isEmpty()) throw new FieldValidationException("library_template_id", Msg.t(
                    "Seçilen şablon bu takımın kütüphanesinde bulunamadı; silinmiş olabilir. Listeden yeniden seçin.",
                    "The chosen template wasn't found in this team's library; it may have been deleted. Pick it again from the list."));
            try {
                // Okunamayan kayıt → 409 TEMPLATE_UNREADABLE (alan library_template_id); sistem şablonuna sessizce düşülmez
                template = com.sitemonitor.service.techerror.TechErrorTeamTemplateService.validatedTemplate(entry.get());
            } catch (FieldValidationException e) {
                throw new FieldValidationException("library_template_id", Msg.t(
                        "Kütüphanedeki şablon kanala uygulanamadı: " + e.getMessage(),
                        "The library template can't be applied to the channel: " + e.getMessage()));
            }
            libraryName = entry.get().getName();
            source = TechErrorReportService.TemplateSource.library(libraryName);
        } else if (fromCopy) {
            Long srcId = parseId(String.valueOf(copyFrom));
            TechErrorChannel src = srcId == null ? null : readableChannel(srcId, session);
            if (src == null) throw new FieldValidationException("copy_from", Msg.t(
                    "Şablonu kopyalanacak kanal bulunamadı. Listeden yeniden seçin.",
                    "The channel to copy the template from wasn't found. Pick it again from the list."));
            // Okunamayan (bozuk) kaynak sistem şablonuna sessizce DÜŞMEZ (inceleme 2026-10-18; kütüphaneyle aynı kural):
            // fromStored burada Türkçe varsayılanı "kopyalanan şablon" diye kanala yazardı → 409 TEMPLATE_UNREADABLE, alan copy_from
            template = TechErrorTemplate.readStored(src.getTemplateJson())
                    .orElseThrow(() -> unreadableChannelTemplate(src, "copy_from"));
            source = TechErrorReportService.TemplateSource.copy();
        } else {
            String lang = b.get("lang") == null ? null : String.valueOf(b.get("lang"));
            template = TechErrorTemplate.defaults("en".equals(lang) ? "en" : "tr");
            source = TechErrorReportService.TemplateSource.defaults();
        }
        TechErrorChannel ch = service.createChannel(teamId, str(b.get("name")), str(b.get("description")), template, userId(session), source);
        auditService.recordAction("TECH_ERROR_CHANNEL_CREATE", session, request, "TECH_ERROR_CHANNEL", String.valueOf(ch.getId()),
                fromLibrary
                        ? AuditDetail.of("team_id", teamId, "name", ch.getName(), "source", "library",
                                "library_template_id", libraryRef, "template_name", libraryName)
                        : AuditDetail.of("team_id", teamId, "name", ch.getName(), "copy_from", copyFrom,
                                "source", source.kind()));
        Map<String, Object> dto = channelDto(ch, team, session, true);
        // Şablonun GERÇEKTEN kullanılan kaynağı (2026-10-18 inceleme): istemci kütüphane şablonu istediyse ve yanıtta bu
        // onay yoksa (yayılım sırasında eski pod library_template_id'yi tanımaz, sistem şablonuyla açar) kullanıcıyı uyarır
        Map<String, Object> src = new LinkedHashMap<>();
        src.put("kind", source.kind());
        if (fromLibrary) {
            src.put("library_template_id", parseId(String.valueOf(libraryRef)));
            src.put("name", libraryName);
        }
        dto.put("template_source", src);
        return ok(dto);
    }

    @PutMapping("/channels/{id}")
    public ResponseEntity<Map<String, Object>> updateChannel(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                             HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        TechErrorChannel before = writableChannel(id, session);
        String oldName = before.getName();
        boolean oldActive = before.isActive();
        if (body != null && body.containsKey("executive_emails") && !SessionScope.canManage(session, before.getTeamId())) {
            throw new SecurityException(Msg.t(
                    "Yönetici (executive) alıcılarını yalnız takımı yönetenler değiştirebilir.",
                    "Only the team's managers can change the executive recipients."));
        }
        TechErrorChannel ch = service.updateChannel(id, body == null ? Map.of() : body, userId(session));
        auditService.recordAction("TECH_ERROR_CHANNEL_UPDATE", session, request, "TECH_ERROR_CHANNEL", String.valueOf(id),
                AuditDetail.of("name_before", oldName, "name", ch.getName(), "active_before", oldActive, "active", ch.isActive(),
                        "fields", body == null ? List.of() : new ArrayList<>(body.keySet())));
        return ok(channelDto(ch, teams.findById(ch.getTeamId()).orElse(null), session, true));
    }

    /**
     * Takımın kanal sırasını TEK istekte yazar (R14 inceleme 2026-10-17): gövde {@code {ids:[…]}} = takımın TÜM kanallarının
     * istenen dizilimi. Kapı kanal PUT'uyla aynı: yazma izni + takımın KENDİ yazma kapsamı (üye / yönetici / global
     * yönetici — erişim paylaşımı sıra değiştirmez → 403); görülemeyen ya da olmayan takım 404 {@code TEAM_NOT_FOUND}
     * (istemci bu kodla "eski pod — uç yok" 404'ünü ayırır). Eksik / fazla / başka takımın kimliği 400 {@code ids}. Bir şey
     * değiştiyse TEK denetim satırı {@code TECH_ERROR_CHANNEL_REORDER} (önceki ve yeni dizilim, kimlikler); değişiklik yoksa
     * yazılmaz. Yanıt: takımın kanalları yeni sırasıyla {@code {id, sort_order}}.
     */
    @PutMapping("/teams/{teamId}/channel-order")
    public ResponseEntity<Map<String, Object>> reorderChannels(@PathVariable Long teamId,
                                                               @RequestBody(required = false) Map<String, Object> body,
                                                               HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        Team team = teamId == null ? null : teams.findById(teamId).orElse(null);
        if (team == null || !canRead(session, teamId)) {
            return error(404, "TEAM_NOT_FOUND", Msg.t(
                    "Takım bulunamadı; silinmiş olabilir ya da görme yetkiniz yok. Listeyi yenileyin.",
                    "The team wasn't found; it may have been deleted or you can't see it. Refresh the list."), null);
        }
        if (!canWriteOwn(session, teamId)) {
            throw new SecurityException(Msg.t(
                    "Kanal sırasını yalnız takımın üyeleri ve yöneticileri değiştirebilir; erişim paylaşımı sırayı değiştirmez.",
                    "Only the team's members and managers can change the channel order; an access share doesn't change it."));
        }
        List<Long> ids = idList(body == null ? null : body.get("ids"));
        TechErrorReportService.ReorderResult r = service.reorderChannels(teamId, ids, userId(session));
        if (r.changed() > 0) {
            // Kimlik listeleri virgüllü metin: denetim ayrıntısında diziler 20 ögede "+N daha" ile kısalır (takımda 50 kanal olabilir)
            auditService.recordAction("TECH_ERROR_CHANNEL_REORDER", session, request, "TEAM", String.valueOf(teamId),
                    AuditDetail.of("team_id", teamId, "before", joinIds(r.before()), "after", joinIds(r.after()),
                            "changed", r.changed()));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < r.after().size(); i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.after().get(i));
            m.put("sort_order", i + 1);
            rows.add(m);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("team_id", teamId);
        data.put("changed", r.changed());
        data.put("channels", rows);
        return ok(data);
    }

    /** {@code ids} gövdesi → kimlik listesi; liste değilse, tavanı aşıyorsa ya da bir öge kimlik değilse 400 {@code ids}. */
    private static List<Long> idList(Object raw) {
        if (!(raw instanceof List<?> list) || list.size() > 2 * TechErrorReportService.MAX_CHANNELS_PER_TEAM) {
            throw new FieldValidationException("ids", Msg.t(
                    "Kanal sırası, takımın kanal kimliklerinin listesi olarak gönderilmeli (takım başına en çok 50 kanal). Sayfayı yenileyip tekrar deneyin.",
                    "The channel order must be sent as a list of the team's channel ids (at most 50 channels per team). Reload the page and try again."));
        }
        List<Long> out = new ArrayList<>(list.size());
        for (Object o : list) {
            Long v = o instanceof Number n ? Long.valueOf(n.longValue()) : o instanceof String s ? parseId(s) : null;
            if (v == null || v <= 0) {
                throw new FieldValidationException("ids", Msg.t(
                        "Kanal sırasında geçersiz bir kanal kimliği var. Sayfayı yenileyip tekrar deneyin.",
                        "The channel order contains an invalid channel id. Reload the page and try again."));
            }
            out.add(v);
        }
        return out;
    }

    private static String joinIds(List<Long> ids) {
        StringBuilder sb = new StringBuilder();
        for (Long id : ids) {
            if (sb.length() > 0) sb.append(',');
            sb.append(id);
        }
        return sb.toString();
    }

    @DeleteMapping("/channels/{id}")
    public ResponseEntity<Map<String, Object>> deleteChannel(@PathVariable Long id, HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        TechErrorChannel ch = readableChannel(id, session);
        if (ch == null) throw notFoundChannel();
        if (!SessionScope.canManage(session, ch.getTeamId())) {
            throw new SecurityException(Msg.t(
                    "Kanalı yalnız takım yöneticisi silebilir. Kanalı pasife alabilir ya da yöneticinizden silmesini isteyebilirsiniz.",
                    "Only a team manager can delete a channel. You can turn it off, or ask your manager to delete it."));
        }
        int removed = service.deleteChannel(id);
        auditService.recordAction("TECH_ERROR_CHANNEL_DELETE", session, request, "TECH_ERROR_CHANNEL", String.valueOf(id),
                AuditDetail.of("team_id", ch.getTeamId(), "name", ch.getName(), "reports_deleted", removed));
        return ok(Map.of("deleted", true, "reports_deleted", removed));
    }

    /**
     * Kanalın şablonu. {@code strict=1} (inceleme 2026-10-18 — "Başka kanaldan şablon al" bu kanalı KAYNAK olarak okur):
     * okunamayan (bozuk) şablon sistem şablonuna düşmez, 409 {@code TEMPLATE_UNREADABLE} döner — kullanıcı Türkçe
     * varsayılanı "o kanalın şablonu" diye taslağına almaz. Parametresiz okuma (kanalın KENDİ şablon ekranı) hoşgörülü kalır:
     * bozuk şablonlu kanalın ekibi düzenleyiciyi açıp şablonu "Varsayılana dön" ya da kaydetmeyle onarabilmeli. Eski pod
     * parametreyi yok sayar (bugünkü hoşgörülü yanıt).
     */
    @GetMapping("/channels/{id}/template")
    public ResponseEntity<Map<String, Object>> getTemplate(@PathVariable Long id,
                                                           @RequestParam(value = "strict", required = false) String strict,
                                                           HttpSession session) {
        requireRead(session);
        TechErrorChannel ch = readableChannel(id, session);
        if (ch == null) throw notFoundChannel();
        boolean strictRead = strict != null && ("1".equals(strict.trim()) || "true".equalsIgnoreCase(strict.trim()));
        Template template = strictRead
                ? TechErrorTemplate.readStored(ch.getTemplateJson()).orElseThrow(() -> unreadableChannelTemplate(ch, null))
                : TechErrorTemplate.fromStored(ch.getTemplateJson());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("channel", channelDto(ch, teams.findById(ch.getTeamId()).orElse(null), session,
                permissions.allows(session, CRUD, "edit")));
        data.put("template", TechErrorTemplate.toMap(template));
        data.put("version", ch.getTemplateVersion());
        return ok(data);
    }

    /** Kaynak kanalın şablonu okunamadı (bozuk JSON / bölümsüz): 409 {@code TEMPLATE_UNREADABLE}; {@code field} doluysa alan hatası. */
    static CodedConflictException unreadableChannelTemplate(TechErrorChannel ch, String field) {
        String name = ch.getName() == null ? "" : ch.getName();
        return new CodedConflictException("TEMPLATE_UNREADABLE", Msg.t(
                "“" + name + "” kanalının şablonu okunamadı; kayıt bozulmuş olabilir. Sistem şablonu yerine kullanılmadı — başka bir kaynak seçin ya da o kanalın ekibi şablonunu kendi şablon ekranından yeniden kaydetsin.",
                "The template of the channel “" + name + "” couldn't be read; the record may be damaged. The system template wasn't used instead — choose another source, or ask that channel's team to save its template again from its template screen."),
                field == null ? null : Map.of("field", field));
    }

    @PutMapping("/channels/{id}/template")
    public ResponseEntity<Map<String, Object>> saveTemplate(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                            HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        TechErrorChannel ch = writableChannel(id, session);
        Map<String, Object> b = body == null ? Map.of() : body;
        Object v = b.get("version");
        if (!(v instanceof Number n)) throw new FieldValidationException("version", Msg.t(
                "Şablonun okunan sürümü gönderilmedi. Sayfayı yenileyip tekrar deneyin.",
                "The template version you read wasn't sent. Reload the page and try again."));
        Template t = TechErrorTemplate.normalize(b.get("template"));
        int next = service.saveTemplate(ch.getId(), n.intValue(), t, userId(session));
        auditService.recordAction("TECH_ERROR_TEMPLATE_SAVE", session, request, "TECH_ERROR_CHANNEL", String.valueOf(id),
                AuditDetail.of("name", ch.getName(), "version", next, "sections", t.sections().size(),
                        "fields", t.allFields().size(), "slots", t.allSlots().size()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("template", TechErrorTemplate.toMap(t));
        data.put("version", next);
        return ok(data);
    }

    @GetMapping("/templates/default")
    public ResponseEntity<Map<String, Object>> defaultTemplate(@RequestParam(value = "lang", required = false) String lang,
                                                               HttpSession session) {
        requireRead(session);
        return ok(Map.of("template", TechErrorTemplate.toMap(TechErrorTemplate.defaults("en".equals(lang) ? "en" : "tr"))));
    }

    /**
     * Şablon önizleme PDF'i (2026-10-17, R19 — kullanıcı onayı): düzenleyicideki GÜNCEL taslak (kaydedilmemiş olabilir)
     * örnek değerlerle ({@link com.sitemonitor.service.techerror.TechErrorSampleValues}) raporun PDF'i gibi basılır; ilk
     * sayfada "ÖRNEK ÖNİZLEME" şeridi. Kapı şablonu OKUMAKLA aynı (paylaşımla okuyan salt okunur şablonu da önizler);
     * taslak kayıttaki gibi KATI doğrulanır (400 {@code VALIDATION_FAILED}, alan {@code template}). Hiçbir şey yazılmaz
     * (rapor, geçmiş, denetim yok — okuma). Üretim rapor PDF'iyle aynı izin ve boyut merdiveninden geçer (429 meşgul).
     * Pod'un iki PDF iznini rapor indirme / gönderimiyle paylaştığından kullanıcı başına dakikada en çok
     * {@link #PREVIEW_PER_MINUTE} önizleme (R19 inceleme): aşan istek 429 {@code RATE_LIMITED} + {@code Retry-After} alır.
     */
    @PostMapping("/channels/{id}/template/preview-pdf")
    public ResponseEntity<?> templatePreviewPdf(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                HttpSession session) {
        requireRead(session);
        TechErrorChannel ch = readableChannel(id, session);
        if (ch == null) throw notFoundChannel();
        Template t = TechErrorTemplate.normalize(body == null ? null : body.get("template"));
        // Sınır doğrulamadan SONRA: geçersiz taslak (400) PDF üretmez, hakkı yemez
        Long retryAfter = reservePreview(previewKey(session));
        if (retryAfter != null) {
            ResponseEntity<Map<String, Object>> e = error(429, "RATE_LIMITED", Msg.t(
                    "Örnek PDF sınırına ulaşıldı: kişi başına dakikada en çok " + PREVIEW_PER_MINUTE + " önizleme hazırlanır, çünkü PDF'ler rapor indirme ve gönderimiyle aynı sırayı paylaşır. " + retryAfter + " saniye sonra yeniden deneyin.",
                    "Sample PDF limit reached: at most " + PREVIEW_PER_MINUTE + " previews per person per minute, because PDFs share one queue with report downloads and sending. Try again in " + retryAfter + " seconds."),
                    Map.of("retry_after_seconds", retryAfter));
            return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter)).body(e.getBody());
        }
        Team team = teams.findById(ch.getTeamId()).orElse(null);
        String teamName = team == null ? null : team.getName();
        YearMonth period = service.defaultPeriod();
        String by = sessionDisplayName(session);
        Instant at = service.now();
        TechErrorReportService.Rendered out = service.renderPdf(() -> com.sitemonitor.service.techerror.TechErrorSampleValues.previewInput(
                t, ch.getName(), teamName, by, period.getYear(), period.getMonthValue(), at));
        String name = TechErrorReportPdfWriter.previewFileName(ch.getName(), t.lang());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline()
                        .filename(name, StandardCharsets.UTF_8).build().toString())
                .body(out.pdf());
    }

    /** Şablon önizleme PDF'i: kullanıcı başına dakikadaki en çok istek (R19 inceleme). */
    static final int PREVIEW_PER_MINUTE = 6;
    private static final long PREVIEW_WINDOW_MS = 60_000L;
    /** Kullanıcı → son istek zamanları (ms); pod başına, sınırlı (1 000 anahtarda süresi geçenler atılır, 10 000'de sıfırlanır). */
    private final Map<String, Deque<Long>> previewCalls = new HashMap<>();
    /** Saat (testlerde ileri sarılır). */
    java.util.function.LongSupplier previewClock = System::currentTimeMillis;

    /** Sınır içindeyse isteği kaydeder ve {@code null} döner; doluysa en eski isteğin pencereden düşmesine kalan saniye (≥ 1). */
    Long reservePreview(String key) {
        long now = previewClock.getAsLong();
        synchronized (previewCalls) {
            if (previewCalls.size() > 1_000) {
                previewCalls.values().removeIf(q -> {
                    while (!q.isEmpty() && now - q.peekFirst() >= PREVIEW_WINDOW_MS) q.pollFirst();
                    return q.isEmpty();
                });
                if (previewCalls.size() > 10_000) previewCalls.clear();
            }
            Deque<Long> q = previewCalls.computeIfAbsent(key, k -> new ArrayDeque<>());
            while (!q.isEmpty() && now - q.peekFirst() >= PREVIEW_WINDOW_MS) q.pollFirst();
            if (q.size() >= PREVIEW_PER_MINUTE) {
                long ms = q.peekFirst() + PREVIEW_WINDOW_MS - now;
                return Math.max(1L, (ms + 999) / 1000);
            }
            q.addLast(now);
            return null;
        }
    }

    private static String previewKey(HttpSession session) {
        Long uid = userId(session);
        if (uid != null) return "u:" + uid;
        Object u = session.getAttribute("username");
        return u != null ? "n:" + u : "s:" + session.getId();
    }

    /** Oturumdaki görünen ad (giriş anında yazılır); yoksa kullanıcı adı. */
    private static String sessionDisplayName(HttpSession session) {
        Object d = session.getAttribute("displayName");
        if (d instanceof String s && !s.isBlank()) return s;
        Object u = session.getAttribute("username");
        return u instanceof String s && !s.isBlank() ? s : null;
    }

    // ── Raporlar ─────────────────────────────────────────────────────────────────────────────────────

    @GetMapping("/channels/{id}/reports")
    public ResponseEntity<Map<String, Object>> listReports(@PathVariable Long id, HttpSession session) {
        requireRead(session);
        TechErrorChannel ch = readableChannel(id, session);
        if (ch == null) throw notFoundChannel();
        boolean writer = permissions.allows(session, CRUD, "edit");
        Team team = teams.findById(ch.getTeamId()).orElse(null);
        Template current = TechErrorTemplate.fromStored(ch.getTemplateJson());
        service.reconcileQueued(List.of(ch.getId()));
        List<TechErrorReportRepository.Row> rows = service.reportRows(ch.getId());
        Map<Long, long[]> imgs = service.imageCounts(rows.stream().map(TechErrorReportRepository.Row::getId).toList());
        Set<Long> userIds = new HashSet<>();
        for (var r : rows) { userIds.add(r.getUpdatedById()); userIds.add(r.getLastSentById()); }
        Map<Long, String> names = service.displayNames(userIds);
        Instant now = service.now();
        List<Map<String, Object>> out = new ArrayList<>();
        for (var r : rows) {
            Map<String, Object> m = maskSharedPeople(statusDto(r, now), session, r.getTeamId());
            // Raporun KENDİ başlığı (gönderilmiş raporun adı şablon sonradan değişse de PDF'teki gibi kalır)
            String pattern = r.getTitlePattern() != null ? r.getTitlePattern() : current.title();
            String lang = r.getTitlePattern() != null && r.getTemplateLang() != null ? r.getTemplateLang() : current.lang();
            m.put("title", TechErrorTemplate.resolve(pattern, ch.getName(), r.getReportYear(), r.getReportMonth(), lang));
            m.put("updated_by_name", nameOf(names, r.getUpdatedById()));
            m.put("last_sent_by_name", nameOf(names, r.getLastSentById()));
            long[] ic = imgs.getOrDefault(r.getId(), new long[]{ 0, 0 });
            m.put("image_count", ic[0]);
            m.put("can_delete", writer && canDeleteReport(session, ch.getTeamId(), r.getLastSentAt(), r.getSendState()));
            out.add(m);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("channel", channelDto(ch, team, session, writer));
        data.put("reports", out);
        YearMonth def = service.defaultPeriod();
        data.put("default_period", Map.of("year", def.getYear(), "month", def.getMonthValue()));
        // Kanal notu özeti (2026-11-20, eklemeli — en sonda): okunamayan için sorgu yok
        data.put("channel_notes", TechErrorChannelNoteController.summaryBlock(channelNotes, session, ch));
        return ok(data);
    }

    @PostMapping("/reports")
    public ResponseEntity<Map<String, Object>> createReport(@RequestBody Map<String, Object> body, HttpSession session,
                                                            HttpServletRequest request) {
        requireWrite(session);
        Map<String, Object> b = body == null ? Map.of() : body;
        Long channelId = b.get("channel_id") == null ? null : parseId(String.valueOf(b.get("channel_id")));
        if (channelId == null) throw notFoundChannel();
        TechErrorChannel ch = contentWritableChannel(channelId, session);     // rapor açma = içerik yazma: EDIT paylaşımı da (9. sürüm)
        int year = intOf(b.get("year"), "year");
        int month = intOf(b.get("month"), "month");
        TechErrorReport r;
        try {
            r = service.createReport(ch, year, month, userId(session));
        } catch (CodedConflictException e) {
            // Eşzamanlı açılış: servisin işlemi geri alındı — kazanan raporu YENİ bir okumayla bul, istemci onu açsın
            if ("REPORT_EXISTS".equals(e.getCode()) && (e.getExtra() == null || !e.getExtra().containsKey("report_id"))) {
                Long existing = service.findReportId(ch.getId(), year, month);
                if (existing != null) throw new CodedConflictException("REPORT_EXISTS", e.getMessage(), Map.of("report_id", existing));
            }
            throw e;
        }
        auditService.recordAction("TECH_ERROR_REPORT_CREATE", session, request, "TECH_ERROR_REPORT", String.valueOf(r.getId()),
                AuditDetail.of("channel_id", ch.getId(), "channel", ch.getName(), "year", year, "month", month));
        return ok(Map.of("id", r.getId()));
    }

    @GetMapping("/reports/{id}")
    public ResponseEntity<Map<String, Object>> getReport(@PathVariable Long id, HttpSession session) {
        requireRead(session);
        return ok(reportDetail(id, session));
    }

    /**
     * Rapor ayrıntısının gövdesi ({@code GET /reports/{id}}'nin {@code data}'sı). Olay kaydı içe alma / yenileme uçları
     * (2026-11-20, {@link TechErrorIncidentController}) yanıtlarını AYNI biçimde verir. Okuma kapsamını denetler (görülemeyen
     * rapor 404); izin denetimi çağıranda.
     */
    Map<String, Object> reportDetail(Long id, HttpSession session) {
        TechErrorReport r = readableReport(id, session);
        if (service.reconcileQueued(List.of(r.getChannelId())) > 0) r = service.report(r.getId());
        TechErrorChannel ch = service.channel(r.getChannelId());
        Team team = teams.findById(r.getTeamId()).orElse(null);
        boolean writer = permissions.allows(session, CRUD, "edit");
        boolean canEdit = writer && canWrite(session, r.getTeamId());
        TechErrorTemplate.Template t = TechErrorTemplate.fromStored(r.getTemplateJson());
        TechErrorValues.Values v = TechErrorValues.fromStored(r.getValuesJson(), t);
        Instant now = service.now();

        Map<String, Object> rep = maskSharedPeople(statusDto(rowOf(r), now), session, r.getTeamId());
        rep.put("version", r.getVersion());
        rep.put("title", TechErrorTemplate.resolve(t.title(), ch.getName(), r.getReportYear(), r.getReportMonth(), t.lang()));
        Map<Long, String> names = service.displayNames(Arrays.asList(r.getCreatedById(), r.getUpdatedById(), r.getLastSentById()));
        rep.put("created_by_name", nameOf(names, r.getCreatedById()));
        rep.put("updated_by_name", nameOf(names, r.getUpdatedById()));
        rep.put("last_sent_by_name", nameOf(names, r.getLastSentById()));
        rep.put("file_name", TechErrorReportPdfWriter.fileName(ch.getName(), r.getReportYear(), r.getReportMonth(), t.lang()));

        List<Map<String, Object>> imgs = new ArrayList<>();
        // Sahipsiz konu görseli (konusu silinmiş — inceleme 2026-10-18) listelenmez: ekranda yeri yok, 40 MB hesabına girmez
        for (TechErrorReportImageRepository.Meta m : service.liveImageMeta(r)) imgs.add(imageDto(m));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("report", rep);
        data.put("channel", channelDto(ch, team, session, writer));
        data.put("template", TechErrorTemplate.toMap(t));
        data.put("values", TechErrorValues.toMap(v));
        data.put("images", imgs);
        data.put("previous", previousDto(r, t));
        List<TechErrorReportRepository.Row> channelRows = service.reportRows(r.getChannelId());
        data.put("neighbors", neighborsDto(r, channelRows));
        // Otomatik trend (2026-10-15, Faz C): yalnız şablonda trend bölümü varsa; okunamazsa rapor yine açılır, trend
        // "okunamadı" der (boş grafik ya da "en az iki ay" denmez)
        if (!com.sitemonitor.service.techerror.TechErrorTrend.referencedFields(t).isEmpty()) {
            try {
                data.put("trend", trendDto(service.trend(r, t, v, channelRows)));
            } catch (RuntimeException e) {
                log.warn("Teknik hata raporu #{} trend verisi okunamadı: {}", r.getId(), e.toString());
                data.put("trend", Map.of("unavailable", true));
            }
        }
        data.put("can_edit", canEdit);
        data.put("can_delete", writer && canDeleteReport(session, r.getTeamId(), r.getLastSentAt(), r.getSendState()));
        // Gönderim / onay isteği takımın kendi kapsamı — paylaşımla düzenleyen gönderemez (9. sürüm); satır paylaşımla mı okunuyor
        data.put("can_send", writer && canWriteOwn(session, r.getTeamId()));
        data.put("shared_access", SessionScope.viewableOnlyByGrant(session, r.getTeamId()));
        TechErrorReportSender.Addresses teamAddresses = TechErrorReportSender.parseAddressesDetailed(team == null ? null : team.getEmail());
        data.put("team_email_set", team != null && !teamAddresses.addresses().isEmpty());
        // Alıcı özeti (R13 / B6): yalnız SAYI — paylaşımla okuyan da görebilir (adres yok). Sayı postanın gittiği (≤ 20)
        // adres sayısı; sınırın dışında kalan teslim edilebilir adresler ayrıca (inceleme 2026-10-17 — "20" fazlalığı gizliyordu)
        data.put("team_email_count", teamAddresses.addresses().size());
        data.put("team_email_dropped", teamAddresses.dropped());
        data.put("approval_detail", approvalDetail(r, ch, team, session, writer));
        data.put("template_update", canEdit ? service.refreshPreview(r, ch) : null);
        data.put("limits", Map.of("image_max_bytes", com.sitemonitor.service.techerror.TechErrorImageValidator.MAX_BYTES,
                "report_image_max_bytes", TechErrorReportService.MAX_REPORT_IMAGE_BYTES));
        // Kanal notu özeti (2026-11-20, eklemeli — en sonda): rapor ekranındaki salt okunur not kartı bununla karar verir
        data.put("channel_notes", TechErrorChannelNoteController.summaryBlock(channelNotes, session, ch));
        // Olay kaydı bağları (2026-11-20, eklemeli): tek izdüşüm sorgusu; okunamazsa null + hata bayrağı ("bağ yok" denmez)
        if (incidentLinks != null) {
            try {
                data.put("incident_links", incidentLinks.linksDto(r, now, incidentReader(session)));
            } catch (RuntimeException e) {
                log.warn("Teknik hata raporu #{} olay bağları okunamadı: {}", r.getId(), e.toString());
                data.put("incident_links", null);
                data.put("incident_links_error", true);
            }
        }
        return data;
    }

    /**
     * Bakan olay kaydını okuyabilir mi: {@code incidents.view} izni + olay kaydı okuma kuralı
     * ({@link IncidentController#canReadIncident}). Bağ durumunda okunamayan olay {@code hidden} döner.
     */
    java.util.function.BiPredicate<Long, Long> incidentReader(HttpSession session) {
        boolean allowed = permissions.allows(session, "incidents.view", "view");
        return (teamId, createdByTeamId) -> allowed && IncidentController.canReadIncident(session, teamId, createdByTeamId);
    }

    /**
     * Çıktıdan (PDF, e-posta önizlemesi, test postası, onay isteği, gönderim) ÖNCE olay bağlarının yetişmesi — en iyi çaba:
     * dondurulmamış raporun bayat bağları senkronlanır; hata çıktıyı engellemez. Bir şey yazıldıysa rapor yeniden okunur.
     */
    private TechErrorReport incidentCatchUp(TechErrorReport r) {
        if (incidentLinks == null || r == null) return r;
        // Okunmuş satırla: dondurulmuş rapor / bayat bağ yok → kilit yok (inceleme 2026-11-20)
        return incidentLinks.catchUpQuietly(r) > 0 ? service.report(r.getId()) : r;
    }

    @PutMapping("/reports/{id}")
    public ResponseEntity<Map<String, Object>> saveReport(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                          HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        TechErrorReport r = writableReport(id, session);
        Map<String, Object> b = body == null ? Map.of() : body;
        Long version = b.get("version") instanceof Number n ? Long.valueOf(n.longValue()) : null;
        // Otomatik kayıt (2026-10-16): istemci 30 sn'de bir; geçmişte birleşir, denetime pencere başına bir kez yazılır
        boolean auto = Boolean.TRUE.equals(b.get("auto"));
        TechErrorReportService.SaveOutcome outcome = service.saveValues(r.getId(), version, b.get("values"), userId(session), auto);
        TechErrorReport saved = outcome.report();
        boolean changed = !Objects.equals(saved.getVersion(), version);
        if (changed && !outcome.mergedHistory()) {
            auditService.recordAction("TECH_ERROR_REPORT_UPDATE", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                    auto ? AuditDetail.of("channel_id", r.getChannelId(), "year", r.getReportYear(), "month", r.getReportMonth(),
                            "version", saved.getVersion(), "auto", true)
                         : AuditDetail.of("channel_id", r.getChannelId(), "year", r.getReportYear(), "month", r.getReportMonth(),
                            "version", saved.getVersion()));
        }
        // Konusu silindiği için bu kayıtta silinen konu görselleri (2026-10-18) — otomatik kayıt birleşse de HER ZAMAN denetimde
        // (elle görsel silmenin image_removed'ı gibi; geçmişte de her biri IMAGE_DELETE)
        if (!outcome.removedImages().isEmpty()) {
            auditService.recordAction("TECH_ERROR_REPORT_UPDATE", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                    AuditDetail.of("image_removed", String.join(", ", outcome.removedImages()), "images_removed",
                            outcome.removedImages().size(), "reason", "topic_removed"));
        }
        TechErrorTemplate.Template t = TechErrorTemplate.fromStored(saved.getTemplateJson());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("version", saved.getVersion());
        data.put("changed", changed);
        data.put("values", TechErrorValues.toMap(TechErrorValues.fromStored(saved.getValuesJson(), t)));
        data.put("updated_at", iso(saved.getUpdatedAt()));
        data.put("updated_by_name", service.displayName(saved.getUpdatedById()));
        return ok(data);
    }

    @PostMapping("/reports/{id}/refresh-template")
    public ResponseEntity<Map<String, Object>> refreshTemplate(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                               HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        TechErrorReport r = writableReport(id, session);
        Long version = body != null && body.get("version") instanceof Number n ? Long.valueOf(n.longValue()) : null;
        TechErrorReportService.RefreshResult res = service.refreshTemplate(r.getId(), version, userId(session));
        auditService.recordAction("TECH_ERROR_REPORT_UPDATE", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("template_refreshed", true, "removed_values", res.removedValues(), "removed_images", res.removedImages()));
        return ok(Map.of("version", res.report().getVersion(), "removed_values", res.removedValues(),
                "removed_images", res.removedImages()));
    }

    @DeleteMapping("/reports/{id}")
    public ResponseEntity<Map<String, Object>> deleteReport(@PathVariable Long id, HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        TechErrorReport r = ownWritableReport(id, session);
        if (!canDeleteReport(session, r.getTeamId(), r.getLastSentAt(), r.getSendState())) {
            throw new SecurityException(Msg.t(
                    "Gönderilmiş bir raporu yalnız takım yöneticisi silebilir.",
                    "Only a team manager can delete a report that has been sent."));
        }
        // Üye yalnız hiç gönderilmemiş taslağı siler — karar silme anında veritabanında yeniden verilir
        boolean wasSent = service.deleteReport(r.getId(), !SessionScope.canManage(session, r.getTeamId()));
        auditService.recordAction("TECH_ERROR_REPORT_DELETE", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("channel_id", r.getChannelId(), "year", r.getReportYear(), "month", r.getReportMonth(),
                        "was_sent", wasSent));
        return ok(Map.of("deleted", true));
    }

    // ── Değişiklik ve sürüm geçmişi (2026-10-14) ─────────────────────────────────────────────────────

    /**
     * Raporun değişiklik geçmişi (en yeni önce, anahtar kümesi sayfalı: {@code before} = son görülen olayın kimliği).
     * Okuma kapısı raporla aynı. Kullanıcı kimliği verilmez — yalnız o anki ad. {@code recorded_since}: geçmişin ne
     * zamandan beri tutulduğu (bu özellikten önce açılmış raporda ondan önceki değişiklikler yoktur).
     */
    @GetMapping("/reports/{id}/history")
    public ResponseEntity<Map<String, Object>> reportHistory(@PathVariable Long id,
                                                             @RequestParam(value = "before", required = false) String before,
                                                             @RequestParam(value = "limit", required = false) Integer limit,
                                                             HttpSession session) {
        requireRead(session);
        TechErrorReport r = readableReport(id, session);
        Long beforeId = before == null || before.isBlank() ? null : parseId(before);
        if (before != null && !before.isBlank() && beforeId == null) {
            throw new FieldValidationException("before", Msg.t("Geçmiş sayfası okunamadı; listeyi yenileyin.",
                    "The history page couldn't be read; reload the list."));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        List<Map<String, Object>> list = new ArrayList<>();
        boolean more = false;
        boolean capped = false;
        Instant since = null;
        boolean peopleHidden = SessionScope.viewableOnlyByGrant(session, r.getTeamId());   // kişi verisi paylaşımla görünmez (R18)
        if (history != null) {
            var page = history.reportHistory(r.getId(), beforeId, limit == null ? 50 : limit);
            for (var e : page.events()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.getId());
                m.put("at", iso(e.getEventAt()));
                m.put("kind", e.getKind());
                m.put("actor_name", e.getActorName());
                m.put("system", e.getActorId() == null);
                m.put("version", e.getReportVersion());
                Map<String, Object> detail = com.sitemonitor.service.techerror.TechErrorHistoryService.detail(e);
                m.put("detail", peopleHidden ? maskHistoryPeople(detail) : detail);
                list.add(m);
            }
            more = page.hasMore();
            since = page.recordedSince();
            capped = page.capped();
        }
        Map<Long, String> names = service.displayNames(Arrays.asList(r.getCreatedById(), r.getUpdatedById()));
        Map<String, Object> rep = new LinkedHashMap<>();
        rep.put("created_at", iso(r.getCreatedAt()));
        rep.put("created_by_name", nameOf(names, r.getCreatedById()));
        rep.put("updated_at", iso(r.getUpdatedAt()));
        rep.put("updated_by_name", nameOf(names, r.getUpdatedById()));
        data.put("events", list);
        data.put("has_more", more);
        data.put("recorded_since", iso(since));
        data.put("capped", capped);
        data.put("max_events", com.sitemonitor.service.techerror.TechErrorHistoryService.MAX_EVENTS_PER_REPORT);
        data.put("report", rep);
        return ok(data);
    }

    /**
     * Kanal şablonunun sürümleri (en yeni önce; şablon gövdesi yok). Bu özellikten önce açılmış ve o günden beri hiç
     * kaydedilmemiş kanalda geçmiş yoktur — o anki sürüm kanalın kendisinden tek satır olarak verilir ({@code
     * recorded:false}).
     */
    @GetMapping("/channels/{id}/template/versions")
    public ResponseEntity<Map<String, Object>> templateVersions(@PathVariable Long id, HttpSession session) {
        requireRead(session);
        TechErrorChannel ch = readableChannel(id, session);
        if (ch == null) throw notFoundChannel();
        List<Map<String, Object>> out = new ArrayList<>();
        boolean currentRecorded = false;
        // Sürüm başına rapor sayısı (2026-10-18, D19): kanal için TEK gruplu sorgu — sürüm başına sorgu yok
        Map<Integer, Long> counts = service.templateVersionCounts(ch.getId());
        Set<Integer> listed = new HashSet<>();
        boolean sharedOnly = SessionScope.viewableOnlyByGrant(session, ch.getTeamId());
        if (history != null) {
            for (var v : history.templateVersions(ch.getId())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("version", v.getVersion());
                m.put("saved_at", iso(v.getSavedAt()));
                m.put("saved_by_name", v.getSavedByName());
                m.put("section_count", v.getSectionCount());
                m.put("field_count", v.getFieldCount());
                m.put("slot_count", v.getSlotCount());
                m.put("current", v.getVersion() == ch.getTemplateVersion());
                m.put("recorded", true);
                m.put("report_count", counts.getOrDefault(v.getVersion(), 0L));
                m.put("source_kind", v.getSourceKind());
                // Kütüphane kaydının adı takımın kendi alanıdır: yalnız paylaşımla okuyana verilmez (tür kalır)
                m.put("source_name", sharedOnly ? null : v.getSourceName());
                listed.add(v.getVersion());
                if (v.getVersion() == ch.getTemplateVersion()) currentRecorded = true;
                out.add(m);
            }
        }
        if (!currentRecorded) {
            Template t = TechErrorTemplate.fromStored(ch.getTemplateJson());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", ch.getTemplateVersion());
            m.put("saved_at", iso(ch.getTemplateUpdatedAt()));
            m.put("saved_by_name", service.displayName(ch.getTemplateUpdatedById()));
            m.put("section_count", t.sections().size());
            m.put("field_count", t.allFields().size());
            m.put("slot_count", t.allSlots().size());
            m.put("current", true);
            m.put("recorded", false);
            m.put("report_count", counts.getOrDefault(ch.getTemplateVersion(), 0L));
            listed.add(ch.getTemplateVersion());
            out.add(0, m);
        }
        // Sürümü bilinmeyen raporlar (bu özellikten önce açılmış) ve listede olmayan (budanmış / hiç kaydedilmemiş) bir
        // sürümle açılmış raporlar ayrıca sayılır — hiçbiri "0" diye gizlenmez
        long unknown = counts.getOrDefault(null, 0L);
        long unlisted = 0;
        for (Map.Entry<Integer, Long> en : counts.entrySet()) {
            if (en.getKey() != null && !listed.contains(en.getKey())) unlisted += en.getValue();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("current_version", ch.getTemplateVersion());
        data.put("versions", out);
        data.put("max_versions", com.sitemonitor.service.techerror.TechErrorHistoryService.MAX_TEMPLATE_VERSIONS);
        data.put("unknown_version_reports", unknown);
        data.put("unlisted_version_reports", unlisted);
        return ok(data);
    }

    /** Sürüm ayrıntısındaki rapor dönemleri: bu sürümle açılmış / güncellenmiş en yeni {@code 24} rapor (başlık raporun kendi kopyasından). */
    private List<Map<String, Object>> versionReports(TechErrorChannel ch, int version) {
        Template current = TechErrorTemplate.fromStored(ch.getTemplateJson());
        List<Map<String, Object>> out = new ArrayList<>();
        for (TechErrorReportRepository.Row r : service.reportsWithTemplateVersion(ch.getId(), version)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("year", r.getReportYear());
            m.put("month", r.getReportMonth());
            String pattern = r.getTitlePattern() != null ? r.getTitlePattern() : current.title();
            String lang = r.getTitlePattern() != null && r.getTemplateLang() != null ? r.getTemplateLang() : current.lang();
            m.put("title", TechErrorTemplate.resolve(pattern, ch.getName(), r.getReportYear(), r.getReportMonth(), lang));
            out.add(m);
        }
        return out;
    }

    /** Tek şablon sürümünün tam hâli (salt okuma). Kayıtlı değilse ve istenen o anki sürümse kanalın kendisinden. */
    @GetMapping("/channels/{id}/template/versions/{version}")
    public ResponseEntity<Map<String, Object>> templateVersion(@PathVariable Long id, @PathVariable int version,
                                                               HttpSession session) {
        requireRead(session);
        TechErrorChannel ch = readableChannel(id, session);
        if (ch == null) throw notFoundChannel();
        Map<String, Object> data = new LinkedHashMap<>();
        var stored = history == null ? Optional.<com.sitemonitor.model.TechErrorTemplateVersion>empty()
                : history.templateVersion(ch.getId(), version);
        if (stored.isPresent()) {
            var v = stored.get();
            data.put("version", v.getVersion());
            data.put("saved_at", iso(v.getSavedAt()));
            data.put("saved_by_name", v.getSavedByName());
            data.put("source_kind", v.getSourceKind());
            data.put("source_name", SessionScope.viewableOnlyByGrant(session, ch.getTeamId()) ? null : v.getSourceName());
            data.put("template", TechErrorTemplate.toMap(TechErrorTemplate.fromStored(v.getTemplateJson())));
        } else if (version == ch.getTemplateVersion()) {
            data.put("version", ch.getTemplateVersion());
            data.put("saved_at", iso(ch.getTemplateUpdatedAt()));
            data.put("saved_by_name", service.displayName(ch.getTemplateUpdatedById()));
            data.put("template", TechErrorTemplate.toMap(TechErrorTemplate.fromStored(ch.getTemplateJson())));
        } else {
            throw new NoSuchElementException(Msg.t(
                    "Bu şablon sürümü kayıtlı değil; sürüm geçmişi bu özellikten sonra tutulmaya başladı ya da eski sürümler budandı.",
                    "This template version isn't recorded; the version history started with this feature, or older versions were pruned."));
        }
        data.put("current", version == ch.getTemplateVersion());
        // Bu sürümle açılmış raporlar (D19): sayı tek gruplu sorgudan, dönemler en çok 24 (en yeni önce)
        data.put("report_count", service.templateVersionCounts(ch.getId()).getOrDefault(version, 0L));
        data.put("reports", versionReports(ch, version));
        return ok(data);
    }

    // ── Kanal gönderim günlüğü (R18 / E22, 2026-10-18) ───────────────────────────────────────────────

    /**
     * Kanalın gönderim günlüğü: rapor gönderimi, kendine test, onay ve hatırlatma postalarının {@code notification_logs}
     * satırları (en yeni önce, sunucu sayfalı — {@code page} 0 tabanlı, {@code size} ≤ 100; {@code kind} all | report | test |
     * approval | reminder, {@code status} all | sent | queued | skipped | failed; son sayfadan büyük {@code page} → son sayfa,
     * yanıttaki {@code page} gerçek sayfa). Kapı kanalın okuma kapsamı (başka takım → 404). Ham durum metni (posta sunucusunun
     * iletisi: sunucu adı, port) HİÇ KİMSEYE dönmez — yalnız durum sınıfı ({@code status}) ve sabit sebep kodu
     * ({@code reason}, {@link com.sitemonitor.service.techerror.TechErrorSendLogService#reasonOf}). Sığdırılmış alıcı
     * listesinin eki ayrılır: {@code to} / {@code cc} yalnız tam adresler, {@code to_more} / {@code cc_more} sığmayan sayısı.
     * Kişi verisi paylaşımla görünmez: yalnız paylaşımla okuyan adresleri görmez — yalnız sayılar ({@code to_count} /
     * {@code cc_count}).
     */
    @GetMapping("/channels/{id}/send-log")
    public ResponseEntity<Map<String, Object>> sendLog(@PathVariable Long id,
                                                       @RequestParam(value = "page", required = false) Integer page,
                                                       @RequestParam(value = "size", required = false) Integer size,
                                                       @RequestParam(value = "kind", required = false) String kind,
                                                       @RequestParam(value = "status", required = false) String status,
                                                       HttpSession session) {
        requireRead(session);
        TechErrorChannel ch = readableChannel(id, session);
        if (ch == null) throw notFoundChannel();
        if (sendLogs == null) {
            throw new CodedConflictException("SEND_LOG_UNAVAILABLE", Msg.t(
                    "Gönderim günlüğü bu sunucuda kullanılamıyor. Birkaç dakika sonra sayfayı yenileyin.",
                    "The send log is not available on this server. Reload the page in a few minutes."));
        }
        boolean hidden = SessionScope.viewableOnlyByGrant(session, ch.getTeamId());
        var p = sendLogs.page(ch.getId(), kind, status, page, size);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var row : p.rows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", row.id());
            m.put("at", row.at());
            m.put("kind", row.kind());
            m.put("trigger", row.trigger());
            m.put("role", row.role());
            m.put("status", row.status());
            // Sabit kod (ham durum metni dönmez — inceleme 2026-10-18); kişi verisi taşımaz, paylaşımla okuyana da gider
            m.put("reason", row.reason());
            m.put("report_id", row.reportId());
            m.put("year", row.year());
            m.put("month", row.month());
            m.put("to", hidden ? null : row.to());
            m.put("cc", hidden ? null : row.cc());
            m.put("to_more", hidden ? 0 : row.toMore());
            m.put("cc_more", hidden ? 0 : row.ccMore());
            m.put("to_count", row.toCount());
            m.put("cc_count", row.ccCount());
            rows.add(m);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("rows", rows);
        data.put("total", p.total());
        data.put("page", p.page());
        data.put("size", p.size());
        data.put("total_pages", p.size() <= 0 ? 0 : (int) Math.ceil(p.total() / (double) p.size()));
        data.put("kind", p.kind());
        data.put("status", p.status());
        data.put("recipients_hidden", hidden);
        return ok(data);
    }

    /**
     * Geçmiş olayı ayrıntısında kişi verisi (R18): yalnız paylaşımla okuyan alıcı / ek Bilgi ADRESLERİNİ görmez — sayıları kalır
     * ({@code recipient_count}, {@code extra_cc_count}). Diğer okuyanlara ayrıntı aynen.
     */
    static Map<String, Object> maskHistoryPeople(Map<String, Object> detail) {
        if (detail == null || (!detail.containsKey("recipients") && !detail.containsKey("extra_cc"))) return detail;
        Map<String, Object> out = new LinkedHashMap<>(detail);
        Object to = out.remove("recipients");
        if (to instanceof Collection<?> c && !out.containsKey("recipient_count")) out.put("recipient_count", c.size());
        Object extra = out.remove("extra_cc");
        if (extra instanceof Collection<?> c) out.put("extra_cc_count", c.size());
        return out;
    }

    // ── Görseller ────────────────────────────────────────────────────────────────────────────────────

    @PostMapping("/reports/{id}/images/{slot}")
    public ResponseEntity<Map<String, Object>> uploadImage(@PathVariable Long id, @PathVariable String slot,
                                                           @RequestParam("file") MultipartFile file,
                                                           HttpSession session, HttpServletRequest request) throws IOException {
        requireWrite(session);
        TechErrorReport r = writableReport(id, session);
        if (file == null || file.isEmpty()) throw new FieldValidationException("file", Msg.t(
                "Dosya seçilmedi ya da boş.", "No file was chosen, or it's empty."));
        if (file.getSize() > com.sitemonitor.service.techerror.TechErrorImageValidator.MAX_BYTES) {
            throw new FieldValidationException("file", Msg.t(
                    "Görsel en çok 5 MB olabilir. Ekran görüntüsünü küçültüp ya da JPEG olarak kaydedip yeniden yükleyin.",
                    "An image can be at most 5 MB. Make the screenshot smaller or save it as JPEG, then upload it again."));
        }
        TechErrorReportImage img = service.upload(r.getId(), slot, file.getBytes(), file.getOriginalFilename(), userId(session));
        auditService.recordAction("TECH_ERROR_REPORT_UPDATE", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("image_added", slot, "size_bytes", img.getSizeBytes(), "width", img.getWidth(), "height", img.getHeight()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", img.getId());
        m.put("slot_id", img.getSlotId());
        m.put("content_type", img.getContentType());
        m.put("file_name", img.getFileName());
        m.put("width", img.getWidth());
        m.put("height", img.getHeight());
        m.put("size_bytes", img.getSizeBytes());
        m.put("uploaded_at", iso(img.getUploadedAt()));
        m.put("uploaded_by_name", service.displayName(img.getUploadedById()));
        return ok(m);
    }

    @DeleteMapping("/reports/{id}/images/{imageId}")
    public ResponseEntity<Map<String, Object>> deleteImage(@PathVariable Long id, @PathVariable Long imageId,
                                                           HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        TechErrorReport r = writableReport(id, session);
        TechErrorReportImage img = service.deleteImage(r.getId(), imageId, userId(session));
        auditService.recordAction("TECH_ERROR_REPORT_UPDATE", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("image_removed", img.getSlotId()));
        return ok(Map.of("deleted", true));
    }

    /**
     * Rapor görseli. Görsel önbellek doğrulaması (2026-11-20, A6): yanıt güçlü bir {@code ETag} taşır — görsel satırı
     * değişmez (yerine yükleme = sil + ekle, yeni kimlik); etiket kimlik + boyut + yükleme anıdır, böylece bir veritabanı geri
     * yüklemesi kimliği yeniden kullansa bile eski bayt sunulmaz (inceleme 2026-11-20). {@code If-None-Match} eşleşirse 304
     * döner: kapsam / izin denetimi AYNEN yapılır (başka takımın görseli yine 404), BYTEA hiç okunmaz (künye izdüşümüyle).
     * {@code Cache-Control} değişmedi ({@code private, max-age=3600}); süre dolunca tarayıcı yeniden indirmek yerine sorar.
     */
    @GetMapping("/images/{imageId}")
    public ResponseEntity<byte[]> image(@PathVariable Long imageId, HttpSession session,
                                        @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        requireRead(session);
        TechErrorReportImageRepository.Meta meta = service.imageMeta(imageId);
        if (meta == null || meta.getReportId() == null) throw new NoSuchElementException();
        TechErrorReport r = readableReport(meta.getReportId(), session);
        if (!r.getId().equals(meta.getReportId())) throw new NoSuchElementException();
        String etag = imageEtag(imageId, meta.getSizeBytes(), meta.getUploadedAt());
        if (etagMatches(ifNoneMatch, etag)) {
            return ResponseEntity.status(org.springframework.http.HttpStatus.NOT_MODIFIED)
                    .eTag(etag)
                    .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                    .build();
        }
        TechErrorReportImage img = service.image(imageId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(img.getContentType()))
                .eTag(etag)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .body(img.getData());
    }

    /**
     * Görselin güçlü ETag'i (tırnaklı): {@code "te-img-<kimlik>-<bayt>-<yükleme anı ms>"} (yükleme anı yoksa 0). Kimlik tek
     * başına yetmez: geri yüklenen bir veritabanında aynı kimlik başka bir görsele düşebilir.
     */
    static String imageEtag(Long imageId, long sizeBytes, java.time.Instant uploadedAt) {
        long at = uploadedAt == null ? 0L : uploadedAt.toEpochMilli();
        return "\"te-img-" + imageId + "-" + Math.max(0L, sizeBytes) + "-" + at + "\"";
    }

    /**
     * {@code If-None-Match} eşleşmesi (RFC 9110 §13.1.2 — zayıf karşılaştırma): {@code *} (kaynak var) ya da virgüllü listede
     * aynı varlık etiketi ({@code W/} öneki yok sayılır). Başlık 1024 karakterden uzunsa okunmaz (eşleşme yok — tam yanıt).
     */
    static boolean etagMatches(String header, String etag) {
        if (header == null || header.isBlank() || header.length() > 1024) return false;
        int n = 0;
        for (String part : header.split(",")) {
            if (++n > 32) return false;
            String tag = part.trim();
            if (tag.equals("*")) return true;
            if (tag.startsWith("W/")) tag = tag.substring(2).trim();
            if (tag.equals(etag)) return true;
        }
        return false;
    }

    // ── PDF + gönderim ───────────────────────────────────────────────────────────────────────────────

    @GetMapping("/reports/{id}/pdf")
    public ResponseEntity<?> pdf(@PathVariable Long id, HttpSession session) {
        requireRead(session);
        TechErrorReport read = readableReport(id, session);
        TechErrorChannel ch = service.channel(read.getChannelId());
        Team team = teams.findById(read.getTeamId()).orElse(null);
        String teamName = team == null ? null : team.getName();
        // Kişi başı sınır kapsam denetiminden SONRA (görülemeyen rapor 404, hak yemez)
        String key = previewKey(session);
        ResponseEntity<Map<String, Object>> limited = beginRender(key);
        if (limited != null) return limited;
        try {
            // Olay bağlarının yetişmesi sınırdan SONRA (inceleme 2026-11-20): sınıra takılan istek rapor satırını kilitlemez
            TechErrorReport r = incidentCatchUp(read);
            // İzin görseller belleğe yüklenmeden ÖNCE alınır (renderPdf yükleyiciyi izinle çağırır)
            TechErrorReportService.Rendered out;
            try {
                out = service.renderPdf(() -> service.pdfInput(r, ch, teamName));
            } catch (TechErrorReportService.PdfBusyException e) {
                cancelRenderReservation(key);
                throw e;
            }
            byte[] pdf = out.pdf();
            String name = TechErrorReportPdfWriter.fileName(ch.getName(), r.getReportYear(), r.getReportMonth(), out.meta().template().lang());
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_PDF)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(name, StandardCharsets.UTF_8).build().toString())
                    .body(pdf);
        } finally {
            rendering.remove(key);
        }
    }

    /** Rapor PDF'i + e-posta önizlemesi: kişi başına dakikadaki en çok istek (bir yılın arşivi — 12 PDF — rahat sığar). */
    static final int RENDER_PER_MINUTE = 20;
    private static final long RENDER_WINDOW_MS = 60_000L;
    /** Kişinin süren PDF'i varken ikinci isteğe önerilen bekleme ({@code Retry-After}, sn). */
    static final long RENDER_BUSY_RETRY_SECONDS = 5L;
    /** Kullanıcı → son istek zamanları (ms); pod başına, sınırlı (1 000 anahtarda süresi geçenler atılır, 10 000'de sıfırlanır). */
    private final Map<String, Deque<Long>> renderCalls = new HashMap<>();
    /** Şu an PDF'i / önizlemesi hazırlanan kullanıcılar (kişi başına tek); her giriş isteğin finally'sinde silinir. */
    final Set<String> rendering = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Saat (testlerde ileri sarılır). */
    java.util.function.LongSupplier renderClock = System::currentTimeMillis;

    /**
     * Kişi başı PDF üretim sınırı (inceleme 2026-10-18): rapor PDF'i ve e-posta önizlemesi her çağrıda tam bir PDF üretir ve
     * pod'un iki PDF iznini GÖNDERİMLE paylaşır — tek kişinin döngüsü (yeniden deneyen betik, art arda tıklama) başkalarının
     * gönderimini 429'a düşürmesin. Kişi başına aynı anda TEK ({@code rendering}), dakikada en çok {@link #RENDER_PER_MINUTE}
     * (ikisi ortak). Doluysa 429 {@code RATE_LIMITED} + {@code Retry-After}; eşzamanlılık reddi ve PDF sırası dolu (429
     * {@code PdfBusyException}) dakikalık hakkı yemez.
     * Gönderim, onay ve test postası yollarında UYGULANMAZ (onlar kendi kurallarıyla). {@code null} = devam — çağıran
     * {@code finally}'de {@code rendering.remove(key)} çağırır.
     */
    ResponseEntity<Map<String, Object>> beginRender(String key) {
        if (!rendering.add(key)) {
            long wait = RENDER_BUSY_RETRY_SECONDS;
            return rateLimited(Msg.t(
                    "Sizin için başka bir PDF ya da e-posta önizlemesi hazırlanıyor; kişi başına aynı anda bir tane hazırlanır. O bitince (yaklaşık " + wait + " saniye sonra) yeniden deneyin; bu deneme dakikalık hakkınızdan düşülmedi.",
                    "Another PDF or e-mail preview is being prepared for you; one is prepared per person at a time. Try again when it has finished (in about " + wait + " seconds); this attempt did not count against your per-minute limit."),
                    wait);
        }
        Long retry = reserveRender(key);
        if (retry != null) {
            rendering.remove(key);
            return rateLimited(Msg.t(
                    "PDF sınırına ulaşıldı: kişi başına dakikada en çok " + RENDER_PER_MINUTE + " rapor PDF'i ya da e-posta önizlemesi hazırlanır, çünkü PDF'ler gönderimle aynı sırayı paylaşır. " + retry + " saniye sonra yeniden deneyin.",
                    "PDF limit reached: at most " + RENDER_PER_MINUTE + " report PDFs or e-mail previews per person per minute, because PDFs share one queue with sending. Try again in " + retry + " seconds."),
                    retry);
        }
        return null;
    }

    private static ResponseEntity<Map<String, Object>> rateLimited(String message, long retryAfter) {
        Map<String, Object> body = error(429, "RATE_LIMITED", message, null).getBody();
        body.remove("data");
        body.put("retry_after_seconds", retryAfter);
        return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter)).body(body);
    }

    /**
     * PDF sırası dolu ({@link TechErrorReportService.PdfBusyException}): üretim yapılmadı, ayrılan hak geri verilir — yıl
     * arşivinin 429 yeniden denemeleri (3 sn arayla) kişinin dakikalık bütçesini yemesin. Kişi başına aynı anda tek üretim
     * olduğundan kuyruğun EN YENİ kaydı bu isteğinkidir.
     */
    void cancelRenderReservation(String key) {
        synchronized (renderCalls) {
            Deque<Long> q = renderCalls.get(key);
            if (q != null && !q.isEmpty()) q.pollLast();
        }
    }

    /** Sınır içindeyse isteği kaydeder ve {@code null} döner; doluysa en eski isteğin pencereden düşmesine kalan saniye (≥ 1). */
    Long reserveRender(String key) {
        long now = renderClock.getAsLong();
        synchronized (renderCalls) {
            if (renderCalls.size() > 1_000) {
                renderCalls.values().removeIf(q -> {
                    while (!q.isEmpty() && now - q.peekFirst() >= RENDER_WINDOW_MS) q.pollFirst();
                    return q.isEmpty();
                });
                if (renderCalls.size() > 10_000) renderCalls.clear();
            }
            Deque<Long> q = renderCalls.computeIfAbsent(key, k -> new ArrayDeque<>());
            while (!q.isEmpty() && now - q.peekFirst() >= RENDER_WINDOW_MS) q.pollFirst();
            if (q.size() >= RENDER_PER_MINUTE) {
                long ms = q.peekFirst() + RENDER_WINDOW_MS - now;
                return Math.max(1L, (ms + 999) / 1000);
            }
            q.addLast(now);
            return null;
        }
    }

    /**
     * E-posta önizlemesi (10. sürüm): gönderilecek postanın gövdesi, konusu, alıcıları ve eki — okuma kapsamı yeter (PDF gibi);
     * yalnız paylaşımla okuyan adresleri değil sayıları görür (kişi verisi kuralı). Gönderim yok, iz yok. Teslim yolu kanalın
     * onay akışına göre: yönetici alıcısı tanımlıysa EXECUTIVE (yöneticilere, takım bilgide), yoksa TEAM.
     */
    @GetMapping("/reports/{id}/mail-preview")
    public ResponseEntity<Map<String, Object>> mailPreview(@PathVariable Long id, HttpSession session) {
        requireRead(session);
        TechErrorReport r = readableReport(id, session);
        TechErrorChannel ch = service.channel(r.getChannelId());
        Team team = teams.findById(r.getTeamId()).orElseThrow(TechErrorReportController::notFoundChannel);
        TechErrorReportSender.Delivery delivery = TechErrorApprovalService.approvalRequired(ch)
                ? TechErrorReportSender.Delivery.EXECUTIVE : TechErrorReportSender.Delivery.TEAM;
        // Önizleme tam bir PDF üretir: rapor PDF'iyle aynı kişi başı sınır (aynı anda 1, dakikada RENDER_PER_MINUTE)
        String key = previewKey(session);
        ResponseEntity<Map<String, Object>> limited = beginRender(key);
        if (limited != null) return limited;
        TechErrorReportSender.Preview p;
        try {
            // Olay bağlarının yetişmesi sınırdan SONRA (inceleme 2026-11-20): sınıra takılan istek rapor satırını kilitlemez
            r = incidentCatchUp(r);
            p = sender.preview(r, ch, team, delivery);
        } catch (TechErrorReportService.PdfBusyException e) {
            cancelRenderReservation(key);
            throw e;
        } finally {
            rendering.remove(key);
        }
        boolean hidden = SessionScope.viewableOnlyByGrant(session, r.getTeamId());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("subject", p.subject());
        m.put("delivery", p.role());
        m.put("to", hidden ? List.of() : p.to());
        m.put("cc", hidden ? List.of() : p.cc());
        m.put("to_count", p.to().size());
        m.put("cc_count", p.cc().size());
        m.put("to_dropped", p.toDropped());      // A3: Kime kaynağında sınırın (20) dışında kalan adres sayısı — pencere uyarır
        m.put("cc_dropped", p.ccDropped());      // Bilgi (takım adresi, yöneticilere gönderimde) sınırın dışında kalan adres sayısı
        m.put("recipients_hidden", hidden);
        m.put("problem", p.problem());
        // Ayrı bayrak (inceleme 2026-10-17): alıcı sorunu da varken `problem` PDF'i söylemez — test düğmesi buna bakar
        m.put("pdf_too_large", p.pdfTooLarge());
        m.put("file_name", p.fileName());
        m.put("images_embedded", p.embeddedImages());
        m.put("images_skipped", p.skippedImages());
        m.put("pdf_bytes", p.pdfBytes());
        m.put("max_mail_mb", p.maxMailMb());
        m.put("html", p.html());
        m.put("text", p.text());
        // Kimlik (2026-10-17): oluşturan / son düzenleyen / onay — yalnız uygulamada (önizleme penceresi); 2026-11-16'dan beri
        // e-posta gövdesine ve PDF kapağına yazılmaz (kullanıcı isteği: "Site Monitor içinde kalabilir ama çıktıda olmaması lazım")
        TechErrorPdfInput.Provenance pv = p.provenance();
        if (pv != null) {
            Map<String, Object> who = new LinkedHashMap<>();
            who.put("created_by", pv.createdBy());
            who.put("created_at", iso(pv.createdAt()));
            who.put("updated_by", pv.updatedBy());
            who.put("updated_at", iso(pv.updatedAt()));
            who.put("approval_state", pv.approvalState());
            who.put("approved_by", pv.approvedBy());
            who.put("approved_at", iso(pv.approvedAt()));
            m.put("provenance", who);
        }
        return ok(m);
    }

    /** Kendine test postası: kullanıcı başına dakikada en çok {@value #TEST_MAIL_LIMIT} deneme (push testleriyle aynı desen). */
    static final int TEST_MAIL_LIMIT = 3;
    static final java.time.Duration TEST_MAIL_WINDOW = java.time.Duration.ofMinutes(1);
    private final Map<String, Deque<Instant>> testMails = new java.util.concurrent.ConcurrentHashMap<>();

    /** Sınır içindeyse denemeyi kaydeder ve null döner; doluysa en eski denemenin pencereden düşmesine kalan saniye. */
    Long reserveTestMail(String key, Instant now) {
        Deque<Instant> q = testMails.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && !q.peekFirst().isAfter(now.minus(TEST_MAIL_WINDOW))) q.pollFirst();
            if (q.size() >= TEST_MAIL_LIMIT) {
                long s = java.time.Duration.between(now, q.peekFirst().plus(TEST_MAIL_WINDOW)).getSeconds();
                return Math.max(1L, s);
            }
            q.addLast(now);
            return null;
        }
    }

    /**
     * Ayrılan denemeyi geri verir (inceleme 2026-10-17): posta denenmeden biten deneme — PDF sırası dolu (429) ya da PDF
     * posta sınırını aşıyor (409 {@code PDF_TOO_LARGE}) — kullanıcının dakikalık hakkını harcamaz. Posta servisine bir şey
     * verildiyse (SENT / QUEUED / SKIPPED / FAILED) hak harcanmış sayılır.
     */
    void releaseTestMail(String key, Instant reservedAt) {
        Deque<Instant> q = testMails.get(key);
        if (q == null) return;
        synchronized (q) {
            q.removeLastOccurrence(reservedAt);
        }
    }

    /** Hata koduyla denetim sebebi: kodlu çakışmada kod (PDF_TOO_LARGE, …), PDF sırası PDF_BUSY, diğerlerinde sınıf adı. */
    static String failureReason(RuntimeException e) {
        if (e instanceof CodedConflictException c && c.getCode() != null) return c.getCode();
        if (e instanceof TechErrorReportService.PdfBusyException) return "PDF_BUSY";
        return e.getClass().getSimpleName();
    }

    /**
     * Önizlenen postayı YALNIZ oturum kullanıcısına gönderir (R13 / B5, 2026-10-17 — "bana test gönder"). Kapı önizlemeyle
     * aynı (okuma kapsamı; paylaşımla okuyan da — posta yalnız kendine gider, PDF'i zaten indirebilir). Hesapta teslim
     * edilebilir adres yoksa 409 {@code NO_EMAIL}; dakikada 3 → 429 {@code RATE_LIMITED}. Talep / geçmiş / içerik sayacı /
     * {@code last_sent_*} / onay denetimi yok; bir {@code notification_logs} satırı ({@code TECH_ERROR_REPORT_TEST}, rol SELF)
     * ve denetim {@code TECH_ERROR_REPORT_TEST_MAIL}. Sonuç eşlemesi gönderimdeki gibi: SKIPPED 409, FAILED 502, PDF sırası 429.
     */
    @PostMapping("/reports/{id}/mail-preview/test")
    public ResponseEntity<Map<String, Object>> mailPreviewTest(@PathVariable Long id, HttpSession session, HttpServletRequest request) {
        requireRead(session);
        TechErrorReport r = readableReport(id, session);
        TechErrorChannel ch = service.channel(r.getChannelId());
        Team team = teams.findById(r.getTeamId()).orElseThrow(TechErrorReportController::notFoundChannel);
        Long uid = userId(session);
        String to = uid == null ? null : service.userEmail(uid);
        if (!TechErrorReportSender.isDeliverable(to)) throw TechErrorReportSender.noEmail();
        // Sınır adres denetiminden SONRA: adresi olmayan kullanıcıya üç tıkta 429 değil, hep aynı 409 söylenir
        String key = uid != null ? "u:" + uid : "n:" + session.getAttribute("username");
        Instant reservedAt = service.now();
        Long retryAfter = reserveTestMail(key, reservedAt);
        if (retryAfter != null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("code", "RATE_LIMITED");
            body.put("error", Msg.t("Test sınırı: dakikada en çok " + TEST_MAIL_LIMIT + " test postası. " + retryAfter + " saniye sonra yeniden deneyin.",
                    "Test limit: at most " + TEST_MAIL_LIMIT + " test mails per minute. Try again in " + retryAfter + " seconds."));
            body.put("retry_after_seconds", retryAfter);
            String rid = MDC.get("requestId");
            if (rid != null) body.put("request_id", rid);
            return ResponseEntity.status(429).header("Retry-After", String.valueOf(retryAfter)).body(body);
        }
        // Olay bağlarının yetişmesi sınırdan SONRA (PDF / önizleme gibi — inceleme 2026-12-25): adresi olmayan ya da sınıra
        // takılan istek rapor satırını kilitleyip senkron yazmaz
        r = incidentCatchUp(r);
        TechErrorReportSender.Delivery delivery = TechErrorApprovalService.approvalRequired(ch)
                ? TechErrorReportSender.Delivery.EXECUTIVE : TechErrorReportSender.Delivery.TEAM;
        TechErrorReportSender.Result res;
        try {
            res = sender.sendTest(r, ch, team, delivery, to.trim(), Msg.lang());
        } catch (RuntimeException e) {
            // Posta denenmediyse hak geri verilir: PDF sırası dolu / PDF sınırı aşıyor (inceleme 2026-10-17)
            if (e instanceof TechErrorReportService.PdfBusyException
                    || (e instanceof CodedConflictException c && "PDF_TOO_LARGE".equals(c.getCode()))) {
                releaseTestMail(key, reservedAt);
            }
            auditService.recordAction("TECH_ERROR_REPORT_TEST_MAIL", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                    AuditDetail.of("outcome", e instanceof TechErrorReportService.PdfBusyException ? "SKIPPED" : "FAILED",
                            "reason", failureReason(e), "delivery", delivery.name()));
            throw e;
        }
        // Adres denetime yazılmaz: alıcı oturumun kendisidir (aktör), kişi verisi kuralı
        auditService.recordAction("TECH_ERROR_REPORT_TEST_MAIL", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("outcome", res.state(), "delivery", delivery.name(), "pdf_bytes", res.pdfBytes(),
                        "channel", ch.getName(), "year", r.getReportYear(), "month", r.getReportMonth()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sent_to", res.to().isEmpty() ? to.trim() : res.to().get(0));
        data.put("status", res.state());
        switch (res.state()) {
            case "SENT", "QUEUED" -> { return ok(data); }
            case "SKIPPED" -> {
                return error(409, "MAIL_DISABLED", Msg.t(
                        "E-posta gönderimi sistemde kapalı ya da adresiniz pasif bir hesaba bağlı; test postası gönderilmedi. PDF'i indirip postayı önizlemeden kontrol edebilirsiniz.",
                        "E-mail sending is turned off, or your address belongs to an inactive account; the test mail wasn't sent. You can download the PDF and check the mail in the preview."), data);
            }
            default -> {
                return error(502, "MAIL_FAILED", Msg.t(
                        "E-posta sunucusu test postasını kabul etmedi. Birkaç dakika sonra tekrar deneyin; sorun sürerse sistem yöneticisine bildirin.",
                        "The mail server didn't accept the test mail. Try again in a few minutes; if it keeps happening, tell a system administrator."), data);
            }
        }
    }

    /**
     * Gönderim. İsteğe bağlı gövde {@code {extra_cc: "a@x.com, b@y.com"}} (R18 / C13, 2026-10-18 — kullanıcı onayı): yalnız
     * BU gönderime ek Bilgi (CC) adresleri — kanalda saklanmaz; takıma ve yöneticilere gönderimde (onay sonrası otomatik
     * gönderimde değil). Kural {@link TechErrorReportSender#extraCc}: geçersiz adres / 10'dan fazla / Bilgi toplamı 20'yi aşıyor
     * → 400 {@code VALIDATION_FAILED} alan {@code extra_cc}, hiçbir şey yazılmaz. Dizi de kabul edilir (öğeler birleştirilir).
     */
    @PostMapping("/reports/{id}/send")
    public ResponseEntity<Map<String, Object>> send(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                    HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        String extraCc = extraCcOf(body);
        TechErrorReport r = incidentCatchUp(ownWritableReport(id, session));
        TechErrorChannel ch = service.channel(r.getChannelId());
        Team team = teams.findById(r.getTeamId()).orElseThrow(TechErrorReportController::notFoundChannel);
        // Yönetici alıcısı tanımlı kanal (S6): gönderim yalnız onaylı ve onaydan beri değişmemiş raporda, yöneticilere
        boolean required = TechErrorApprovalService.approvalRequired(ch);
        if (required && (!"APPROVED".equals(r.getApprovalState()) || r.getApprovalRev() == null
                || !Objects.equals(r.getApprovalRev(), r.getContentRev() == null ? 0L : r.getContentRev()))) {
            return error(409, "APPROVAL_REQUIRED", Msg.t(
                    "Bu kanalın raporları PO onayıyla gönderilir: önce \"Onaya gönder\" ile isteyin; PO onaylayınca rapor yöneticilere kendiliğinden gider. Onaydan sonra değişen rapor yeniden onay ister.",
                    "Reports of this channel are sent after PO approval: submit it with \"Send for approval\" first; once the PO approves, the report goes to the executives automatically. A report changed after approval needs approval again."),
                    Map.of("approval", approvalDto(rowOf(r))));
        }
        TechErrorReportSender.Result res;
        boolean extra = extraCc != null;
        try {
            // Ek Bilgi yoksa eski çağrılar (byte-identical yol); varsa teslim yolu açıkça verilir
            if (extra) {
                res = sender.send(r, ch, team, userId(session),
                        required ? TechErrorReportSender.Delivery.EXECUTIVE : TechErrorReportSender.Delivery.TEAM, extraCc);
            } else {
                res = required ? sender.send(r, ch, team, userId(session), TechErrorReportSender.Delivery.EXECUTIVE)
                        : sender.send(r, ch, team, userId(session));
            }
        } catch (FieldValidationException e) {
            throw e;            // giriş hatası (ek Bilgi): gönderim denenmedi, denetime yazılmaz
        } catch (CodedConflictException e) {
            // Önceki gönderim kuyrukta (R2a, MP-41): hiçbir şey sahiplenilmedi / gönderilmedi — gönderim olarak denetlenmez
            if (!TechErrorReportSender.SEND_QUEUED.equals(e.getCode())) {
                auditService.recordAction("TECH_ERROR_REPORT_SEND", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                        AuditDetail.of("outcome", "FAILED", "reason", failureReason(e)));
            }
            throw e;
        } catch (RuntimeException e) {
            auditService.recordAction("TECH_ERROR_REPORT_SEND", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                    AuditDetail.of("outcome", e instanceof TechErrorReportService.PdfBusyException ? "SKIPPED" : "FAILED",
                            "reason", failureReason(e)));
            throw e;
        }
        List<String> resCc = res.cc() == null ? List.of() : res.cc();
        auditService.recordAction("TECH_ERROR_REPORT_SEND", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                extra ? AuditDetail.of("outcome", res.state(), "recipients", res.to().size(), "pdf_bytes", res.pdfBytes(),
                        "channel", ch.getName(), "year", r.getReportYear(), "month", r.getReportMonth(), "cc", resCc.size(), "extra_cc", true)
                        : AuditDetail.of("outcome", res.state(), "recipients", res.to().size(), "pdf_bytes", res.pdfBytes(),
                        "channel", ch.getName(), "year", r.getReportYear(), "month", r.getReportMonth()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", res.state());
        data.put("to", res.to());
        data.put("cc", resCc);
        data.put("subject", res.subject());
        data.put("pdf_bytes", res.pdfBytes());
        switch (res.state()) {
            case "SENT", "QUEUED" -> { return ok(data); }
            case "SKIPPED" -> {
                return error(409, "MAIL_DISABLED", Msg.t(
                        "E-posta gönderimi sistemde kapalı ya da alıcı adresleri pasif kullanıcılara ait; rapor gönderilmedi. PDF'i indirip elle iletebilirsiniz.",
                        "E-mail sending is turned off, or the recipient addresses belong to inactive users; the report wasn't sent. You can download the PDF and forward it yourself."), data);
            }
            default -> {
                return error(502, "MAIL_FAILED", Msg.t(
                        "E-posta sunucusu raporu kabul etmedi. Birkaç dakika sonra tekrar deneyin; sorun sürerse PDF'i indirip elle iletin ve sistem yöneticisine bildirin.",
                        "The mail server didn't accept the report. Try again in a few minutes; if it keeps happening, download the PDF, forward it yourself and tell a system administrator."), data);
            }
        }
    }

    // ── PO onayı (2026-10-17, S6) ─────────────────────────────────────────────────────────────────────

    @GetMapping("/reports/{id}/approval")
    public ResponseEntity<Map<String, Object>> approval(@PathVariable Long id, HttpSession session) {
        requireRead(session);
        TechErrorReport r = readableReport(id, session);
        TechErrorChannel ch = service.channel(r.getChannelId());
        Team team = teams.findById(r.getTeamId()).orElse(null);
        boolean writer = permissions.allows(session, CRUD, "edit");
        return ok(approvalDetail(r, ch, team, session, writer));
    }

    @PostMapping("/reports/{id}/approval/request")
    public ResponseEntity<Map<String, Object>> requestApproval(@PathVariable Long id, HttpSession session, HttpServletRequest request) {
        requireWrite(session);
        TechErrorApprovalService a = requireApprovals();
        TechErrorReport r = incidentCatchUp(ownWritableReport(id, session));
        TechErrorChannel ch = service.channel(r.getChannelId());
        Team team = teams.findById(r.getTeamId()).orElseThrow(TechErrorReportController::notFoundChannel);
        TechErrorApprovalService.RequestResult res;
        try {
            res = a.request(r, ch, team, userId(session));
        } catch (RuntimeException e) {
            auditService.recordAction("TECH_ERROR_REPORT_APPROVAL_REQUEST", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                    AuditDetail.of("outcome", "FAILED", "reason", e instanceof CodedConflictException c ? c.getCode() : e.getClass().getSimpleName()));
            throw e;
        }
        auditService.recordAction("TECH_ERROR_REPORT_APPROVAL_REQUEST", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("outcome", "PENDING", "approvers", res.approvers().size(), "mailed", res.mailed(), "failed", res.failed(),
                        "mail_problem", res.mailProblem(), "channel", ch.getName(), "year", r.getReportYear(), "month", r.getReportMonth()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", "pending");
        data.put("approvers", approverRows(res.approvers()));
        data.put("mailed", res.mailed());
        data.put("failed", res.failed());
        data.put("mail_problem", res.mailProblem());
        data.put("approval", approvalDto(rowOf(service.report(id))));
        return ok(data);
    }

    @PostMapping("/reports/{id}/approval/decide")
    public ResponseEntity<Map<String, Object>> decideApproval(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                              HttpSession session, HttpServletRequest request) {
        requireRead(session);
        if (!permissions.allows(session, APPROVE, "execute")) throw new SecurityException(APPROVE + " yetkisi gerekli");
        TechErrorApprovalService a = requireApprovals();
        TechErrorReport r = readableReport(id, session);
        TechErrorChannel ch = service.channel(r.getChannelId());
        Team team = teams.findById(r.getTeamId()).orElseThrow(TechErrorReportController::notFoundChannel);
        Map<String, Object> b = body == null ? Map.of() : body;
        String decision = b.get("decision") == null ? "" : String.valueOf(b.get("decision")).trim().toLowerCase(Locale.ROOT);
        if (!"approve".equals(decision) && !"reject".equals(decision)) {
            throw new FieldValidationException("decision", Msg.t("Karar 'approve' ya da 'reject' olmalı.", "The decision must be 'approve' or 'reject'."));
        }
        boolean approve = "approve".equals(decision);
        String note = b.get("note") == null ? null : String.valueOf(b.get("note"));
        String event = approve ? "TECH_ERROR_REPORT_APPROVE" : "TECH_ERROR_REPORT_REJECT";
        TechErrorApprovalService.Decision d;
        try {
            d = a.decide(r, ch, team, userId(session), approve, note, "app");
        } catch (RuntimeException e) {
            auditService.recordAction(event, session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                    AuditDetail.of("outcome", "FAILED", "reason", e instanceof CodedConflictException c ? c.getCode() : e.getClass().getSimpleName()));
            throw e;
        }
        auditService.recordAction(event, session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("via", "app", "channel", ch.getName(), "send_state", d.send() == null ? d.sendError() : d.send().state(),
                        "recipients", d.send() == null ? 0 : d.send().to().size()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", d.state().toLowerCase(Locale.ROOT));
        data.put("send_state", d.send() == null ? null : d.send().state());
        data.put("send_error", d.sendError());
        data.put("sent_to", d.send() == null ? List.of() : d.send().to());
        data.put("approval", approvalDto(rowOf(service.report(id))));
        return ok(data);
    }

    private TechErrorApprovalService requireApprovals() {
        if (approvals == null) {
            throw new CodedConflictException("APPROVAL_UNAVAILABLE", Msg.t("Onay akışı bu sunucuda kullanılamıyor.",
                    "The approval flow is not available on this server."));
        }
        return approvals;
    }

    /**
     * Onay bloğunun ayrıntısı: akış var mı (kanalda yönetici alıcısı), alıcı sayısı, onaylayıcılar (ad; e-postası
     * olmayan uygulama içinden onaylar), isteyen / karar veren adı, bu oturum isteyebilir / karar verebilir mi.
     */
    private Map<String, Object> approvalDetail(TechErrorReport r, TechErrorChannel ch, Team team, HttpSession session, boolean writer) {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean required = TechErrorApprovalService.approvalRequired(ch);
        List<String> execs = TechErrorReportSender.executiveRecipients(ch);
        boolean sharedOnly = SessionScope.viewableOnlyByGrant(session, r.getTeamId());   // kişi verisi paylaşımla görünmez
        m.put("required", required);
        m.put("executive_count", execs.size());
        m.put("executive_emails", sharedOnly ? null : execs);
        List<TechErrorApprovalService.Approver> apps = approvals == null || team == null ? List.of() : approvals.approvers(team.getId());
        m.put("approvers", approverRows(apps, sharedOnly));
        m.put("approver_count", apps.size());
        Map<Long, String> names = service.displayNames(Arrays.asList(r.getApprovalRequestedById(), r.getApprovalDecidedById()));
        m.put("requested_by_name", nameOf(names, r.getApprovalRequestedById()));
        m.put("decided_by_name", nameOf(names, r.getApprovalDecidedById()));
        Map<String, Object> a = approvalDto(rowOf(r));
        m.put("approval", a);
        String state = String.valueOf(a.get("state"));
        boolean canWrite = writer && canWriteOwn(session, r.getTeamId());        // onay / gönderim paylaşımla açılmaz (9. sürüm)
        // İstenebilir: akış var, onaylayıcı var ve istek yok / reddedildi / eskidi; bekleyen istek sessiz süreden eskiyse
        // yeniden gönderilebilir (hatırlatma); ONAYLI ve değişmemiş rapor yeniden istenmez (onay boşa gitmesin — inceleme 2026-10-17)
        Instant now = service.now();
        boolean resend = "pending".equals(state) && r.getApprovalRequestedAt() != null
                && r.getApprovalRequestedAt().isBefore(now.minus(TechErrorApprovalService.RESEND_AFTER));
        boolean requestable = required && !apps.isEmpty()
                && ("none".equals(state) || "rejected".equals(state) || "stale".equals(state) || resend);
        m.put("can_request", canWrite && requestable && approvals != null);
        m.put("resend", canWrite && resend && approvals != null);
        Long uid = userId(session);
        boolean approver = uid != null && apps.stream().anyMatch(ap -> uid.equals(ap.id()));
        m.put("is_approver", approver);
        // Akış kaldırıldıysa (yönetici alıcısı yok) karar verilmez — servis de 409 APPROVAL_FLOW_REMOVED der (inceleme 2026-10-18)
        m.put("can_decide", required && approver && "pending".equals(state) && permissions.allows(session, APPROVE, "execute"));
        // Onaylı ve onaydan beri değişmemiş rapor: yazabilen yöneticilere (yeniden) gönderebilir
        m.put("can_send_executive", canWrite && required && "approved".equals(state));
        return m;
    }

    private static List<Map<String, Object>> approverRows(List<TechErrorApprovalService.Approver> apps) {
        return approverRows(apps, false);
    }

    /** Onaylayıcı satırları; paylaşımla okuyana ad verilmez (kişi listesi) — yalnız sayı ve e-posta var/yok. */
    private static List<Map<String, Object>> approverRows(List<TechErrorApprovalService.Approver> apps, boolean nameless) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (TechErrorApprovalService.Approver a : apps) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", nameless ? null : a.name());
            row.put("has_email", a.email() != null);
            out.add(row);
        }
        return out;
    }

    // ── Kapsam ───────────────────────────────────────────────────────────────────────────────────────

    /**
     * Görünür takımlar: null = hepsi (kurum geneli görüntüleyici). Modül görünürlüğü (S6) takım bazlıysa kapsamdaki
     * takımlardan yalnız açık olanlar kalır — kurum geneli görüntüleyici her takımı görür (ayarı o yönetir).
     */
    static Set<Long> visibleTeamIds(HttpSession session) {
        if (SessionScope.isGlobalViewer(session)) return null;
        Set<Long> out = ownVisibleTeamIds(session);
        out.addAll(SessionScope.grantViewTeamIds(session));              // erişim paylaşımı (9. sürüm, 2026-10-17): VIEW ve üstü okur
        out.remove(null);
        out.removeIf(t -> !TechErrorVisibilityService.visible(t));
        return out;
    }

    /**
     * Takımın KENDİ kapsamı (paylaşım hariç) — yönetim yüzeyleri (Ayarlar → Teknik hata raporu genel bakışı) bunu kullanır:
     * yönetim alanları paylaşımla açılmaz (inceleme 2026-10-17). null = kurum geneli görüntüleyici.
     */
    static Set<Long> ownVisibleTeamIds(HttpSession session) {
        if (SessionScope.isGlobalViewer(session)) return null;
        Set<Long> out = new LinkedHashSet<>();
        List<Long> v = SessionScope.viewTeamIds(session);
        if (v != null) out.addAll(v);
        List<Long> m = SessionScope.manageTeamIds(session);
        if (m != null) out.addAll(m);
        out.addAll(SessionScope.memberTeamIds(session));
        out.remove(null);
        out.removeIf(t -> !TechErrorVisibilityService.visible(t));
        return out;
    }

    /**
     * Kişi verisi paylaşımla görünmez (proje kuralı, 4. inceleme turu 2026-10-12): yalnız paylaşımla okuyan kişi gönderim
     * alıcılarını (adresler) görmez — yalnız sayısı kalır. Yönetici alıcıları ve onaylayıcı adları ilgili DTO'larda maskelenir.
     */
    static Map<String, Object> maskSharedPeople(Map<String, Object> row, HttpSession session, Long teamId) {
        if (row == null || !SessionScope.viewableOnlyByGrant(session, teamId)) return row;
        Object to = row.get("last_sent_to");
        if (to != null) {
            row.put("last_sent_to", null);
            row.put("last_sent_count", TechErrorReportSender.parseAddresses(String.valueOf(to)).size());
        }
        return row;
    }

    static boolean canRead(HttpSession session, Long teamId) {
        if (teamId == null) return false;
        if (SessionScope.isGlobalViewer(session)) return true;
        Set<Long> v = visibleTeamIds(session);
        return v != null && v.contains(teamId);
    }

    /**
     * Rapor İÇERİĞİNİ yazma (değerler, görseller, rapor açma, şablonun son hâlini uygulama): takımın üyesi / yöneticisi
     * ya da takım erişim paylaşımında EDIT (ve üstü) düzeyi olan (9. sürüm, 2026-10-17 — kullanıcı isteği: "raporlar
     * paylaşıma açılabilsin"). Kanal / şablon / onay / gönderim / silme ve yönetici alıcıları {@link #canWriteOwn} ister.
     */
    static boolean canWrite(HttpSession session, Long teamId) {
        return canWriteOwn(session, teamId)
                || (teamId != null && TechErrorVisibilityService.visible(teamId) && SessionScope.grantedEdit(session, teamId));
    }

    /** Takımın KENDİ yazma kapsamı (paylaşım hariç): kanal açma / düzenleme / silme, şablon, onay isteği, gönderim, rapor silme. */
    static boolean canWriteOwn(HttpSession session, Long teamId) {
        if (teamId == null) return false;
        if (SessionScope.isGlobalAdmin(session)) return true;
        if (!TechErrorVisibilityService.visible(teamId)) return false;      // modül bu takıma kapalı (S6)
        return SessionScope.canManage(session, teamId) || SessionScope.isMemberOf(session, teamId);
    }

    /** Hiç gönderilmemiş taslak: takımın yazabileni siler; gönderilmiş rapor: yalnız yönetim kapsamı. Paylaşım silmez. */
    static boolean canDeleteReport(HttpSession session, Long teamId, Instant lastSentAt, String sendState) {
        if (!canWriteOwn(session, teamId)) return false;
        // Kuyruktaki gönderim teslim edilmiş olabilir: üye için "gönderilmiş" sayılır
        return (lastSentAt == null && !"QUEUED".equals(sendState)) || SessionScope.canManage(session, teamId);
    }

    private TechErrorChannel readableChannel(Long id, HttpSession session) {
        TechErrorChannel ch;
        try {
            ch = service.channel(id);
        } catch (NoSuchElementException e) {
            return null;
        }
        return canRead(session, ch.getTeamId()) ? ch : null;
    }

    private TechErrorChannel writableChannel(Long id, HttpSession session) {
        TechErrorChannel ch = readableChannel(id, session);
        if (ch == null) throw notFoundChannel();
        if (!canWriteOwn(session, ch.getTeamId())) {
            throw new SecurityException(Msg.t(
                    "Bu kanalı yalnız takımın üyeleri ve yöneticileri değiştirebilir.",
                    "Only the team's members and managers can change this channel."));
        }
        return ch;
    }

    private TechErrorReport readableReport(Long id, HttpSession session) {
        TechErrorReport r = service.report(id);
        if (!canRead(session, r.getTeamId())) {
            throw new NoSuchElementException(Msg.t(
                    "Rapor bulunamadı; silinmiş olabilir ya da görme yetkiniz yok. Listeyi yenileyin.",
                    "The report wasn't found; it may have been deleted or you can't see it. Refresh the list."));
        }
        return r;
    }

    private TechErrorReport writableReport(Long id, HttpSession session) {
        TechErrorReport r = readableReport(id, session);
        if (!canWrite(session, r.getTeamId())) {
            throw new SecurityException(Msg.t(
                    "Bu raporu yalnız takımın üyeleri ve yöneticileri (ya da düzenleme paylaşımı olanlar) değiştirebilir.",
                    "Only the team's members and managers (or people with an edit share) can change this report."));
        }
        return r;
    }

    /** Rapor AÇMA (içerik yazma kapsamı): takımın üyesi / yöneticisi ya da EDIT paylaşımı (9. sürüm); kanalı değiştirmez. */
    private TechErrorChannel contentWritableChannel(Long id, HttpSession session) {
        TechErrorChannel ch = readableChannel(id, session);
        if (ch == null) throw notFoundChannel();
        if (!canWrite(session, ch.getTeamId())) {
            throw new SecurityException(Msg.t(
                    "Bu kanalda rapor açmak için takımın üyesi ya da yöneticisi olmanız (ya da düzenleme paylaşımı almanız) gerekir.",
                    "To open a report in this channel you must be a member or manager of the team (or have an edit share)."));
        }
        return ch;
    }

    /** Gönderim / onay isteği / silme: paylaşımla DEĞİL — takımın kendi yazma kapsamı (9. sürüm). */
    private TechErrorReport ownWritableReport(Long id, HttpSession session) {
        TechErrorReport r = readableReport(id, session);
        if (!canWriteOwn(session, r.getTeamId())) {
            throw new SecurityException(Msg.t(
                    "Bu işlemi yalnız takımın üyeleri ve yöneticileri yapabilir; erişim paylaşımı raporu düzenletir, göndertmez.",
                    "Only the team's members and managers can do this; an access share lets you edit the report, not send it."));
        }
        return r;
    }

    private void requireRead(HttpSession session) {
        if (!permissions.allows(session, READ, "view")) throw new SecurityException(READ + " yetkisi gerekli");
        requireModuleVisible(session);
    }

    /** Modül görünürlüğü (S6): takım bazlıysa kapsamında açık bir takım olmayan kullanıcı 403 alır (arayüz menüyü de gizler). */
    static void requireModuleVisible(HttpSession session) {
        TechErrorVisibilityService v = TechErrorVisibilityService.current();
        if (v != null && !v.sessionSees(session)) {
            throw new SecurityException(Msg.t(
                    "Kanal teknik hata raporu modülü takımınız için açık değil. Gerekiyorsa sistem yöneticisi Ayarlar → Teknik hata raporu'ndan açar.",
                    "The channel technical error report module is not enabled for your team. A system administrator can enable it under Settings → Technical error report."));
        }
    }

    private void requireWrite(HttpSession session) {
        if (!permissions.allows(session, CRUD, "edit")) throw new SecurityException(CRUD + " yetkisi gerekli");
        requireModuleVisible(session);
    }

    // ── DTO ──────────────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> channelDto(TechErrorChannel ch, Team team, HttpSession session, boolean writer) {
        TemplateSummary t = templateSummaries.get(ch.getId(), ch.getTemplateVersion(), ch.getTemplateJson());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ch.getId());
        m.put("team_id", ch.getTeamId());
        m.put("team_name", team == null ? null : team.getName());
        m.put("name", ch.getName());
        m.put("description", ch.getDescription());
        m.put("active", ch.isActive());
        m.put("sort_order", ch.getSortOrder());
        m.put("template_version", ch.getTemplateVersion());
        m.put("template_updated_at", iso(ch.getTemplateUpdatedAt()));
        m.put("lang", t.lang());
        m.put("section_count", t.sections());
        m.put("field_count", t.fields());
        m.put("slot_count", t.slots());
        m.put("can_edit", writer && canWriteOwn(session, ch.getTeamId()));       // kanal / şablon: takımın kendi kapsamı
        m.put("can_report", writer && canWrite(session, ch.getTeamId()));        // rapor açma / içerik: paylaşım EDIT de (9. sürüm)
        m.put("can_delete", writer && SessionScope.canManage(session, ch.getTeamId()));
        m.put("can_manage", writer && SessionScope.canManage(session, ch.getTeamId()));
        m.put("shared_access", SessionScope.viewableOnlyByGrant(session, ch.getTeamId()));
        // PO onayı (S6): yönetici alıcıları (takımı yönetenler değiştirir) — doluysa gönderim onaya bağlı
        List<String> execs = TechErrorReportSender.executiveRecipients(ch);
        // Adresler kişi verisidir: yalnız paylaşımla okuyan sayıyı görür (inceleme 2026-10-17)
        m.put("executive_emails", SessionScope.viewableOnlyByGrant(session, ch.getTeamId()) ? null : ch.getExecutiveEmails());
        m.put("executive_count", execs.size());
        m.put("approval_required", !execs.isEmpty());
        // Kanal notları (2026-11-20, eklemeli — en sonda; yalnız oturumdan, kanal başına sorgu YOK): arayüz not uçlarını
        // bu bayraklara bakarak çağırır (yalnız görüntüleme paylaşımıyla gören çağırmaz)
        m.put("can_read_notes", permissions.allows(session, READ, "view")
                && TechErrorChannelNoteController.canReadNotes(session, ch.getTeamId()));
        m.put("can_edit_notes", writer && TechErrorChannelNoteController.canEditNotes(session, ch.getTeamId()));
        return m;
    }

    /** Liste / durum satırı. {@code status}: draft | sending | sent | changed (gönderimden sonra değişti). */
    static Map<String, Object> statusDto(TechErrorReportRepository.Row r, Instant now) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (r == null) return m;
        m.put("id", r.getId());
        m.put("channel_id", r.getChannelId());
        m.put("team_id", r.getTeamId());
        m.put("year", r.getReportYear());
        m.put("month", r.getReportMonth());
        m.put("status", status(r, now));
        m.put("send_state", r.getSendState());
        m.put("last_send_status", publicSendStatus(r.getSendState()));
        m.put("created_at", iso(r.getCreatedAt()));
        m.put("updated_at", iso(r.getUpdatedAt()));
        m.put("content_changed_at", iso(r.getContentChangedAt()));
        m.put("last_sent_at", iso(r.getLastSentAt()));
        m.put("last_attempt_at", iso(r.getLastAttemptAt()));
        m.put("last_sent_to", r.getLastSentTo());
        m.put("send_count", r.getSendCount());
        // Raporun kopyaladığı kanal şablonu sürümü (D19); null = bilinmiyor (arayüz "v0" / "vnull" yazmaz)
        m.put("template_version", r.getTemplateVersion());
        m.put("approval", approvalDto(r));
        return m;
    }

    /**
     * Onay bloğu (2026-10-17, S6): {@code state} none | pending | approved | rejected | stale (istek ya da onay, içerik
     * değiştiği için eskidi — yeniden onay gerekir). Kişi adları çağıranın eklediği ad haritasından (opak kimlik kuralı).
     */
    static Map<String, Object> approvalDto(TechErrorReportRepository.Row r) {
        Map<String, Object> a = new LinkedHashMap<>();
        String st = r.getApprovalState();
        long content = r.getContentRev() == null ? 0L : r.getContentRev();
        boolean stale = st != null && !"REJECTED".equals(st) && r.getApprovalRev() != null && content > r.getApprovalRev();
        a.put("state", st == null ? "none" : stale ? "stale" : st.toLowerCase(Locale.ROOT));
        a.put("raw_state", st);
        a.put("stale", stale);
        a.put("requested_at", iso(r.getApprovalRequestedAt()));
        a.put("decided_at", iso(r.getApprovalDecidedAt()));
        a.put("note", r.getApprovalNote());
        return a;
    }

    /** Varlıktan liste satırı görünümü (tek rapor okumasında ikinci sorgu olmasın). */
    static TechErrorReportRepository.Row rowOf(TechErrorReport r) {
        return new TechErrorReportRepository.Row() {
            public Long getId() { return r.getId(); }
            public Long getChannelId() { return r.getChannelId(); }
            public Long getTeamId() { return r.getTeamId(); }
            public Integer getReportYear() { return r.getReportYear(); }
            public Integer getReportMonth() { return r.getReportMonth(); }
            public Instant getCreatedAt() { return r.getCreatedAt(); }
            public Instant getUpdatedAt() { return r.getUpdatedAt(); }
            public Long getUpdatedById() { return r.getUpdatedById(); }
            public Instant getContentChangedAt() { return r.getContentChangedAt(); }
            public Long getContentRev() { return r.getContentRev(); }
            public Long getSentRev() { return r.getSentRev(); }
            public String getTitlePattern() { return r.getTitlePattern(); }
            public String getTemplateLang() { return r.getTemplateLang(); }
            public Integer getTemplateVersion() { return r.getTemplateVersion(); }
            public String getSendState() { return r.getSendState(); }
            public Instant getSendClaimedAt() { return r.getSendClaimedAt(); }
            public Instant getLastSentAt() { return r.getLastSentAt(); }
            public Long getLastSentById() { return r.getLastSentById(); }
            public String getLastSentTo() { return r.getLastSentTo(); }
            public Instant getLastAttemptAt() { return r.getLastAttemptAt(); }
            public String getLastSendStatus() { return r.getLastSendStatus(); }
            public int getSendCount() { return r.getSendCount(); }
            public String getApprovalState() { return r.getApprovalState(); }
            public Long getApprovalRev() { return r.getApprovalRev(); }
            public Instant getApprovalRequestedAt() { return r.getApprovalRequestedAt(); }
            public Long getApprovalRequestedById() { return r.getApprovalRequestedById(); }
            public Instant getApprovalDecidedAt() { return r.getApprovalDecidedAt(); }
            public Long getApprovalDecidedById() { return r.getApprovalDecidedById(); }
            public String getApprovalNote() { return r.getApprovalNote(); }
        };
    }

    /** Tek kaynak servistedir ({@link TechErrorReportService#reportStatus}) — dönem özeti de aynı kuralı okur. */
    static String status(TechErrorReportRepository.Row r, Instant now) {
        return TechErrorReportService.reportStatus(r, now);
    }

    /** Son denemenin sonucu (ham SMTP iletisi değil — yalnız sınıf). */
    static String publicSendStatus(String state) {
        if (state == null) return null;
        return switch (state) {
            case "SENT", "QUEUED", "SKIPPED", "FAILED", "SENDING" -> state.toLowerCase(Locale.ROOT);
            default -> null;
        };
    }

    private Map<String, Object> previousDto(TechErrorReport r, Template current) {
        Optional<TechErrorReport> prev = service.previousReport(r);
        if (prev.isEmpty()) return null;
        TechErrorReport p = prev.get();
        // Yalnız AYNI türdeki alan (inceleme 2026-10-13): kimliği başka bir alana geçmiş ya da türü değişmiş bir alanın geçen
        // ay değeri "geçen ay" ipucu olarak gösterilmez — sunucunun değişim hesabı da aynı süzgeci kullanır
        Template pt = TechErrorTemplate.fromStored(p.getTemplateJson());
        com.sitemonitor.service.techerror.TechErrorValues.Values pv =
                com.sitemonitor.service.techerror.TechErrorValues.fromStored(p.getValuesJson(), pt);
        Map<String, Object> fields = TechErrorReportService.sameTypeFields(pt, pv, current);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("year", p.getReportYear());
        m.put("month", p.getReportMonth());
        m.put("fields", fields);
        // Geçen ayın kısaltmaları (2026-10-18): "geçen ay" ipucu geçen ayın kendi yazımıyla ("4,4G") — yalnız yukarıdaki alanlar
        Map<String, Integer> units = TechErrorReportService.sameTypeUnits(pv, fields);
        if (!units.isEmpty()) m.put("units", units);
        return m;
    }

    /** Trend: aylar (eskiden yeniye) + alan → değerler (boş ay null). Değerler kayıtlı hâl; düzenleyici kendi ayını taslakla günceller. */
    private static Map<String, Object> trendDto(com.sitemonitor.service.techerror.TechErrorTrend tr) {
        if (tr == null) tr = com.sitemonitor.service.techerror.TechErrorTrend.empty();
        List<Map<String, Object>> months = new ArrayList<>();
        for (java.time.YearMonth ym : tr.months()) months.add(Map.of("year", ym.getYear(), "month", ym.getMonthValue()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("months", months);
        m.put("values", new LinkedHashMap<>(tr.values()));
        m.put("min_points", com.sitemonitor.service.techerror.TechErrorTrend.MIN_POINTS);
        return m;
    }

    /**
     * Aynı kanalın bu rapordan önceki ve sonraki EN YAKIN raporu (dönem sırası; ara ay boş olabilir) — rapor ekranında
     * tek tıkla geçiş. Kanalın rapor listesi zaten sınırlı ({@code reportRows}, ≤ 600 hafif satır); trend aynı listeyi
     * kullanır (bir kez okunur).
     */
    private Map<String, Object> neighborsDto(TechErrorReport r, List<TechErrorReportRepository.Row> rows) {
        int here = r.getReportYear() * 12 + r.getReportMonth();
        TechErrorReportRepository.Row prev = null, next = null;
        for (var row : rows) {
            int p = row.getReportYear() * 12 + row.getReportMonth();
            if (p < here && (prev == null || p > prev.getReportYear() * 12 + prev.getReportMonth())) prev = row;
            if (p > here && (next == null || p < next.getReportYear() * 12 + next.getReportMonth())) next = row;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("prev", prev == null ? null : Map.of("id", prev.getId(), "year", prev.getReportYear(), "month", prev.getReportMonth()));
        m.put("next", next == null ? null : Map.of("id", next.getId(), "year", next.getReportYear(), "month", next.getReportMonth()));
        return m;
    }

    private Map<String, Object> imageDto(TechErrorReportImageRepository.Meta i) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", i.getId());
        m.put("slot_id", i.getSlotId());
        m.put("content_type", i.getContentType());
        m.put("file_name", i.getFileName());
        m.put("width", i.getWidth());
        m.put("height", i.getHeight());
        m.put("size_bytes", i.getSizeBytes());
        m.put("uploaded_at", iso(i.getUploadedAt()));
        return m;
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────────────────────────────

    private static String nameOf(Map<Long, String> names, Long id) {
        return id == null || names == null ? null : names.get(id);
    }

    private static String iso(Instant i) {
        return i == null ? null : i.toString();
    }

    /**
     * Genel bakış takım satırının onay bilgisi (2026-11-15, eksikler penceresi — eklemeli): {@code approver_count} = aktif PO
     * üye sayısı (kişi adı / kimliği YOK, yalnız sayı) ve {@code can_approve} = bu kullanıcı onaylayıcı mı (rol izni + PO üye).
     * Onay servisi yoksa ya da okuma düşerse ikisi de {@code null} — "bilinmiyor"; istemci eksik saymaz.
     */
    private static void putApprovers(Map<String, Object> tm, Set<Long> approverIds, Long me, boolean mayApprove) {
        if (approverIds == null) {
            tm.put("approver_count", null);
            tm.put("can_approve", null);
            return;
        }
        tm.put("approver_count", approverIds.size());
        tm.put("can_approve", mayApprove && me != null && approverIds.contains(me));
    }

    /** Takımların onaylayıcı kimlikleri tek okumada; onay servisi yoksa / okuma düşerse null (bilinmiyor — eksik sayılmaz). */
    private Map<Long, Set<Long>> approverIdsOrNull(Set<Long> teamIds) {
        if (approvals == null) return null;
        if (teamIds.isEmpty()) return Map.of();
        try {
            return approvals.approverIdsByTeam(teamIds);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Long userId(HttpSession session) {
        Object v = session.getAttribute("userId");
        if (v instanceof Number n) return Long.valueOf(n.longValue());
        try { return v == null ? null : Long.valueOf(String.valueOf(v)); } catch (NumberFormatException e) { return null; }
    }

    private static Long parseId(String s) {
        try {
            long v = Long.parseLong(s.trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int intOf(Object o, String field) {
        if (o instanceof Number n) return n.intValue();
        if (o != null) {
            try { return Integer.parseInt(String.valueOf(o).trim()); } catch (NumberFormatException ignored) { /* aşağıda */ }
        }
        throw new FieldValidationException(field, "year".equals(field)
                ? Msg.t("Yıl seçin.", "Choose a year.") : Msg.t("Ay seçin.", "Choose a month."));
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /**
     * Gönderim gövdesinin {@code extra_cc}'si (R18 / C13): yok / boş → null (ek Bilgi yok); metin aynen; dizi → öğeler virgülle
     * birleşir; başka tür → 400 {@code extra_cc}. Uzunluk / adres kuralı {@link TechErrorReportSender#extraCc}'te.
     */
    static String extraCcOf(Map<String, Object> body) {
        if (body == null) return null;
        Object v = body.get("extra_cc");
        if (v == null) return null;
        String raw;
        if (v instanceof String s) {
            raw = s;
        } else if (v instanceof Collection<?> c) {
            if (c.size() > TechErrorReportSender.MAX_EXTRA_CC_INPUT) raw = "x".repeat(TechErrorReportSender.MAX_EXTRA_CC_INPUT + 1);
            else {
                StringBuilder sb = new StringBuilder();
                for (Object o : c) {
                    if (!(o instanceof String s)) throw extraCcType();
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(s);
                    if (sb.length() > TechErrorReportSender.MAX_EXTRA_CC_INPUT) break;
                }
                raw = sb.toString();
            }
        } else {
            throw extraCcType();
        }
        return raw.isBlank() ? null : raw;
    }

    private static FieldValidationException extraCcType() {
        return new FieldValidationException("extra_cc", Msg.t(
                "Ek Bilgi (CC) adresleri metin olarak gönderilmeli (virgülle ayrılmış). Sayfayı yenileyip tekrar deneyin.",
                "The extra CC addresses must be sent as text (separated by commas). Reload the page and try again."));
    }

    private static NoSuchElementException notFoundChannel() {
        return new NoSuchElementException(Msg.t(
                "Kanal bulunamadı; silinmiş olabilir ya da görme yetkiniz yok. Listeyi yenileyin.",
                "The channel wasn't found; it may have been deleted or you can't see it. Refresh the list."));
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        return ResponseEntity.ok(body);
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String code, String message, Map<String, Object> data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("code", code);
        body.put("error", message);
        String rid = MDC.get("requestId");
        if (rid != null) body.put("request_id", rid);
        body.put("data", data);
        return ResponseEntity.status(status).body(body);
    }
}
