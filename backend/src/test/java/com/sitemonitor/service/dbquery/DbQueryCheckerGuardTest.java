package com.sitemonitor.service.dbquery;

import com.sitemonitor.model.DbConnectionProfile;
import com.sitemonitor.model.DbQueryMonitor;
import com.sitemonitor.repository.DbConnectionProfileRepository;
import com.sitemonitor.repository.DbQueryCheckRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.SecretCipher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * V-A çalıştırma kapısı: devre açıkken zamanlanmış / teyit FAIL satırı (bağlanmadan), elle kontrol / deneme ATLANIR;
 * yarı açık yoklama yalnız zamanlanmış çalıştırmada; günlük sınır dolu → ATLA (bağlanmaz); bağlantı denemesi sınıra
 * sayılır, formdaki yeni parolanın sonucu devreye dokunmaz.
 */
class DbQueryCheckerGuardTest {

    private DbConnectionProfileRepository profiles;
    private DbQueryRunner runner;
    private DbConnectionGuard guard;
    private DbQueryCheckerService svc;
    private DbConnectionProfile profile;

    @BeforeEach
    void setUp() {
        DbQuerySqlGuard.clearCache();
        profiles = mock(DbConnectionProfileRepository.class);
        DbQueryCheckRepository checks = mock(DbQueryCheckRepository.class);
        SecretCipher cipher = mock(SecretCipher.class);
        runner = mock(DbQueryRunner.class);
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getInt(anyString(), anyInt())).thenAnswer(inv -> inv.getArgument(1));
        when(settings.getString(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(settings.getDouble(anyString(), org.mockito.ArgumentMatchers.anyDouble())).thenAnswer(inv -> inv.getArgument(1));
        svc = new DbQueryCheckerService(profiles, checks, cipher, runner, settings);
        guard = mock(DbConnectionGuard.class);
        svc.setConnectionGuard(guard);
        profile = new DbConnectionProfile();
        profile.setId(7L);
        profile.setTeamId(3L);
        profile.setDbType("POSTGRESQL");
        profile.setHost("db.example");
        profile.setPort(5432);
        profile.setDatabaseName("app");
        profile.setUsername("u");
        profile.setPasswordEnc("enc:v1:xyz");
        profile.setAuthFailCount(3);
        when(cipher.decrypt("enc:v1:xyz")).thenReturn("secret");
        when(profiles.findById(7L)).thenReturn(Optional.of(profile));
        when(guard.decide(any(), anyBoolean())).thenReturn(DbConnectionGuard.Gate.ALLOW);
        when(guard.countRun(any())).thenReturn(true);
    }

    private DbQueryMonitor monitor() {
        DbQueryMonitor m = new DbQueryMonitor();
        m.setId(11L);
        m.setTeamId(3L);
        m.setProfileId(7L);
        m.setSqlText("SELECT 1");
        return m;
    }

    private void runnerOk() {
        when(runner.run(any(), anyString(), anyInt(), anyInt(), any(DbQueryRunner.RunOptions.class)))
                .thenReturn(new DbQueryRunner.QueryResult(true, 12, 1, false, List.of(new DbQueryRunner.Column("a", "INT")),
                        List.of(List.of(1)), false, null, null, "PostgreSQL 16"));
    }

    @Test
    void scheduledBlockedWritesFailWithoutConnecting() {
        when(guard.decide(any(), anyBoolean())).thenReturn(DbConnectionGuard.Gate.BLOCKED);
        DbQueryCheckerService.Result r = svc.check(monitor(), false);
        assertThat(r.status()).isEqualTo("FAIL");
        assertThat(r.failureReason()).isEqualTo(DbConnectionGuard.DB_AUTH_BREAKER_OPEN);
        assertThat(r.error()).contains("3");
        verify(guard).decide(any(), eq(true));   // yalnız zamanlanmış çalıştırma yoklama yapabilir
        verifyNoInteractions(runner);
        verify(guard, never()).countRun(any());   // bağlanmayan çalıştırma günlük sınıra sayılmaz
    }

    @Test
    void manualAndRecheckNeverProbe() {
        when(guard.decide(any(), anyBoolean())).thenReturn(DbConnectionGuard.Gate.BLOCKED);
        DbQueryCheckerService.Result manual = svc.check(monitor(), true);
        assertThat(manual.status()).isEqualTo(DbQueryCheckerService.STATUS_SKIPPED);
        assertThat(manual.failureReason()).isEqualTo(DbConnectionGuard.DB_AUTH_BREAKER_OPEN);
        DbQueryCheckerService.Result recheck = svc.recheck(monitor());
        assertThat(recheck.status()).isEqualTo("FAIL");
        assertThat(recheck.failureReason()).isEqualTo(DbConnectionGuard.DB_AUTH_BREAKER_OPEN);
        DbQueryCheckerService.Result test = svc.test(monitor(), null);
        assertThat(test.status()).isEqualTo(DbQueryCheckerService.STATUS_SKIPPED);
        verify(guard, org.mockito.Mockito.times(3)).decide(any(), eq(false));
        verifyNoInteractions(runner);
    }

    @Test
    void probeIsReportedAsProbe() {
        when(guard.decide(any(), anyBoolean())).thenReturn(DbConnectionGuard.Gate.PROBE);
        when(guard.claimProbe(any())).thenReturn(new DbConnectionGuard.ProbeClaim("2026-12-24T08:00:00", null, "2026-12-24T09:00:00"));
        when(runner.run(any(), anyString(), anyInt(), anyInt(), any(DbQueryRunner.RunOptions.class)))
                .thenReturn(new DbQueryRunner.QueryResult(false, 5, 0, false, List.of(), List.of(), false,
                        "password authentication failed", DbQueryErrors.DB_AUTH, null));
        DbQueryCheckerService.Result r = svc.check(monitor(), false);
        assertThat(r.failureReason()).isEqualTo(DbQueryErrors.DB_AUTH);
        verify(guard).afterAttempt(any(), eq(DbQueryErrors.DB_AUTH), eq(false), eq(true), eq("probe"));
    }

    @Test
    void successfulRunTellsTheGuardLoginWorked() {
        runnerOk();
        assertThat(svc.check(monitor(), false).status()).isEqualTo("OK");
        verify(guard).afterAttempt(any(), isNull(), eq(true), eq(false), eq("scheduled"));
        verify(guard).countRun(any());
    }

    @Test
    void dailyLimitSkipsWithoutConnecting() {
        when(guard.countRun(any())).thenReturn(false);
        profile.setMaxRunsPerDay(5);
        DbQueryCheckerService.Result r = svc.check(monitor(), false);
        assertThat(r.status()).isEqualTo(DbQueryCheckerService.STATUS_SKIPPED);
        assertThat(r.failureReason()).isEqualTo(DbConnectionGuard.DB_DAILY_LIMIT);
        assertThat(r.error()).contains("5");
        verifyNoInteractions(runner);
        verify(guard, never()).afterAttempt(any(), any(), anyBoolean(), anyBoolean(), any());
    }

    @Test
    void connectionTestCountsAndOverrideLeavesBreakerAlone() {
        when(runner.test(any(), anyBoolean())).thenReturn(new DbQueryRunner.ConnectionTest(true, 8, "PostgreSQL 16", null, null));
        assertThat(svc.testConnection(profile, null).ok()).isTrue();
        verify(guard).afterAttempt(any(), isNull(), eq(true), eq(false), eq("connection_test"));
        org.mockito.Mockito.clearInvocations(guard);
        assertThat(svc.testConnection(profile, "yeni-parola").ok()).isTrue();
        verify(guard, never()).afterAttempt(any(), any(), anyBoolean(), anyBoolean(), any());
        verify(guard).countRun(any());   // formdaki parolayla deneme de bağlantı açar → sayılır

        when(guard.countRun(any())).thenReturn(false);
        DbQueryRunner.ConnectionTest limited = svc.testConnection(profile, null);
        assertThat(limited.ok()).isFalse();
        assertThat(limited.failureReason()).isEqualTo(DbConnectionGuard.DB_DAILY_LIMIT);
    }

    @Test
    void breakerOpenConnectionTestStillRuns() {
        // devre açıkken bağlantı denemesi YAPILIR (parolanın düzeldiğini gösteren tek yol)
        profile.setAuthBreakerOpenAt("2026-12-24T08:00:00");
        when(runner.test(any(), anyBoolean())).thenReturn(new DbQueryRunner.ConnectionTest(true, 8, "PostgreSQL 16", null, null));
        assertThat(svc.testConnection(profile, null).ok()).isTrue();
        verify(runner).test(any(), anyBoolean());
        verify(guard, never()).decide(any(), anyBoolean());
        verify(guard, never()).claimProbe(any());
    }

    @Test
    void probeDueButDailyLimitReachedGivesTheProbeBack() {
        // inceleme 2026-12-24: sınıra takılan (denenmeyen) yoklama hakkı geri verilir — devre bir bekleme daha boş yere
        // açık kalmasın
        DbConnectionGuard.ProbeClaim claim = new DbConnectionGuard.ProbeClaim("2026-12-24T08:00:00", null, "2026-12-24T09:00:00");
        when(guard.decide(any(), anyBoolean())).thenReturn(DbConnectionGuard.Gate.PROBE);
        when(guard.claimProbe(any())).thenReturn(claim);
        when(guard.countRun(any())).thenReturn(false);
        profile.setMaxRunsPerDay(5);
        DbQueryCheckerService.Result r = svc.check(monitor(), false);
        assertThat(r.status()).isEqualTo(DbQueryCheckerService.STATUS_SKIPPED);
        assertThat(r.failureReason()).isEqualTo(DbConnectionGuard.DB_DAILY_LIMIT);
        verify(guard).releaseProbe(eq(7L), eq(claim));
        verifyNoInteractions(runner);
        verify(guard, never()).afterAttempt(any(), any(), anyBoolean(), anyBoolean(), any());
    }

    @Test
    void probeClaimedByAnotherPodWritesFailWithoutConnecting() {
        when(guard.decide(any(), anyBoolean())).thenReturn(DbConnectionGuard.Gate.PROBE);
        when(guard.claimProbe(any())).thenReturn(null);
        DbQueryCheckerService.Result r = svc.check(monitor(), false);
        assertThat(r.status()).isEqualTo("FAIL");
        assertThat(r.failureReason()).isEqualTo(DbConnectionGuard.DB_AUTH_BREAKER_OPEN);
        verifyNoInteractions(runner);
        verify(guard, never()).countRun(any());
        verify(guard, never()).releaseProbe(any(), any());
    }

    @Test
    void decideRunsBeforeAnyWriteAndClaimOnlyWhenProbeDue() {
        runnerOk();
        assertThat(svc.check(monitor(), false).status()).isEqualTo("OK");
        verify(guard).decide(any(), eq(true));
        verify(guard, never()).claimProbe(any());
        verify(guard, never()).gate(any(), anyBoolean());
    }

    @Test
    void planCheckAuthRejectionFeedsTheBreaker() {
        // inceleme 2026-12-24: plan denetimi de kayıtlı parolayla bağlanır — parola reddi devreye sayılır
        when(runner.plan(any(), anyString(), anyInt()))
                .thenReturn(new DbQueryRunner.PlanResult(true, false, null, null, "password authentication failed",
                        DbQueryErrors.DB_AUTH));
        DbQueryCheckerService.PlanVerdict v = svc.planCheck(profile, "SELECT 1");
        assertThat(v.verdict()).isEqualTo("UNKNOWN");
        verify(guard).afterAttempt(any(), eq(DbQueryErrors.DB_AUTH), eq(false), eq(false), eq("plan_check"));
    }

    @Test
    void planCheckSuccessResetsAndUnsupportedLeavesBreakerAlone() {
        when(runner.plan(any(), anyString(), anyInt()))
                .thenReturn(new DbQueryRunner.PlanResult(true, true, 12.0, 3.0, null));
        assertThat(svc.planCheck(profile, "SELECT 1").verdict()).isEqualTo("OK");
        verify(guard).afterAttempt(any(), isNull(), eq(true), eq(false), eq("plan_check"));
        org.mockito.Mockito.clearInvocations(guard);
        when(runner.plan(any(), anyString(), anyInt()))
                .thenReturn(new DbQueryRunner.PlanResult(false, false, null, null, null));
        svc.planCheck(profile, "SELECT 1");
        verify(guard, never()).afterAttempt(any(), any(), anyBoolean(), anyBoolean(), any());
    }
}
