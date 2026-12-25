package com.sitemonitor.service;

import com.sitemonitor.service.oncall.OnCallRotation;
import com.sitemonitor.service.oncall.OnCallService;
import com.sitemonitor.service.techerror.TechErrorApprovalService;
import com.sitemonitor.service.techerror.TechErrorVisibilityService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * "Görevlerim" (2026-12-03, D1): onayımı bekleyen raporlar, gecikmiş aksiyonlarım, yaklaşan nöbetim — gerçek SQL (H2
 * PostgreSQL kipi). Her tür kendi izniyle; izin yoksa sorgu YOK; başka kişinin / takımın işi listelenmez.
 */
class InboxTaskServiceTest {

    JdbcTemplate jdbc;
    InboxTaskService svc;
    TechErrorApprovalService approvals;
    OnCallService oncall;
    private TechErrorVisibilityService previousVisibility;

    @BeforeEach
    void setUp() {
        previousVisibility = TechErrorVisibilityService.current();
        TechErrorVisibilityService.setCurrent(null);
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:h2:mem:inboxtasks;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        jdbc = new JdbcTemplate(ds);
        for (String t : List.of("tech_error_reports", "tech_error_channels", "teams", "incident_action_items", "incident_records"))
            jdbc.update("DROP TABLE IF EXISTS " + t);
        jdbc.update("CREATE TABLE teams(id BIGINT, name VARCHAR(100))");
        jdbc.update("CREATE TABLE tech_error_channels(id BIGINT, name VARCHAR(120), team_id BIGINT, executive_emails VARCHAR(2000))");
        jdbc.update("CREATE TABLE tech_error_reports(id BIGINT, channel_id BIGINT, team_id BIGINT, report_year INT, report_month INT,"
                + " approval_state VARCHAR(16), approval_rev INT, content_rev INT, approval_requested_at VARCHAR(30))");
        jdbc.update("CREATE TABLE incident_records(id BIGINT, title VARCHAR(255), team_id BIGINT, team_name VARCHAR(255))");
        jdbc.update("CREATE TABLE incident_action_items(id BIGINT, incident_id BIGINT, title VARCHAR(255), status VARCHAR(20),"
                + " priority VARCHAR(10), owner_user_id BIGINT, due_date VARCHAR(10))");
        jdbc.update("INSERT INTO teams VALUES (1, 'Takım A'), (2, 'Takım B')");
        jdbc.update("INSERT INTO tech_error_channels VALUES (10, 'Mobil', 1, 'yonetici@example.com'), (11, 'Web', 1, NULL), (12, 'Şube', 2, 'y@example.com')");
        jdbc.update("INSERT INTO tech_error_reports VALUES "
                + "(100, 10, 1, 2026, 11, 'PENDING', 3, 3, '2026-12-01T08:00:00'),"   // görev
                + "(101, 10, 1, 2026, 10, 'PENDING', 2, 3, '2026-11-01T08:00:00'),"   // eskimiş (içerik onaydan sonra değişti)
                + "(102, 11, 1, 2026, 11, 'PENDING', 1, 1, '2026-12-01T09:00:00'),"   // kanalın onay akışı yok
                + "(103, 10, 1, 2026, 9, 'APPROVED', 1, 1, '2026-10-01T08:00:00'),"   // karar verilmiş
                + "(104, 12, 2, 2026, 11, 'PENDING', 1, 1, '2026-12-01T10:00:00')");  // onaylayıcısı olmadığım takım
        String yesterday = LocalDate.now(ZoneId.of("Europe/Istanbul")).minusDays(1).toString();
        String tomorrow = LocalDate.now(ZoneId.of("Europe/Istanbul")).plusDays(1).toString();
        jdbc.update("INSERT INTO incident_records VALUES (500, 'Ödeme kesintisi', 1, 'Takım A')");
        jdbc.update("INSERT INTO incident_action_items VALUES "
                + "(1, 500, 'Kök neden belgesi', 'OPEN', 'HIGH', 42, '" + yesterday + "'),"
                + "(2, 500, 'İzleme ekle', 'IN_PROGRESS', 'LOW', 42, '" + tomorrow + "'),"    // süresi geçmemiş
                + "(3, 500, 'Bitti', 'DONE', 'LOW', 42, '" + yesterday + "'),"                // kapanmış
                + "(4, 500, 'Başkasının', 'OPEN', 'LOW', 7, '" + yesterday + "'),"           // başka kişi
                + "(5, 500, 'Tarihsiz', 'OPEN', 'LOW', 42, NULL)");
        svc = new InboxTaskService(jdbc);
        approvals = mock(TechErrorApprovalService.class);
        oncall = mock(OnCallService.class);
        svc.setApprovals(approvals);
        svc.setOncall(oncall);
    }

