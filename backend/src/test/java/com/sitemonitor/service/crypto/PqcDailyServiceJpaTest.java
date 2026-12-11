package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Kuantum geçişi günlük görüntüsü (paket D2, 2026-12-11) — GERÇEK SQL (H2, PostgreSQL kipi): gün × kova tek satır (ikinci
 * yazım no-op), kurum her sertifikayı bir kez, takım SY kovasında (takımsız -1), seviyesiz satır UNKNOWN; seri: tüm envanteri
 * gören kurum kovasını, kapsamlı kullanıcı takım kovalarının TOPLAMINI alır; 400 günden eski satır silinir.
 */
@DataJpaTest
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)   // MODE=PostgreSQL (ON CONFLICT)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PqcDailyServiceJpaTest {

    @Autowired DataSource dataSource;
    JdbcTemplate jdbc;
    CertificateService certService;
    PqcDailyService svc;

    private static CertificateDto row(String domain, String level, Long team) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain); c.setPqcLevel(level); c.setTeamId(team);
        return c;
    }

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM pqc_daily");
        certService = mock(CertificateService.class);
        svc = new PqcDailyService(jdbc, certService);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("yazım: kurum + SY takım + takımsız kovaları, ikinci yazım no-op; seri kapsamı")
    void writeAndRead() {
        when(certService.getAllLatestForTeams(null)).thenReturn(List.of(
                row("a", "CRITICAL", 1L), row("b", "RISK", 1L), row("c", "READY", 2L),
                row("d", null, null), row("e", "NOT_APPLICABLE", 2L)));
        Instant now = Instant.now();
        assertThat(svc.snapshotWritten(now)).isFalse();
        assertThat(svc.writeDailySnapshot(now)).isEqualTo(4);   // 0, 1, 2, -1
        svc.writeDailySnapshot(now);                             // no-op
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_daily", Integer.class)).isEqualTo(4);
        assertThat(svc.snapshotWritten(now)).isTrue();

        Map<String, Object> org = svc.series(null, 30);
        List<Map<String, Object>> p = (List<Map<String, Object>>) org.get("points");
        assertThat(p).hasSize(1);
        assertThat(p.get(0)).containsEntry("CRITICAL", 1).containsEntry("RISK", 1).containsEntry("READY", 1)
                .containsEntry("UNKNOWN", 1).containsEntry("NOT_APPLICABLE", 1);
        assertThat(org.get("collecting_since")).isEqualTo(LocalDate.now(ZoneId.of("Europe/Istanbul")).toString());

        // kapsamlı: takım 1 + 2 toplamı; takımsız (-1) dahil değil
        Map<String, Object> mine = svc.series(List.of(1L, 2L), 30);
        Map<String, Object> m = ((List<Map<String, Object>>) mine.get("points")).get(0);
        assertThat(m).containsEntry("CRITICAL", 1).containsEntry("RISK", 1).containsEntry("READY", 1)
                .containsEntry("UNKNOWN", 0).containsEntry("NOT_APPLICABLE", 1);
        assertThat((List<?>) svc.series(List.of(), 30).get("points")).isEmpty();
        assertThat(svc.series(null, 5000).get("days")).isEqualTo(PqcDailyService.MAX_DAYS);
    }

    @Test
    @DisplayName("400 günden eski satır her yazımda silinir")
    void prune() {
        when(certService.getAllLatestForTeams(null)).thenReturn(List.of());
        String old = LocalDate.now(ZoneId.of("Europe/Istanbul")).minusDays(PqcDailyService.KEEP_DAYS + 1L).toString();
        jdbc.update("INSERT INTO pqc_daily(snap_day, team_key, critical_count, risk_count, partial_count, ready_count, "
                + "unknown_count, na_count, created_at) VALUES (?, 0, 1, 0, 0, 0, 0, 0, 'x')", old);
        svc.writeDailySnapshot(Instant.now());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_daily WHERE snap_day = ?", Integer.class, old)).isZero();
    }
}
