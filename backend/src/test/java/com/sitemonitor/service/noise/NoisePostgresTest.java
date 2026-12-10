package com.sitemonitor.service.noise;

import com.sitemonitor.it.PostgresIntegration;
import com.sitemonitor.it.PostgresIt;
import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.MonitorPausePlan;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.MonitorPausePlanRepository;
import com.sitemonitor.service.EscalationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Gürültü ve ulaşma paketi İ2'nin PostgreSQL'e özgü güvenceleri ({@code mvn -Ppostgres-it test}). H2 türsüz parametreleri,
 * {@code DISTINCT … ORDER BY} takma adını ve tekil kısıt ihlalini hoşgörüyle çözer; buradaki iddiaları yalnız PostgreSQL kanıtlar:
 * <ul>
 *   <li>Dört yeni tablonun tekil kısıtları ({@code uk_aun_alert}, {@code uk_afd_team_hour}, {@code uk_mec_window_end},
 *       {@code uk_mpp_monitor}) ddl-auto ile gerçekten kurulur — sahiplenmeler "önce satır" kuralına dayanır.</li>
 *   <li>İşlerin INSERT sahiplenmesi ikinci kez yazılamaz ({@link DataIntegrityViolationException}) ve otomatik işlemde
 *       bağlantıyı zehirlemez (25P02 yok) — iş işlem dışında koşar.</li>
 *   <li>Titreşim freni, otomatik yükseltme ve ulaşmayan alarm ağının yerel / JPQL sorguları PostgreSQL'de çalışır;
 *       koşullu yazımlar tek kazanan verir.</li>
 * </ul>
 */
@PostgresIntegration
class NoisePostgresTest {

    private static JdbcTemplate jdbc() { return PostgresIt.app().jdbc(); }

    private static <T> T bean(Class<T> type) { return PostgresIt.app().bean(type); }

