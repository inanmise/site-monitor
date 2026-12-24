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
        // Tek sabit gün (İstanbul öğlesi): yazım ve karşılaştırma aynı güne bakar — gece yarısı yarışı yok.
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Istanbul"));
        Instant now = today.atTime(12, 0).atZone(ZoneId.of("Europe/Istanbul")).toInstant();
        assertThat(svc.snapshotWritten(now)).isFalse();
        assertThat(svc.writeDailySnapshot(now)).isEqualTo(4);   // 0, 1, 2, -1
        svc.writeDailySnapshot(now);                             // no-op
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_daily", Integer.class)).isEqualTo(4);
        assertThat(svc.snapshotWritten(now)).isTrue();

        Map<String, Object> org = svc.series(null, 30);
        List<Map<String, Object>> p = (List<Map<String, Object>>) org.get("points");
        assertThat(p).hasSize(1);
        assertThat(p.get(0)).containsEntry("CRITICAL", 1).containsEntry("RISK", 1).containsEntry("READY", 1)
                .containsEntry("UNKNOWN", 1).containsEntry("NOT_APPLICABLE", 1)
                .containsEntry("score", 41);   // paket F2: floor(100 × (1 + 0,25) / 3)
        assertThat(org.get("collecting_since")).isEqualTo(today.toString());

        // kapsamlı: takım 1 + 2 toplamı; takımsız (-1) dahil değil
        Map<String, Object> mine = svc.series(List.of(1L, 2L), 30);
        Map<String, Object> m = ((List<Map<String, Object>>) mine.get("points")).get(0);
        assertThat(m).containsEntry("CRITICAL", 1).containsEntry("RISK", 1).containsEntry("READY", 1)
                .containsEntry("UNKNOWN", 0).containsEntry("NOT_APPLICABLE", 1);
        assertThat((List<?>) svc.series(List.of(), 30).get("points")).isEmpty();
        assertThat(svc.series(null, 5000).get("days")).isEqualTo(PqcDailyService.MAX_DAYS);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("kapsamlı seri: görüntü yazılmış ama takım satırı olmayan gün 0, görüntü olmayan gün yok")
    void scopedSeriesFillsSnapshotDaysWithZero() {
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Istanbul"));
        String sql = "INSERT INTO pqc_daily(snap_day, team_key, critical_count, risk_count, partial_count, ready_count, "
                + "unknown_count, na_count, created_at) VALUES (?, ?, ?, 0, 0, 0, 0, 0, 'x')";
        jdbc.update(sql, today.minusDays(3).toString(), 0L, 2);   // görüntü + takım 1 satırı
        jdbc.update(sql, today.minusDays(3).toString(), 1L, 2);
        jdbc.update(sql, today.minusDays(2).toString(), 0L, 1);   // görüntü var, takım 1'in satırı yok → 0
        // today-1: görüntü hiç yazılmamış → nokta yok
        jdbc.update(sql, today.toString(), 0L, 1);
        jdbc.update(sql, today.toString(), 1L, 1);
        List<Map<String, Object>> p = (List<Map<String, Object>>) svc.series(List.of(1L), 30).get("points");
        assertThat(p).extracting(m -> m.get("day")).containsExactly(today.minusDays(3).toString(),
                today.minusDays(2).toString(), today.toString());
        assertThat(p.get(1)).containsEntry("CRITICAL", 0);
        assertThat((List<?>) svc.series(List.of(), 30).get("points")).isEmpty();
    }

    @Test
    @DisplayName("400 günden eski satır her yazımda silinir")
    void prune() {
        when(certService.getAllLatestForTeams(null)).thenReturn(List.of());
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Istanbul"));
        String old = today.minusDays(PqcDailyService.KEEP_DAYS + 1L).toString();
        String edge = today.minusDays(PqcDailyService.KEEP_DAYS).toString();   // sınırdaki gün kalır
        jdbc.update("INSERT INTO pqc_daily(snap_day, team_key, critical_count, risk_count, partial_count, ready_count, "
                + "unknown_count, na_count, created_at) VALUES (?, 0, 1, 0, 0, 0, 0, 0, 'x')", old);
        jdbc.update("INSERT INTO pqc_daily(snap_day, team_key, critical_count, risk_count, partial_count, ready_count, "
                + "unknown_count, na_count, created_at) VALUES (?, 0, 1, 0, 0, 0, 0, 0, 'x')", edge);
        svc.writeDailySnapshot(today.atTime(12, 0).atZone(ZoneId.of("Europe/Istanbul")).toInstant());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_daily WHERE snap_day = ?", Integer.class, old)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_daily WHERE snap_day = ?", Integer.class, edge)).isEqualTo(1);
    }
    /** İfade sayacı — hazırlanan ve düz ifadeler (sabit sorgu sayısı kanıtı). */
    static final class CountingDataSource extends org.springframework.jdbc.datasource.DelegatingDataSource {
        final java.util.concurrent.atomic.AtomicInteger prepared = new java.util.concurrent.atomic.AtomicInteger();
        CountingDataSource(DataSource ds) { super(ds); }
        @Override
        public java.sql.Connection getConnection() throws java.sql.SQLException {
            java.sql.Connection c = super.getConnection();
            return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{java.sql.Connection.class}, (p, m, a) -> {
                        if (m.getName().startsWith("prepareStatement") || m.getName().equals("createStatement")) prepared.incrementAndGet();
                        try { return m.invoke(c, a); }
                        catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                    });
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("paket H takım puanı eğilimi: seçilen kovalar, görüntü günü + takım satırı yok → null (boşluk), sabit 3 sorgu")
    void teamScoreSeries() {
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Istanbul"));
        String d3 = today.minusDays(3).toString(), d2 = today.minusDays(2).toString(), d0 = today.toString();
        insert(d3, 0L, 1, 0, 0, 1, 0);
        insert(d3, 1L, 1, 0, 0, 1, 0);      // 50
        insert(d3, -1L, 0, 0, 0, 2, 0);     // takımsız 100
        insert(d2, 0L, 0, 0, 0, 1, 0);      // görüntü var, takım 1 satırı yok → null
        insert(d0, 0L, 0, 0, 0, 2, 0);
        insert(d0, 1L, 0, 0, 0, 2, 0);      // 100
        insert(d0, 2L, 0, 0, 0, 0, 3);      // kararlı yok → null
        insert(today.minusDays(40).toString(), 1L, 1, 0, 0, 0, 0);   // pencere dışı (30 gün)
        CountingDataSource counting = new CountingDataSource(dataSource);
        PqcDailyService s = new PqcDailyService(new JdbcTemplate(counting), certService);
        Map<String, Object> out = s.teamScoreSeries(List.of(1L, -1L, 2L), 30);
        assertThat(counting.prepared.get()).isEqualTo(3);
        assertThat(out.get("days")).isEqualTo(30);
        Map<Long, List<Map<String, Object>>> series = (Map<Long, List<Map<String, Object>>>) out.get("series");
        assertThat(series.keySet()).containsExactly(1L, -1L, 2L);
        assertThat(series.get(1L)).extracting(m -> m.get("day")).containsExactly(d3, d2, d0);
        assertThat(series.get(1L)).extracting(m -> m.get("score")).containsExactly(50, null, 100);
        assertThat(series.get(-1L)).extracting(m -> m.get("score")).containsExactly(100, null, null);
        assertThat(series.get(2L)).extracting(m -> m.get("score")).containsExactly(null, null, null);
        assertThat(out.get("collecting_since")).isEqualTo(d3);   // ilk KURUM görüntüsü (takım 1'in eski satırı değil)

        // izinli olmayan gün → 30; boş anahtar listesi takım sorgusu atmaz (2 sorgu)
        CountingDataSource c2 = new CountingDataSource(dataSource);
        Map<String, Object> empty = new PqcDailyService(new JdbcTemplate(c2), certService).teamScoreSeries(List.of(), 7);
        assertThat(empty.get("days")).isEqualTo(30);
        assertThat((Map<?, ?>) empty.get("series")).isEmpty();
        assertThat(c2.prepared.get()).isEqualTo(2);
        // en çok TEAM_SCORE_LIMIT kova
        List<Long> many = new java.util.ArrayList<>();
        for (long i = 1; i <= 12; i++) many.add(i);
        assertThat((Map<?, ?>) s.teamScoreSeries(many, 90).get("series")).hasSize(PqcDailyService.TEAM_SCORE_LIMIT);
    }

    private void insert(String day, long key, int crit, int risk, int partial, int ready, int unknown) {
        jdbc.update(PqcDailyService.SQL_INSERT, day, key, crit, risk, partial, ready, unknown, 0, "2026-01-01T00:00:00Z");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("G3 takım karşılaştırması: 30 gün önceki en yakın görüntü (≤ 7 gün geride), takım puanları; görüntü yoksa none")
    void teamScoresAgo() {
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Istanbul"));
        assertThat(svc.teamScoresAgo()).containsEntry("status", "none").containsEntry("day", null);

        PqcDailyService fresh = new PqcDailyService(jdbc, certService);   // bellek önbelleği yeni nesnede boş
        String day = today.minusDays(33).toString();
        insert(day, 0L, 1, 0, 0, 1, 0);
        insert(day, 1L, 1, 0, 0, 1, 0);       // 100 × 4 / 8 = 50
        insert(day, 2L, 0, 0, 0, 3, 2);       // 100
        insert(day, -1L, 0, 0, 0, 0, 4);      // kararlı yok → null
        insert(today.minusDays(10).toString(), 0L, 0, 0, 0, 9, 0);   // hedef günden YENİ — sayılmaz
        insert(today.minusDays(10).toString(), 1L, 0, 0, 0, 9, 0);
        Map<String, Object> m = fresh.teamScoresAgo();
        assertThat(m).containsEntry("status", "ok").containsEntry("day", day).containsEntry("days_ago", 33L);
        Map<String, Integer> scores = (Map<String, Integer>) m.get("scores");
        assertThat(scores).containsEntry("1", 50).containsEntry("2", 100).containsEntry("none", null).doesNotContainKey("0");

        // 7 günlük pencereden eski görüntü sayılmaz
        jdbc.update("DELETE FROM pqc_daily");
        insert(today.minusDays(40).toString(), 0L, 0, 0, 0, 1, 0);
        assertThat(new PqcDailyService(jdbc, certService).teamScoresAgo()).containsEntry("status", "none");
    }
}
