package com.sitemonitor.service;

import com.sitemonitor.model.EscalationContact;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.WeeklyReportImageRepository;
import com.sitemonitor.repository.WeeklyReportMailRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import com.sitemonitor.service.WeeklyReportService.Actor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.temporal.WeekFields;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Gönderim anı gösterge görüntüsü (2026-11-26, P16): onaya gönderimde PO postasının sayıları koşullu UPDATE ile saklanır
 * ve AYNI gönderim döngüsünde müdür postası / önizleme / tekrar gönderim onları kullanır; yazılamayan, bozuk, başka
 * gönderime ait ya da geri çekilmiş raporun görüntüsü yok sayılır (canlı sayılar — bugünkü çıktı).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WeeklyReportKpiSnapshotTest {

    @Mock WeeklyReportRepository reportRepo;
    @Mock WeeklyReportImageRepository imageRepo;
    @Mock WeeklyReportMailRepository mailRepo;
    @Mock TeamRepository teamRepo;
    @Mock AppUserRepository userRepo;
    @Mock EscalationContactRepository contactRepo;
    @Mock EmailNotificationService emailService;
    @Mock AppSettingsService appSettings;
    @Mock PermissionService permissionService;
    @Mock WeeklyReportKpiService kpiService;
    @Mock MonitoringWeeklyStatsService monitoringStatsService;

    private WeeklyReportService service;
    private final ObjectMapper mapper = new ObjectMapper();

    private static final Actor ADMIN = new Actor(1L, "admin", "Admin", null, "ADMIN");
    private static final Actor USER_T2 = new Actor(10L, "user2", "Kullanıcı", 2L, "USER");

    @BeforeEach
    void setUp() {
        service = new WeeklyReportService(reportRepo, imageRepo, mailRepo, teamRepo, userRepo, contactRepo, emailService,
                mapper, appSettings, permissionService, kpiService, monitoringStatsService,
                mock(com.sitemonitor.repository.DomainMonitorRepository.class),
                mock(com.sitemonitor.repository.DomainCheckRepository.class));
        WeeklyReportClaimStubs.allWin(reportRepo);
        when(appSettings.getString(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        when(mailRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(emailService.fromAddress()).thenReturn("sitemonitor@test");
        when(emailService.sendHtml(any(), any(), anyString(), anyString(), any())).thenReturn("SENT");
        when(emailService.buildWeeklyReportHtml(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(), any(), any()))
                .thenReturn("<html/>");
        when(imageRepo.findByReportIdOrderByIdAsc(anyLong())).thenReturn(List.of());
        Team t = new Team(); t.setId(2L); t.setName("TakimA"); t.setEmail("takim@x.com"); t.setWeeklyReportsEnabled(true);
        when(teamRepo.findById(2L)).thenReturn(Optional.of(t));
        EscalationContact po = new EscalationContact(); po.setRole("PO"); po.setName("PO"); po.setEmail("po@x.com"); po.setActive(true);
        EscalationContact mgr = new EscalationContact(); mgr.setRole("MANAGER"); mgr.setName("Müdür"); mgr.setEmail("m@x.com"); mgr.setActive(true);
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "PO")).thenReturn(List.of(po));
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "MANAGER")).thenReturn(List.of(mgr));
        when(userRepo.findByTeamIdAndOrgRoleAndActiveTrue(anyLong(), anyString())).thenReturn(List.of());
        when(kpiService.compute(anyLong(), anyInt(), anyInt())).thenReturn(kpis(10));
    }

    private static WeeklyReportKpiService.WeeklyReportKpis kpis(int totalCerts) {
        return new WeeklyReportKpiService.WeeklyReportKpis(
                new WeeklyReportKpiService.KpiSet(totalCerts, 2, 1, 3, 1, 0, 99.5, "W"), null, List.of(),
                new WeeklyReportKpiService.SummaryBlock(Map.of("tr", "Sakin hafta"),
                        new WeeklyReportKpiService.ScoreBlock(80, null, "green"), List.of(), List.of()));
    }

    private static WeeklyReport report(String status) {
        LocalDate today = WeeklyReportService.today();
        WeeklyReport r = new WeeklyReport();
        r.setId(5L); r.setTeamId(2L); r.setStatus(status); r.setVersion(2);
        r.setReportYear(today.get(WeekFields.ISO.weekBasedYear()));
        r.setWeekNo(today.get(WeekFields.ISO.weekOfWeekBasedYear()));
        r.setWeekLabel("bu hafta");
        r.setContentJson(WeeklyReportService.DEFAULT_TEMPLATE_JSON);
        return r;
    }

    private String snapshot(String submittedAt, int totalCerts) throws Exception {
        return mapper.writeValueAsString(Map.of("v", 1, "submitted_at", submittedAt, "kpi", Map.of("total_certs", totalCerts)));
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private Map<String, Object> lastMailKpi() {
        ArgumentCaptor<Map> kpi = ArgumentCaptor.forClass(Map.class);
        verify(emailService, org.mockito.Mockito.atLeastOnce()).buildWeeklyReportHtml(any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), any(), any(), kpi.capture());
        return kpi.getValue();
    }

    @Test
    @DisplayName("onaya gönderim: PO postasının göstergesi aynı gönderim anıyla koşullu yazılır (v=1, submitted_at, kpi)")
    void submitWritesSnapshot() throws Exception {
        WeeklyReport r = report("DRAFT");
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));

        Map<String, Object> out = service.submit(5L, USER_T2);

        WeeklyReport data = (WeeklyReport) out.get("data");
        ArgumentCaptor<String> at = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> tok = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(reportRepo).writeKpiSnapshot(eq(5L), at.capture(), tok.capture(), json.capture());
        assertThat(at.getValue()).isEqualTo(data.getSubmittedAt());
        // D11: yazım BU gönderimin tekil onay belirtecine bağlı (yeniden gönderimin belirteci başkadır)
        assertThat(tok.getValue()).isNotBlank().isEqualTo(data.getApprovalToken());
        @SuppressWarnings("unchecked")
        Map<String, Object> snap = mapper.readValue(json.getValue(), Map.class);
        assertThat(snap.get("v")).isEqualTo(1);
        assertThat(snap.get("submitted_at")).isEqualTo(data.getSubmittedAt());
        @SuppressWarnings("unchecked") Map<String, Object> kpi = (Map<String, Object>) snap.get("kpi");
        assertThat(kpi).containsEntry("total_certs", 10).containsEntry("score", 80);
        assertThat(data.getKpiSnapshot()).isEqualTo(json.getValue());
        assertThat(lastMailKpi()).containsEntry("total_certs", 10);   // PO postası aynı harita
    }

    @Test
    @DisplayName("görüntü yazılamazsa (0 satır ya da hata) gönderim yine tamamlanır; PO postası gider")
    void submitSurvivesSnapshotFailure() {
        when(reportRepo.findById(5L)).thenReturn(Optional.of(report("DRAFT")));
        when(reportRepo.writeKpiSnapshot(any(), any(), any(), any())).thenReturn(0);
        Map<String, Object> out = service.submit(5L, USER_T2);
        assertThat(((WeeklyReport) out.get("data")).getKpiSnapshot()).isNull();
        assertThat(out.get("po_mail")).isEqualTo("SENT");

        when(reportRepo.findById(5L)).thenReturn(Optional.of(report("DRAFT")));
        when(reportRepo.writeKpiSnapshot(any(), any(), any(), any())).thenThrow(new org.springframework.dao.QueryTimeoutException("x"));
        assertThat(service.submit(5L, USER_T2).get("po_mail")).isEqualTo("SENT");

        // gösterge hesaplanamazsa hiç yazılmaz
        when(reportRepo.findById(5L)).thenReturn(Optional.of(report("DRAFT")));
        when(kpiService.compute(anyLong(), anyInt(), anyInt())).thenThrow(new IllegalStateException("kpi"));
        org.mockito.Mockito.clearInvocations(reportRepo);
        service.submit(5L, USER_T2);
        verify(reportRepo, never()).writeKpiSnapshot(any(), any(), any(), any());
    }

    @Test
    @DisplayName("onay: aynı gönderimin görüntüsü varsa müdür postası O sayıları kullanır (canlı hesap yapılmaz)")
    void approveUsesSnapshot() throws Exception {
        WeeklyReport r = report("PENDING_APPROVAL");
        r.setSubmittedAt("2026-11-20T10:00:00");
        r.setKpiSnapshot(snapshot("2026-11-20T10:00:00", 7));
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));

        service.approve(5L, ADMIN);
        assertThat(lastMailKpi()).containsEntry("total_certs", 7);
        verify(kpiService, never()).compute(anyLong(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("onay: görüntü başka gönderime ait / bozuk / başka sürüm → canlı sayılar (bugünkü çıktı)")
    void approveFallsBackToLive() throws Exception {
        WeeklyReport r = report("PENDING_APPROVAL");
        r.setSubmittedAt("2026-11-20T10:00:00");
        r.setKpiSnapshot(snapshot("2026-11-19T10:00:00", 7));
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));
        service.approve(5L, ADMIN);
        assertThat(lastMailKpi()).containsEntry("total_certs", 10);
    }

    @Test
    @DisplayName("kpiSnapshotOf doğruluk tablosu: yalnız PENDING / APPROVED + aynı submitted_at + v=1 + kpi haritası")
    void snapshotRule() throws Exception {
        WeeklyReport r = report("PENDING_APPROVAL");
        r.setSubmittedAt("2026-11-20T10:00:00");
        r.setKpiSnapshot(snapshot("2026-11-20T10:00:00", 7));
        assertThat(service.kpiSnapshotOf(r)).containsEntry("total_certs", 7);
        r.setStatus("APPROVED");
        assertThat(service.kpiSnapshotOf(r)).containsEntry("total_certs", 7);
        r.setStatus("DRAFT");                                      // geri çekilmiş / revizyona açılmış
        assertThat(service.kpiSnapshotOf(r)).isNull();
        r.setStatus("REJECTED");
        assertThat(service.kpiSnapshotOf(r)).isNull();
        r.setStatus("PENDING_APPROVAL");
        r.setSubmittedAt("2026-11-21T10:00:00");
        assertThat(service.kpiSnapshotOf(r)).isNull();
        r.setSubmittedAt(null);
        assertThat(service.kpiSnapshotOf(r)).isNull();
        r.setSubmittedAt("2026-11-20T10:00:00");
        r.setKpiSnapshot(mapper.writeValueAsString(Map.of("v", 2, "submitted_at", "2026-11-20T10:00:00", "kpi", Map.of())));
        assertThat(service.kpiSnapshotOf(r)).isNull();
        r.setKpiSnapshot("{bozuk");
        assertThat(service.kpiSnapshotOf(r)).isNull();
        r.setKpiSnapshot("{\"v\":1,\"submitted_at\":\"2026-11-20T10:00:00\",\"kpi\":[1,2]}");
        assertThat(service.kpiSnapshotOf(r)).isNull();
        r.setKpiSnapshot(null);
        assertThat(service.kpiSnapshotOf(r)).isNull();
        assertThat(service.kpiSnapshotOf(null)).isNull();
    }

    @Test
    @DisplayName("devir (transfer): eski takımın gönderim görüntüsü silinir (D2) — yeni takım canlı sayıyla gösterilir")
    void transferClearsSnapshot() throws Exception {
        WeeklyReport r = report("PENDING_APPROVAL");
        r.setSubmittedAt("2026-11-20T10:00:00");
        r.setKpiSnapshot(snapshot("2026-11-20T10:00:00", 7));
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));
        when(teamRepo.existsById(3L)).thenReturn(true);
        when(reportRepo.findByTeamIdAndReportYearAndWeekNo(eq(3L), anyInt(), anyInt())).thenReturn(Optional.empty());
        when(reportRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        Map<String, Object> out = service.transfer(List.of(5L), 3L, ADMIN);

        assertThat(out.get("transferred")).isEqualTo(1);
        verify(reportRepo).clearKpiSnapshot(5L);
        assertThat(r.getKpiSnapshot()).isNull();
        assertThat(service.kpiSnapshotOf(r)).isNull();   // aynı nesne üzerinden de canlıya düşer
    }

    @Test
    @DisplayName("görüntü JSON'u yanıt / liste gövdesine girmez (@JsonIgnore)")
    void snapshotNotSerialized() throws Exception {
        WeeklyReport r = report("PENDING_APPROVAL");
        r.setKpiSnapshot("{\"v\":1}");
        assertThat(mapper.writeValueAsString(r)).doesNotContain("kpi_snapshot").doesNotContain("kpiSnapshot");
    }
}
