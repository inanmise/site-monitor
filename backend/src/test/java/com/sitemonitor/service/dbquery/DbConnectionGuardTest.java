package com.sitemonitor.service.dbquery;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.DbConnectionProfile;
import com.sitemonitor.repository.DbConnectionProfileRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.AuditService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V-A bağlantı koruması GERÇEK H2 üstünde (iki ayrı {@link DbConnectionGuard} = iki pod, tek veritabanı satırı):
 * devre eşikte AÇILIR ve yalnız bir denetim satırı yazılır; başarılı giriş / parola değişimi kapatır; yarı açık yoklamayı
 * iki pod'dan yalnız biri sahiplenir; başarısız yoklama açık tutar; bekleme 0 = yalnız elle; günlük sayaç iki iş
 * parçacığıyla sınırı aşmaz ve gün değişince sıfırlanır. {@code NOT_SUPPORTED}: koşullu UPDATE'lerin gerçek yazımı görünsün.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DbConnectionGuardTest {

    @Autowired DbConnectionProfileRepository repo;

    AppSettingsService settings;
    AuditService audit;
    AtomicLong now = new AtomicLong(Instant.parse("2026-12-24T08:00:00Z").toEpochMilli());
    DbConnectionGuard podA, podB;

    @BeforeEach
    void setUp() {
        repo.deleteAll();
        settings = mock(AppSettingsService.class);
        when(settings.getInt(eq(DbConnectionGuard.KEY_THRESHOLD), anyInt())).thenReturn(3);
        when(settings.getInt(eq(DbConnectionGuard.KEY_COOLDOWN), anyInt())).thenReturn(60);
        audit = mock(AuditService.class);
        podA = guard();
        podB = guard();
    }

    @AfterEach
    void tearDown() {
        repo.deleteAll();
    }

    private DbConnectionGuard guard() {
        DbConnectionGuard g = new DbConnectionGuard(repo, settings);
        g.setAudit(audit);
        g.clock = now::get;
        return g;
    }

    private DbConnectionProfile saved() {
        DbConnectionProfile p = new DbConnectionProfile();
        p.setTeamId(1L); p.setName("Sipariş DB"); p.setDbType("POSTGRESQL");
        p.setHost("db.internal"); p.setPort(5432); p.setDatabaseName("orders"); p.setUsername("ro");
        p.setConnectTimeoutMs(10_000);
        return repo.save(p);
    }

    private DbConnectionProfile fresh(long id) {
        return repo.findById(id).orElseThrow();
    }

    @Test
    @DisplayName("eşikte devre açılır, açılışı tek bir çağrı denetler; eşik altında başarılı giriş sayacı sıfırlar")
    void opensAtThresholdOnce() {
        long id = saved().getId();
        podA.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, false, "scheduled");
        podB.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, false, "scheduled");
        assertThat(fresh(id).getAuthFailCount()).isEqualTo(2);
        assertThat(DbConnectionGuard.breakerOpen(fresh(id))).isFalse();

        // başarılı giriş (sorgu SQL hatasıyla bitse bile oturum açıldı) sayacı sıfırlar
        podA.afterAttempt(fresh(id), DbQueryErrors.DB_SQL_ERROR, DbConnectionGuard.loginWorked(false, DbQueryErrors.DB_SQL_ERROR),
                false, "scheduled");
        assertThat(fresh(id).getAuthFailCount()).isZero();

        for (int i = 0; i < 3; i++) podA.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, false, "scheduled");
        DbConnectionProfile p = fresh(id);
        assertThat(DbConnectionGuard.breakerOpen(p)).isTrue();
        assertThat(p.getAuthBreakerOpenAt()).isEqualTo("2026-12-24T08:00:00");
        verify(audit, times(1)).recordSystemEvent(eq(DbConnectionGuard.AUDIT_OPEN), eq("DBQUERY_CONNECTION"),
                eq(String.valueOf(id)), contains("auth_failures"));

        // erişilemez / zaman aşımı devreye dokunmaz
        podB.afterAttempt(fresh(id), DbQueryErrors.DB_UNREACHABLE, false, false, "scheduled");
        assertThat(DbConnectionGuard.breakerOpen(fresh(id))).isTrue();
    }

    @Test
    @DisplayName("açık devre: elle / deneme / teyit her zaman BLOCKED; zamanlanmış çalıştırma bekleme dolmadan BLOCKED")
    void blockedWhileOpen() {
        long id = saved().getId();
        for (int i = 0; i < 3; i++) podA.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, false, "scheduled");
        DbConnectionProfile p = fresh(id);
        assertThat(podA.gate(p, false)).isEqualTo(DbConnectionGuard.Gate.BLOCKED);
        now.addAndGet(59 * 60_000L);
        assertThat(podA.gate(p, true)).as("bekleme dolmadı").isEqualTo(DbConnectionGuard.Gate.BLOCKED);
        assertThat(fresh(id).getAuthBreakerProbeAt()).isNull();

        // kapalı devre her zaman ALLOW
        DbConnectionProfile other = saved();
        assertThat(podA.gate(other, true)).isEqualTo(DbConnectionGuard.Gate.ALLOW);
        assertThat(podA.gate(other, false)).isEqualTo(DbConnectionGuard.Gate.ALLOW);
    }

    @Test
    @DisplayName("yarı açık yoklama: iki pod aynı anda dener, yalnız biri PROBE alır; başarısız yoklama açık tutar, sonraki "
            + "yoklama yine bir beklemeden sonra; başarılı yoklama kapatır")
    void halfOpenProbeClaimedOnce() {
        long id = saved().getId();
        for (int i = 0; i < 3; i++) podA.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, false, "scheduled");
        now.addAndGet(61 * 60_000L);
        DbConnectionProfile seenA = fresh(id), seenB = fresh(id);
        DbConnectionGuard.Gate a = podA.gate(seenA, true), b = podB.gate(seenB, true);
        assertThat(List.of(a, b)).containsExactlyInAnyOrder(DbConnectionGuard.Gate.PROBE, DbConnectionGuard.Gate.BLOCKED);
        String probeAt = fresh(id).getAuthBreakerProbeAt();
        assertThat(probeAt).isEqualTo("2026-12-24T09:01:00");

        // yoklama yine DB_AUTH → açık kalır, sayaç ilerlemez (eşik yeniden işlemez)
        podA.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, true, "probe");
        assertThat(DbConnectionGuard.breakerOpen(fresh(id))).isTrue();
        // inceleme 2026-12-24: başarısız yoklama yeni bir açılış değildir — denetim satırı yazılmaz, pod sayacı artar
        verify(audit, times(1)).recordSystemEvent(eq(DbConnectionGuard.AUDIT_OPEN), anyString(), anyString(), anyString());
        verify(audit, never()).recordSystemEvent(anyString(), anyString(), anyString(), contains("probe_failed"));
        assertThat(podA.probeFailures()).isEqualTo(1);

        // aynı dakikada bir sonraki tık: bekleme son yoklamadan sayılır → BLOCKED
        now.addAndGet(60_000L);
        assertThat(podB.gate(fresh(id), true)).isEqualTo(DbConnectionGuard.Gate.BLOCKED);
        now.addAndGet(60 * 60_000L);
        assertThat(podB.gate(fresh(id), true)).isEqualTo(DbConnectionGuard.Gate.PROBE);
        // eski okumayla gelen pod (damga değişti) sahiplenemez
        DbConnectionProfile stale = new DbConnectionProfile();
        stale.setId(id); stale.setAuthBreakerOpenAt(fresh(id).getAuthBreakerOpenAt()); stale.setAuthBreakerProbeAt(probeAt);
        assertThat(podA.gate(stale, true)).isEqualTo(DbConnectionGuard.Gate.BLOCKED);

        podB.afterAttempt(fresh(id), null, true, true, "probe");
        DbConnectionProfile closed = fresh(id);
        assertThat(DbConnectionGuard.breakerOpen(closed)).isFalse();
        assertThat(closed.getAuthFailCount()).isZero();
        assertThat(closed.getAuthBreakerProbeAt()).isNull();
        verify(audit).recordSystemEvent(eq(DbConnectionGuard.AUDIT_CLOSE), anyString(), eq(String.valueOf(id)), contains("probe_ok"));
    }

    @Test
    @DisplayName("inceleme 2026-12-24: decide yazmaz; claimProbe iki pod arasında bir kez kazanılır; releaseProbe hakkı geri "
            + "verir (ilk yoklama → boş, sonraki → önceki damga) ve sonraki çalıştırma yeniden yoklayabilir")
    void decideClaimRelease() {
        long id = saved().getId();
        for (int i = 0; i < 3; i++) podA.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, false, "scheduled");
        now.addAndGet(61 * 60_000L);
        assertThat(podA.decide(fresh(id), true)).isEqualTo(DbConnectionGuard.Gate.PROBE);
        assertThat(podB.decide(fresh(id), true)).isEqualTo(DbConnectionGuard.Gate.PROBE);
        assertThat(fresh(id).getAuthBreakerProbeAt()).as("decide yazmaz").isNull();
        assertThat(podA.decide(fresh(id), false)).isEqualTo(DbConnectionGuard.Gate.BLOCKED);

        DbConnectionProfile seenA = fresh(id), seenB = fresh(id);
        DbConnectionGuard.ProbeClaim ca = podA.claimProbe(seenA), cb = podB.claimProbe(seenB);
        assertThat(ca == null ^ cb == null).as("yalnız biri kazanır").isTrue();
        DbConnectionGuard.ProbeClaim won = ca != null ? ca : cb;
        assertThat(won.previous()).isNull();
        assertThat(fresh(id).getAuthBreakerProbeAt()).isEqualTo("2026-12-24T09:01:00");

        // günlük sınır doldu, bağlanılmadı → hak geri verilir; sonraki tık yeniden yoklar
        podA.releaseProbe(id, won);
        assertThat(fresh(id).getAuthBreakerProbeAt()).isNull();
        now.addAndGet(60_000L);
        assertThat(podB.gate(fresh(id), true)).isEqualTo(DbConnectionGuard.Gate.PROBE);
        String second = fresh(id).getAuthBreakerProbeAt();
        assertThat(second).isEqualTo("2026-12-24T09:02:00");
        podB.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, true, "probe");

        // sonraki yoklama (önceki damga var) geri verilince önceki damgaya döner
        now.addAndGet(61 * 60_000L);
        DbConnectionGuard.ProbeClaim next = podA.claimProbe(fresh(id));
        assertThat(next).isNotNull();
        assertThat(next.previous()).isEqualTo(second);
        podA.releaseProbe(id, next);
        assertThat(fresh(id).getAuthBreakerProbeAt()).isEqualTo(second);

        // geri verme koşulludur: damga başka bir sahiplenmeyle değiştiyse dokunmaz
        now.addAndGet(60_000L);
        DbConnectionGuard.ProbeClaim again = podB.claimProbe(fresh(id));
        assertThat(again).isNotNull();
        podA.releaseProbe(id, next);   // eski sahiplenmenin geri vermesi
        assertThat(fresh(id).getAuthBreakerProbeAt()).isEqualTo(again.claimedAt());
        podA.releaseProbe(null, again);
        podA.releaseProbe(id, null);
        assertThat(fresh(id).getAuthBreakerProbeAt()).isEqualTo(again.claimedAt());
    }

    @Test
    @DisplayName("bekleme 0 = yalnız elle: yoklama hiç yapılmaz; başarılı bağlantı denemesi kapatır (bir kez denetlenir)")
    void cooldownZeroManualOnly() {
        when(settings.getInt(eq(DbConnectionGuard.KEY_COOLDOWN), anyInt())).thenReturn(0);
        long id = saved().getId();
        for (int i = 0; i < 3; i++) podA.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, false, "scheduled");
        now.addAndGet(10L * 24 * 3600_000L);
        assertThat(podA.gate(fresh(id), true)).isEqualTo(DbConnectionGuard.Gate.BLOCKED);

        podA.afterAttempt(fresh(id), null, true, false, "connection_test");
        podB.afterAttempt(fresh(id), null, true, false, "connection_test");
        assertThat(DbConnectionGuard.breakerOpen(fresh(id))).isFalse();
        verify(audit, times(1)).recordSystemEvent(eq(DbConnectionGuard.AUDIT_CLOSE), anyString(), anyString(), contains("login_ok"));
    }

    @Test
    @DisplayName("parola değişimi açık devreyi kapatır + parola süresini sıfırlar; kapalıyken yalnız sayacı sıfırlar (denetimsiz)")
    void passwordChangeCloses() {
        long id = saved().getId();
        repo.recordPasswordExpiry(id, DbPasswordExpiry.EXPIRES, "2027-01-02T00:00:00", "2026-12-24T07:00:00");
        for (int i = 0; i < 3; i++) podA.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, false, "scheduled");
        podB.onPasswordChanged(id);
        DbConnectionProfile p = fresh(id);
        assertThat(DbConnectionGuard.breakerOpen(p)).isFalse();
        assertThat(p.getAuthFailCount()).isZero();
        assertThat(p.getPasswordExpiryState()).isNull();
        assertThat(p.getPasswordExpiryCheckedAt()).as("bir sonraki çalıştırma yeniden okur").isNull();
        verify(audit).recordSystemEvent(eq(DbConnectionGuard.AUDIT_CLOSE), anyString(), anyString(), contains("password_changed"));

        podA.afterAttempt(fresh(id), DbQueryErrors.DB_AUTH, false, false, "scheduled");
        podA.onPasswordChanged(id);
        assertThat(fresh(id).getAuthFailCount()).isZero();
        verify(audit, times(1)).recordSystemEvent(eq(DbConnectionGuard.AUDIT_CLOSE), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("günlük sayaç: iki iş parçacığı 40 çalıştırma dener, sınır 25 — tam 25 geçer; gün değişince 1'den başlar")
    void dailyCounterNeverExceedsLimit() throws Exception {
        DbConnectionProfile p = saved();
        p.setMaxRunsPerDay(25);
        p = repo.save(p);
        DbConnectionProfile seen = fresh(p.getId());
        ExecutorService ex = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> fs = new ArrayList<>();
        for (DbConnectionGuard g : List.of(podA, podB)) {
            fs.add(ex.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                int ok = 0;
                for (int i = 0; i < 20; i++) if (g.countRun(seen)) ok++;
                return ok;
            }));
        }
        start.countDown();
        int total = 0;
        for (Future<Integer> f : fs) total += f.get(30, TimeUnit.SECONDS);
        ex.shutdownNow();
        assertThat(total).isEqualTo(25);
        DbConnectionProfile after = fresh(p.getId());
        assertThat(after.getRunsToday()).isEqualTo(25);
        assertThat(after.getRunsDay()).isEqualTo("2026-12-24");
        assertThat(podA.limitReached(after)).isTrue();
        assertThat(podA.runsToday(after)).isEqualTo(25);

        // İstanbul gece yarısı (21:00Z) geçince yeni gün
        now.set(Instant.parse("2026-12-24T21:00:01Z").toEpochMilli());
        assertThat(podA.today()).isEqualTo("2026-12-25");
        assertThat(podA.runsToday(after)).as("eski günün sayısı bugünün değil").isZero();
        assertThat(podA.limitReached(after)).isFalse();
        assertThat(podA.countRun(after)).isTrue();
        assertThat(fresh(p.getId()).getRunsToday()).isEqualTo(1);
        assertThat(podA.secondsToMidnight()).isBetween(86_000L, 86_400L);
    }

    @Test
    @DisplayName("sınır yoksa sayaç hiç yazılmaz")
    void noLimitWritesNothing() {
        DbConnectionProfile p = saved();
        for (int i = 0; i < 5; i++) assertThat(podA.countRun(p)).isTrue();
        assertThat(fresh(p.getId()).getRunsToday()).isNull();
        assertThat(DbConnectionGuard.limitOf(p)).isNull();
        p.setMaxRunsPerDay(0);
        assertThat(DbConnectionGuard.limitOf(p)).isNull();
    }

    @Test
    @DisplayName("parola süresi: günde bir okunur; yazılan değer İstanbul gününe göre tazelenir")
    void expiryReadOncePerDay() {
        long id = saved().getId();
        assertThat(podA.needsExpiryRead(fresh(id))).isTrue();
        podA.recordExpiry(id, new DbPasswordExpiry.Result(DbPasswordExpiry.EXPIRES, Instant.parse("2027-01-03T10:15:30.5Z")));
        DbConnectionProfile p = fresh(id);
        assertThat(p.getPasswordExpiresAt()).isEqualTo("2027-01-03T10:15:30");
        assertThat(p.getPasswordExpiryState()).isEqualTo(DbPasswordExpiry.EXPIRES);
        assertThat(podA.needsExpiryRead(p)).isFalse();
        podA.recordExpiry(id, DbPasswordExpiry.Result.NEVER_RESULT);
        assertThat(fresh(id).getPasswordExpiresAt()).as("süresiz = bitiş yok").isNull();
        now.set(Instant.parse("2026-12-24T21:30:00Z").toEpochMilli());
        assertThat(podA.needsExpiryRead(fresh(id))).as("İstanbul'da yeni gün").isTrue();
    }

    @Test
    @DisplayName("ayar doğrulaması: eşik 1–20, bekleme 0–1440; boş serbest; başka anahtara dokunmaz")
    void settingValidation() {
        DbConnectionGuard.validateSetting(DbConnectionGuard.KEY_THRESHOLD, "1");
        DbConnectionGuard.validateSetting(DbConnectionGuard.KEY_THRESHOLD, "20");
        DbConnectionGuard.validateSetting(DbConnectionGuard.KEY_COOLDOWN, "0");
        DbConnectionGuard.validateSetting(DbConnectionGuard.KEY_COOLDOWN, " 1440 ");
        DbConnectionGuard.validateSetting(DbConnectionGuard.KEY_COOLDOWN, "");
        DbConnectionGuard.validateSetting("site.monitor.other", "abc");
        for (String bad : new String[]{"0", "21", "-1", "3.5", "abc", "1234567"}) {
            assertThatThrownBy(() -> DbConnectionGuard.validateSetting(DbConnectionGuard.KEY_THRESHOLD, bad))
                    .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
        }
        assertThatThrownBy(() -> DbConnectionGuard.validateSetting(DbConnectionGuard.KEY_COOLDOWN, "1441"))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
        // okunan bozuk ayar varsayılana döner
        when(settings.getInt(eq(DbConnectionGuard.KEY_THRESHOLD), anyInt())).thenReturn(99);
        when(settings.getInt(eq(DbConnectionGuard.KEY_COOLDOWN), anyInt())).thenReturn(-5);
        assertThat(podA.threshold()).isEqualTo(DbConnectionGuard.DEFAULT_THRESHOLD);
        assertThat(podA.cooldownMinutes()).isEqualTo(DbConnectionGuard.DEFAULT_COOLDOWN_MINUTES);
        verify(audit, never()).recordSystemEvent(anyString(), anyString(), anyString(), anyString());
    }
}
