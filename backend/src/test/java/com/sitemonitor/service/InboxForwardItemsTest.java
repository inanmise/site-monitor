package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.repository.WeakAlgorithmExceptionRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import com.sitemonitor.service.forward.AlertForwardRouting;
import com.sitemonitor.service.forward.ForwardTarget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * "Görevlerim" iletilen alarmlar (2026-12-03, D1): yalnız alıcı takımın üyesine (tüm takıma ya da seçilen üyeye), kutuda zaten
 * "açık alarm" olarak görünen alarm tekrarlanmaz, bağlantı yalnız alarm okunabiliyorsa; iletim tanımlı değilse yönlendirme
 * sorulmaz. Görev satırları alarm tavanına takılmaz.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InboxForwardItemsTest {

    @Mock AlertEventRepository alertEventRepo;
    @Mock CertificateInventoryRepository inventoryRepo;
    @Mock MaintenanceWindowRepository maintenanceRepo;
    @Mock MaintenanceService maintenanceService;
    @Mock WeakAlgorithmExceptionRepository exceptionRepo;
    @Mock WeeklyReportRepository weeklyReportRepo;
    @Mock AppSettingsService appSettings;
    AlertForwardRouting routing;
    InboxService svc;

    private static AlertEvent ev(long id, String domain, Long team, String level) {
        AlertEvent e = new AlertEvent(); e.setId(id); e.setDomain(domain); e.setTeamId(team); e.setAlertLevel(level);
        e.setAlertType("HTTP_DOWN"); e.setCreatedAt("2026-12-01T10:00:00"); e.setResolved(false);
        return e;
    }

    private static ForwardTarget target(long recipient, boolean whole, List<Long> members) {
        return new ForwardTarget(recipient, "Alıcı " + recipient, List.of(), List.of("Sahip Takım"), List.of(1L), List.of(), members, whole);
    }

    @BeforeEach
    void setUp() {
        svc = new InboxService(alertEventRepo, inventoryRepo, maintenanceRepo, maintenanceService, exceptionRepo, weeklyReportRepo, appSettings);
        when(inventoryRepo.findActiveDomainTeams()).thenReturn(List.of());
        when(alertEventRepo.findAllOpenOrderBySeverity()).thenReturn(List.of(ev(1, "a.example.com", 1L, "CRITICAL"), ev(3, "b.example.com", 2L, "HIGH")));
        when(alertEventRepo.findByResolvedAtGreaterThanEqual(anyString())).thenReturn(List.of());
        when(maintenanceRepo.findByActiveTrue()).thenReturn(List.of());
        when(exceptionRepo.findAll()).thenReturn(List.of());
        when(appSettings.getString(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        routing = mock(AlertForwardRouting.class);
        when(routing.anyLive()).thenReturn(true);
        when(routing.anyFor(any())).thenReturn(true);
        when(routing.targetsFor(any())).thenAnswer(inv -> {
            AlertForwardRouting.AlertRef ref = inv.getArgument(0);
            if ("a.example.com".equals(ref.domain())) return List.of(target(5L, false, List.of(42L)));   // takım 5'in yalnız 42'sine
            return List.of(target(1L, true, List.of()));                                               // takım 1'in tümüne
        });
        svc.setForwardRouting(routing);
    }

    private static InboxTaskService.Context ctx(long user, List<Long> teams, java.util.function.Predicate<Long> readable, boolean seesAll) {
        return new InboxTaskService.Context(user, teams, false, false, false, true, readable, seesAll);
    }

    private static List<InboxService.Item> forwards(List<InboxService.Item> items) {
        return items.stream().filter(i -> "forward_received".equals(i.kind())).toList();
    }

    @Test
    @DisplayName("seçilen üye: takım 5'in 42'si alarmı görür (okuyamadığı için bağlantısız); seçilmeyen 43 görmez")
    void selectedMemberOnly() {
        List<InboxService.Item> me = forwards(svc.build(t -> t != null && t == 5L, List.of(5L), "u42", false, null,
                ctx(42L, List.of(5L), t -> false, false)));
        assertThat(me).extracting(InboxService.Item::key).containsExactly("fwd:1:5");
        assertThat(me.get(0).tab()).isNull();
        assertThat(me.get(0).params()).isEmpty();
        assertThat(me.get(0).teamName()).isEqualTo("Sahip Takım");
        assertThat(me.get(0).level()).isEqualTo("CRITICAL");
        List<InboxService.Item> other = forwards(svc.build(t -> t != null && t == 5L, List.of(5L), "u43", false, null,
                ctx(43L, List.of(5L), t -> false, false)));
        assertThat(other).isEmpty();
    }

    @Test
    @DisplayName("tüm takıma iletim: takım 1 üyesi b'nin alarmını görür; paylaşım ile okunabiliyorsa bağlantı alarmı açar")
    void wholeTeamAndReadableLink() {
        List<InboxService.Item> items = forwards(svc.build(t -> t != null && t == 1L, List.of(1L), "u7", false, null,
                ctx(7L, List.of(1L), t -> t != null && t == 2L, false)));
        assertThat(items).extracting(InboxService.Item::key).containsExactly("fwd:3:1");
        assertThat(items.get(0).tab()).isEqualTo("alerthistory");
        assertThat(items.get(0).params()).containsEntry("alert", 3L);
    }

    @Test
    @DisplayName("kendi kapsamından zaten görünen alarm tekrarlanmaz (global görüntüleyici iletim satırı almaz)")
    void noDuplicateOfVisibleAlarm() {
        List<InboxService.Item> items = svc.build(t -> true, List.of(1L), "admin", true, null,
                ctx(7L, List.of(1L), t -> true, true));
        assertThat(forwards(items)).isEmpty();
        assertThat(items).extracting(InboxService.Item::kind).contains("alert_open");
    }

    @Test
    @DisplayName("iletim tanımlı değil (anyLive=false) → yönlendirme hiç sorulmaz; izin yoksa (forwards=false) satır yok")
    void noForwardsNoRouting() {
        when(routing.anyLive()).thenReturn(false);
        assertThat(forwards(svc.build(t -> false, List.of(5L), "u42", false, null, ctx(42L, List.of(5L), t -> false, false)))).isEmpty();
        verify(routing, never()).targetsFor(any());
        when(routing.anyLive()).thenReturn(true);
        InboxTaskService.Context noPerm = new InboxTaskService.Context(42L, List.of(5L), false, false, false, false, t -> false, false);
        assertThat(forwards(svc.build(t -> false, List.of(5L), "u42", false, null, noPerm))).isEmpty();
    }

    @Test
    @DisplayName("görev bağlamı yoksa (null) çıktı bugünküyle aynı; görev satırları alarm tavanına takılmaz")
    void tasksBypassCap() {
        List<AlertEvent> many = new ArrayList<>();
        for (long i = 100; i < 100 + InboxService.MAX_ITEMS + 10; i++) many.add(ev(i, "x" + i + ".example.com", 5L, "CRITICAL"));
        many.add(ev(1, "a.example.com", 1L, "CRITICAL"));
        when(alertEventRepo.findAllOpenOrderBySeverity()).thenReturn(many);
        List<InboxService.Item> base = svc.build(t -> t != null && t == 5L, List.of(5L), "u42", false, null, null);
        assertThat(base).hasSize(InboxService.MAX_ITEMS);
        assertThat(forwards(base)).isEmpty();
        List<InboxService.Item> withTasks = svc.build(t -> t != null && t == 5L, List.of(5L), "u42", false, null,
                ctx(42L, List.of(5L), t -> false, false));
        assertThat(withTasks).hasSize(InboxService.MAX_ITEMS + 1);
        assertThat(forwards(withTasks)).extracting(InboxService.Item::key).containsExactly("fwd:1:5");
    }

    @Test
    @DisplayName("bilinmeyen ≠ yok (2026-12-10): açık alarmlar okunamazsa iletilen alarm türü unreadable; okunursa liste boş")
    void openAlarmsUnreadableMarksForwardsUnreadable() {
        when(alertEventRepo.findAllOpenOrderBySeverity()).thenThrow(new RuntimeException("db down"));
        InboxService.Built b = svc.buildWithStatus(t -> t != null && t == 5L, List.of(5L), "u42", false, null,
                ctx(42L, List.of(5L), t -> false, false));
        assertThat(forwards(b.items())).isEmpty();
        assertThat(b.unreadableTasks()).containsExactly("forward_received");
        // İzin yok → türe hiç bakılmaz, okunamadı sayılmaz
        InboxTaskService.Context noPerm = new InboxTaskService.Context(42L, List.of(5L), false, false, false, false, t -> false, false);
        assertThat(svc.buildWithStatus(t -> true, List.of(5L), "u42", false, null, noPerm).unreadableTasks()).isEmpty();
    }
}
