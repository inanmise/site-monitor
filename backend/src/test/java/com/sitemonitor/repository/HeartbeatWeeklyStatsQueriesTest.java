package com.sitemonitor.repository;

import com.sitemonitor.model.HeartbeatEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nabız izlemesinin haftalık rapor sorgusu (12. tür, 2026-11-26) GERÇEK şemada (H2): yalnız SONUÇ olayları sayılır
 * (SUCCESS + FAIL + MISSED; START bir başlangıç, OVERRUN bir çalışmanın ara hâlidir), başarı = ZAMANINDA başarı
 * ({@code ok = true}), ortalama süre yalnız süreli satırlardan, aralık dışı olaylar ve başka izlemeler dışarıda.
 * {@code NOT_SUPPORTED}: sorgu, üretimdeki gibi bir işlem dışında koşar (yazmalar kendi işlemlerinde kalıcı).
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class HeartbeatWeeklyStatsQueriesTest {

    @Autowired HeartbeatEventRepository repo;

    private void event(long monitorId, String signal, Boolean ok, Long durationMs, String at) {
        HeartbeatEvent e = new HeartbeatEvent();
        e.setMonitorId(monitorId);
        e.setSignal(signal);
        e.setOk(ok);
        e.setDurationMs(durationMs);
        e.setReceivedAt(at);
        e.setReceivedMs(java.time.Instant.parse(at + "Z").toEpochMilli());
        repo.save(e);
    }

    @Test
    @DisplayName("haftalık istatistik: SUCCESS + FAIL + MISSED sayılır, başarı = zamanında başarı, START / OVERRUN / aralık dışı değil")
    void weeklyStatsCountsOnlyResults() {
        try {
            event(5L, "START", null, null, "2026-11-23T01:00:00");
            event(5L, "SUCCESS", true, 1_000L, "2026-11-23T01:05:00");       // zamanında
            event(5L, "SUCCESS", false, 3_000L, "2026-11-24T02:00:00");      // geç geldi → başarı sayılmaz
            event(5L, "OVERRUN", null, null, "2026-11-25T03:00:00");
            event(5L, "FAIL", false, null, "2026-11-26T04:00:00");
            event(5L, "MISSED", false, null, "2026-11-27T05:00:00");
            event(5L, "SUCCESS", true, 500L, "2026-11-30T09:00:00");         // aralık dışı
            event(6L, "SUCCESS", true, 2_000L, "2026-11-23T06:00:00");

            List<Object[]> rows = repo.weeklyStatsByMonitor(List.of(5L, 6L), "2026-11-23T00:00:00", "2026-11-29T23:59:59");
            assertThat(rows).hasSize(2);
            Object[] r5 = rows.stream().filter(r -> ((Number) r[0]).longValue() == 5L).findFirst().orElseThrow();
            assertThat(((Number) r5[1]).longValue()).as("sonuç olayları").isEqualTo(4L);
            assertThat(((Number) r5[2]).longValue()).as("zamanında başarı").isEqualTo(1L);
            assertThat(((Number) r5[3]).doubleValue()).as("ortalama süre (süreli satırlar)").isEqualTo(2_000.0);
            assertThat(((Number) r5[4]).longValue()).as("süreli satır").isEqualTo(2L);
            Object[] r6 = rows.stream().filter(r -> ((Number) r[0]).longValue() == 6L).findFirst().orElseThrow();
            assertThat(((Number) r6[1]).longValue()).isEqualTo(1L);
            assertThat(((Number) r6[2]).longValue()).isEqualTo(1L);
        } finally {
            repo.deleteByMonitorId(5L);
            repo.deleteByMonitorId(6L);
        }
    }

    /**
     * İnceleme 2026-12-03: {@code ok} null sonuç satırı SAYILMAZ — duraklatılmış izlemeye gelen sinyal (yalnız geçmiş) ve geç
     * bir sonuçla cevaplanmış dönemin MISSED satırı. Kart oranı ({@code AvailabilityRows}) ile haftalık özet AYNI kuralı okur.
     */
    @Test
    @DisplayName("haftalık istatistik = kart kuralı: ok null satır (duraklatılmış sinyal, cevaplanmış MISSED) sayılmaz")
    void weeklyStatsSkipsUncountedRows() {
        try {
            event(21L, "SUCCESS", null, 1_000L, "2026-11-23T01:00:00");      // duraklatılmışken gelen sinyal
            event(21L, "MISSED", null, null, "2026-11-23T02:05:00");          // sonra geç sonuçla cevaplandı
            event(21L, "SUCCESS", false, 2_000L, "2026-11-23T02:20:00");      // o dönemin geç sonucu (bir kez)
            event(21L, "MISSED", false, null, "2026-11-23T03:05:00");         // cevaplanmamış dönem
            List<Object[]> rows = repo.weeklyStatsByMonitor(List.of(21L), "2026-11-23T00:00:00", "2026-11-23T23:59:59");
            assertThat(rows).hasSize(1);
            assertThat(((Number) rows.get(0)[1]).longValue()).as("sayılan sonuç").isEqualTo(2L);
            assertThat(((Number) rows.get(0)[2]).longValue()).as("zamanında başarı").isZero();
        } finally {
            repo.deleteByMonitorId(21L);
        }
    }

    @Test
    @DisplayName("tek kural: AvailabilityRows nabız süzgeci = HeartbeatEvent.COUNTED_SQL; haftalık sorgu COUNTED_JPQL'i okur")
    void countedRuleIsOneSource() throws Exception {
        assertThat(com.sitemonitor.service.AvailabilityRows.counted("heartbeat_events"))
                .isEqualTo(HeartbeatEvent.COUNTED_SQL);
        assertThat(HeartbeatEvent.COUNTED_JPQL.replace("e.", "")).isEqualTo(HeartbeatEvent.COUNTED_SQL);
        String jpql = HeartbeatEventRepository.class
                .getMethod("weeklyStatsByMonitor", java.util.Collection.class, String.class, String.class)
                .getAnnotation(org.springframework.data.jpa.repository.Query.class).value();
        assertThat(jpql).contains(HeartbeatEvent.COUNTED_JPQL);
    }

    @Test
    @DisplayName("izleme silme: olaylar TOPLU silinir (yalnız o izlemenin), dönen sayı silinen satır")
    void deleteByMonitorIdIsBulkAndScoped() {
        try {
            event(11L, "SUCCESS", true, 100L, "2026-11-23T01:00:00");
            event(11L, "FAIL", false, null, "2026-11-23T02:00:00");
            event(12L, "SUCCESS", true, 100L, "2026-11-23T03:00:00");
            assertThat(repo.deleteByMonitorId(11L)).isEqualTo(2);
            assertThat(repo.weeklyStatsByMonitor(List.of(11L, 12L), "2026-11-23T00:00:00", "2026-11-24T00:00:00"))
                    .extracting(r -> ((Number) r[0]).longValue()).containsExactly(12L);
        } finally {
            repo.deleteByMonitorId(11L);
            repo.deleteByMonitorId(12L);
        }
    }
}
