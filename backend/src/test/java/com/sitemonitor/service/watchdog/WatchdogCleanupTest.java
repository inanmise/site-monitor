package com.sitemonitor.service.watchdog;

import com.sitemonitor.model.RetentionRun;
import com.sitemonitor.model.WatchdogState;
import com.sitemonitor.repository.RetentionRunRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.watchdog.WatchdogTransition.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kendi kendini izleme "Gece temizliği" (2026-12-24): son gerçek saklama çalışmasında başarısız politika varsa ya da
 * son çalışma 36 saatten eskiyse → PROBLEM (orta). Veri saklama yok / legal hold açık / hiç çalışmamış → NA (sayaçlar
 * değişmez, açık sorun kapanır). Okunamadı → UNKNOWN. Katalogda SON sırada. Kart (Sistem Sağlığı) aynı kuralı kullanır
 * ({@code ExtendedHealthService.getCleanupStatus}).
 */
class WatchdogCleanupTest {

    static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");

    private static AppSettingsService settings(boolean hold) {
        AppSettingsService s = mock(AppSettingsService.class);
        when(s.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
        when(s.getBoolean("site.monitor.retention.hold-enabled", false)).thenReturn(hold);
        return s;
    }

    private static RetentionRun run(String startedAt, int failed, long deleted) {
        RetentionRun r = new RetentionRun();
        r.setStartedAt(startedAt);
        r.setFailedCount(failed);
        r.setTotalDeleted(deleted);
        r.setDryRun(false);
        return r;
    }

    private static RetentionRunRepository repo(RetentionRun last) {
        RetentionRunRepository r = mock(RetentionRunRepository.class);
        when(r.findFirstByDryRunFalseOrderByStartedAtDesc()).thenReturn(Optional.ofNullable(last));
        return r;
    }

    private static WatchdogProbes probes(RetentionRunRepository repo, boolean hold) {
        WatchdogProbes p = new WatchdogProbes(mock(JdbcTemplate.class), settings(hold));
        p.setRetentionRuns(repo);
        return p;
    }

    private static WatchdogProbes.Probe probe(RetentionRun last) {
        return probes(repo(last), false).run(WatchdogCheck.CLEANUP, NOW);
    }

    @Test
    @DisplayName("katalog: anahtar cleanup, varsayılan orta önem, iki dilde ad ve sorun cümlesi; katalogda SON; 10 kontrol")
    void catalog() {
        assertThat(WatchdogCheck.byKey("cleanup")).isEqualTo(WatchdogCheck.CLEANUP);
        assertThat(WatchdogCheck.CLEANUP.severity()).isEqualTo(WatchdogCheck.Severity.MEDIUM);
        assertThat(WatchdogCheck.CLEANUP.labelTr()).isEqualTo("Gece temizliği");
        assertThat(WatchdogCheck.CLEANUP.labelEn()).isEqualTo("Nightly cleanup");
        assertThat(WatchdogCheck.CLEANUP.problemTr()).contains("36 saat");
        assertThat(WatchdogCheck.CLEANUP.problemEn()).contains("36 hours");
        WatchdogCheck[] all = WatchdogCheck.values();
        assertThat(all[all.length - 1]).isEqualTo(WatchdogCheck.CLEANUP);
        assertThat(all).hasSize(10);
    }

    @Test
    @DisplayName("NA: veri saklama deposu yok (sorgu yok), legal hold açık (sorgu yok), hiç çalışmamış")
    void notApplicable() {
        WatchdogProbes noRepo = new WatchdogProbes(mock(JdbcTemplate.class), settings(false));
        WatchdogProbes.Probe a = noRepo.run(WatchdogCheck.CLEANUP, NOW);
        assertThat(a.result()).isEqualTo(Result.NA);
        assertThat(a.facts()).containsEntry("reason", "no_retention");

        RetentionRunRepository held = repo(run("2026-12-01T03:00:00", 3, 0));
        WatchdogProbes.Probe b = probes(held, true).run(WatchdogCheck.CLEANUP, NOW);
        assertThat(b.result()).isEqualTo(Result.NA);
        assertThat(b.facts()).containsEntry("reason", "retention_hold");
        verify(held, never()).findFirstByDryRunFalseOrderByStartedAtDesc();

        WatchdogProbes.Probe c = probe(null);
        assertThat(c.result()).isEqualTo(Result.NA);
        assertThat(c.facts()).containsEntry("reason", "cleanup_never_run");

        WatchdogProbes.Probe d = probe(run(null, 0, 0));
        assertThat(d.result()).isEqualTo(Result.NA);
        assertThat(d.facts()).containsEntry("reason", "cleanup_never_run");
    }

    @Test
    @DisplayName("OK: bu geceki çalışma temiz; 36 saat tam sınırda hâlâ OK")
    void ok() {
        WatchdogProbes.Probe p = probe(run("2026-12-24T03:00:00", 0, 1234));
        assertThat(p.result()).isEqualTo(Result.OK);
        assertThat(p.severity()).isNull();
        assertThat(p.facts())
                .containsEntry("hours_since", 7L)
                .containsEntry("failed_count", 0)
                .containsEntry("total_deleted", 1234L)
                .containsEntry("limit_hours", 36L)
                .containsEntry("last_run", "2026-12-24T03:00:00");

        assertThat(probe(run("2026-12-22T22:00:00", 0, 0)).result()).isEqualTo(Result.OK);   // tam 36 sa
    }

    @Test
    @DisplayName("PROBLEM (orta): başarısız politika var; son çalışma 36 saatten eski")
    void problem() {
        WatchdogProbes.Probe failed = probe(run("2026-12-24T03:00:00", 2, 10));
        assertThat(failed.result()).isEqualTo(Result.PROBLEM);
        assertThat(failed.severity()).isEqualTo("MEDIUM");
        assertThat(failed.facts()).containsEntry("failed_count", 2);

        WatchdogProbes.Probe stale = probe(run("2026-12-22T21:00:00", 0, 10));
        assertThat(stale.result()).isEqualTo(Result.PROBLEM);
        assertThat(stale.facts()).containsEntry("hours_since", 37L);
    }

    @Test
    @DisplayName("gelecekteki başlangıç (pod saati kaymış) → saat 0, sorun değil; boş sayaçlar 0 sayılır")
    void futureStartAndNullCounters() {
        RetentionRun r = new RetentionRun();
        r.setStartedAt("2026-12-24T11:00:00");
        r.setFailedCount(null);
        r.setTotalDeleted(null);
        WatchdogProbes.Probe p = probe(r);
        assertThat(p.result()).isEqualTo(Result.OK);
        assertThat(p.facts()).containsEntry("hours_since", 0L).containsEntry("failed_count", 0).containsEntry("total_deleted", 0L);
    }

    @Test
    @DisplayName("okunamadı → UNKNOWN probe_failed (depo istisnası ya da bozuk zaman damgası) — sayaçlar değişmez")
    void unknown() {
        RetentionRunRepository broken = mock(RetentionRunRepository.class);
        when(broken.findFirstByDryRunFalseOrderByStartedAtDesc()).thenThrow(new RuntimeException("db down"));
        WatchdogProbes.Probe a = probes(broken, false).run(WatchdogCheck.CLEANUP, NOW);
        assertThat(a.result()).isEqualTo(Result.UNKNOWN);
        assertThat(a.facts()).containsEntry("reason", "probe_failed");

        WatchdogProbes.Probe b = probe(run("bozuk", 0, 0));
        assertThat(b.result()).isEqualTo(Result.UNKNOWN);
    }

    @Test
    @DisplayName("ayrıntı cümlesi iki dilde: yaş, başarısız politika (yalnız > 0), silinen satır, sınır; NA nedenleri")
    void detailSentence() {
        WatchdogProbes.Probe failed = probe(run("2026-12-24T03:00:00", 2, 10));
        assertThat(WatchdogMessages.detail(WatchdogCheck.CLEANUP, failed.facts(), false))
                .isEqualTo("Son temizlik 7 sa önce; 2 politika başarısız; 10 satır silindi. (sınır 36 sa)");
        assertThat(WatchdogMessages.detail(WatchdogCheck.CLEANUP, failed.facts(), true))
                .isEqualTo("Last cleanup 7 h ago; 2 policy(ies) failed; 10 row(s) deleted. (limit 36 h)");
        WatchdogProbes.Probe clean = probe(run("2026-12-24T03:00:00", 0, 5));
        assertThat(WatchdogMessages.detail(WatchdogCheck.CLEANUP, clean.facts(), false))
                .doesNotContain("başarısız").contains("5 satır silindi");
        assertThat(WatchdogMessages.detail(WatchdogCheck.CLEANUP, Map.of("reason", "retention_hold"), false))
                .contains("legal hold");
        assertThat(WatchdogMessages.detail(WatchdogCheck.CLEANUP, Map.of("reason", "cleanup_never_run"), true))
                .contains("has not run yet");
        assertThat(WatchdogMessages.detail(WatchdogCheck.CLEANUP, Map.of("reason", "no_retention"), true))
                .startsWith("Not applicable");
    }

    @Test
    @DisplayName("geçiş: iki ardışık PROBLEM açar; legal hold açılınca NA açık sorunu kapatır (RECOVER)")
    void transitions() {
        WatchdogState st = new WatchdogState();
        st.setCheckKey("cleanup");
        WatchdogProbes.Probe p = probe(run("2026-12-24T03:00:00", 1, 0));
        WatchdogTransition.apply(st, p.result(), p.severity(), null, NOW, 2, 0);
        WatchdogTransition.Action open = WatchdogTransition.apply(st, p.result(), p.severity(), null, NOW.plusSeconds(60), 2, 0);
        assertThat(open).isEqualTo(WatchdogTransition.Action.ALERT);
        assertThat(st.getStatus()).isEqualTo("PROBLEM");
        RetentionRunRepository held = repo(run("2026-12-24T03:00:00", 1, 0));
        WatchdogProbes.Probe na = probes(held, true).run(WatchdogCheck.CLEANUP, NOW.plusSeconds(120));
        assertThat(WatchdogTransition.apply(st, na.result(), na.severity(), null, NOW.plusSeconds(120), 2, 0))
                .isEqualTo(WatchdogTransition.Action.RECOVER);
    }
}