    private static long freshId() {
        return 900_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L);
    }

    @Test
    @DisplayName("PostgreSQL: dört İ2 tablosunun tekil kısıtı açılıştan sonra yerinde")
    void uniqueConstraintsExist() {
        for (String name : List.of("uk_aun_alert", "uk_afd_team_hour", "uk_mec_window_end", "uk_mpp_monitor")) {
            Integer n = jdbc().queryForObject("SELECT COUNT(*) FROM pg_constraint WHERE conname = ? AND contype = 'u'",
                    Integer.class, name);
            assertThat(n).as(name).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("PostgreSQL: ağ / özet / bakım sonu sahiplenmesi bir kez yazılır; ihlal bağlantıyı zehirlemez")
    void claimsAreOnceOnly() {
        long alertId = freshId();
        long teamId = freshId();
        long windowId = freshId();
        String at = "2026-12-03T10:00:00";
        try {
            assertThat(jdbc().update(UnreachedAlertNet.SQL_CLAIM, alertId, at, "pod-a", at)).isEqualTo(1);
            assertThatThrownBy(() -> jdbc().update(UnreachedAlertNet.SQL_CLAIM, alertId, at, "pod-b", at))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(jdbc().queryForObject("SELECT 1", Integer.class)).as("bağlantı sağlam").isEqualTo(1);

            assertThat(jdbc().update(FlapDigestJob.SQL_CLAIM, teamId, "2026-12-03T12", 2, at)).isEqualTo(1);
            assertThatThrownBy(() -> jdbc().update(FlapDigestJob.SQL_CLAIM, teamId, "2026-12-03T12", 2, at))
                    .isInstanceOf(DataIntegrityViolationException.class);

            assertThat(jdbc().update(MaintenanceEndVerifier.SQL_CLAIM, windowId, at, "2026-12-03T10:05:00", at, "pod-a"))
                    .isEqualTo(1);
            assertThatThrownBy(() -> jdbc().update(MaintenanceEndVerifier.SQL_CLAIM, windowId, at, "2026-12-03T10:05:00",
                    at, "pod-b")).isInstanceOf(DataIntegrityViolationException.class);

            // sonuç yazımları yalnız kendi sahiplenmesine
            assertThat(jdbc().update(UnreachedAlertNet.SQL_FINISH, "NOTIFIED", "LEADER", "x", at, alertId, "2026-01-01T00:00:00"))
                    .as("başka sahiplenme").isZero();
            assertThat(jdbc().update(UnreachedAlertNet.SQL_FINISH, "NOTIFIED", "LEADER", "x", at, alertId, at)).isEqualTo(1);
        } finally {
            jdbc().update("DELETE FROM alert_unreached_notices WHERE alert_event_id = ?", alertId);
            jdbc().update("DELETE FROM alert_flap_digests WHERE team_id = ?", teamId);
            jdbc().update("DELETE FROM maintenance_end_checks WHERE window_id = ?", windowId);
        }
    }

    @Test
    @DisplayName("PostgreSQL: titreşim sayımı, saat kovaları, kararlılık damgası ve aday sorguları çalışır; yükseltme CAS tek kazanan")
    void noiseQueriesRunOnPostgres() throws Exception {
        AlertEventRepository repo = bean(AlertEventRepository.class);
        String domain = "pg-it-i2-" + UUID.randomUUID() + ".example";
        List<Long> ids = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                AlertEvent e = new AlertEvent();
                e.setDomain(domain);
                e.setAlertType("HTTP_DOWN");
                e.setAlertLevel(i == 2 ? "HIGH" : "WARNING");
                e.setCreatedAt("2025-01-01T0" + i + ":10:00");
                e.setLastReAlertAt("2025-01-01T0" + i + ":10:00");
                ids.add(repo.save(e).getId());
            }
            assertThat(repo.setFlapBrake(ids.get(0), FlapBrake.SUPPRESSED)).isEqualTo(1);

            List<Object[]> counts = repo.countFlapOpenings(domain, "HTTP_DOWN", "2025-01-01T00:00:00", ids.get(2));
            assertThat(((Number) counts.get(0)[0]).longValue()).isEqualTo(2);
            assertThat(((Number) counts.get(0)[1]).longValue()).isEqualTo(1);

            List<String> buckets = repo.findFlapSuppressedHourBuckets("2025-01-01T00:00:00", "2025-01-01T03:00:00", 10);
            assertThat(buckets).contains("2025-01-01T00");
            assertThat(repo.findFlapSuppressedBetween("2025-01-01T00:00:00", "2025-01-01T01:00:00", 10))
                    .extracting(r -> ((Number) r[0]).longValue()).contains(ids.get(0));

            assertThat(repo.markFlapHealthySince(ids.get(0), "2025-01-01T05:00:00")).isEqualTo(1);
            assertThat(repo.markFlapHealthySince(ids.get(0), "2025-01-01T05:01:00")).as("yalnız boşken").isZero();
            assertThat(repo.clearFlapHealthySince(ids.get(0))).isEqualTo(1);
            assertThat(repo.clearFlapHealthySince(ids.get(0))).isZero();

            List<AlertEvent> raise = repo.findAutoRaiseCandidates(Set.of("HTTP_DOWN"), List.of("WARNING"),
                    "2025-01-01T03:00:00", "2024-12-31T23:59:59", 0L, PageRequest.of(0, 500));
            assertThat(raise).extracting(AlertEvent::getId).contains(ids.get(0), ids.get(1));

            List<AlertEvent> net = repo.findUnreachedNetCandidates(List.of("HIGH", "CRITICAL"), "2025-01-01T00:00:00",
                    "2025-01-01T03:00:00", "2024-12-31T23:59:59", 0L, PageRequest.of(0, 500));
            assertThat(net).extracting(AlertEvent::getId).contains(ids.get(2)).doesNotContain(ids.get(0));
            jdbc().update(UnreachedAlertNet.SQL_CLAIM, ids.get(2), "2025-01-01T03:00:00", "pod-a", "2025-01-01T03:00:00");
            assertThat(repo.findUnreachedNetCandidates(List.of("HIGH", "CRITICAL"), "2025-01-01T00:00:00",
                    "2025-01-01T03:00:00", "2024-12-31T23:59:59", 0L, PageRequest.of(0, 500)))
                    .extracting(AlertEvent::getId).as("ağa giren alarm bir daha aday olmaz").doesNotContain(ids.get(2));

            Field f = EscalationService.class.getDeclaredField("SQL_AUTO_RAISE_CLAIM");
            f.setAccessible(true);
            String claimSql = (String) f.get(null);
            Long id = ids.get(1);
            String seen = "2025-01-01T01:10:00";
            assertThat(jdbc().update(claimSql, "2025-01-02T00:00:00", "CRITICAL", id, seen, "WARNING")).isEqualTo(1);
            assertThat(jdbc().update(claimSql, "2025-01-02T00:00:01", "CRITICAL", id, seen, "WARNING"))
                    .as("ikinci pod: damga ve seviye değişti").isZero();
        } finally {
            for (Long id : ids) {
                jdbc().update("DELETE FROM alert_unreached_notices WHERE alert_event_id = ?", id);
                jdbc().update("DELETE FROM alert_events WHERE id = ?", id);
            }
        }
    }

    @Test
    @DisplayName("PostgreSQL: duraklatma planı — tür listesi ve COALESCE'li devam sahiplenmesi tek kazanan")
    void pausePlanClaimOnPostgres() {
        MonitorPausePlanRepository repo = bean(MonitorPausePlanRepository.class);
        MonitorPausePlan p = new MonitorPausePlan();
        p.setMonitorType("http");
        p.setMonitorId(freshId());
        p.setResumeAt("2025-01-01T00:00:00");
        p.setCreatedAt("2024-12-31T00:00:00");
        p.setState("PLANNED");
        Long id = repo.save(p).getId();
        try {
            assertThat(repo.findForType("http")).extracting(MonitorPausePlan::getId).contains(id);
            String at = "2025-01-01T00:01:00";
            assertThat(jdbc().update(MonitorPausePlanService.SQL_CLAIM, at, "pod-a", id, "PLANNED", "")).isEqualTo(1);
            assertThat(jdbc().update(MonitorPausePlanService.SQL_CLAIM, at, "pod-b", id, "PLANNED", ""))
                    .as("ikinci pod").isZero();
            assertThat(jdbc().queryForObject("SELECT attempts FROM monitor_pause_plans WHERE id = ?", Integer.class, id))
                    .isEqualTo(1);
            assertThat(jdbc().update(MonitorPausePlanService.SQL_DELETE_OWN, id, at)).isEqualTo(1);
        } finally {
            jdbc().update("DELETE FROM monitor_pause_plans WHERE id = ?", id);
        }
    }
}
