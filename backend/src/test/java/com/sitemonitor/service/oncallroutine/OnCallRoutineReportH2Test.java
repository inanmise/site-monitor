package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.InactiveRecipientGuard;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore.MonthlyRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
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
import java.util.Optional;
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
import static org.mockito.Mockito.never;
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
        return job(mail, logs, now, reports);
    }

    OnCallRoutineMonthlyReportJob job(EmailNotificationService mail, NotificationLogRepository logs, Instant now,
                                      OnCallRoutineReportStore store) {
        OnCallRoutineMonthlyReportJob j = new OnCallRoutineMonthlyReportJob(svc, rig.store, store);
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

    // ── 2026-12-11 bağımsız inceleme düzeltmeleri ──────────────────────────────────────────────────────

    @Test
    @DisplayName("denetim izi: gün tamamlama olayı ve ölçüm/onay alanları rapora girer; sınır aşılınca 'en az N' (sayım yok)")
    void auditDayEventsAndRowLimit() throws Exception {
        TeamCtx c = fixture();
        OnCallRoutineAuditReportService a = new OnCallRoutineAuditReportService(svc, reports);
        try {
            OnCallRoutineAuditReportService.Built b = a.build(c, MON, LocalDate.parse("2026-11-26"), A);
            String s;
            try (PDDocument d = Loader.loadPDF(b.pdf(), "", null, null, IOUtils.createMemoryOnlyStreamCache())) {
                s = new PDFTextStripper().getText(d).replaceAll("\\s+", " ");
            }
            assertThat(s).contains("Gün olayları").contains("Gün tamamlandı").contains("Yedek sunucusu bakımda");
            a.maxRows = 2;
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> a.build(c, MON, LocalDate.parse("2026-11-26"), A))
                    .isInstanceOfSatisfying(CodedConflictException.class, e -> {
                        assertThat(e.getCode()).isEqualTo("AUDIT_REPORT_TOO_LARGE");
                        assertThat(e.getExtra()).containsEntry("rows_at_least", true).containsEntry("max_rows", 2);
                        assertThat((Integer) e.getExtra().get("rows")).isEqualTo(3);
                        assertThat(e.getMessage()).contains("en az 3");
                    });
        } finally {
            a.stop();
        }
    }

    @Test
    @DisplayName("yönetici panosu: başka istek hesaplarken eski görüntü BEKLEMEDEN döner; görüntü yoksa beklenir")
    void managerServesStaleWhileComputing() throws Exception {
        fixture();
        OnCallRoutineManagerService m = new OnCallRoutineManagerService(svc, rig.store, reports);
        long[] now = { 1_000_000L };
        m.clock = () -> now[0];
        OnCallRoutineManagerService.Snapshot s1 = m.snapshot(60_000);
        now[0] += 120_000;   // eskidi
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            m.lock.lock();
            try {
                held.countDown();
                done.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                m.lock.unlock();
            }
        });
        other.start();
        try {
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
            long t0 = System.nanoTime();
            assertThat(m.snapshot(60_000)).isSameAs(s1);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).isLessThan(2_000);
        } finally {
            done.countDown();
            other.join(10_000);
        }
        assertThat(m.snapshot(60_000)).isNotSameAs(s1);
    }

    @Test
    @DisplayName("yönetici panosu: görüntü yokken kilit sınırlı beklenir — başka hesap sürerken null (çağıran 503), asılı kalmaz")
    void managerNoSnapshotLockWaitIsBounded() throws Exception {
        fixture();
        OnCallRoutineManagerService m = new OnCallRoutineManagerService(svc, rig.store, reports);
        m.lockWaitMs = 200;
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            m.lock.lock();
            try {
                held.countDown();
                done.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                m.lock.unlock();
            }
        });
        other.start();
        try {
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
            long t0 = System.nanoTime();
            assertThat(m.snapshot(60_000)).isNull();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).isLessThan(3_000);
        } finally {
            done.countDown();
            other.join(10_000);
        }
        assertThat(m.snapshot(60_000)).isNotNull();   // kilit boşalınca hesaplanır
    }

    @Test
    @DisplayName("yönetici panosu: hesap hatası null döner ve geri çekilme süresince yeniden hesaplanmaz; sonra yeniden denenir")
    void managerComputeFailureBacksOff() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        boolean[] failing = { true };
        OnCallRoutineManagerService m = new OnCallRoutineManagerService(svc, rig.store, reports) {
            @Override
            Snapshot compute() {
                calls.incrementAndGet();
                if (failing[0]) throw new org.springframework.dao.DataAccessResourceFailureException("db kapalı");
                return new Snapshot(clock.getAsLong(), Instant.EPOCH, LocalDate.parse("2026-11-26"), List.of(), false,
                        false, false, false, false, List.of());
            }
        };
        long[] now = { 1_000_000L };
        m.clock = () -> now[0];
        assertThat(m.snapshot(60_000)).isNull();
        assertThat(calls.get()).isEqualTo(1);
        now[0] += OnCallRoutineManagerService.FAILURE_BACKOFF_MS - 1;
        assertThat(m.snapshot(60_000)).isNull();      // geri çekilme: hesap denenmez
        assertThat(calls.get()).isEqualTo(1);
        failing[0] = false;
        now[0] += 2;
        OnCallRoutineManagerService.Snapshot s = m.snapshot(60_000);
        assertThat(s).isNotNull();
        assertThat(calls.get()).isEqualTo(2);
        // Sonraki hata eldeki (eski) görüntüyü bozmaz: eskiyince hesap hata verse de o döner — ama yalnız
        // maxAge + STALE_GRACE_MS içinde; daha eski görüntü null (2026-12-24 inceleme: dışa aktarıcı bayat seri yazmasın).
        failing[0] = true;
        now[0] += 90_000;
        assertThat(m.snapshot(60_000)).isSameAs(s);
        assertThat(calls.get()).isEqualTo(3);
        now[0] += OnCallRoutineManagerService.FAILURE_BACKOFF_MS - 1;   // geri çekilme içinde, yaş 100 sn
        assertThat(m.snapshot(60_000)).isSameAs(s);
        assertThat(calls.get()).isEqualTo(3);
        now[0] += 30_000;                                               // yaş 130 sn > 60 + 60 → okunamadı
        assertThat(m.snapshot(60_000)).isNull();
        assertThat(calls.get()).isEqualTo(4);
        now[0] += 1;                                                    // geri çekilme içinde de null kalır
        assertThat(m.snapshot(60_000)).isNull();
        assertThat(calls.get()).isEqualTo(4);
    }

    @Test
    @DisplayName("2026-12-24 inceleme: başka istek hesaplarken eski görüntü yalnız maxAge + STALE_GRACE_MS içinde döner")
    void managerStaleWhileComputingIsBounded() throws Exception {
        OnCallRoutineManagerService m = new OnCallRoutineManagerService(svc, rig.store, reports) {
            @Override
            Snapshot compute() {
                return new Snapshot(clock.getAsLong(), Instant.EPOCH, LocalDate.parse("2026-11-26"), List.of(), false,
                        false, false, false, false, List.of());
            }
        };
        long[] now = { 1_000_000L };
        m.clock = () -> now[0];
        OnCallRoutineManagerService.Snapshot s = m.snapshot(60_000);
        assertThat(s).isNotNull();
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            m.lock.lock();
            try {
                held.countDown();
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                m.lock.unlock();
            }
        });
        holder.setDaemon(true);
        holder.start();
        try {
            assertThat(held.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            now[0] += 90_000;   // eski ama sınır içinde → beklemeden döner
            assertThat(m.snapshot(60_000)).isSameAs(s);
            now[0] += 60_000;   // yaş 150 sn → null (çağıran 503 / source_up 0)
            assertThat(m.snapshot(60_000)).isNull();
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    @Test
    @DisplayName("2026-12-24 inceleme: recentOrNull sınırı")
    void managerRecentOrNullRule() {
        OnCallRoutineManagerService.Snapshot s = new OnCallRoutineManagerService.Snapshot(1_000L, Instant.EPOCH,
                LocalDate.parse("2026-11-26"), List.of(), false, false, false, false, false, List.of());
        long grace = OnCallRoutineManagerService.STALE_GRACE_MS;
        assertThat(OnCallRoutineManagerService.recentOrNull(null, 5_000, 60_000)).isNull();
        assertThat(OnCallRoutineManagerService.recentOrNull(s, 1_000 + 60_000 + grace, 60_000)).isSameAs(s);
        assertThat(OnCallRoutineManagerService.recentOrNull(s, 1_000 + 60_000 + grace + 1, 60_000)).isNull();
        assertThat(OnCallRoutineManagerService.recentOrNull(s, 999, 60_000)).isNull();   // saat geri gitti
    }

    EmailNotificationService failingMail(String status) {
        EmailNotificationService mail = mock(EmailNotificationService.class);
        when(mail.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), anyList())).thenReturn(status);
        return mail;
    }

    OnCallRoutineMonthlyReportJob.Result runAt(EmailNotificationService mail, NotificationLogRepository logs,
                                               SystemMaintenanceService maint, String instant) {
        Instant at = Instant.parse(instant);
        rig.at(at);
        OnCallRoutineMonthlyReportJob j = job(mail, logs, at);
        j.maintenance = maint;
        return j.run(at, () -> false);
    }

    @Test
    @DisplayName("aylık rapor: bakım susturması satır YAZMAZ, susturma bitince gönderilir; yalnız son şansta karar satırı")
    void monthlyMaintenanceWaits() {
        fixture();
        rig.teamRows.get(TEAM).setManagerId(10L);
        reports.saveSetting(TEAM, true, "Kişi A", "2026-11-26T06:30:00");
        EmailNotificationService mail = failingMail("SENT");
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        SystemMaintenanceService muted = mock(SystemMaintenanceService.class);
        when(muted.notificationsMuted()).thenReturn(true);
        OnCallRoutineMonthlyReportJob.Result r1 = runAt(mail, logs, muted, "2026-12-01T06:00:00Z");
        assertThat(r1.sent() + r1.skipped() + r1.failed()).isZero();
        assertThat(reports.latestMonthly(TEAM)).isNull();
        verify(logs, never()).save(any());
        // Susturma bitti (2 Aralık): gönderilir
        assertThat(runAt(mail, logs, null, "2026-12-02T06:25:00Z").sent()).isEqualTo(1);
        assertThat(reports.latestMonthly(TEAM).status()).isEqualTo("SENT");
        // Pencerenin son turunda hâlâ susturma varsa: karar satırı + iz
        jdbc.update("DELETE FROM oncall_routine_monthly_reports");
        OnCallRoutineMonthlyReportJob.Result r3 = runAt(mail, logs, muted, "2026-12-03T20:25:00Z");
        assertThat(r3.skipped()).isEqualTo(1);
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("SKIPPED");
        assertThat(r.reason()).isEqualTo("MAINTENANCE");
        assertThat(OnCallRoutineMonthlyReportJob.lastChance(java.time.LocalDateTime.parse("2026-12-03T23:25"))).isTrue();
        assertThat(OnCallRoutineMonthlyReportJob.lastChance(java.time.LocalDateTime.parse("2026-12-03T22:25"))).isFalse();
    }

    @Test
    @DisplayName("aylık rapor: geçici hata (FAILED/ERROR) 10 dk arayla en çok 3 kez denenir, sonra bırakılır")
    void monthlyTransientFailureRetried() {
        fixture();
        rig.teamRows.get(TEAM).setManagerId(10L);
        reports.saveSetting(TEAM, true, "Kişi A", "2026-11-26T06:30:00");
        EmailNotificationService mail = failingMail("FAILED: bağlantı reddedildi");
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        assertThat(runAt(mail, logs, null, "2026-12-01T06:00:00Z").failed()).isEqualTo(1);
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("FAILED");
        assertThat(r.reason()).isEqualTo("ERROR");
        assertThat(r.attemptCount()).isEqualTo(1);
        // 10 dakika dolmadan yeniden denenmez
        assertThat(runAt(mail, logs, null, "2026-12-01T06:05:00Z").failed()).isZero();
        assertThat(runAt(mail, logs, null, "2026-12-01T06:11:00Z").failed()).isEqualTo(1);
        assertThat(reports.latestMonthly(TEAM).attemptCount()).isEqualTo(2);
        assertThat(runAt(mail, logs, null, "2026-12-01T06:22:00Z").failed()).isEqualTo(1);
        assertThat(reports.latestMonthly(TEAM).attemptCount()).isEqualTo(3);
        assertThat(runAt(mail, logs, null, "2026-12-01T06:40:00Z").failed()).isZero();
        verify(mail, times(3)).sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), anyList());
        // tek satır kalır (takım × ay)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_monthly_reports", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("aylık rapor: ikinci deneme başarılıysa satır SENT olur")
    void monthlyRetrySucceeds() {
        fixture();
        rig.teamRows.get(TEAM).setManagerId(10L);
        reports.saveSetting(TEAM, true, "Kişi A", "2026-11-26T06:30:00");
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        runAt(failingMail("FAILED: zaman aşımı"), logs, null, "2026-12-01T06:00:00Z");
        assertThat(runAt(failingMail("SENT"), logs, null, "2026-12-01T06:15:00Z").sent()).isEqualTo(1);
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("SENT");
        assertThat(r.reason()).isNull();
        assertThat(r.attemptCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("aylık rapor: yönetici okunamadı → 'müdür yok' DEĞİL; satır yazılmaz, son şansta FAILED/RECIPIENTS_UNREADABLE")
    void monthlyRecipientsUnreadable() {
        fixture();
        rig.teamRows.get(TEAM).setManagerId(10L);
        reports.saveSetting(TEAM, true, "Kişi A", "2026-11-26T06:30:00");
        org.mockito.Mockito.doAnswer(i -> {
            if (((java.util.Collection<?>) i.getArgument(0)).contains(10L)) throw new IllegalStateException("db kapalı");
            return List.of();
        }).when(rig.users).findOnCallPersonRows(any());
        EmailNotificationService mail = failingMail("SENT");
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        OnCallRoutineMonthlyReportJob.Result r1 = runAt(mail, logs, null, "2026-12-01T06:00:00Z");
        assertThat(r1.sent() + r1.skipped() + r1.failed()).isZero();
        assertThat(reports.latestMonthly(TEAM)).isNull();
        assertThat(runAt(mail, logs, null, "2026-12-03T20:25:00Z").failed()).isEqualTo(1);
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("FAILED");
        assertThat(r.reason()).isEqualTo("RECIPIENTS_UNREADABLE");
        verify(mail, never()).sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), anyList());
        verify(logs, times(1)).save(any(NotificationLog.class));
        // FAILED/RECIPIENTS_UNREADABLE geçici değildir: yeniden denenmez
        assertThat(reports.retryableMonthly("2026-11", "2026-12-31T00:00:00", 3, 10)).isEmpty();
    }

    @Test
    @DisplayName("aylık rapor: yarıda kalan SENDING'in izi varsa izdeki sonuçla kapanır, İKİNCİ iz yazılmaz")
    void monthlyStaleWithTrace() {
        fixture();
        Long id = reports.claimMonthly(TEAM, "2026-11", "SENDING", null, "2026-12-01T06:00:00", "pod-x");
        assertThat(id).isNotNull();
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        NotificationLog trace = new NotificationLog();
        trace.setEmailStatus("SENT");
        when(logs.findTopByTriggerAndSubjectAndSentAtGreaterThanEqualOrderByIdDesc(anyString(), anyString(), anyString()))
                .thenReturn(Optional.of(trace));
        Instant later = Instant.parse("2026-12-01T07:00:00Z");
        assertThat(job(mock(EmailNotificationService.class), logs, later).settleStale(later)).isEqualTo(1);
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("SENT");
        verify(logs, never()).save(any());
    }

    @Test
    @DisplayName("aylık rapor: pasif alıcı atlaması 'posta kapalı' sayılmaz (RECIPIENT_INACTIVE)")
    void monthlyReasonOf() {
        assertThat(OnCallRoutineMonthlyReportJob.statusOf(InactiveRecipientGuard.STATUS_SKIPPED)).isEqualTo("SKIPPED");
        assertThat(OnCallRoutineMonthlyReportJob.reasonOf("SKIPPED", InactiveRecipientGuard.STATUS_SKIPPED)).isEqualTo("RECIPIENT_INACTIVE");
        assertThat(OnCallRoutineMonthlyReportJob.reasonOf("SKIPPED", OnCallRoutineMonthlyReportJob.MAIL_OFF)).isEqualTo("MAIL_OFF");
        assertThat(OnCallRoutineMonthlyReportJob.reasonOf("FAILED", "FAILED: x")).isEqualTo("ERROR");
        assertThat(OnCallRoutineMonthlyReportJob.reasonOf("SENT", "SENT")).isNull();
        assertThat(OnCallRoutineMonthlyReportJob.statusOf("QUEUED_RETRY 421")).isEqualTo("SENT");
        assertThat(OnCallRoutineMonthlyReportJob.statusOf(null)).isEqualTo("FAILED");
        assertThat(OnCallRoutineReportCodes.MONTHLY_REASONS).contains("RECIPIENT_INACTIVE", "RECIPIENTS_UNREADABLE");
    }

    @Test
    @DisplayName("aylık rapor: pencere dışı turu yarıda kalanı yine kapatır (gönderim yok)")
    void monthlyStaleSettledOutsideWindow() {
        fixture();
        reports.claimMonthly(TEAM, "2026-11", "SENDING", null, "2026-12-03T20:00:00", "pod-x");
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        EmailNotificationService mail = mock(EmailNotificationService.class);
        OnCallRoutineMonthlyReportJob j = job(mail, logs, Instant.parse("2026-12-05T08:00:00Z"));
        j.settleOutsideWindow();
        assertThat(reports.latestMonthly(TEAM).status()).isEqualTo("UNKNOWN");
        verify(logs, times(1)).save(any(NotificationLog.class));
        verify(mail, never()).sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), anyList());
    }

    // ── inceleme 2026-12-24 #12 / #13 ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("aylık rapor #12: takım adı sahiplenmeden sonra değişse de yarıda kalan satır SAKLANAN konuyla izden kapanır")
    void monthlyStaleUsesStoredSubject() {
        fixture();
        String subject = com.sitemonitor.service.mail.OnCallRoutineMonthlyMail.subject(rig.ctx().teamName(), "Kasım 2026");
        Long id = reports.claimMonthly(TEAM, "2026-11", "SENDING", null, "2026-12-01T06:00:00", "pod-x", subject);
        assertThat(id).isNotNull();
        assertThat(reports.latestMonthly(TEAM).mailSubject()).isEqualTo(subject);
        rig.teamRows.get(TEAM).setName("Yeniden Adlandırılmış Takım (Dijital Kanallar)");
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        NotificationLog trace = new NotificationLog();
        trace.setEmailStatus("SENT");
        when(logs.findTopByTriggerAndSubjectAndSentAtGreaterThanEqualOrderByIdDesc(anyString(),
                org.mockito.ArgumentMatchers.eq(subject), anyString())).thenReturn(Optional.of(trace));
        Instant later = Instant.parse("2026-12-01T07:00:00Z");
        assertThat(job(mock(EmailNotificationService.class), logs, later).settleStale(later)).isEqualTo(1);
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("SENT");
        verify(logs, never()).save(any());
    }

    @Test
    @DisplayName("aylık rapor #12: konu sahiplenmede saklanır; yeniden denemede yenilenir, eski satır (konusuz) güncel adla aranır")
    void monthlySubjectStoredAtClaim() {
        fixture();
        rig.teamRows.get(TEAM).setManagerId(10L);
        reports.saveSetting(TEAM, true, "Kişi A", "2026-11-26T06:30:00");
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        runAt(failingMail("FAILED: zaman aşımı"), logs, null, "2026-12-01T06:00:00Z");
        String expected = com.sitemonitor.service.mail.OnCallRoutineMonthlyMail.subject(rig.ctx().teamName(), "Kasım 2026");
        assertThat(reports.latestMonthly(TEAM).mailSubject()).isEqualTo(expected);
        rig.teamRows.get(TEAM).setName("Yeni Ad");
        runAt(failingMail("SENT"), logs, null, "2026-12-01T06:15:00Z");
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("SENT");
        assertThat(r.mailSubject()).isEqualTo(com.sitemonitor.service.mail.OnCallRoutineMonthlyMail.subject("Yeni Ad", "Kasım 2026"));
        // eski sürümün satırı (konusuz): bayat kapanışta güncel adla aranır
        jdbc.update("DELETE FROM oncall_routine_monthly_reports");
        reports.claimMonthly(TEAM, "2026-11", "SENDING", null, "2026-12-01T06:00:00", "eski-pod");
        assertThat(reports.latestMonthly(TEAM).mailSubject()).isNull();
        NotificationLogRepository logs2 = mock(NotificationLogRepository.class);
        Instant later = Instant.parse("2026-12-01T07:00:00Z");
        job(mock(EmailNotificationService.class), logs2, later).settleStale(later);
        verify(logs2).findTopByTriggerAndSubjectAndSentAtGreaterThanEqualOrderByIdDesc(anyString(),
                org.mockito.ArgumentMatchers.eq(com.sitemonitor.service.mail.OnCallRoutineMonthlyMail.subject("Yeni Ad", "Kasım 2026")),
                anyString());
    }

    @Test
    @DisplayName("aylık rapor #13: posta gitti ama ilk sonuç yazımı düştü → satır postanın GERÇEK sonucunu alır (SENT), ikinci iz yok")
    void monthlySentButFirstFinishFailed() {
        fixture();
        rig.teamRows.get(TEAM).setManagerId(10L);
        reports.saveSetting(TEAM, true, "Kişi A", "2026-11-26T06:30:00");
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        OnCallRoutineReportStore flaky = new OnCallRoutineReportStore(jdbc) {
            @Override
            public int finishMonthly(Long id, String claimedAt, String status, String reason, String recipientSource,
                                     String recipients, String mailStatus, Double onTimePct, String at) {
                if (calls.getAndIncrement() == 0) {
                    throw new org.springframework.dao.TransientDataAccessResourceException("bağlantı koptu");
                }
                return super.finishMonthly(id, claimedAt, status, reason, recipientSource, recipients, mailStatus, onTimePct, at);
            }
        };
        EmailNotificationService mail = failingMail("SENT");
        NotificationLogRepository logs = mock(NotificationLogRepository.class);
        Instant at = Instant.parse("2026-12-01T06:00:00Z");
        rig.at(at);
        OnCallRoutineMonthlyReportJob.Result res = job(mail, logs, at, flaky).run(at, () -> false);
        assertThat(res.sent()).isEqualTo(1);
        assertThat(calls.get()).isEqualTo(2);
        MonthlyRow r = reports.latestMonthly(TEAM);
        assertThat(r.status()).isEqualTo("SENT");
        assertThat(r.reason()).isNull();
        assertThat(r.mailStatus()).isEqualTo("SENT");
        verify(mail, times(1)).sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), anyList());
        verify(logs, times(1)).save(any(NotificationLog.class));
    }

    @Test
    @DisplayName("aylık rapor #11: açık takımlar kimlik anahtarıyla sayfalanır (sessiz 500 sınırı yok)")
    void monthlyEnabledTeamsKeyset() {
        for (long t = 100L; t < 106L; t++) reports.saveSetting(t, true, "Kişi A", "2026-11-26T06:30:00");
        reports.saveSetting(103L, false, "Kişi A", "2026-11-26T06:30:00");
        assertThat(reports.monthlyEnabledTeams(null, 2)).containsExactly(100L, 101L);
        assertThat(reports.monthlyEnabledTeams(101L, 2)).containsExactly(102L, 104L);
        assertThat(reports.monthlyEnabledTeams(104L, 2)).containsExactly(105L);
        assertThat(reports.monthlyEnabledTeams(105L, 2)).isEmpty();
        assertThat(reports.monthlyEnabledTeams(3)).containsExactly(100L, 101L, 102L);
    }
}