    @AfterEach
    void restore() { TechErrorVisibilityService.setCurrent(previousVisibility); }

    private static InboxTaskService.Context ctx(boolean approvals, boolean actions, boolean oncall) {
        return new InboxTaskService.Context(42L, List.of(1L, 2L), approvals, actions, oncall, false, t -> false, false);
    }

    private static List<String> keysOf(List<InboxService.Item> items, String kind) {
        return items.stream().filter(i -> kind.equals(i.kind())).map(InboxService.Item::key).toList();
    }

    @Test
    @DisplayName("onay bekleyen: yalnız onaylayıcısı olduğum takımın, eskimemiş, onay akışı açık raporu; bağlantı raporu açar")
    void approvalPending() {
        when(approvals.approverIdsByTeam(any())).thenReturn(Map.of(1L, Set.of(42L, 9L), 2L, Set.of(7L)));
        List<InboxService.Item> items = svc.items(ctx(true, false, false));
        assertThat(keysOf(items, "approval_pending")).containsExactly("approval:100:2026-12-01T08:00:00");
        InboxService.Item it = items.get(0);
        assertThat(it.title()).isEqualTo("Mobil");
        assertThat(it.sub()).isEqualTo("2026-11");
        assertThat(it.tab()).isEqualTo("channelreports");
        assertThat(it.params()).containsEntry("te_view", "report").containsEntry("te_ch", 10L).containsEntry("te_rep", 100L);
        assertThat(it.teamName()).isEqualTo("Takım A");
    }

    @Test
    @DisplayName("onay: modül takıma kapalıysa görev yok; onaylayıcı değilsem görev yok ve rapor sorgusu atılmaz")
    void approvalGates() {
        TechErrorVisibilityService v = mock(TechErrorVisibilityService.class);
        when(v.teamVisible(any())).thenReturn(false);
        TechErrorVisibilityService.setCurrent(v);
        when(approvals.approverIdsByTeam(any())).thenReturn(Map.of(1L, Set.of(42L)));
        assertThat(keysOf(svc.items(ctx(true, false, false)), "approval_pending")).isEmpty();
        TechErrorVisibilityService.setCurrent(null);
        when(approvals.approverIdsByTeam(any())).thenReturn(Map.of(1L, Set.of(9L)));
        assertThat(keysOf(svc.items(ctx(true, false, false)), "approval_pending")).isEmpty();
    }

    @Test
    @DisplayName("izin yoksa o türün sorgusu hiç atılmaz")
    void noPermissionNoQuery() {
        assertThat(svc.items(ctx(false, false, false))).isEmpty();
        verifyNoInteractions(approvals);
        verifyNoInteractions(oncall);
        assertThat(svc.items(new InboxTaskService.Context(null, List.of(1L), true, true, true, true, t -> true, true))).isEmpty();
    }

    @Test
    @DisplayName("gecikmiş aksiyon: yalnız bana atanmış, açık ve süresi dünden önce geçmiş; bağlantı 'gecikmiş, bana atanan' aksiyon listesi")
    void actionOverdue() {
        List<InboxService.Item> items = svc.items(ctx(false, true, false));
        assertThat(items).extracting(InboxService.Item::kind).containsOnly("action_overdue");
        assertThat(items).extracting(InboxService.Item::title).containsExactly("Kök neden belgesi");
        InboxService.Item it = items.get(0);
        assertThat(it.level()).isEqualTo("HIGH");
        assertThat(it.sub()).isEqualTo("Ödeme kesintisi");
        assertThat(it.tab()).isEqualTo("incident-history");
        assertThat(it.params()).containsEntry("ih_view", "actions").containsEntry("ih_amine", "1").containsEntry("ih_aover", "1");
    }

