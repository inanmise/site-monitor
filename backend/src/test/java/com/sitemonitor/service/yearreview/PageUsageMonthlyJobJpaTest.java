package com.sitemonitor.service.yearreview;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Yıl Özeti (2026-12-31): {@code page_usage_daily} → {@code page_usage_monthly} aylık ekran özeti — GERÇEK SQL (H2,
 * PostgreSQL kipi). İlk koşu tüm ayları yazar, sonraki koşular önceki + bu ayı yeniden yazar (aynı sonuç), saklama süresi
 * eski günleri sildiyse ay korunur. Kullanıcı adları sahtedir ve özet tabloya HİÇ yazılmaz.
 */
@DataJpaTest
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop",
        // Kendi H2 örneği: "day" kolonu (page_usage_daily / monitor_check_daily ham tabloları) H2'de anahtar sözcük.
        "spring.datasource.url=jdbc:h2:mem:yrmonthly;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE,DAY"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PageUsageMonthlyJobJpaTest {

    static final String DDL = "CREATE TABLE IF NOT EXISTS page_usage_daily(day VARCHAR(10) NOT NULL, "
            + "username VARCHAR(120) NOT NULL, tab VARCHAR(40) NOT NULL, pings BIGINT DEFAULT 0, first_seen VARCHAR(40), "
            + "last_seen VARCHAR(40), PRIMARY KEY (day, username, tab))";

    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager txManager;

    JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute(DDL);
        jdbc.update("DELETE FROM page_usage_daily");
        jdbc.update("DELETE FROM page_usage_monthly");
        jdbc.update("DELETE FROM app_users");
        jdbc.update("DELETE FROM teams");
        jdbc.update("INSERT INTO teams(id, name, active) VALUES (1, 'Takım A', TRUE), (2, 'Takım B', TRUE)");
        jdbc.update("INSERT INTO app_users(username, system_role, active, team_id) VALUES "
                + "('kullanici1', 'USER', TRUE, 1), ('kullanici2', 'USER', TRUE, 1), ('kullanici3', 'USER', TRUE, 2)");
    }

    private void daily(String day, String user, String tab, long pings) {
        jdbc.update("INSERT INTO page_usage_daily(day, username, tab, pings) VALUES (?, ?, ?, ?)", day, user, tab, pings);
    }

    private PageUsageMonthlyJob job(String nowUtc) {
        return new PageUsageMonthlyJob(jdbc, txManager, null, true,
                Clock.fixed(Instant.parse(nowUtc), ZoneOffset.UTC));
    }

    private Map<String, Object> row(String month, String tab) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM page_usage_monthly WHERE usage_month = ? AND tab = ?", month, tab);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long num(Map<String, Object> r, String col) {
        Object v = r.get(col);
        if (v == null) v = r.get(col.toUpperCase());
        return ((Number) v).longValue();
    }

    @Test
    @DisplayName("İlk koşu günlük tablodaki tüm ayları yazar: sekme başına kişi-gün / ping / tekil kişi + ay toplamı '*'")
    void firstRunWritesEveryMonth() {
        daily("2026-10-05", "kullanici1", "dashboard", 40);
        daily("2026-10-05", "kullanici1", "alerthistory", 20);
        daily("2026-10-06", "kullanici2", "dashboard", 10);
        daily("2026-11-01", "kullanici3", "dashboard", 5);
        daily("2026-12-30", "kullanici1", "monitoring", 8);

        int written = job("2026-12-31T10:00:00Z").runOnce();

        assertThat(written).isEqualTo(3);
        Map<String, Object> octDash = row("2026-10", "dashboard");
        assertThat(num(octDash, "person_days")).isEqualTo(2);
        assertThat(num(octDash, "pings")).isEqualTo(50);
        assertThat(num(octDash, "unique_users")).isEqualTo(2);
        assertThat(num(octDash, "unique_teams")).isEqualTo(1);
        Map<String, Object> octAll = row("2026-10", "*");
        // Ay toplamı kişi-günü sekmelerden bağımsız sayar: kullanici1 5 Ekim'de iki sekme açtı ama bir kişi-gün.
        assertThat(num(octAll, "person_days")).isEqualTo(2);
        assertThat(num(octAll, "pings")).isEqualTo(70);
        assertThat(num(octAll, "unique_users")).isEqualTo(2);
        assertThat(row("2026-11", "*")).isNotNull();
        assertThat(row("2026-12", "monitoring")).isNotNull();
        // Kişisel veri yok: tabloda kullanıcı adı sütunu bulunmaz.
        assertThat(jdbc.queryForList("SELECT * FROM page_usage_monthly").get(0).keySet())
                .noneMatch(k -> k.equalsIgnoreCase("username"));
    }

    @Test
    @DisplayName("Sonraki koşu yalnız önceki + bu ayı yeniden yazar; aynı veriyle iki koşu aynı sonucu verir (eş etkili)")
    void laterRunsAreIdempotent() {
        daily("2026-10-05", "kullanici1", "dashboard", 40);
        daily("2026-12-01", "kullanici1", "dashboard", 4);
        PageUsageMonthlyJob job = job("2026-12-31T10:00:00Z");
        job.runOnce();
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM page_usage_monthly", Long.class);

        daily("2026-12-02", "kullanici2", "dashboard", 6);
        int written = job.runOnce();
        int again = job.runOnce();

        assertThat(written).isEqualTo(1); // Kasım'da veri yok → yazılmaz; Aralık yeniden yazılır
        assertThat(again).isEqualTo(1);
        assertThat(num(row("2026-12", "dashboard"), "person_days")).isEqualTo(2);
        assertThat(num(row("2026-12", "dashboard"), "pings")).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM page_usage_monthly", Long.class)).isEqualTo(before);
        assertThat(num(row("2026-10", "dashboard"), "pings")).isEqualTo(40); // Ekim'e dokunulmadı
    }

    @Test
    @DisplayName("Saklama süresi ayın eski günlerini sildiyse özet korunur (yeniden yazılmaz)")
    void retentionTrimmedMonthIsKept() {
        daily("2026-10-01", "kullanici1", "dashboard", 40);
        daily("2026-10-20", "kullanici2", "dashboard", 10);
        PageUsageMonthlyJob job = job("2026-10-25T10:00:00Z");
        job.runOnce();
        jdbc.update("DELETE FROM page_usage_daily WHERE day = '2026-10-01'");

        assertThat(job.summarize(YearMonth.of(2026, 10))).isFalse();
        assertThat(num(row("2026-10", "dashboard"), "pings")).isEqualTo(50);
    }

    @Test
    @DisplayName("Bugün özet yazıldıysa doneToday true; boş tabloda false")
    void doneToday() {
        PageUsageMonthlyJob job = job("2026-12-31T10:00:00Z");
        assertThat(job.doneToday()).isFalse();
        daily("2026-12-31", "kullanici1", "dashboard", 1);
        job.runOnce();
        assertThat(job.doneToday()).isTrue();
        assertThat(job("2027-01-01T10:00:00Z").doneToday()).isFalse();
    }

    @Test
    @DisplayName("Yıl sonu tazeleme yalnız Aralık'ı yazar (zamanlayıcı yoksa doğrudan)")
    void refreshYearEnd() {
        daily("2026-12-31", "kullanici1", "dashboard", 3);
        job("2027-01-01T10:00:00Z").refreshYearEnd(2026);
        assertThat(num(row("2026-12", "dashboard"), "pings")).isEqualTo(3);
    }

    @Test
    @DisplayName("Ay anahtarı okunamazsa null")
    void parseMonth() {
        assertThat(PageUsageMonthlyJob.parseMonth("2026-10-05")).isEqualTo(YearMonth.of(2026, 10));
        assertThat(PageUsageMonthlyJob.parseMonth("bozuk")).isNull();
        assertThat(PageUsageMonthlyJob.parseMonth(null)).isNull();
    }
}
