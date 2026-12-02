package com.sitemonitor.service;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.IncidentPostmortem;
import com.sitemonitor.model.IncidentRecord;
import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.IncidentPostmortemRepository;
import com.sitemonitor.repository.IncidentRecordRepository;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Haftalık raporun "Sistemden ekle" verisi (2026-11-26, P15) — gerçek JPQL (H2) ve gerçek bakım motoru üstünde: hafta
 * sınırı İstanbul Pazartesi 00:00 → sonraki Pazartesi; YALNIZ raporun takımı; ≤ 50 satır + truncated; okuma hatası 503
 * istisnası (asla "kayıt yok").
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class WeeklyReportFactsServiceTest {

    @Autowired IncidentRecordRepository incidentRepo;
    @Autowired IncidentPostmortemRepository postmortemRepo;
    @Autowired AlertEventRepository alertRepo;
    @Autowired CertificateInventoryRepository invRepo;
    @Autowired MaintenanceWindowRepository maintenanceRepo;

    private final RenewalForecastService renewals = mock(RenewalForecastService.class);
    private WeeklyReportFactsService facts;

    /** 2026-W46: İstanbul Pzt 2026-11-09 00:00 = 2026-11-08T21:00:00Z → 2026-11-15T21:00:00Z. */
    private static final String FROM = "2026-11-08T21:00:00";
    private static final String TO = "2026-11-15T21:00:00";
    /** Haftanın bitiminden sonra (açık alarm hafta sonuna kadar sayılır). */
    private static final Instant NOW = Instant.parse("2026-11-20T09:00:00Z");

    @BeforeEach
    void setUp() {
        facts = new WeeklyReportFactsService(incidentRepo, postmortemRepo, alertRepo, invRepo, maintenanceRepo,
                new MaintenanceService(maintenanceRepo), renewals);
        facts.clock = () -> NOW;
    }

    private static WeeklyReport report(Long team, Integer year, Integer week) {
        WeeklyReport r = new WeeklyReport();
        r.setId(77L); r.setTeamId(team); r.setReportYear(year); r.setWeekNo(week);
        return r;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> out) {
        return (List<Map<String, Object>>) out.get("rows");
    }

    // ── Hafta sınırı ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("hafta sınırı: İstanbul Pazartesi 00:00 → sonraki Pazartesi (UTC metin); 53. hafta yalnız 53 haftalık yılda")
    void weekBounds() {
        WeeklyReportFactsService.WeekBounds w = WeeklyReportFactsService.weekBounds(2026, 46);
        assertThat(w.fromIso()).isEqualTo(FROM);
        assertThat(w.toIso()).isEqualTo(TO);
        assertThat(w.to().getEpochSecond() - w.from().getEpochSecond()).isEqualTo(7 * 86_400L);
        // Yıl sınırı: 2027-W01 Pazartesi 2027-01-04
        assertThat(WeeklyReportFactsService.weekBounds(2027, 1).fromIso()).isEqualTo("2027-01-03T21:00:00");
        // 2026 53 haftalık (Perşembe 31 Aralık), 2025 değil
        assertThat(WeeklyReportFactsService.weekBoundsOrNull(2026, 53)).isNotNull();
        assertThat(WeeklyReportFactsService.weekBoundsOrNull(2025, 53)).isNull();
        assertThat(WeeklyReportFactsService.weekBoundsOrNull(2026, 0)).isNull();
        assertThat(WeeklyReportFactsService.weekBoundsOrNull(2026, 54)).isNull();
        assertThat(WeeklyReportFactsService.weekBoundsOrNull(null, 3)).isNull();
    }

    @Test
    @DisplayName("bilinmeyen tür 400 alan 'kind'; haftası okunamayan rapor boş satır (hiçbir şey okunmaz)")
    void unknownKindAndUnknownWeek() {
        assertThatThrownBy(() -> facts.facts(report(5L, 2026, 46), "alarms"))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class)
                .satisfies(e -> assertThat(((GlobalExceptionHandler.FieldValidationException) e).getFields()).containsOnlyKeys("kind"));
        assertThatThrownBy(() -> facts.facts(report(5L, 2026, 46), null))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
        Map<String, Object> out = facts.facts(report(5L, null, null), "incidents");
        assertThat(rows(out)).isEmpty();
        assertThat(out.get("truncated")).isEqualTo(false);
        assertThat(out.get("week_from")).isNull();
        // büyük / küçük harf ve boşluk serbest
        assertThat(facts.facts(report(5L, 2026, 46), "  Incidents ").get("kind")).isEqualTo("incidents");
    }

    // ── Olay kayıtları ───────────────────────────────────────────────────────────────────────────────────────────

    private IncidentRecord incident(String title, String occurredAt, Long team, Long createdByTeam, boolean sla) {
        IncidentRecord i = new IncidentRecord();
        i.setTitle(title); i.setOccurredAt(occurredAt); i.setSeverity("HIGH"); i.setStatus("RESOLVED");
        i.setCategory("APPLICATION"); i.setTeamId(team); i.setCreatedByTeamId(createdByTeam); i.setSlaBreached(sla);
        i.setDurationMinutes(42);
        return incidentRepo.save(i);
    }

    @Test
    @DisplayName("olaylar: takıma atanmış + atanmamış ve takımca açılmış; başka takıma atanmış ve hafta dışı yok; postmortem durumu; eski → yeni")
    void incidents() {
        IncidentRecord a = incident("İkinci", "2026-11-12T10:00:00", 5L, 9L, true);
        IncidentRecord b = incident("Birinci", "2026-11-09T08:00:00", null, 5L, false);
        incident("Başka takıma atanmış", "2026-11-10T08:00:00", 6L, 5L, true);
        incident("Önceki hafta", "2026-11-08T20:59:59", 5L, 5L, true);
        incident("Sonraki hafta", TO, 5L, 5L, true);
        IncidentPostmortem pm = new IncidentPostmortem();
        pm.setIncidentId(a.getId()); pm.setStatus("IN_REVIEW");
        postmortemRepo.save(pm);

        Map<String, Object> out = facts.facts(report(5L, 2026, 46), "incidents");
        assertThat(out.get("week_from")).isEqualTo(FROM);
        assertThat(out.get("week_to")).isEqualTo(TO);
        List<Map<String, Object>> rs = rows(out);
        assertThat(rs).extracting(m -> m.get("id")).containsExactly(b.getId(), a.getId());
        assertThat(rs.get(1)).containsEntry("sla_breached", true).containsEntry("postmortem_status", "IN_REVIEW")
                .containsEntry("duration_minutes", 42).containsEntry("severity", "HIGH");
        assertThat(rs.get(0).get("postmortem_status")).isNull();
        assertThat(out.get("truncated")).isEqualTo(false);

        // P14 önerilerinin sayıları aynı takım + hafta kuralıyla
        assertThat(incidentRepo.countWeeklySlaBreached(5L, FROM, TO)).isEqualTo(1);
        assertThat(incidentRepo.countWeeklyOpenPostmortems(5L, FROM, TO)).isEqualTo(1);
        pm.setStatus("PUBLISHED");
        postmortemRepo.save(pm);
        assertThat(incidentRepo.countWeeklyOpenPostmortems(5L, FROM, TO)).isZero();
        assertThat(incidentRepo.countWeeklySlaBreached(6L, FROM, TO)).isEqualTo(1);
    }

    @Test
    @DisplayName("olaylar: 50 satır tavanı + truncated")
    void incidentsTruncated() {
        for (int i = 0; i < 52; i++) incident("Olay " + i, String.format("2026-11-10T%02d:%02d:00", i / 60, i % 60), 5L, 5L, false);
        Map<String, Object> out = facts.facts(report(5L, 2026, 46), "incidents");
        assertThat(rows(out)).hasSize(WeeklyReportFactsService.MAX_ROWS);
        assertThat(out.get("truncated")).isEqualTo(true);
    }

    // ── Kesintiler ───────────────────────────────────────────────────────────────────────────────────────────────

    private AlertEvent alert(String domain, String type, Long team, String created, String resolved, String ctx) {
        AlertEvent e = new AlertEvent();
        e.setDomain(domain); e.setAlertType(type); e.setAlertLevel("HIGH"); e.setAcknowledged(false);
        e.setResolved(resolved != null); e.setResolvedAt(resolved); e.setCreatedAt(created); e.setTeamId(team);
        e.setContextJson(ctx);
        return alertRepo.save(e);
    }

    private void inventory(String domain, Long sy, Long ug) {
        CertificateInventory c = new CertificateInventory();
        c.setDomain(domain); c.setPort(443); c.setTeamId(sy); c.setUgTeamId(ug); c.setActive(true);
        invRepo.save(c);
    }

    @Test
    @DisplayName("kesintiler: kesin sahiplik (bağımsız izleme yalnız damga, türev Port envanter SY/UG), haftaya kırpılmış dakika, açık alarm hafta sonuna, hedef maskeli; yavaşlık sayılmaz")
    void outages() {
        inventory("shared.example.com", 5L, 8L);
        // Takım 5'in bağımsız HTTP izlemesi; hafta öncesinde başladı, içinde kapandı → hafta başından itibaren 60 dk
        AlertEvent http = alert("https://shared.example.com/health?token=gizli", "HTTP_DOWN", 5L,
                "2026-11-08T20:00:00", "2026-11-08T22:00:00", "{\"team_id\":5}");
        // Envanter türevi Port (damgasız) → SY 5 + UG 8; haftanın sonunda hâlâ açık → hafta sonuna kadar
        AlertEvent port = alert("shared.example.com", "PORT_DOWN", null, "2026-11-15T20:00:00", null, "{}");
        // Takım 9'un bağımsız HTTP izlemesi aynı hostta → takım 5'in DEĞİL
        alert("shared.example.com", "HTTP_DOWN", 9L, "2026-11-10T07:00:00", "2026-11-10T08:00:00", "{\"team_id\":9}");
        // Yavaş yanıt kesinti değil
        alert("shared.example.com", "HTTP_SLOW", 5L, "2026-11-10T07:00:00", "2026-11-10T08:00:00", null);
        // Hafta öncesinde kapandı
        alert("shared.example.com", "HTTP_DOWN", 5L, "2026-11-01T07:00:00", "2026-11-02T08:00:00", null);
        // Haftadan sonra açıldı
        alert("shared.example.com", "HTTP_DOWN", 5L, TO, null, null);

        List<Map<String, Object>> rs = rows(facts.facts(report(5L, 2026, 46), "outages"));
        assertThat(rs).extracting(m -> m.get("alert_id")).containsExactly(http.getId(), port.getId());
        assertThat(rs.get(0)).containsEntry("minutes_in_week", 60L).containsEntry("open", false);
        assertThat(String.valueOf(rs.get(0).get("target"))).doesNotContain("gizli").contains("shared.example.com/health");
        assertThat(rs.get(1)).containsEntry("minutes_in_week", 60L).containsEntry("open", true);
        assertThat(rs.get(1).get("resolved_at")).isNull();

        // UG takımı (8) türev Port'u görür, bağımsız HTTP'yi görmez
        assertThat(rows(facts.facts(report(8L, 2026, 46), "outages"))).extracting(m -> m.get("alert_id"))
                .containsExactly(port.getId());
        // Takım 9 yalnız kendi alarmını
        assertThat(rows(facts.facts(report(9L, 2026, 46), "outages"))).hasSize(1);
    }

    /** Bölünmeden ÖNCEKİ tek sorgu (inceleme D9 öncesi) — üç parçalı sorgunun kâhini. */
    static final String SINGLE_OUTAGE_JPQL = """
            SELECT e.id, e.domain, e.alertType, e.alertLevel, e.teamId, e.createdAt, e.resolvedAt, e.resolved,
                   CASE WHEN e.alertType IN :contextTypes THEN e.contextJson ELSE NULL END
              FROM AlertEvent e
             WHERE e.alertType IN :types
               AND e.createdAt < :end
               AND (e.createdAt >= :start OR e.resolved = false OR e.resolvedAt >= :start)
               AND (e.teamId = :team OR EXISTS (
                       SELECT 1 FROM CertificateInventory ti
                        WHERE ti.domain = e.domain AND (ti.teamId = :team OR ti.ugTeamId = :team)))
             ORDER BY e.createdAt DESC, e.id DESC
            """;

    @Autowired jakarta.persistence.EntityManager em;

    @SuppressWarnings("unchecked")
    private List<Object[]> single(List<String> types, List<String> ctx, Long team, String start, String end, int limit) {
        return em.createQuery(SINGLE_OUTAGE_JPQL).setParameter("types", types).setParameter("contextTypes", ctx)
                .setParameter("team", team).setParameter("start", start).setParameter("end", end)
                .setMaxResults(limit).getResultList();
    }

    private static List<String> rowKeys(List<Object[]> rows) {
        List<String> out = new ArrayList<>();
        for (Object[] r : rows) out.add(java.util.Arrays.deepToString(r));
        return out;
    }

    @Test
    @DisplayName("D9: kesinti adayları ÜÇ parçaya bölündü — her tavanda ve takımda tek sorguyla BİREBİR aynı satırlar ve sıra (sınır anları, NULL resolved, eşit created_at, hafta dışı, tür dışı)")
    void outageSplitEqualsSingleQuery() {
        inventory("inv.example.com", 5L, 8L);
        inventory("other.example.com", 9L, null);
        String before = "2026-11-08T20:59:59";
        // hafta içinde açılan: sınır dahil (= başlangıç), eşit created_at iki satır (id sırası), bitişte değil (= son hariç)
        alert("inv.example.com", "HTTP_DOWN", null, FROM, null, "{}");
        alert("a.example.com", "HTTP_DOWN", 5L, "2026-11-10T10:00:00", "2026-11-10T11:00:00", null);
        alert("b.example.com", "PORT_DOWN", 5L, "2026-11-10T10:00:00", null, null);
        alert("c.example.com", "PING_DOWN", 5L, "2026-11-15T20:59:59", null, null);
        alert("d.example.com", "HTTP_DOWN", 5L, TO, null, null);                                  // = son → dışarıda
        alert("e.example.com", "HTTP_SLOW", 5L, "2026-11-11T10:00:00", null, null);              // tür dışı
        // haftadan önce açılıp hâlâ açık
        alert("f.example.com", "HTTP_DOWN", 5L, "2026-10-01T10:00:00", null, null);
        alert("inv.example.com", "PORT_DOWN", null, before, null, "{}");
        // haftadan önce açılıp hafta başından sonra çözülen (= başlangıç dahil, hafta sonundan sonra da)
        alert("g.example.com", "HTTP_DOWN", 5L, "2026-11-01T10:00:00", FROM, null);
        alert("h.example.com", "HTTP_DOWN", 5L, "2026-11-07T10:00:00", "2026-11-20T10:00:00", null);
        alert("inv.example.com", "DNS_FAILURE", null, "2026-11-08T10:00:00", "2026-11-09T10:00:00", "{}");
        // haftadan önce çözülmüş → dışarıda
        alert("i.example.com", "HTTP_DOWN", 5L, "2026-11-01T10:00:00", before, null);
        // açık ama resolved_at dolu (yeniden açılmış eski satır): ikinci parça verir, üçüncü VERMEZ (tek sorgu bir kez verirdi)
        AlertEvent reopened = alert("j.example.com", "HTTP_DOWN", 5L, "2026-11-02T10:00:00", "2026-11-09T09:00:00", null);
        reopened.setResolved(false);
        alertRepo.saveAndFlush(reopened);
        // çözülmüş ama resolved_at yok (eski satır) → tek sorguda da dışarıda
        AlertEvent legacy = alert("k.example.com", "HTTP_DOWN", 5L, "2026-11-03T10:00:00", null, null);
        legacy.setResolved(true);
        alertRepo.saveAndFlush(legacy);
        // hafta öncesinde açılıp hâlâ açık iki satır eşit created_at (id sırası parçalar arası da korunur)
        alert("l.example.com", "HTTP_DOWN", 5L, "2026-11-05T10:00:00", null, null);
        alert("m.example.com", "HTTP_DOWN", 5L, "2026-11-05T10:00:00", "2026-11-12T10:00:00", null);
        // başka takımın alarmları
        alert("other.example.com", "HTTP_DOWN", null, "2026-11-10T10:00:00", null, "{}");
        alert("n.example.com", "HTTP_DOWN", 9L, "2026-11-01T10:00:00", null, null);
        em.flush();
        em.clear();

        List<String> types = OutageCalendarService.DOWN_TYPES;
        List<String> ctx = OutageCalendarService.CONTEXT_TYPES.isEmpty() ? List.of("-") : OutageCalendarService.CONTEXT_TYPES;
        int totalForFive = single(types, ctx, 5L, FROM, TO, 1000).size();
        assertThat(totalForFive).as("kâhin takım 5 için anlamlı küme").isGreaterThanOrEqualTo(10);
        for (Long team : List.of(5L, 8L, 9L, 404L)) {
            for (int limit = 1; limit <= totalForFive + 2; limit++) {
                List<Object[]> expected = single(types, ctx, team, FROM, TO, limit);
                List<Object[]> actual = alertRepo.findWeeklyOutageRows(types, ctx, team, FROM, TO,
                        org.springframework.data.domain.PageRequest.of(0, limit));
                assertThat(rowKeys(actual)).as("takım %d tavan %d", team, limit).containsExactlyElementsOf(rowKeys(expected));
            }
        }
        // başka bir hafta da (hafta öncesi kolları farklı satırları kapsar)
        String from2 = "2026-11-01T21:00:00", to2 = FROM;
        assertThat(rowKeys(alertRepo.findWeeklyOutageRows(types, ctx, 5L, from2, to2,
                org.springframework.data.domain.PageRequest.of(0, 201))))
                .containsExactlyElementsOf(rowKeys(single(types, ctx, 5L, from2, to2, 201)));
    }

    @Test
    @DisplayName("D9 birleşim kuralı: hafta içindekiler önce, haftadan öncekiler created_at DESC, id DESC birleşir; tavan kesilir")
    void mergeWeeklyOutagePartsRule() {
        Object[] a1 = { 10L, null, null, null, null, "2026-11-10T10:00:00" };
        Object[] a2 = { 9L, null, null, null, null, "2026-11-09T10:00:00" };
        Object[] o1 = { 3L, null, null, null, null, "2026-11-05T10:00:00" };
        Object[] r1 = { 4L, null, null, null, null, "2026-11-05T10:00:00" };
        Object[] r2 = { 7L, null, null, null, null, "2026-11-07T10:00:00" };
        List<Object[]> merged = AlertEventRepository.mergeWeeklyOutageParts(List.of(a1, a2), List.<Object[]>of(o1),
                List.of(r2, r1), 10);
        assertThat(merged).containsExactly(a1, a2, r2, r1, o1);
        assertThat(AlertEventRepository.mergeWeeklyOutageParts(List.of(a1, a2), List.<Object[]>of(o1), List.of(r2, r1), 3))
                .containsExactly(a1, a2, r2);
        assertThat(AlertEventRepository.mergeWeeklyOutageParts(List.of(a1, a2), List.<Object[]>of(o1),
                List.<Object[]>of(r2), 1)).containsExactly(a1);
        assertThat(AlertEventRepository.mergeWeeklyOutageParts(List.of(), List.of(), List.of(), 5)).isEmpty();
    }

    @Test
    @DisplayName("D9: hafta içindekiler tavanı doldurursa haftadan önceki iki parça HİÇ sorulmaz")
    void outagePartsStopWhenCapFilled() {
        AlertEventRepository repo = mock(AlertEventRepository.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        List<Object[]> two = List.of(new Object[] { 2L, null, null, null, null, "2026-11-10T10:00:00" },
                new Object[] { 1L, null, null, null, null, "2026-11-09T10:00:00" });
        org.mockito.Mockito.doReturn(two).when(repo).findWeeklyOutageRowsOpenedIn(any(), any(), any(), any(), any(), any());
        assertThat(repo.findWeeklyOutageRows(List.of("HTTP_DOWN"), List.of("-"), 5L, FROM, TO,
                org.springframework.data.domain.PageRequest.of(0, 2))).hasSize(2);
        verify(repo, never()).findWeeklyOutageRowsStillOpen(any(), any(), any(), any(), any());
        verify(repo, never()).findWeeklyOutageRowsResolvedSince(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("okuma hatası → DataAccessResourceFailureException (genel işleyici 503) — asla boş liste")
    void readFailure() {
        AlertEventRepository broken = mock(AlertEventRepository.class);
        when(broken.findWeeklyOutageRows(any(), any(), anyLong(), anyString(), anyString(), any()))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("yavaş"));
        WeeklyReportFactsService s = new WeeklyReportFactsService(incidentRepo, postmortemRepo, broken, invRepo,
                maintenanceRepo, new MaintenanceService(maintenanceRepo), renewals);
        assertThatThrownBy(() -> s.facts(report(5L, 2026, 46), "outages"))
                .isInstanceOf(DataAccessResourceFailureException.class);
        RenewalForecastService brokenRenewals = mock(RenewalForecastService.class);
        when(brokenRenewals.sharedRenewalGroups()).thenThrow(new IllegalStateException("db"));
        inventory("r.example.com", 5L, null);
        WeeklyReportFactsService s2 = new WeeklyReportFactsService(incidentRepo, postmortemRepo, alertRepo, invRepo,
                maintenanceRepo, new MaintenanceService(maintenanceRepo), brokenRenewals);
        assertThatThrownBy(() -> s2.facts(report(5L, 2026, 46), "renewals"))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    // ── Bakım pencereleri ────────────────────────────────────────────────────────────────────────────────────────

    private MaintenanceWindow window(String name, Long team, boolean all, String startAt, int minutes, String recurrence,
                                     boolean active) {
        MaintenanceWindow w = new MaintenanceWindow();
        w.setName(name); w.setTeamId(team); w.setAllMonitors(all); w.setStartAt(startAt); w.setDurationMinutes(minutes);
        w.setRecurrence(recurrence); w.setActive(active); w.setTimezone("Europe/Istanbul");
        return maintenanceRepo.save(w);
    }

    @Test
    @DisplayName("bakım: takımın tek seferlik + günlük tekrarlı (7 oluşum) + kurum geneli 'tüm izlemeler'; başka takım ve duraklatılmış yok")
    void maintenance() {
        MaintenanceWindow once = window("Tek", 5L, false, "2026-11-11T22:00:00", 120, "NONE", true);
        MaintenanceWindow daily = window("Gece", 5L, false, "2026-10-01T23:00:00", 30, "DAILY", true);   // İstanbul 02:00
        MaintenanceWindow org = window("Kurum", null, true, "2026-11-13T00:00:00", 60, "NONE", true);
        window("Başka takım", 6L, false, "2026-11-11T22:00:00", 120, "NONE", true);
        window("Duraklatılmış", 5L, false, "2026-11-11T22:00:00", 120, "NONE", false);
        window("Kurum ama hedefli", null, false, "2026-11-11T22:00:00", 120, "NONE", true);

        List<Map<String, Object>> rs = rows(facts.facts(report(5L, 2026, 46), "maintenance"));
        assertThat(rs.stream().filter(m -> daily.getId().equals(m.get("window_id"))).count()).isEqualTo(7);
        assertThat(rs.stream().filter(m -> once.getId().equals(m.get("window_id"))).toList())
                .singleElement().satisfies(m -> {
                    assertThat(m.get("start")).isEqualTo("2026-11-11T22:00:00");
                    assertThat(m.get("end")).isEqualTo("2026-11-12T00:00:00");
                    assertThat(m.get("recurring")).isEqualTo(false);
                });
        assertThat(rs.stream().filter(m -> org.getId().equals(m.get("window_id"))).toList())
                .singleElement().satisfies(m -> assertThat(m.get("all_monitors")).isEqualTo(true));
        assertThat(rs).hasSize(9);
        // başlangıca göre sıralı
        List<String> starts = rs.stream().map(m -> String.valueOf(m.get("start"))).toList();
        assertThat(starts).isSorted();
        assertThat(facts.facts(report(5L, 2026, 46), "maintenance").get("truncated")).isEqualTo(false);
    }

    @Test
    @DisplayName("bakım: haftayla onlarca kez kesişen çok günlük günlük pencere pencere başına tavana kırpılır ve liste 'kırpıldı' der")
    void maintenancePerWindowCapIsReported() {
        // 30 gün süren GÜNLÜK pencere: hafta içinde başlayan 7 oluşum + önceki 30 günden taşanlar (~37) → tavanı aşar
        window("Uzun günlük", 5L, false, "2026-09-01T23:00:00", 30 * 24 * 60, "DAILY", true);
        Map<String, Object> out = facts.facts(report(5L, 2026, 46), "maintenance");
        assertThat(rows(out)).hasSize(WeeklyReportFactsService.OCCURRENCES_PER_WINDOW);
        assertThat(out.get("truncated")).isEqualTo(true);
    }

    @Test
    @DisplayName("bakım oluşum motoru: haftadan önce başlayıp içine taşan oluşum girer; 32 gün / üst sınır kırpar; duraklatılmış hiçbir şey vermez")
    void occurrencesBetween() {
        MaintenanceService ms = new MaintenanceService(maintenanceRepo);
        WeeklyReportFactsService.WeekBounds w = WeeklyReportFactsService.weekBounds(2026, 46);
        MaintenanceWindow spill = new MaintenanceWindow();
        spill.setName("Taşan"); spill.setStartAt("2026-11-08T20:00:00"); spill.setDurationMinutes(180); spill.setRecurrence("NONE");
        spill.setActive(true);
        assertThat(ms.occurrencesBetween(spill, w.from(), w.to(), 20)).hasSize(1);
        spill.setActive(false);
        assertThat(ms.occurrencesBetween(spill, w.from(), w.to(), 20)).isEmpty();

        MaintenanceWindow daily = new MaintenanceWindow();
        daily.setName("Günlük"); daily.setStartAt("2026-01-01T00:00:00"); daily.setDurationMinutes(60); daily.setRecurrence("DAILY");
        daily.setActive(true); daily.setTimezone("Europe/Istanbul");
        assertThat(ms.occurrencesBetween(daily, w.from(), w.to(), 3)).hasSize(3);                         // üst sınır
        assertThat(ms.occurrencesBetween(daily, w.from(), w.from().plusSeconds(400L * 86_400), 100)).hasSizeLessThanOrEqualTo(34);
        assertThat(ms.occurrencesBetween(daily, w.to(), w.from(), 10)).isEmpty();                          // ters aralık

        MaintenanceWindow weekly = new MaintenanceWindow();
        weekly.setName("Haftalık"); weekly.setStartAt("2026-01-01T07:00:00"); weekly.setDurationMinutes(60);
        weekly.setRecurrence("WEEKLY"); weekly.setDaysOfWeek("1,3"); weekly.setActive(true); weekly.setTimezone("Europe/Istanbul");
        assertThat(ms.occurrencesBetween(weekly, w.from(), w.to(), 20)).hasSize(2);   // Pazartesi + Çarşamba
    }

    // ── Sertifika yenilemeleri ───────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("yenilemeler: takımın (SY ya da UG) etkin alan adlarında bitişi UZATAN ve haftada görülen parmak izi değişimi; başka takım ve uzatmayan değişim yok")
    void renewals() {
        inventory("a.example.com", 5L, null);
        inventory("u.example.com", 3L, 5L);
        inventory("other.example.com", 6L, null);
        Map<String, List<Object[]>> groups = new LinkedHashMap<>();
        groups.put("a.example.com", List.of(
                new Object[] { "fp1", "2026-01-01T00:00:00", "2026-12-01T00:00:00" },
                new Object[] { "fp2", "2026-11-10T09:00:00", "2027-12-01T00:00:00" }));
        groups.put("u.example.com", new ArrayList<>(List.of(
                new Object[] { "fp1", "2026-01-01T00:00:00", "2026-12-01T00:00:00" },
                new Object[] { "fp2", "2026-11-11T09:00:00", "2026-11-30T00:00:00" },     // bitişi kısaltan → değil
                new Object[] { "fp3", "2026-11-20T09:00:00", "2027-12-01T00:00:00" })));   // hafta dışı
        groups.put("other.example.com", List.of(
                new Object[] { "fp1", "2026-01-01T00:00:00", "2026-12-01T00:00:00" },
                new Object[] { "fp2", "2026-11-12T09:00:00", "2027-12-01T00:00:00" }));
        when(renewals.sharedRenewalGroups()).thenReturn(groups);

        Map<String, Object> out = facts.facts(report(5L, 2026, 46), "renewals");
        assertThat(rows(out)).singleElement().satisfies(m -> {
            assertThat(m.get("domain")).isEqualTo("a.example.com");
            assertThat(m.get("renewed_at")).isEqualTo("2026-11-10T09:00:00");
            assertThat(m.get("prev_not_after")).isEqualTo("2026-12-01T00:00:00");
            assertThat(m.get("new_not_after")).isEqualTo("2027-12-01T00:00:00");
        });
        assertThat(out).doesNotContainKey("coverage_note");   // hafta saklama süresinin içinde

        // Saklama süresinden eski hafta → kısmi
        facts.clock = () -> Instant.parse("2028-01-01T00:00:00Z");
        assertThat(facts.facts(report(5L, 2026, 46), "renewals").get("coverage_note")).isEqualTo("partial");
    }

    @Test
    @DisplayName("yenilemeler: takımın etkin alan adı yoksa yenileme belleği hiç okunmaz")
    void renewalsNoDomainsNoRead() {
        inventory("other.example.com", 6L, null);
        assertThat(rows(facts.facts(report(5L, 2026, 46), "renewals"))).isEmpty();
        verify(renewals, never()).sharedRenewalGroups();
    }

    // ── Sınırlı okumalar (inceleme D9) ─────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("D9: bakım penceresi okuması takım + kurum geneli ile DB'de süzülür ve tavanlı (MAX + 1); tavanı aşan liste 'kırpıldı' der")
    void maintenanceWindowsReadIsBounded() {
        MaintenanceWindowRepository mockRepo = mock(MaintenanceWindowRepository.class);
        List<MaintenanceWindow> many = new ArrayList<>();
        for (int i = 0; i <= WeeklyReportFactsService.MAINTENANCE_WINDOWS_MAX; i++) {
            MaintenanceWindow w = new MaintenanceWindow();
            w.setId((long) i); w.setName("Uzak " + i); w.setTeamId(5L); w.setActive(true); w.setRecurrence("NONE");
            w.setStartAt("2030-01-01T00:00:00"); w.setDurationMinutes(30); w.setTimezone("Europe/Istanbul");
            many.add(w);
        }
        when(mockRepo.findActiveForTeamOrOrg(org.mockito.ArgumentMatchers.eq(5L), any())).thenReturn(many);
        WeeklyReportFactsService s = new WeeklyReportFactsService(incidentRepo, postmortemRepo, alertRepo, invRepo, mockRepo,
                new MaintenanceService(mockRepo), renewals);
        s.clock = () -> NOW;
        Map<String, Object> out = s.facts(report(5L, 2026, 46), "maintenance");
        assertThat(rows(out)).isEmpty();                       // hiçbiri haftada değil
        assertThat(out.get("truncated")).isEqualTo(true);      // ama liste tavanı aştı → eksik olabilir
        org.mockito.ArgumentCaptor<org.springframework.data.domain.Pageable> page =
                org.mockito.ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);
        verify(mockRepo).findActiveForTeamOrOrg(org.mockito.ArgumentMatchers.eq(5L), page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(WeeklyReportFactsService.MAINTENANCE_WINDOWS_MAX + 1);
        verify(mockRepo, never()).findByActiveTrue();         // kurumun tüm pencereleri okunmaz
    }

    @Test
    @DisplayName("D9: yenilemede takımın etkin alan adları DB'de süzülür ve tavanlı; tavanı aşan takımda liste 'kırpıldı' der")
    void renewalDomainsReadIsBounded() {
        CertificateInventoryRepository mockInv = mock(CertificateInventoryRepository.class);
        List<String> many = new ArrayList<>();
        for (int i = 0; i <= WeeklyReportFactsService.RENEWAL_DOMAINS_MAX; i++) many.add("d" + i + ".example.com");
        when(mockInv.findActiveDomainsOfTeam(org.mockito.ArgumentMatchers.eq(5L), any())).thenReturn(many);
        when(renewals.sharedRenewalGroups()).thenReturn(Map.of());
        WeeklyReportFactsService s = new WeeklyReportFactsService(incidentRepo, postmortemRepo, alertRepo, mockInv,
                maintenanceRepo, new MaintenanceService(maintenanceRepo), renewals);
        s.clock = () -> NOW;
        Map<String, Object> out = s.facts(report(5L, 2026, 46), "renewals");
        assertThat(rows(out)).isEmpty();
        assertThat(out.get("truncated")).isEqualTo(true);
        org.mockito.ArgumentCaptor<org.springframework.data.domain.Pageable> page =
                org.mockito.ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);
        verify(mockInv).findActiveDomainsOfTeam(org.mockito.ArgumentMatchers.eq(5L), page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(WeeklyReportFactsService.RENEWAL_DOMAINS_MAX + 1);
        verify(mockInv, never()).findAll();
    }

    @Test
    @DisplayName("D9: 'Sistemden ekle' ve öneri sorgularının HEPSİ sorgu zaman aşımı taşır (jakarta.persistence.query.timeout)")
    void everyFactsQueryHasATimeout() throws Exception {
        Object[][] methods = {
                { IncidentRecordRepository.class, "findWeeklyFacts" },
                { IncidentRecordRepository.class, "countWeeklySlaBreached" },
                { IncidentRecordRepository.class, "countWeeklyOpenPostmortems" },
                { IncidentPostmortemRepository.class, "statusForBounded" },
                { AlertEventRepository.class, "findWeeklyOutageRowsOpenedIn" },
                { AlertEventRepository.class, "findWeeklyOutageRowsStillOpen" },
                { AlertEventRepository.class, "findWeeklyOutageRowsResolvedSince" },
                { CertificateInventoryRepository.class, "findDomainOwnersInBounded" },
                { CertificateInventoryRepository.class, "findActiveDomainsOfTeam" },
                { MaintenanceWindowRepository.class, "findActiveForTeamOrOrg" },
        };
        for (Object[] m : methods) {
            java.lang.reflect.Method found = null;
            for (java.lang.reflect.Method x : ((Class<?>) m[0]).getMethods()) if (x.getName().equals(m[1])) found = x;
            assertThat(found).as("%s#%s", ((Class<?>) m[0]).getSimpleName(), m[1]).isNotNull();
            org.springframework.data.jpa.repository.QueryHints hints =
                    found.getAnnotation(org.springframework.data.jpa.repository.QueryHints.class);
            assertThat(hints).as("%s#%s zaman aşımı", ((Class<?>) m[0]).getSimpleName(), m[1]).isNotNull();
            assertThat(java.util.Arrays.stream(hints.value())
                    .anyMatch(h -> "jakarta.persistence.query.timeout".equals(h.name()) && Integer.parseInt(h.value()) > 0
                            && Integer.parseInt(h.value()) <= 10_000))
                    .as("%s#%s", ((Class<?>) m[0]).getSimpleName(), m[1]).isTrue();
        }
    }
}
