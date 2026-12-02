package com.sitemonitor.service;

import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.WeakAlgorithmExceptionRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import com.sitemonitor.util.TtlMemo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Bildirim kutusu haftalık rapor satırları (2026-11-26, P5): onayımı bekleyen ({@code weekly_approval}) ve iade edilen
 * ({@code weekly_rejected}) raporlar kişinin BİRİNCİL takımından, P1 / P4 kurallarıyla; modülü kapalı / pasif olduğu
 * BİLİNEN takım hiçbir haftalık satır almaz (son gün "rapor eksik" satırı dahil). Bağlam yoksa (izin yok / servis yok)
 * kutu bugünkü gibidir.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InboxWeeklyItemsTest {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");

    @Mock AlertEventRepository alertEventRepo;
    @Mock CertificateInventoryRepository inventoryRepo;
    @Mock MaintenanceWindowRepository maintenanceRepo;
    @Mock MaintenanceService maintenanceService;
    @Mock WeakAlgorithmExceptionRepository exceptionRepo;
    @Mock WeeklyReportRepository weeklyReportRepo;
    @Mock AppSettingsService appSettings;
    @Mock TeamRepository teamRepo;

    private final List<Object[]> openRows = new ArrayList<>();

    private static Team team(long id, String name, boolean active, boolean weekly) {
        Team t = new Team(); t.setId(id); t.setName(name); t.setActive(active); t.setWeeklyReportsEnabled(weekly);
        return t;
    }

    private InboxService service() {
        InboxService s = new InboxService(alertEventRepo, inventoryRepo, maintenanceRepo, maintenanceService, exceptionRepo,
                weeklyReportRepo, appSettings);
        ReflectionTestUtils.setField(s, "teamRepo", teamRepo);
        ReflectionTestUtils.setField(s, "cacheMs", 0L);   // her çağrı taze okuma — testler birbirini etkilemez
        ReflectionTestUtils.setField(s, "orgMemo", new TtlMemo<InboxService.OrgInbox>(4, System::currentTimeMillis));
        return s;
    }

    /** id, team, year, week, status, submittedAt, submittedBy, rejectedAt, rejectedBy */
    private void openRow(long id, long team, int year, int week, String status, String submittedAt, String submittedBy,
                         String rejectedAt, String rejectedBy) {
        openRows.add(new Object[]{id, team, year, week, status, submittedAt, submittedBy, rejectedAt, rejectedBy});
    }

    @BeforeEach
    void setUp() {
        openRows.clear();
        when(inventoryRepo.findActiveDomainTeams()).thenReturn(List.of());
        // 1: modül açık · 2: modül kapalı · 3: pasif (modül açık) · 4 listede YOK (bilinmeyen)
        when(teamRepo.findAll()).thenReturn(List.of(team(1, "Takım A", true, true), team(2, "Takım B", true, false),
                team(3, "Takım C", false, true)));
        when(alertEventRepo.findAllOpenOrderBySeverity()).thenReturn(List.of());
        when(alertEventRepo.findByResolvedAtGreaterThanEqual(anyString())).thenReturn(List.of());
        when(maintenanceRepo.findByActiveTrue()).thenReturn(List.of());
        when(exceptionRepo.findAll()).thenReturn(List.of());
        when(weeklyReportRepo.findInboxOpenRows(anyString(), any(Pageable.class))).thenAnswer(inv -> new ArrayList<>(openRows));
        // Son giriş günü BUGÜN (rapor eksik satırı için) — rapor yok
        String todayCode = LocalDate.now(IST).getDayOfWeek().name().substring(0, 3);
        when(appSettings.getString(eq(WeeklyReportDeadline.KEY_DAY), any())).thenReturn(todayCode);
        when(appSettings.getString(eq(WeeklyReportDeadline.KEY_TIME), any())).thenReturn("15:00");
        when(weeklyReportRepo.findByTeamIdAndReportYearAndWeekNo(anyLong(), anyInt(), anyInt())).thenReturn(Optional.empty());
    }

    private static final Predicate<Long> ALL = t -> true;

    private static String ago(long hours) { return ISO.format(Instant.now().minus(hours, ChronoUnit.HOURS)); }

    private static List<String> keys(List<InboxService.Item> items) {
        return items.stream().map(InboxService.Item::key).toList();
    }

    private static InboxService.Item find(List<InboxService.Item> items, String kind) {
        return items.stream().filter(i -> kind.equals(i.kind())).findFirst().orElse(null);
    }

    @Test
    @DisplayName("onaylayıcı: birincil takımın onay bekleyen raporu weekly_approval; anahtar + derin bağlantı parametreleri")
    void approvalForApprover() {
        String sub = ago(3);
        openRow(11, 1, 2026, 40, "PENDING_APPROVAL", sub, "Ali Veli", null, null);
        openRow(12, 2, 2026, 40, "PENDING_APPROVAL", sub, "Başka", null, null);   // başka takım (modül kapalı)
        openRow(13, 4, 2026, 40, "PENDING_APPROVAL", sub, "Başka", null, null);   // başka takım

        List<InboxService.Item> items = service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, true, false, 7));
        InboxService.Item a = find(items, "weekly_approval");
        assertThat(a).isNotNull();
        assertThat(a.key()).isEqualTo("weekly-approval:11:" + sub);
        assertThat(a.level()).isEqualTo("INFO");
        assertThat(a.title()).isEqualTo("W40");
        assertThat(a.sub()).isEqualTo("Ali Veli");
        assertThat(a.at()).isEqualTo(sub);
        assertThat(a.tab()).isEqualTo("weeklyreports");
        assertThat(a.params()).containsEntry("team", 1L).containsEntry("w_year", 2026).containsEntry("w_week", 40)
                .containsEntry("w_id", 11L);
        assertThat(a.teamId()).isEqualTo(1L);
        assertThat(a.teamName()).isEqualTo("Takım A");
        assertThat(keys(items)).noneMatch(k -> k.startsWith("weekly-approval:12:") || k.startsWith("weekly-approval:13:"));
    }

    @Test
    @DisplayName("onaylayıcı değil (üye / AUDIT): onay bekleyen raporu HABER OLARAK görmez")
    void approvalOnlyForApprover() {
        openRow(11, 1, 2026, 40, "PENDING_APPROVAL", ago(3), "Ali", null, null);
        assertThat(keys(service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, false, false, 7))))
                .noneMatch(k -> k.startsWith("weekly-approval:"));
        assertThat(keys(service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, false, true, 7))))
                .noneMatch(k -> k.startsWith("weekly-approval:"));
    }

    @Test
    @DisplayName("iade: süre içinde → weekly_rejected (WARNING, reddeden alt satırda); süre dolmuş + eski hafta → yok; AUDIT → yok")
    void rejectedWithinGrace() {
        String rej = ago(24);
        openRow(21, 1, 2020, 10, "REJECTED", ago(48), "Ali", rej, "PO Ayşe");        // eski hafta, süre içinde
        openRow(22, 1, 2020, 11, "REJECTED", ago(48), "Ali", ago(24 * 10), "PO");   // eski hafta, süre dolmuş (7 gün)

        List<InboxService.Item> items = service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, false, false, 7));
        InboxService.Item r = find(items, "weekly_rejected");
        assertThat(r).isNotNull();
        assertThat(r.key()).isEqualTo("weekly-rejected:21:" + rej);
        assertThat(r.level()).isEqualTo("WARNING");
        assertThat(r.title()).isEqualTo("W10");
        assertThat(r.sub()).isEqualTo("PO Ayşe");
        assertThat(r.at()).isEqualTo(rej);
        assertThat(r.params()).containsEntry("team", 1L).containsEntry("w_year", 2020).containsEntry("w_week", 10)
                .containsEntry("w_id", 21L);
        assertThat(keys(items)).noneMatch(k -> k.startsWith("weekly-rejected:22:"));

        // AUDIT düzenleyemez → iade haberi almaz
        assertThat(keys(service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, true, true, 7))))
                .noneMatch(k -> k.startsWith("weekly-rejected:"));
        // İade süresi kapalı (0) ve hafta penceresi dışı → yok
        assertThat(keys(service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, false, false, 0))))
                .noneMatch(k -> k.startsWith("weekly-rejected:"));
    }

    @Test
    @DisplayName("iade: hafta penceresi içinde (bu / geçen hafta) süre kapalı olsa da haber var (P4 zaman kuralı)")
    void rejectedInEditWindow() {
        LocalDate today = LocalDate.now(IST);
        int y = today.get(WeekFields.ISO.weekBasedYear()), w = today.get(WeekFields.ISO.weekOfWeekBasedYear());
        openRow(31, 1, y, w, "REJECTED", ago(5), "Ali", ago(24 * 30), "PO");
        assertThat(keys(service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, false, false, 0))))
                .anyMatch(k -> k.startsWith("weekly-rejected:31:"));
    }

    @Test
    @DisplayName("modülü kapalı / pasif takım: weekly_due, weekly_approval, weekly_rejected HİÇBİRİ yok")
    void moduleOffOrPassiveTeamGetsNothing() {
        openRow(41, 2, 2020, 10, "PENDING_APPROVAL", ago(3), "x", null, null);
        openRow(42, 2, 2020, 11, "REJECTED", ago(3), "x", ago(2), "PO");
        openRow(43, 3, 2020, 10, "PENDING_APPROVAL", ago(3), "x", null, null);
        openRow(44, 3, 2020, 11, "REJECTED", ago(3), "x", ago(2), "PO");

        List<InboxService.Item> off = service().build(ALL, List.of(2L), new InboxService.WeeklyContext(2L, true, false, 7));
        assertThat(keys(off)).noneMatch(k -> k.startsWith("weekly"));
        List<InboxService.Item> passive = service().build(ALL, List.of(3L), new InboxService.WeeklyContext(3L, true, false, 7));
        assertThat(keys(passive)).noneMatch(k -> k.startsWith("weekly"));
    }

    @Test
    @DisplayName("takım listesinde olmayan (bilinmeyen) takım: kapalı sayılmaz — 'rapor eksik' satırı bugünkü gibi kalır")
    void unknownTeamKeepsWeeklyDue() {
        List<InboxService.Item> items = service().build(ALL, List.of(4L, 1L), (InboxService.WeeklyContext) null);
        assertThat(keys(items)).anyMatch(k -> k.startsWith("weekly:4:")).anyMatch(k -> k.startsWith("weekly:1:"));
    }

    @Test
    @DisplayName("takımlar okunamazsa: kapalı takım BİLİNMEZ → süzgeç yok (bugünkü davranış), kutu düşmez")
    void teamsUnreadableNoFilter() {
        when(teamRepo.findAll()).thenThrow(new IllegalStateException("db"));
        List<InboxService.Item> items = service().build(ALL, List.of(2L), (InboxService.WeeklyContext) null);
        assertThat(keys(items)).anyMatch(k -> k.startsWith("weekly:2:"));
    }

    @Test
    @DisplayName("bağlam yok (izin yok / servis yok): yeni haftalık türler üretilmez; açık rapor satırları olsa da")
    void nullContextNoNewKinds() {
        openRow(11, 1, 2026, 40, "PENDING_APPROVAL", ago(3), "Ali", null, null);
        openRow(21, 1, 2020, 10, "REJECTED", ago(48), "Ali", ago(24), "PO");
        List<InboxService.Item> items = service().build(ALL, List.of(1L), (InboxService.WeeklyContext) null);
        assertThat(items).extracting(InboxService.Item::kind).doesNotContain("weekly_approval", "weekly_rejected");
        // Birincil takımı olmayan bağlam da üretmez
        List<InboxService.Item> noTeam = service().build(ALL, List.of(), new InboxService.WeeklyContext(null, true, false, 7));
        assertThat(noTeam).extracting(InboxService.Item::kind).doesNotContain("weekly_approval", "weekly_rejected");
    }

    @Test
    @DisplayName("açık raporlar okunamazsa: kutu düşmez, haftalık onay / iade satırı yok, görüntü saklanmaz (complete=false)")
    void openRowsReadFailure() {
        when(weeklyReportRepo.findInboxOpenRows(anyString(), any(Pageable.class))).thenThrow(new IllegalStateException("db"));
        InboxService s = service();
        InboxService.OrgInbox org = s.loadOrgInbox(Instant.now());
        assertThat(org.complete()).isFalse();
        assertThat(org.weeklyOpen()).isNull();
        List<InboxService.Item> items = s.build(ALL, List.of(1L), new InboxService.WeeklyContext(1L, true, false, 7));
        assertThat(items).extracting(InboxService.Item::kind).doesNotContain("weekly_approval", "weekly_rejected")
                .contains("weekly_due");
    }

    @Test
    @DisplayName("kurum okuması: açık raporlar tek sorgu, tavan WEEKLY_OPEN_MAX, pencere en uzun iade süresi + 1 gün")
    void orgReadIsBounded() {
        InboxService s = service();
        Instant now = Instant.parse("2026-11-26T09:00:00Z");
        s.loadOrgInbox(now);
        org.mockito.ArgumentCaptor<String> since = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Pageable> page = org.mockito.ArgumentCaptor.forClass(Pageable.class);
        org.mockito.Mockito.verify(weeklyReportRepo).findInboxOpenRows(since.capture(), page.capture());
        assertThat(since.getValue()).isEqualTo(ISO.format(now.minus(WeeklyReportEditRule.MAX_DAYS + 1L, ChronoUnit.DAYS)));
        assertThat(page.getValue().getPageSize()).isEqualTo(InboxService.WEEKLY_OPEN_MAX);
        assertThat(page.getValue().getPageNumber()).isZero();
    }

    @Test
    @DisplayName("bozuk satır (kısa dizi / kimliksiz) atlanır; diğerleri işlenir")
    void malformedRowsSkipped() {
        openRows.add(new Object[]{1L, 1L});
        openRows.add(new Object[]{null, 1L, 2026, 40, "PENDING_APPROVAL", ago(1), "x", null, null});
        openRow(11, 1, 2026, 40, "PENDING_APPROVAL", ago(3), "Ali", null, null);
        List<InboxService.Item> items = service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, true, false, 7));
        assertThat(items).filteredOn(i -> "weekly_approval".equals(i.kind())).extracting(InboxService.Item::key)
                .singleElement().asString().startsWith("weekly-approval:11:");
    }

    @Test
    @DisplayName("sıralama: haftalık onay / iade satırları 'rapor eksik' ile aynı önemde (rank 3), bakımın üstünde")
    void rankOfWeeklyItems() {
        openRow(11, 1, 2026, 40, "PENDING_APPROVAL", ago(30), "Ali", null, null);   // bakımdan daha ESKİ an
        MaintenanceWindow w = new MaintenanceWindow(); w.setId(7L); w.setName("Bakım"); w.setTeamId(1L); w.setActive(true);
        w.setStartAt(ago(1));
        when(maintenanceRepo.findByActiveTrue()).thenReturn(List.of(w));
        when(maintenanceService.isActiveAt(any(), any())).thenReturn(true);
        List<InboxService.Item> items = service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, true, false, 7));
        List<String> kinds = items.stream().map(InboxService.Item::kind).toList();
        assertThat(kinds).contains("weekly_approval", "maintenance_active");
        assertThat(kinds.indexOf("weekly_approval")).isLessThan(kinds.indexOf("maintenance_active"));
    }

    @Test
    @DisplayName("O2: onay yetkisi TEMBEL — takımda onay bekleyen rapor yoksa hiç sorulmaz; varsa en çok bir kez; okuma hatası kutuyu düşürmez")
    void approverCheckIsLazy() {
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.BooleanSupplier check = () -> { asked.incrementAndGet(); return true; };

        openRow(21, 1, 2020, 10, "REJECTED", ago(48), "Ali", ago(24), "PO");          // iade — onay sorusu gerektirmez
        openRow(12, 2, 2026, 40, "PENDING_APPROVAL", ago(3), "Başka", null, null);    // başka takım
        service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, check, false, 7));
        assertThat(asked.get()).as("birincil takımda onay bekleyen yok").isZero();

        openRow(11, 1, 2026, 40, "PENDING_APPROVAL", ago(3), "Ali", null, null);
        openRow(13, 1, 2026, 41, "PENDING_APPROVAL", ago(2), "Ali", null, null);
        List<InboxService.Item> items = service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, check, false, 7));
        assertThat(asked.get()).as("iki bekleyen rapor, tek soru").isEqualTo(1);
        assertThat(items).filteredOn(i -> "weekly_approval".equals(i.kind())).hasSize(2);

        java.util.function.BooleanSupplier failing = () -> { throw new IllegalStateException("db"); };
        List<InboxService.Item> safe = service().build(ALL, List.of(), new InboxService.WeeklyContext(1L, failing, false, 7));
        assertThat(safe).extracting(InboxService.Item::kind).doesNotContain("weekly_approval").contains("weekly_rejected");
        assertThat(new InboxService.WeeklyContext(1L, (java.util.function.BooleanSupplier) null, false, 7).approver()).isFalse();
    }

    @Test
    @DisplayName("D8: bu haftanın raporu iade edildiyse rapor başına TEK öğe — weekly_rejected kazanır, weekly_due düşer; başka takımın 'rapor eksik'i kalır")
    void oneItemPerReport() {
        LocalDate today = LocalDate.now(IST);
        int y = today.get(WeekFields.ISO.weekBasedYear()), w = today.get(WeekFields.ISO.weekOfWeekBasedYear());
        com.sitemonitor.model.WeeklyReport rej = new com.sitemonitor.model.WeeklyReport();
        rej.setStatus("REJECTED");
        when(weeklyReportRepo.findByTeamIdAndReportYearAndWeekNo(eq(1L), anyInt(), anyInt())).thenReturn(Optional.of(rej));
        openRow(31, 1, y, w, "REJECTED", ago(5), "Ali", ago(2), "PO");

        List<InboxService.Item> items = service().build(ALL, List.of(1L, 4L), new InboxService.WeeklyContext(1L, false, false, 7));
        assertThat(items).extracting(InboxService.Item::kind).contains("weekly_rejected");
        assertThat(keys(items)).noneMatch(k -> k.equals("weekly:1:" + y + "-" + w));
        assertThat(keys(items)).anyMatch(k -> k.equals("weekly:4:" + y + "-" + w));   // başka takım etkilenmez

        // iade haberi yoksa (AUDIT) 'rapor eksik' öğesi bugünkü gibi kalır
        List<InboxService.Item> audit = service().build(ALL, List.of(1L), new InboxService.WeeklyContext(1L, false, true, 7));
        assertThat(keys(audit)).anyMatch(k -> k.equals("weekly:1:" + y + "-" + w));
    }

    @Test
    @DisplayName("D8 saf kural: yalnız aynı takım + yıl + hafta düşer; parametresiz öğe dokunulmaz")
    void dropDueRule() {
        List<InboxService.Item> out = new ArrayList<>();
        out.add(new InboxService.Item("weekly:1:2026-40", "weekly_due", "WARNING", "W40", null, null, "weeklyreports",
                java.util.Map.of("team", 1L, "w_week", 40)));
        out.add(new InboxService.Item("weekly:1:2026-41", "weekly_due", "WARNING", "W41", null, null, "weeklyreports",
                java.util.Map.of("team", 1L, "w_week", 41)));
        out.add(new InboxService.Item("weekly-rejected:9:x", "weekly_rejected", "WARNING", "W40", null, null, "weeklyreports",
                java.util.Map.of("team", 1L, "w_year", 2026, "w_week", 40, "w_id", 9L)));
        out.add(new InboxService.Item("weekly-rejected:8:x", "weekly_rejected", "WARNING", "W?", null, null, "weeklyreports", null));
        InboxService.dropDueShadowedByRejected(out);
        assertThat(keys(out)).containsExactly("weekly:1:2026-41", "weekly-rejected:9:x", "weekly-rejected:8:x");
    }
}