    @Test
    @DisplayName("yaklaşan nöbet: 24 saat içinde BAŞLAYAN dilimim; şu anki dilim, başkasının dilimi ve kesintisiz devam görev değil")
    void oncallUpcoming() {
        Instant now = Instant.now();
        Instant in3h = now.plus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        Instant in27h = now.plus(27, ChronoUnit.HOURS);
        when(oncall.upcomingSlotsChecked(any(), any(Duration.class))).thenReturn(Map.of(
                1L, List.of(
                        new OnCallRotation.Slot(7L, now.minus(1, ChronoUnit.HOURS), in3h, false, null),   // başkası, şu an
                        new OnCallRotation.Slot(42L, in3h, in27h, true, 5L)),                            // benim, 3 sa sonra
                2L, List.of(
                        new OnCallRotation.Slot(42L, now.minus(2, ChronoUnit.HOURS), now.plus(1, ChronoUnit.HOURS), false, null),  // şu an benim
                        new OnCallRotation.Slot(42L, now.plus(1, ChronoUnit.HOURS), now.plus(30, ChronoUnit.HOURS), true, 6L))));  // kesintisiz devam
        jdbc.update("DELETE FROM teams");
        jdbc.update("INSERT INTO teams VALUES (1, 'Takım A'), (2, 'Takım B')");
        List<InboxService.Item> items = svc.items(ctx(false, false, true));
        assertThat(items).hasSize(1);
        InboxService.Item it = items.get(0);
        assertThat(it.kind()).isEqualTo("oncall_upcoming");
        assertThat(it.teamId()).isEqualTo(1L);
        assertThat(it.title()).isEqualTo("Takım A");
        assertThat(it.tab()).isNull();                       // bilgi satırı
        assertThat(it.startedAt()).isNotNull();
        assertThat(it.endedAt()).isNotNull();
        assertThat(it.sub()).isEqualTo("override");
        verify(oncall).upcomingSlotsChecked(any(), any(Duration.class));
        verify(approvals, never()).approverIdsByTeam(any());
    }

    @Test
    @DisplayName("tür başına tavan: en çok MAX_PER_KIND aksiyon")
    void capPerKind() {
        String yesterday = LocalDate.now(ZoneId.of("Europe/Istanbul")).minusDays(1).toString();
        for (int i = 0; i < 30; i++)
            jdbc.update("INSERT INTO incident_action_items VALUES (?, 500, ?, 'OPEN', 'LOW', 42, ?)", 1000 + i, "a" + i, yesterday);
        assertThat(svc.items(ctx(false, true, false))).hasSize(InboxTaskService.MAX_PER_KIND);
    }

    @Test
    @DisplayName("bilinmeyen ≠ yok (2026-12-10): okunamayan tür satırsız ama kodu unreadable'da; izinsiz tür sorgulanmaz ve listede yok")
    void unreadableKindsAreReported() {
        when(approvals.approverIdsByTeam(any())).thenThrow(new RuntimeException("db down"));
        when(oncall.upcomingSlotsChecked(any(), any(Duration.class))).thenThrow(new RuntimeException("db down"));
        jdbc.update("DROP TABLE incident_action_items");
        InboxTaskService.Outcome all = svc.read(ctx(true, true, true));
        assertThat(all.items()).isEmpty();
        assertThat(all.unreadable()).containsExactly("approval_pending", "action_overdue", "oncall_upcoming");
        // İzni olmayan tür hiç sorgulanmaz ve "okunamadı" sayılmaz
        InboxTaskService.Outcome none = svc.read(ctx(false, false, false));
        assertThat(none.unreadable()).isEmpty();
        // Başarılı okuma: liste boş da olsa unreadable boş
        InboxTaskService fresh = new InboxTaskService(jdbc);
        assertThat(fresh.read(ctx(true, false, true)).unreadable()).isEmpty();   // servisler yok = tür yok, hata değil
        // items() eski sözleşme: satırlar (atmaz)
        assertThat(svc.items(ctx(true, true, true))).isEmpty();
    }

