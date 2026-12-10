package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.repository.AlertEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Değişiklik etkisi (R3 öneri 8): eşit tam-saat pencereleri, "henüz erken", saatlik özetten erişilebilirlik (planlı bakım
 * düşülür), sahiplik süzgeçli alarm sayımı, sabit sorgu sayısı, bellek önbelleği ve okunamaz durum (asla uydurma).
 */
class ChangeImpactServiceTest {

    static final String URL = "https://shop.example.com/";
    AtomicInteger statements = new AtomicInteger();
    JdbcTemplate jdbc;
    AlertEventRepository alerts;
    AvailabilityPolicy policy;
    ChangeImpactService svc;

    @BeforeEach
    void setUp() {
        String url = "jdbc:h2:mem:changeimpact;DB_CLOSE_DELAY=-1;MODE=PostgreSQL";
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        jdbc.update("DROP TABLE IF EXISTS monitor_check_hourly");
        jdbc.update("CREATE TABLE monitor_check_hourly(monitor_type VARCHAR(16), monitor_key VARCHAR(255), hour_bucket VARCHAR(13),"
                + " total_checks BIGINT, up_checks BIGINT, avg_response_ms INTEGER, max_response_ms INTEGER, maint_checks BIGINT, maint_up BIGINT)");
        DriverManagerDataSource counting = new DriverManagerDataSource(url, "sa", "") {
            @Override
            public Connection getConnection() throws java.sql.SQLException {
                Connection c = super.getConnection();
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                        (p, m, a) -> {
                            if (m.getName().startsWith("prepareStatement") || m.getName().equals("createStatement")) statements.incrementAndGet();
                            try { return m.invoke(c, a); } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                        });
            }
        };
        alerts = mock(AlertEventRepository.class);
        when(alerts.findOverlappingNewest(anyString(), anyCollection(), anyString(), anyString(), any())).thenReturn(List.of());
        policy = mock(AvailabilityPolicy.class);
        when(policy.excludeMaintenance()).thenReturn(true);
        svc = new ChangeImpactService(new JdbcTemplate(counting), alerts, policy);
    }

    void hour(String bucket, long total, long up, Integer ms, Long mc, Long mu) {
        jdbc.update("INSERT INTO monitor_check_hourly VALUES ('HTTP', '7', ?, ?, ?, ?, ?, ?, ?)", bucket, total, up, ms, ms, mc, mu);
    }

    static AlertEvent alarm(long id, String created, Long monitorId) {
        AlertEvent e = new AlertEvent();
        e.setId(id);
        e.setCreatedAt(created);
        e.setDomain(URL);
        e.setAlertType("HTTP_DOWN");
        if (monitorId != null) e.setContextJson("{\"monitor_id\":" + monitorId + "}");
        return e;
    }

    ChangeImpactService.Target target(List<String> keys) {
        return new ChangeImpactService.Target("HTTP", "7", keys, Set.of("HTTP_DOWN"), Map.of("monitor_id", 7L));
    }

    @Test
    @DisplayName("pencere: değişiklik saati iki tarafa da girmez; en çok 168 sa; 24 sa altı 'henüz erken'")
    void windowHours() {
        Instant at = Instant.parse("2026-12-01T10:25:00Z");
        assertThat(ChangeImpactService.windowHours(at, Instant.parse("2026-12-01T11:59:00Z"))).isZero();
        assertThat(ChangeImpactService.windowHours(at, Instant.parse("2026-12-02T11:30:00Z"))).isEqualTo(24);
        assertThat(ChangeImpactService.windowHours(at, Instant.parse("2026-12-30T00:00:00Z"))).isEqualTo(168);
        Map<String, Object> early = svc.impact("HTTP:7:2", at, Instant.parse("2026-12-02T05:00:00Z"), target(List.of(URL)), true);
        assertThat(early).containsEntry("state", "early").containsEntry("measurable_at", "2026-12-02T11:00:00Z");
        assertThat(early).doesNotContainKeys("alarms", "availability");
        assertThat(statements.get()).isZero();
        verify(alerts, never()).findOverlappingNewest(anyString(), anyCollection(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("ölçüm: erişilebilirlik (bakım düşülür), ağırlıklı ortalama yanıt, alarm önce/sonra, sahiplik süzgeci, sabit sorgu")
    void measured() {
        Instant at = Instant.parse("2026-12-01T10:25:00Z");
        Instant now = Instant.parse("2026-12-20T00:00:00Z");   // 168 sa pencere
        hour("2026-11-24T10", 60, 50, 200, 0L, 0L);    // önce (pencere başı dahil)
        hour("2026-11-30T09", 60, 54, 400, 10L, 4L);   // önce: bakım 10 satır (4'ü ayakta) düşülür → 50 / 50
        hour("2026-11-24T09", 60, 0, 999, null, null); // pencere dışı
        hour("2026-12-01T10", 60, 0, 999, null, null); // değişiklik saati — iki tarafa da girmez
        hour("2026-12-01T11", 60, 60, 100, null, null);// sonra
        hour("2026-12-08T10", 60, 0, 100, null, null); // sonra penceresinin sonu (dahil değil: < 12-08T11)
        hour("2026-12-08T11", 60, 0, 100, null, null); // dışı
        when(alerts.findOverlappingNewest(eq(URL), anyCollection(), anyString(), anyString(), any())).thenReturn(List.of(
                alarm(1, "2026-11-25T00:00:00", 7L), alarm(2, "2026-11-26T00:00:00", 7L), alarm(3, "2026-11-27T00:00:00", 7L),
                alarm(4, "2026-11-28T00:00:00", 8L),   // başka izleme — sayılmaz
                alarm(5, "2026-12-03T00:00:00", 7L),
                alarm(6, "2026-12-01T10:40:00", 7L),   // değişiklik saati — sayılmaz
                alarm(7, "2026-11-01T00:00:00", 7L))); // pencere öncesi açılmış (hâlâ açık) — sayılmaz
        Map<String, Object> r = svc.impact("HTTP:7:2", at, now, target(List.of(URL)), true);
        assertThat(r).containsEntry("state", "measured").containsEntry("window_hours", 168);
        @SuppressWarnings("unchecked") Map<String, Object> a = (Map<String, Object>) r.get("alarms");
        assertThat(a).containsEntry("before", 3L).containsEntry("after", 1L).containsEntry("change_pct", -67);
        @SuppressWarnings("unchecked") Map<String, Object> av = (Map<String, Object>) r.get("availability");
        assertThat(av).containsEntry("checks_before", 110L).containsEntry("checks_after", 120L)
                .containsEntry("maintenance_excluded", true).containsEntry("maintenance_seen", true);
        assertThat(av.get("before_pct")).isEqualTo(90.91);   // 100 / 110
        assertThat(av.get("after_pct")).isEqualTo(50.0);     // 60 / 120
        @SuppressWarnings("unchecked") Map<String, Object> resp = (Map<String, Object>) r.get("response");
        assertThat(resp).containsEntry("before_ms", 300).containsEntry("after_ms", 100).containsEntry("change_pct", -67);
        assertThat(statements.get()).isEqualTo(1);
        // bellek önbelleği: ikinci çağrı sorgu yapmaz
        svc.impact("HTTP:7:2", at, now, target(List.of(URL)), true);
        assertThat(statements.get()).isEqualTo(1);
        verify(alerts, times(1)).findOverlappingNewest(anyString(), anyCollection(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("bakım ayarı kapalı: bakım satırları sayılır; alarm izni yok: alarm sorgusu yapılmaz")
    void maintenanceOffAndNoAlarms() {
        when(policy.excludeMaintenance()).thenReturn(false);
        hour("2026-11-30T09", 10, 5, 100, 5L, 0L);
        hour("2026-12-01T11", 10, 10, 100, null, null);
        Map<String, Object> r = svc.impact("HTTP:7:3", Instant.parse("2026-12-01T10:00:00Z"),
                Instant.parse("2026-12-20T00:00:00Z"), target(List.of(URL)), false);
        @SuppressWarnings("unchecked") Map<String, Object> av = (Map<String, Object>) r.get("availability");
        assertThat(av).containsEntry("checks_before", 10L).doesNotContainKey("maintenance_excluded");
        assertThat(av.get("before_pct")).isEqualTo(50.0);
        assertThat(r).doesNotContainKey("alarms");
        verify(alerts, never()).findOverlappingNewest(anyString(), anyCollection(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("veri yok → yüzdeler null (asla %100 / 0); özetsiz tür → no_rollup; iki anahtar aynı alarmı bir kez sayar")
    void unknownsAndKeys() {
        AlertEvent e = alarm(9, "2026-12-03T00:00:00", 7L);
        when(alerts.findOverlappingNewest(anyString(), anyCollection(), anyString(), anyString(), any())).thenReturn(List.of(e));
        Map<String, Object> r = svc.impact("HTTP:7:4", Instant.parse("2026-12-01T10:00:00Z"),
                Instant.parse("2026-12-20T00:00:00Z"), target(List.of(URL, "https://old.example.com/")), true);
        @SuppressWarnings("unchecked") Map<String, Object> av = (Map<String, Object>) r.get("availability");
        assertThat(av.get("before_pct")).isNull();
        assertThat(av.get("delta_points")).isNull();
        @SuppressWarnings("unchecked") Map<String, Object> resp = (Map<String, Object>) r.get("response");
        assertThat(resp.get("before_ms")).isNull();
        @SuppressWarnings("unchecked") Map<String, Object> a = (Map<String, Object>) r.get("alarms");
        assertThat(a).containsEntry("before", 0L).containsEntry("after", 1L);
        assertThat(a.get("change_pct")).isNull();   // önce 0 → yüzde yok

        ChangeImpactService.Target dns = new ChangeImpactService.Target(null, "7", List.of("a.example.com"), Set.of("DNS_FAILURE"), null);
        Map<String, Object> d = svc.impact("DNS:7:1", Instant.parse("2026-12-01T10:00:00Z"), Instant.parse("2026-12-20T00:00:00Z"), dns, true);
        assertThat(d.get("availability")).isEqualTo(Map.of("unavailable", "no_rollup"));
    }

    @Test
    @DisplayName("okunamaz: alarm / özet hatası null döner ve önbelleğe alınmaz")
    void unreadable() {
        when(alerts.findOverlappingNewest(anyString(), anyCollection(), anyString(), anyString(), any()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("x"));
        jdbc.update("DROP TABLE monitor_check_hourly");
        Map<String, Object> r = svc.impact("HTTP:7:5", Instant.parse("2026-12-01T10:00:00Z"),
                Instant.parse("2026-12-20T00:00:00Z"), target(List.of(URL)), true);
        assertThat(r).containsEntry("state", "measured");
        assertThat(r.get("alarms")).isNull();
        assertThat(r.get("availability")).isNull();
        assertThat(r.get("response")).isNull();
        int before = statements.get();
        svc.impact("HTTP:7:5", Instant.parse("2026-12-01T10:00:00Z"), Instant.parse("2026-12-20T00:00:00Z"), target(List.of(URL)), true);
        assertThat(statements.get()).isGreaterThan(before);   // hata önbelleğe alınmadı
    }

    @Test
    @DisplayName("satır tavanı aşılırsa capped")
    void capped() {
        List<AlertEvent> many = new ArrayList<>();
        for (int i = 0; i < ChangeImpactService.ALARM_ROW_CAP; i++) many.add(alarm(1000 + i, "2026-12-03T00:00:00", 7L));
        when(alerts.findOverlappingNewest(anyString(), anyCollection(), anyString(), anyString(), any())).thenReturn(many);
        Map<String, Object> r = svc.impact("HTTP:7:6", Instant.parse("2026-12-01T10:00:00Z"),
                Instant.parse("2026-12-20T00:00:00Z"), target(List.of(URL)), true);
        @SuppressWarnings("unchecked") Map<String, Object> a = (Map<String, Object>) r.get("alarms");
        assertThat(a).containsEntry("capped", true);
    }
}
