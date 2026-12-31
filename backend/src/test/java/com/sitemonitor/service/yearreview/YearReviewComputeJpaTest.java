package com.sitemonitor.service.yearreview;

import com.sitemonitor.service.ReleaseIndexService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Yıl Özeti (2026-12-31) hesaplaması — GERÇEK SQL (H2, PostgreSQL kipi), sahte veri. Oturum sayısı, tekil kişi, giriş
 * yöntemi dağılımı (yöntemi yazılmamış satır hesap kaynağından TAHMİN), İstanbul gün sınırı, maskeli en çok giriş
 * yapanlar, teşekkür bölümü, ürün bölümü ve okunamayan bölüm / değer kuralları.
 */
@DataJpaTest
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop",
        // Kendi H2 örneği: "day" kolonu (page_usage_daily / monitor_check_daily ham tabloları) H2'de anahtar sözcük.
        "spring.datasource.url=jdbc:h2:mem:yrcompute;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE,DAY"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class YearReviewComputeJpaTest {

    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP TABLE IF EXISTS monitor_check_daily");
        for (String t : List.of("audit_log", "login_issue_reports", "app_users", "teams", "alert_events")) {
            jdbc.update("DELETE FROM " + t);
        }
        jdbc.update("INSERT INTO teams(id, name, active) VALUES (1, 'Takım A', TRUE), (2, 'Takım B', TRUE)");
        jdbc.update("INSERT INTO app_users(username, system_role, active, team_id, auth_source) VALUES "
                + "('kullanici1', 'USER', TRUE, 1, 'LDAP'), ('kullanici2', 'USER', TRUE, 1, 'LDAP'), "
                + "('kullanici3', 'USER', TRUE, 2, 'LOCAL')");
        // Önceki yıl: kullanici2'nin ilk girişi 2025'te, kullanici1'in 2025-12-31 23:30 İstanbul (= 20:30Z) girişi de 2025.
        login("kullanici2", "2025-06-01T10:00:00", null);
        login("kullanici1", "2025-12-31T20:30:00", "{\"method\":\"LDAP\"}");
        // 2026-01-01 00:30 İstanbul = 2025-12-31T21:30Z → 2026 Ocak'a sayılır.
        login("kullanici1", "2025-12-31T21:30:00", "{\"method\":\"LDAP\"}");
        login("kullanici1", "2026-03-10T08:00:00", "{\"method\":\"OTP_PUSH\"}");
        login("kullanici2", "2026-03-10T09:00:00", null);
        login("kullanici2", "2026-03-10T09:10:00", "{\"method\":\"LOCAL\"}");
        login("eski_kullanici", "2026-03-11T07:00:00", null);
        // 2026-12-31 23:59 İstanbul (dahil) ve 2027-01-01 00:00 İstanbul (hariç).
        login("kullanici3", "2026-12-31T20:59:00", "{\"method\":\"REMEMBER_ME\"}");
        login("kullanici3", "2026-12-31T21:00:00", "{\"method\":\"REMEMBER_ME\"}");
        jdbc.update("INSERT INTO audit_log(event_type, event_time, actor) VALUES ('LOGIN_FAILED', '2026-05-05T10:00:00', 'kullanici3')");
    }

    private void login(String actor, String utc, String detail) {
        jdbc.update("INSERT INTO audit_log(event_type, event_time, actor, detail) VALUES ('LOGIN', ?, ?, ?)", utc, actor, detail);
    }

    private YearReviewCompute compute(String nowUtc) {
        return new YearReviewCompute(jdbc, Clock.fixed(Instant.parse(nowUtc), ZoneOffset.UTC));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> data, String name) {
        return (Map<String, Object>) ((Map<String, Object>) data.get("sections")).get(name);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> m, String key) {
        return (List<Map<String, Object>>) m.get(key);
    }

    private static long n(Object o) {
        return ((Number) o).longValue();
    }

    @Test
    @DisplayName("Kullanım: oturum + tekil kişi + yöntem dağılımı; İstanbul gün sınırı; tahmin sayısı; ilk kez girenler")
    @SuppressWarnings("unchecked")
    void usageCountsAndBoundaries() {
        Map<String, Object> data = compute("2027-01-15T10:00:00Z").compute(2026);
        assertThat(data.get("live")).isEqualTo(false);
        Map<String, Object> u = section(data, "usage");
        assertThat(u.get("state")).isEqualTo("ok");
        assertThat(n(u.get("users"))).isEqualTo(4);
        assertThat(n(u.get("sessions"))).isEqualTo(6);
        Map<String, Object> methods = (Map<String, Object>) u.get("methods");
        assertThat(n(methods.get("LDAP"))).as("Ocak LDAP + yöntemsiz satırın hesap kaynağı tahmini").isEqualTo(2);
        assertThat(n(methods.get("OTP_PUSH"))).isEqualTo(1);
        assertThat(n(methods.get("LOCAL"))).isEqualTo(1);
        assertThat(n(methods.get("REMEMBER_ME"))).isEqualTo(1);
        assertThat(n(methods.get("OTP_EMAIL"))).isZero();
        assertThat(n(methods.get("UNKNOWN"))).as("hesabı olmayan yöntemsiz satır").isEqualTo(1);
        assertThat(n(u.get("methods_estimated"))).isEqualTo(1);
        List<Map<String, Object>> monthly = list(u, "monthly");
        assertThat(monthly).hasSize(12);
        assertThat(n(monthly.get(0).get("sessions"))).isEqualTo(1);
        assertThat(n(monthly.get(0).get("users"))).isEqualTo(1);
        assertThat(n(monthly.get(2).get("sessions"))).isEqualTo(4);
        assertThat(n(monthly.get(2).get("users"))).isEqualTo(3);
        assertThat(n(monthly.get(11).get("sessions"))).as("23:59 dahil, 00:00 hariç").isEqualTo(1);
        // İlk kez girenler: kullanici1 ve kullanici2'nin ilk girişi 2025'te → yalnız eski_kullanici (Mart) + kullanici3 (Aralık).
        assertThat(n(u.get("new_users_total"))).isEqualTo(2);
        assertThat(n(monthly.get(2).get("new_users"))).isEqualTo(1);
        assertThat(n(monthly.get(11).get("new_users"))).isEqualTo(1);
        assertThat(n(monthly.get(0).get("new_users"))).isZero();
        assertThat(u.get("audit_from")).isEqualTo("2025-06-01");
        Map<String, Object> busiest = (Map<String, Object>) u.get("busiest_day");
        assertThat(busiest.get("day")).isEqualTo("2026-03-10");
        assertThat(n(busiest.get("sessions"))).isEqualTo(3);
        // 2026-01-01 Perşembe (Pzt = 0 → 3), saat 00.
        List<List<Number>> heat = (List<List<Number>>) u.get("heatmap");
        assertThat(heat.get(3).get(0).longValue()).isEqualTo(1);
        assertThat(u.get("truncated")).isEqualTo(false);
        assertThat(u).doesNotContainKey("errors");
    }

    @Test
    @DisplayName("En çok giriş yapanlar SUNUCUDA maskelenir; yanıtta ham kullanıcı adı geçmez; takım etkinlik oranı")
    void topUsersMasked() throws Exception {
        Map<String, Object> data = compute("2027-01-15T10:00:00Z").compute(2026);
        Map<String, Object> u = section(data, "usage");
        List<Map<String, Object>> top = list(u, "top_users");
        assertThat(top).extracting(m -> m.get("user"))
                .containsExactly("ku••••••1", "ku••••••2", "es••••••i", "ku••••••3");
        assertThat(top.get(0).get("team")).isEqualTo("Takım A");
        assertThat(top.get(2).get("team")).as("hesabı olmayan kişi").isNull();
        assertThat(n(top.get(0).get("sessions"))).isEqualTo(2);
        List<Map<String, Object>> teams = list(u, "teams");
        assertThat(teams).hasSize(2);
        assertThat(teams.get(0).get("team")).isEqualTo("Takım A");
        assertThat(n(teams.get(0).get("active"))).isEqualTo(2);
        assertThat(((Number) teams.get(0).get("pct")).doubleValue()).isEqualTo(100.0);
        String json = JsonMapper.builder().build().writeValueAsString(data);
        for (String raw : List.of("kullanici1", "kullanici2", "kullanici3", "eski_kullanici")) {
            assertThat(json).doesNotContain(raw);
        }
    }

    @Test
    @DisplayName("Sürüyor olan yıl: live, gelecek aylar null, dönem bugünde biter")
    @SuppressWarnings("unchecked")
    void liveYearHidesFutureMonths() {
        Map<String, Object> data = compute("2026-06-15T10:00:00Z").compute(2026);
        assertThat(data.get("live")).isEqualTo(true);
        assertThat(((Map<String, Object>) data.get("period")).get("through")).isEqualTo("2026-06-15");
        List<Map<String, Object>> monthly = list(section(data, "usage"), "monthly");
        assertThat(monthly.get(5).get("sessions")).isNotNull();
        assertThat(monthly.get(6).get("sessions")).isNull();
        assertThat(monthly.get(11).get("users")).isNull();
    }

    @Test
    @DisplayName("Teşekkür: geri bildirim sayısı / kategorileri / takım adları ve giriş yapan takımlar (kişi adı yok)")
    @SuppressWarnings("unchecked")
    void thanksSection() {
        jdbc.update("INSERT INTO login_issue_reports(reported_at, username, message, status, image_count, source, category) "
                + "VALUES ('2026-04-01T10:00:00', 'kullanici1', 'sahte ileti', 'OPEN', 0, 'USER_REPORT', 'bug')");
        jdbc.update("INSERT INTO login_issue_reports(reported_at, username, message, status, image_count, source, category) "
                + "VALUES ('2026-05-01T10:00:00', 'kullanici3', 'sahte ileti', 'OPEN', 0, 'USER_REPORT', NULL)");
        jdbc.update("INSERT INTO login_issue_reports(reported_at, username, message, status, image_count, source, category) "
                + "VALUES ('2026-05-02T10:00:00', 'kullanici2', 'sahte ileti', 'OPEN', 0, 'LOGIN', NULL)");
        Map<String, Object> t = section(compute("2027-01-15T10:00:00Z").compute(2026), "thanks");
        assertThat(t.get("state")).isEqualTo("ok");
        assertThat(n(t.get("feedback"))).isEqualTo(2);
        assertThat(n(t.get("feedback_people"))).isEqualTo(2);
        assertThat((Map<String, Object>) t.get("feedback_categories")).containsEntry("BUG", 1L).containsEntry("OTHER", 1L);
        assertThat((List<String>) t.get("feedback_teams")).containsExactly("Takım A", "Takım B");
        assertThat((List<String>) t.get("teams")).containsExactly("Takım A", "Takım B");
        assertThat(n(t.get("team_count"))).isEqualTo(2);
    }

    @Test
    @DisplayName("Ürün: sürüm dizini yoksa bölüm okunamaz (sıfır değil); varsa İstanbul yılına göre sayılır")
    void productSection() {
        YearReviewCompute c = compute("2027-01-15T10:00:00Z");
        Map<String, Object> missing = section(c.compute(2026), "product");
        assertThat(missing.get("state")).isEqualTo("unreadable");
        assertThat(missing).containsKey("error").doesNotContainKey("releases");

        ReleaseIndexService releases = mock(ReleaseIndexService.class);
        when(releases.loaded()).thenReturn(true);
        when(releases.all()).thenReturn(List.of(
                release("20.1.0", "2026-05-16T10:00:00Z", Map.of("feat", 3, "fix", 1)),
                release("20.1.1", "2026-06-01T08:00:00Z", Map.of("fix", 2)),
                release("20.2.0", "2026-12-31T22:00:00Z", Map.of("feat", 9))));
        c.setReleases(releases);
        Map<String, Object> p = section(c.compute(2026), "product");
        assertThat(p.get("state")).isEqualTo("ok");
        assertThat(n(p.get("releases"))).as("2026-12-31T22:00Z İstanbul'da 2027").isEqualTo(2);
        assertThat(n(p.get("feat"))).isEqualTo(3);
        assertThat(n(p.get("fix"))).isEqualTo(3);
        assertThat(p.get("first_version")).isEqualTo("20.1.0");
        assertThat(p.get("last_version")).isEqualTo("20.1.1");
    }

    private static ReleaseIndexService.Release release(String v, String at, Map<String, Integer> counts) {
        return new ReleaseIndexService.Release(v, "v" + v, at, "abc", null, "minor", false, counts, List.of(), false, 0);
    }

    @Test
    @DisplayName("İzleme: kontrol özeti tablosu yoksa değer okunamaz (null + errors), varsa erişilebilirlik hesaplanır")
    void monitoringChecks() {
        Map<String, Object> m = section(compute("2027-01-15T10:00:00Z").compute(2026), "monitoring");
        assertThat(m.get("state")).isEqualTo("ok");
        assertThat(m.get("complete")).isEqualTo(true);
        assertThat(m.get("checks")).isNull();
        assertThat(m.get("availability_pct")).isNull();
        assertThat(m).containsKey("errors");

        jdbc.execute("CREATE TABLE monitor_check_daily(monitor_type VARCHAR(16) NOT NULL, monitor_key VARCHAR(255) NOT NULL, "
                + "day VARCHAR(10) NOT NULL, total_checks BIGINT DEFAULT 0, up_checks BIGINT DEFAULT 0, maint_checks BIGINT, "
                + "maint_up BIGINT, PRIMARY KEY (monitor_type, monitor_key, day))");
        jdbc.update("INSERT INTO monitor_check_daily(monitor_type, monitor_key, day, total_checks, up_checks) VALUES "
                + "('http', '1', '2026-02-01', 100, 99), ('heartbeat', '2', '2026-02-01', 50, 10), "
                + "('http', '1', '2025-12-31', 1000, 0)");
        Map<String, Object> m2 = section(compute("2027-01-15T10:00:00Z").compute(2026), "monitoring");
        assertThat(n(m2.get("checks"))).isEqualTo(150);
        assertThat(((Number) m2.get("availability_pct")).doubleValue())
                .as("nabız erişilebilirliğe girmez, önceki yıl sayılmaz").isEqualTo(99.0);
        assertThat(m2).doesNotContainKey("errors");
        assertThat(m2.get("utc_days")).as("günler UTC — ekran not düşer").isEqualTo(true);
    }

    @Test
    @DisplayName("Satır sınırı: sınır + 1 okunur; aşılırsa *_truncated işaretlenir ve sayı alt sınırdır (sessiz kesme yok)")
    void rowCapsMarkTruncated() {
        jdbc.update("INSERT INTO login_issue_reports(reported_at, username, message, status, image_count, source, category) "
                + "VALUES ('2026-04-01T10:00:00', 'kullanici1', 'sahte ileti', 'OPEN', 0, 'USER_REPORT', 'bug')");
        jdbc.update("INSERT INTO login_issue_reports(reported_at, username, message, status, image_count, source, category) "
                + "VALUES ('2026-05-01T10:00:00', 'kullanici3', 'sahte ileti', 'OPEN', 0, 'USER_REPORT', NULL)");
        YearReviewCompute full = compute("2027-01-15T10:00:00Z");
        Map<String, Object> fullUsage = section(full.compute(2026), "usage");
        Map<String, Object> fullThanks = section(full.compute(2026), "thanks");
        assertThat(fullUsage).doesNotContainKey("new_users_truncated");
        assertThat(fullThanks).doesNotContainKey("feedback_truncated").doesNotContainKey("teams_truncated");

        YearReviewCompute capped = compute("2027-01-15T10:00:00Z");
        capped.setRowCaps(1, 1);
        Map<String, Object> data = capped.compute(2026);
        Map<String, Object> u = section(data, "usage");
        assertThat(u.get("new_users_truncated")).isEqualTo(true);
        assertThat(u.get("truncated")).isEqualTo(true);
        Map<String, Object> t = section(data, "thanks");
        assertThat(t.get("feedback_truncated")).isEqualTo(true);
        assertThat(n(t.get("feedback"))).as("ilk sınır kadar satır sayılır, ikincisi okunmaz").isEqualTo(1);
        assertThat(t.get("teams_truncated")).isEqualTo(true);
        assertThat(YearReviewService.problems(t)).as("kesilmiş bölüm eksik sayılır").isGreaterThan(0);
    }

    @Test
    @DisplayName("Yenilemeler: saklama tabanı yıl sonundan sonraysa 0 değil null + errors.renewals=retention (kalıcı neden)")
    @SuppressWarnings("unchecked")
    void renewalsOutsideRetention() {
        YearReviewCompute c = compute("2026-12-31T10:00:00Z");
        c.setRenewalForecast(mock(com.sitemonitor.service.RenewalForecastService.class));
        Map<String, Object> cert = section(c.compute(2025), "certificates");
        Map<String, Object> ren = (Map<String, Object>) cert.get("renewals");
        assertThat(ren.get("renewals")).isNull();
        assertThat(ren.get("before_expiry")).isNull();
        assertThat(ren.get("lapses")).isNull();
        assertThat(ren.get("clamped")).isEqualTo(true);
        assertThat((Map<String, Object>) cert.get("errors")).containsEntry("renewals", "retention");
        Map<String, Object> payload = Map.of("sections", Map.of("certificates",
                Map.of("state", "ok", "errors", Map.of("renewals", ren.get("renewals") == null ? "retention" : "x"))));
        assertThat(YearReviewService.hasRetryable(payload)).as("saklama nedeni kalıcı, dondurmayı bekletmez").isFalse();
    }

    @Test
    @DisplayName("Okunamayan bölüm: tablo yoksa state unreadable + istisna sınıfı adı; diğer bölümler etkilenmez")
    void unreadableSection() {
        YearReviewCompute c = compute("2027-01-15T10:00:00Z");
        Map<String, Object> broken = c.section("x", () -> { throw new IllegalStateException("gizli ileti"); });
        assertThat(broken.get("state")).isEqualTo("unreadable");
        assertThat(broken.get("error")).isEqualTo("IllegalStateException");
        assertThat(broken.toString()).doesNotContain("gizli ileti");
        Map<String, Object> screens = section(c.compute(2026), "screens");
        assertThat(screens.get("state")).as("özet tablo boş → empty, okunamaz değil").isEqualTo("empty");
    }
}