    @Test
    @DisplayName("yaklaşan hatırlatma: geciken HIGH, bugünkü WARNING, bayraklı HIGH; an İstanbul saatiyle Z'li; tarihsiz atlanır; izinsiz sorgu yok")
    void reminderDueItems() {
        com.sitemonitor.service.reminder.ReminderService rs = mock(com.sitemonitor.service.reminder.ReminderService.class);
        when(rs.sendTime()).thenReturn(java.time.LocalTime.of(9, 0));
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Istanbul"));
        com.sitemonitor.model.Reminder late = reminder(1L, "Geciken", today.minusDays(2).toString(), null, false);
        com.sitemonitor.model.Reminder soon = reminder(2L, "Bugün 17:00", today.toString(), "17:00", false);
        com.sitemonitor.model.Reminder flagged = reminder(3L, "Acil", today.plusDays(3).toString(), null, true);
        com.sitemonitor.model.Reminder undated = reminder(4L, "Tarihsiz", null, null, false);
        when(rs.dueForPerson(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(late, soon, flagged, undated));
        svc.setReminders(rs);
        InboxTaskService.Context withReminders = new InboxTaskService.Context(42L, List.of(1L), false, false, false, false,
                t -> false, false, true);
        List<InboxService.Item> items = svc.items(withReminders);
        assertThat(items).extracting(InboxService.Item::key).containsExactly(
                "reminder:1:" + today.minusDays(2), "reminder:2:" + today, "reminder:3:" + today.plusDays(3));
        assertThat(items).extracting(InboxService.Item::kind).containsOnly("reminder_due");
        assertThat(items).extracting(InboxService.Item::level).containsExactly("HIGH", "WARNING", "HIGH");
        InboxService.Item at17 = items.get(1);
        assertThat(at17.sub()).isEqualTo(today.toString());   // İstanbul günü — istemci bunu biçimler
        assertThat(at17.at()).isEqualTo(today.atTime(17, 0).atZone(ZoneId.of("Europe/Istanbul")).toInstant().toString());
        assertThat(items.get(0).at()).isEqualTo(today.minusDays(2).atTime(9, 0).atZone(ZoneId.of("Europe/Istanbul"))
                .toInstant().toString());
        assertThat(at17.tab()).isEqualTo("reminders");
        assertThat(at17.params()).containsEntry("rm_id", 2L);
        verify(rs).dueForPerson(org.mockito.ArgumentMatchers.eq(42L), any(), any(),
                org.mockito.ArgumentMatchers.eq(InboxTaskService.MAX_PER_KIND));

        // okunamazsa tür "okunamadı" (boş liste ≠ iş yok)
        when(rs.dueForPerson(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new RuntimeException("db down"));
        InboxTaskService.Outcome failed = svc.read(withReminders);
        assertThat(failed.items()).isEmpty();
        assertThat(failed.unreadable()).containsExactly("reminder_due");

        // izin yoksa hiç sorulmaz
        com.sitemonitor.service.reminder.ReminderService quiet = mock(com.sitemonitor.service.reminder.ReminderService.class);
        svc.setReminders(quiet);
        assertThat(svc.read(ctx(false, false, false)).unreadable()).isEmpty();
        verifyNoInteractions(quiet);
    }

    @Test
    @DisplayName("bana atanmış rutin görevi: takım başına bir satır, anahtar sayıyı taşır; okunamazsa tür okunamadı; izinsiz sorgu yok")
    void routineAssignedItems() {
        com.sitemonitor.service.oncallroutine.OnCallRoutineService rs =
                mock(com.sitemonitor.service.oncallroutine.OnCallRoutineService.class);
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Istanbul"));
        when(rs.assignedTasksFor(any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of(
                new com.sitemonitor.service.oncallroutine.OnCallRoutineService.AssignedRow(7L, "Ödeme Kanalları Ekibi", today, 3)));
        svc.setRoutines(rs);
        InboxTaskService.Context withRoutines = new InboxTaskService.Context(42L, List.of(7L), false, false, false, false,
                t -> false, false, false, true);
        List<InboxService.Item> items = svc.items(withRoutines);
        assertThat(items).hasSize(1);
        InboxService.Item it = items.get(0);
        assertThat(it.kind()).isEqualTo("routine_assigned");
        assertThat(it.key()).isEqualTo("routine-assigned:7:" + today + ":3");
        assertThat(it.sub()).isEqualTo("3");
        assertThat(it.at()).isEqualTo(today + "T00:00:00");
        assertThat(it.tab()).isEqualTo("oncallroutines");
        assertThat(it.params()).containsEntry("or_team", "7").containsEntry("or_view", "today");
        assertThat(InboxTaskService.KINDS).contains("routine_assigned");

        when(rs.assignedTasksFor(any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenThrow(new RuntimeException("db down"));
        InboxTaskService.Outcome failed = svc.read(withRoutines);
        assertThat(failed.items()).isEmpty();
        assertThat(failed.unreadable()).containsExactly("routine_assigned");

        com.sitemonitor.service.oncallroutine.OnCallRoutineService quiet =
                mock(com.sitemonitor.service.oncallroutine.OnCallRoutineService.class);
        svc.setRoutines(quiet);
        assertThat(svc.read(ctx(false, false, false)).unreadable()).isEmpty();
        verifyNoInteractions(quiet);
    }

    private static com.sitemonitor.model.Reminder reminder(Long id, String title, String due, String time, boolean flagged) {
        com.sitemonitor.model.Reminder r = new com.sitemonitor.model.Reminder();
        r.setId(id);
        r.setTitle(title);
        r.setDueDate(due);
        r.setDueTime(time);
        r.setFlagged(flagged);
        return r;
    }
}
