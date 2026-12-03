package com.sitemonitor.service.certexpiry;

import com.sitemonitor.it.PostgresIntegration;
import com.sitemonitor.it.PostgresIt;
import com.sitemonitor.service.schema.DeferredIndexBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1 inceleme M2 — "son bilinen bitiş" doldurmasının geçmiş okuması ({@link CertLastKnownBackfill#SQL_LAST_OK}) GERÇEK
 * PostgreSQL'de ({@code mvn -Ppostgres-it test}). Laboratuvar şeması: canlı {@code certificate_checks} dizinleriyle, 300 alan
 * adı × 400 kontrol zaman sırasıyla iç içe; bir alan adının son başarılı satırı çok eski (sonrası hep hatalı), biri hiç başarılı
 * değil. Özel VE genel planda (pgjdbc 5 yürütmeden sonra sunucu tarafı hazırlar; PostgreSQL genel plana geçebilir):
 * tablo taranmaz, {@code idx_cc_domain_ts} kullanılır, {@code idx_cc_checked_at} üzerinde GERİYE tarama yoktur
 * ("latest per key" yasak biçimi — CLAUDE.md "Performance rules"). Sonuç da doğrulanır: aynı saniyede büyük id.
 */
@PostgresIntegration
class CertLastKnownBackfillPostgresTest {

    private static final String LAB = "lkb_plan_" + UUID.randomUUID().toString().substring(0, 8);

    private static JdbcTemplate jdbc() { return PostgresIt.app().jdbc(); }

    @BeforeAll
    static void lab() throws Exception {
        CompletableFuture<DeferredIndexBuilder.Result> run = DeferredIndexBuilder.lastRun();
        if (run != null) run.get(5, TimeUnit.MINUTES);
        String live = jdbc().queryForObject("SELECT current_schema()", String.class);
        jdbc().execute("CREATE SCHEMA " + LAB);
        String table = "certificate_checks";
        jdbc().execute("CREATE TABLE " + LAB + "." + table + " (LIKE " + live + "." + table + " INCLUDING DEFAULTS INCLUDING IDENTITY)");
        for (String col : jdbc().queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = ?"
                + " AND table_name = ? AND is_nullable = 'NO' AND column_name <> 'id'", String.class, LAB, table)) {
            jdbc().execute("ALTER TABLE " + LAB + "." + table + " ALTER COLUMN \"" + col + "\" DROP NOT NULL");
        }
        for (String def : jdbc().queryForList("SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND tablename = ?",
                String.class, live, table)) {
            jdbc().execute(def.replace(" ON " + live + "." + table + " ", " ON " + LAB + "." + table + " "));
        }
        // 300 alan adı × 400 kontrol (saatlik), zaman sırasıyla iç içe; her 5. kontrol hatalı
        String at = "to_char(timestamp '2026-06-01' + s * interval '3600 second', 'YYYY-MM-DD\"T\"HH24:MI:SS')";
        jdbc().execute("INSERT INTO " + LAB + ".certificate_checks (domain, checked_at, status, not_after, fingerprint)"
                + " SELECT 'd' || d || '.example.com', " + at + ","
                + " CASE WHEN s % 5 = 0 THEN 'error' ELSE 'valid' END,"
                + " CASE WHEN s % 5 = 0 THEN NULL ELSE '2027-01-01T00:00:00' END, 'FP' || s"
                + " FROM generate_series(0, 399) s CROSS JOIN generate_series(1, 300) d ORDER BY s, d");
        // Son başarılı satırı ÇOK eski alan adı (ilk saatte başarılı, sonrası hep hatalı) ve hiç başarılı olmayan alan adı
        jdbc().execute("INSERT INTO " + LAB + ".certificate_checks (domain, checked_at, status, not_after, fingerprint)"
                + " SELECT 'old.example.com', " + at + ", CASE WHEN s = 0 THEN 'valid' ELSE 'error' END,"
                + " CASE WHEN s = 0 THEN '2026-12-31T00:00:00' END, 'OLD' || s FROM generate_series(0, 399) s");
        jdbc().execute("INSERT INTO " + LAB + ".certificate_checks (domain, checked_at, status) SELECT 'never.example.com', " + at
                + ", 'error' FROM generate_series(0, 399) s");
        // Aynı saniyede iki başarılı satır: büyük id kazanır
        jdbc().execute("INSERT INTO " + LAB + ".certificate_checks (domain, checked_at, status, not_after, fingerprint) VALUES "
                + "('tie.example.com', '2026-07-01T00:00:00', 'valid', '2027-01-01T00:00:00', 'FIRST'),"
                + "('tie.example.com', '2026-07-01T00:00:00', 'valid', '2027-02-01T00:00:00', 'SECOND')");
        jdbc().execute("VACUUM (ANALYZE) " + LAB + ".certificate_checks");
    }

    @AfterAll
    static void dropLab() {
        jdbc().execute("DROP SCHEMA IF EXISTS " + LAB + " CASCADE");
    }

    private static String explain(String statement) {
        PostgresIt.Config cfg = PostgresIt.config();
        String url = cfg.url() + (cfg.url().contains("?") ? "&" : "?") + "preferQueryMode=simple";
        try (Connection c = DriverManager.getConnection(url, cfg.user(), cfg.password());
             Statement st = c.createStatement()) {
            st.execute("SET search_path TO " + LAB);
            StringBuilder plan = new StringBuilder();
            try (ResultSet rs = st.executeQuery(statement)) {
                while (rs.next()) plan.append(rs.getString(1)).append('\n');
            }
            return plan.toString();
        } catch (SQLException e) {
            throw new IllegalStateException("plan okunamadı: " + statement, e);
        }
    }

    private static String custom(String domain) {
        return explain("EXPLAIN " + CertLastKnownBackfill.SQL_LAST_OK.replace("?", "'" + domain + "'"));
    }

    private static String generic() {
        StringBuilder positional = new StringBuilder();
        int n = 0;
        for (char ch : CertLastKnownBackfill.SQL_LAST_OK.toCharArray()) {
            if (ch == '?') positional.append('$').append(++n); else positional.append(ch);
        }
        assertThat(n).isEqualTo(3);
        return explain("EXPLAIN (GENERIC_PLAN) " + positional);
    }

    private static void assertIndexFriendly(String what, String plan) {
        assertThat(plan).as("%s — tablo taranmaz:%n%s", what, plan).doesNotContain("Seq Scan on certificate_checks");
        assertThat(plan).as("%s — alan adı + zaman dizini:%n%s", what, plan).contains("idx_cc_domain_ts");
        assertThat(plan).as("%s — checked_at dizininde geriye tarama yok:%n%s", what, plan)
                .doesNotContain("Index Scan Backward using idx_cc_checked_at")
                .doesNotContain("Index Only Scan Backward using idx_cc_checked_at");
    }

    @Test
    @DisplayName("PostgreSQL: geçmiş okuması özel planda (olağan, çok eski, hiç başarılı olmayan alan adı) ve genel planda idx_cc_domain_ts'ten")
    void lastOkPlanUsesDomainIndex() {
        for (String d : List.of("d17.example.com", "old.example.com", "never.example.com")) assertIndexFriendly(d, custom(d));
        assertIndexFriendly("genel plan", generic());
    }

    @Test
    @DisplayName("PostgreSQL: sonuç — en yeni başarılı satır; çok eski tek başarılı satır bulunur; hiç başarılı yoksa boş; aynı saniyede büyük id")
    void lastOkResults() {
        String sql = CertLastKnownBackfill.SQL_LAST_OK.replace("certificate_checks", LAB + ".certificate_checks");
        List<Map<String, Object>> d = jdbc().queryForList(sql, "d17.example.com", "d17.example.com", "d17.example.com");
        assertThat(d).singleElement().satisfies(r -> assertThat(r.get("checked_at")).isEqualTo("2026-06-17T15:00:00"));
        List<Map<String, Object>> old = jdbc().queryForList(sql, "old.example.com", "old.example.com", "old.example.com");
        assertThat(old).singleElement().satisfies(r -> assertThat(r.get("not_after")).isEqualTo("2026-12-31T00:00:00"));
        assertThat(jdbc().queryForList(sql, "never.example.com", "never.example.com", "never.example.com")).isEmpty();
        List<Map<String, Object>> tie = jdbc().queryForList(sql, "tie.example.com", "tie.example.com", "tie.example.com");
        assertThat(tie).singleElement().satisfies(r -> assertThat(r.get("fingerprint")).isEqualTo("SECOND"));
    }
}
