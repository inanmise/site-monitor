package com.sitemonitor.service.dbquery;

import com.sitemonitor.model.DbConnectionProfile;
import com.sitemonitor.model.DbQueryCheck;
import com.sitemonitor.model.DbQueryMonitor;
import com.sitemonitor.repository.DbConnectionProfileRepository;
import com.sitemonitor.repository.DbQueryCheckRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.SecretCipher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V-C zaman yer tutucuları — denetleyici akışı: yer tutucusuz sorguda geçmiş okunmaz ve değer verilmez (bugünkü davranış);
 * ilk çalıştırma {@code :window_start}'a düşer; önceki satırın pencere sonu {@code :last_run} olur; teyit zinciri çapadan
 * ÖNCEKİ satırları okur; sonuç "sorgu penceresi" + pencere sonunu taşır.
 */
class DbQueryCheckerPlaceholderTest {

    private DbQueryCheckRepository checks;
    private DbQueryRunner runner;
    private DbQueryCheckerService svc;

    @BeforeEach
    void setUp() {
        DbQuerySqlGuard.clearCache();
        DbConnectionProfileRepository profiles = mock(DbConnectionProfileRepository.class);
        checks = mock(DbQueryCheckRepository.class);
        SecretCipher cipher = mock(SecretCipher.class);
        runner = mock(DbQueryRunner.class);
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getInt(anyString(), anyInt())).thenAnswer(inv -> inv.getArgument(1));
        when(settings.getString(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(settings.getDouble(anyString(), org.mockito.ArgumentMatchers.anyDouble())).thenAnswer(inv -> inv.getArgument(1));
        svc = new DbQueryCheckerService(profiles, checks, cipher, runner, settings);
        DbConnectionProfile p = new DbConnectionProfile();
        p.setId(7L);
        p.setTeamId(3L);
        p.setDbType("POSTGRESQL");
        p.setHost("db.example");
        p.setPort(5432);
        p.setDatabaseName("app");
        p.setUsername("u");
        p.setPasswordEnc("enc:v1:xyz");
        when(cipher.decrypt("enc:v1:xyz")).thenReturn("secret");
        when(profiles.findById(7L)).thenReturn(Optional.of(p));
        when(runner.run(any(), anyString(), anyInt(), anyInt(), any(DbQueryRunner.RunOptions.class)))
                .thenReturn(new DbQueryRunner.QueryResult(true, 12, 0, false, List.of(), List.of(), false, null, null,
                        "PostgreSQL 16"));
        when(checks.findRecentScheduledOk(anyLong())).thenReturn(List.of());
        when(checks.findLatestScheduled(anyLong())).thenReturn(Optional.empty());
    }

    private static DbQueryMonitor monitor(String sql) {
        DbQueryMonitor m = new DbQueryMonitor();
        m.setId(11L);
        m.setTeamId(3L);
        m.setProfileId(7L);
        m.setSqlText(sql);
        m.setIntervalSeconds(600);
        return m;
    }

    private DbQueryRunner.RunOptions capturedOptions() {
        ArgumentCaptor<DbQueryRunner.RunOptions> opts = ArgumentCaptor.forClass(DbQueryRunner.RunOptions.class);
        verify(runner).run(any(), anyString(), anyInt(), anyInt(), opts.capture());
        return opts.getValue();
    }

    private static DbQueryCheck row(long id, String checkedAt, Integer durationMs, Long windowEndMs) {
        DbQueryCheck c = new DbQueryCheck();
        c.setId(id);
        c.setMonitorId(11L);
        c.setCheckedAt(checkedAt);
        c.setDurationMs(durationMs);
        c.setWindowEndMs(windowEndMs);
        c.setOk(true);
        return c;
    }

    @Test
    @DisplayName("Yer tutucusuz sorgu: geçmiş okunmaz, çalıştırıcıya değer verilmez, sonuçta pencere yok (bugünkü davranış)")
    void plainQueryIsByteIdentical() {
        DbQueryCheckerService.Result r = svc.check(monitor("SELECT count(*) FROM orders"), false);
        DbQueryRunner.RunOptions o = capturedOptions();
        assertThat(o.placeholders()).isNull();
        assertThat(o.zone()).isNull();
        assertThat(r.queryWindow()).isEmpty();
        assertThat(r.windowEndMs()).isNull();
        verify(checks, never()).findLatestScheduled(anyLong());
    }

    @Test
    @DisplayName("İlk çalıştırma: :last_run ve :last_ok_run = :window_start (şimdi − aralık); pencere sonu = :now")
    void firstRunFallsBackToWindowStart() {
        DbQueryCheckerService.Result r = svc.check(monitor(
                "SELECT count(*) FROM orders WHERE created >= :last_run AND created < :now"), false);
        DbQueryRunner.RunOptions o = capturedOptions();
        assertThat(o.placeholders()).isNotNull();
        assertThat(o.zone()).isEqualTo(ZoneId.of("Europe/Istanbul"));
        LocalDateTime now = o.placeholders().values().get("now");
        assertThat(o.placeholders().values().get("last_run")).isEqualTo(now.minusSeconds(600));
        assertThat(o.placeholders().values().get("window_start")).isEqualTo(now.minusSeconds(600));
        assertThat(o.placeholders().lastRunFallback()).isTrue();
        // Ekranda yalnız sorgunun kullandığı adlar
        assertThat(r.queryWindow()).containsOnlyKeys("last_run", "now");
        assertThat(r.windowEndMs()).isNotNull();
        assertThat(Instant.ofEpochMilli(r.windowEndMs()).atZone(ZoneId.of("Europe/Istanbul")).toLocalDateTime())
                .isEqualTo(now);
    }

    @Test
    @DisplayName("Önceki zamanlanmış satır: :last_run = onun pencere sonu; V-C öncesi satırda checked_at − süre")
    void previousRowWindowEnd() {
        Instant prevEnd = Instant.parse("2026-12-31T06:00:00Z");
        when(checks.findLatestScheduled(11L)).thenReturn(Optional.of(row(5, "2026-12-31T06:00:02", 2000, prevEnd.toEpochMilli())));
        // :last_ok_run için eski (window_end_ms yok) satır: başlangıç = 05:50:05 − 5 sn
        when(checks.findRecentScheduledOk(11L)).thenReturn(List.of(row(4, "2026-12-31T05:50:05", 5000, null)));
        svc.check(monitor("SELECT count(*) FROM orders WHERE created >= :last_run AND updated >= :last_ok_run"), false);
        DbQueryRunner.RunOptions o = capturedOptions();
        ZoneId ist = ZoneId.of("Europe/Istanbul");
        assertThat(o.placeholders().values().get("last_run")).isEqualTo(LocalDateTime.ofInstant(prevEnd, ist));
        assertThat(o.placeholders().values().get("last_ok_run"))
                .isEqualTo(LocalDateTime.ofInstant(Instant.parse("2026-12-31T05:50:00Z"), ist));
        assertThat(o.placeholders().lastRunFallback()).isFalse();
    }

    @Test
    @DisplayName("Teyit zinciri: :last_run çapadan ÖNCEKİ satırdan okunur (zincir boyunca sabit), son satırdan değil")
    void recheckReadsRowsBeforeTheAnchor() {
        Instant before = Instant.parse("2026-12-31T05:00:00Z");
        when(checks.findScheduledBefore(eq(11L), eq("2026-12-31T06:00:00"), eq(9L)))
                .thenReturn(Optional.of(row(8, "2026-12-31T05:00:01", 1000, before.toEpochMilli())));
        when(checks.findScheduledOkBefore(eq(11L), eq("2026-12-31T06:00:00"), eq(9L))).thenReturn(Optional.empty());
        svc.recheck(monitor("SELECT count(*) FROM orders WHERE created >= :last_run"),
                new DbQueryCheckerService.Anchor("2026-12-31T06:00:00", 9L));
        DbQueryRunner.RunOptions o = capturedOptions();
        assertThat(o.placeholders().values().get("last_run"))
                .isEqualTo(LocalDateTime.ofInstant(before, ZoneId.of("Europe/Istanbul")));
        verify(checks, never()).findLatestScheduled(anyLong());
    }

    @Test
    @DisplayName("Geçmiş okunamazsa (DB hatası) çalıştırma düşmez: :window_start kullanılır")
    void historyReadFailureFallsBack() {
        when(checks.findLatestScheduled(11L)).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("x"));
        DbQueryCheckerService.Result r = svc.check(monitor("SELECT count(*) FROM t WHERE c >= :last_run"), false);
        assertThat(r.status()).isNotEqualTo("FAIL");
        DbQueryRunner.RunOptions o = capturedOptions();
        assertThat(o.placeholders().lastRunFallback()).isTrue();
    }

    @Test
    @DisplayName("startOf: pencere sonu önce; yoksa checked_at − süre; okunamazsa null")
    void startOfRule() {
        assertThat(DbQueryCheckerService.startOf(null)).isNull();
        assertThat(DbQueryCheckerService.startOf(row(1, "2026-12-31T06:00:10", 3000, 123L)))
                .isEqualTo(Instant.ofEpochMilli(123L));
        assertThat(DbQueryCheckerService.startOf(row(1, "2026-12-31T06:00:10", 3000, null)))
                .isEqualTo(LocalDateTime.parse("2026-12-31T06:00:07").toInstant(ZoneOffset.UTC));
        assertThat(DbQueryCheckerService.startOf(row(1, "2026-12-31T06:00:10", null, null)))
                .isEqualTo(LocalDateTime.parse("2026-12-31T06:00:10").toInstant(ZoneOffset.UTC));
        assertThat(DbQueryCheckerService.startOf(row(1, "bozuk", 10, null))).isNull();
    }
}
