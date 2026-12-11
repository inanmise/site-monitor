package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore.MonthlyRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.A;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.TEAM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Nöbet rutinleri PAKET D (2026-12-11) gerçek H2 üzerinde: yönetici panosu kapsam süzgeci, görev etkinliği, denetim izi
 * PDF'i + özet doğrulama (eşleşti / veri aynı / değiştirilmiş / bulunamadı, ayrıntı gizleme), aylık rapor sahiplenmesi
 * (iki pod → tek posta), ölü pod SENDING → UNKNOWN + tek iz, alıcı yoksa karar satırı.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineReportH2Test {

    static final LocalDate MON = LocalDate.parse("2026-11-23");
    static final LocalDate TUE = LocalDate.parse("2026-11-24");

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;
    OnCallRoutineTestRig rig;
    OnCallRoutineService svc;
    OnCallRoutineReportStore reports;

    @BeforeEach
    void setUp() {
        rig = new OnCallRoutineTestRig(jdbc, txm);
        clean();
        svc = rig.svc;
        reports = new OnCallRoutineReportStore(jdbc);
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    void clean() {
        rig.clean();
        for (String t : List.of("oncall_routine_monthly_reports", "oncall_routine_audit_reports", "oncall_routine_report_settings")) {
            jdbc.update("DELETE FROM " + t);
        }
    }

    /** Pazartesi A tamamlar (görev d1 + d2), Salı A d1 yapar, d2'yi atlar, sorun açar; Perşembe 09:30 bakılır. */
    TeamCtx fixture() {
        rig.at(Instant.parse("2026-11-23T07:00:00Z"));
        rig.saveTemplate(OnCallRoutineTestRig.template());
        TeamCtx c = rig.ctx();
        svc.applyState(c, MON, "d1", "DAY", "2026-11-23", "DONE", null, null, A, true);
        svc.applyState(c, MON, "d2", "DAY", "2026-11-23", "DONE", null, null, A, true);
        svc.completeDay(c, MON, rig.store.day(TEAM, "2026-11-23").version(), null, null, A);
        rig.at(Instant.parse("2026-11-24T07:00:00Z"));
        c = rig.ctx();
        svc.applyState(c, TUE, "d1", "DAY", "2026-11-24", "DONE", null, null, A, true);
        svc.applyState(c, TUE, "d2", "DAY", "2026-11-24", "SKIPPED", null, "Yedek sunucusu bakımda", A, true);
        rig.at(OnCallRoutineTestRig.THU_0930);
        return rig.ctx();
    }

    @Test
    @DisplayName("yönetici panosu: kapsam süzgeci her çağrıda; izin verilmeyen takım satırı gelmez")
    void managerScope() {
        fixture();
        OnCallRoutineManagerService m = new OnCallRoutineManagerService(svc, rig.store, reports);
        OnCallRoutineManagerService.Snapshot s = m.snapshot(60_000);
        Map<String, Object> all = m.view(s, null);
        List<?> rows = (List<?>) all.get("teams");
        assertThat(rows).hasSize(1);
        Map<?, ?> row = (Map<?, ?>) rows.get(0);
        assertThat(row.get("team_id")).isEqualTo(TEAM);
        assertThat(row.get("compliance")).isNotNull();
        assertThat(((List<?>) all.get("weeks"))).hasSize(OnCallRoutineReportCodes.TREND_WEEKS);
        Map<String, Object> scoped = m.view(s, Set.of(999L));
        assertThat((List<?>) scoped.get("teams")).isEmpty();
        assertThat(((Map<?, ?>) scoped.get("summary")).get("teams")).isEqualTo(0);
        // önbellek: aynı anlık görüntü yeniden kullanılır
        assertThat(m.snapshot(60_000)).isSameAs(s);
    }

    @Test
    @DisplayName("görev etkinliği: atlanan görev sayılır, şablondaki görev başlıklarıyla gelir")
    void effectiveness() {
        TeamCtx c = fixture();
        OnCallRoutineManagerService m = new OnCallRoutineManagerService(svc, rig.store, reports);
        Map<String, Object> e = m.effectiveness(c, 90);
        assertThat(e.get("days")).isEqualTo(90);
        assertThat((Integer) e.get("tasks_seen")).isGreaterThanOrEqualTo(2);
        assertThat(OnCallRoutineManagerService.reviewReasons(25, 0, 0)).containsExactly(OnCallRoutineReportCodes.REASON_NO_PROBLEMS);
        assertThat(OnCallRoutineManagerService.reviewReasons(10, 9, 1)).containsExactly(OnCallRoutineReportCodes.REASON_MOSTLY_SKIPPED);
        assertThat(OnCallRoutineManagerService.reviewReasons(4, 4, 0)).isEmpty();
        assertThat(OnCallRoutineManagerService.reviewReasons(30, 1, 2)).isEmpty();
    }

    @Test
    @DisplayName("denetim izi: PDF üretilir, kayıt yazılır; dosya → eşleşti, özet → veri aynı, değiştirilmiş dosya → değiştirilmiş")
    void auditTrailAndVerify() throws Exception {
        TeamCtx c = fixture();
        OnCallRoutineAuditReportService a = new OnCallRoutineAuditReportService(svc, reports);
        try {
            OnCallRoutineAuditReportService.Built b = a.build(c, MON, LocalDate.parse("2026-11-26"), A);
            assertThat(b.uid()).startsWith(OnCallRoutineReportCodes.AUDIT_UID_PREFIX);
            assertThat(b.items()).isGreaterThanOrEqualTo(3);
            assertThat(b.dataSha256()).hasSize(64);
            try (PDDocument d = Loader.loadPDF(b.pdf(), "", null, null, IOUtils.createMemoryOnlyStreamCache())) {
                assertThat(d.getDocumentInformation().getTitle()).contains(b.uid());
            }
            Map<String, Object> file = a.verify(b.pdf(), null, t -> true);
            assertThat(file.get("result")).isEqualTo(OnCallRoutineReportCodes.VERIFY_MATCH);
            assertThat(((Map<?, ?>) file.get("report")).get("uid")).isEqualTo(b.uid());

            Map<String, Object> dig = a.verify(null, b.dataSha256().toUpperCase(), t -> true);
            assertThat(dig.get("result")).isEqualTo(OnCallRoutineReportCodes.VERIFY_DATA_MATCH);

            Map<String, Object> hidden = a.verify(null, b.dataSha256(), t -> false);
            assertThat(hidden.get("details_hidden")).isEqualTo(true);
            assertThat(hidden).doesNotContainKey("report");

            byte[] tampered;
            try (PDDocument d = Loader.loadPDF(b.pdf(), "", null, null, IOUtils.createMemoryOnlyStreamCache())) {
                d.getDocumentInformation().setAuthor("başka biri");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                d.save(out);
                tampered = out.toByteArray();
            }
            assertThat(a.verify(tampered, null, t -> true).get("result")).isEqualTo(OnCallRoutineReportCodes.VERIFY_CHANGED);
            assertThat(a.verify(null, "0".repeat(64), t -> true).get("result")).isEqualTo(OnCallRoutineReportCodes.VERIFY_NOT_FOUND);
            assertThat(a.recent(TEAM, 10)).hasSize(1);
        } finally {
            a.stop();
        }
    }

    @Test
    @DisplayName("denetim izi: aralık kuralları (gelecek, ters sıra, 366 gün)")
    void rangeRules() {
        LocalDate today = LocalDate.parse("2026-11-26");
        OnCallRoutineAuditReportService.validateRange(today.minusDays(365), today, today);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                OnCallRoutineAuditReportService.validateRange(today, today.plusDays(1), today)).hasMessageContaining("");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                OnCallRoutineAuditReportService.validateRange(today, today.minusDays(1), today));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                OnCallRoutineAuditReportService.validateRange(today.minusDays(366), today, today));
        assertThat(OnCallRoutineAuditReportService.normalizeDigest("AB:" + "c".repeat(62))).isEqualTo("ab" + "c".repeat(62));
        assertThat(OnCallRoutineAuditReportService.normalizeDigest("xyz")).isNull();
        assertThat(OnCallRoutineAuditReportService.uidFromTitle("Nöbet rutini denetim izi ORA-20261126-ABCDEF12"))
                .isEqualTo("ORA-20261126-ABCDEF12");
        assertThat(OnCallRoutineAuditReportService.uidFromTitle("başka bir belge")).isNull();
    }

    OnCallRoutineMonthlyReportJob job(EmailNotificationService mail, NotificationLogRepository logs, Instant now) {
        OnCallRoutineMonthlyReportJob j = new OnCallRoutineMonthlyReportJob(svc, rig.store, reports);
        j.email = mail;
        j.notificationLogs = logs;
        j.teams = rig.teams;
        j.users = rig.users;
        j.clock = Clock.fixed(now, ZoneOffset.UTC);
        return j;
    }

    @Test
    @DisplayName("aylık rapor: iki pod aynı anda → tek posta; ikinci tur satırı olan takımı atlar")
    void monthlyClaimOnce() throws Exception {
        fixture();
        rig.teamRows.get(TEAM).setManagerId(10L);
        reports.saveSetting(TEAM, true, "Kişi A", "2026-11-26T06:30:00");
        EmailNotificationService mail = mock(EmailNotificationService.class);
        when(mail.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), anyList()))
                .thenAnswer(i -> { Thread.sleep(150); return "SENT"; });
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        when(logs.save(any())).thenAnswer(i -> i.getArgument(0));
        Instant first = Instant.parse("2026-12-01T06:00:00Z");   // 1 Aralık 09:00 İstanbul → Kasım raporu
        OnCallRoutineMonthlyReportJob p1 = job(mail, logs, first);
        OnCallRoutineMonthlyReportJob p2 = job(mail, logs, first);
        rig.at(first);
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            Future<OnCallRoutineMonthlyReportJob.Result> f1 = ex.submit(() -> { go.await(); return p1.run(first, () -> false); });
            Future<OnCallRoutineMonthlyReportJob.Result> f2 = ex.submit(() -> { go.await(); return p2.run(first, () -> false); });
            go.countDown();
            int sent = f1.get(30, TimeUnit.SECONDS).sent() + f2.get(30, TimeUnit.SECONDS).sent();
            assertThat(sent).isEqualTo(1);
        } finally {
            ex.shutdownNow();
        }
        verify(mail, times(1)).sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), anyList());
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.month()).isEqualTo("2026-11");
        assertThat(r.status()).isEqualTo("SENT");
        assertThat(r.recipientSource()).isEqualTo("MANAGER");
        assertThat(job(mail, logs, first).run(first, () -> false).sent()).isZero();
        verify(logs, atLeastOnce()).save(any(NotificationLog.class));
    }

    @Test
    @DisplayName("aylık rapor: alıcı yok → karar satırı SKIPPED/NO_RECIPIENT + iz, posta yok")
    void monthlyNoRecipient() {
        fixture();
        reports.saveSetting(TEAM, true, "Kişi A", "2026-11-26T06:30:00");
        EmailNotificationService mail = mock(EmailNotificationService.class);
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        Instant first = Instant.parse("2026-12-01T06:00:00Z");
        rig.at(first);
        OnCallRoutineMonthlyReportJob.Result res = job(mail, logs, first).run(first, () -> false);
        assertThat(res.skipped()).isEqualTo(1);
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("SKIPPED");
        assertThat(r.reason()).isEqualTo("NO_RECIPIENT");
        verify(logs, times(1)).save(any(NotificationLog.class));
        verify(mail, times(0)).sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), anyList());
    }

    @Test
    @DisplayName("aylık rapor: 30 dakikadan eski SENDING → UNKNOWN + tek iz; yeniden gönderilmez")
    void monthlyStaleSending() {
        fixture();
        Long id = reports.claimMonthly(TEAM, "2026-11", "SENDING", null, "2026-12-01T06:00:00", "pod-x");
        assertThat(id).isNotNull();
        EmailNotificationService mail = mock(EmailNotificationService.class);
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        Instant later = Instant.parse("2026-12-01T07:00:00Z");
        OnCallRoutineMonthlyReportJob j = job(mail, logs, later);
        assertThat(j.settleStale(later)).isEqualTo(1);
        assertThat(j.settleStale(later)).isZero();
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("UNKNOWN");
        assertThat(r.reason()).isEqualTo("INTERRUPTED");
        verify(logs, times(1)).save(any(NotificationLog.class));
    }

    @Test
    @DisplayName("aylık rapor: ay adı ve telafi penceresi")
    void monthlyHelpers() {
        assertThat(OnCallRoutineMonthlyReportJob.monthLabel(YearMonth.parse("2026-11"))).isEqualTo("Kasım 2026");
        assertThat(OnCallRoutineMonthlyReportJob.inCatchUpWindow(java.time.LocalDateTime.parse("2026-12-01T09:10"))).isFalse();
        assertThat(OnCallRoutineMonthlyReportJob.inCatchUpWindow(java.time.LocalDateTime.parse("2026-12-01T10:25"))).isTrue();
        assertThat(OnCallRoutineMonthlyReportJob.inCatchUpWindow(java.time.LocalDateTime.parse("2026-12-04T10:25"))).isFalse();
    }
}
