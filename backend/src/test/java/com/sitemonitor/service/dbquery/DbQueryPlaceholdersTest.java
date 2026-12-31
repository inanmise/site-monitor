package com.sitemonitor.service.dbquery;

import com.sitemonitor.service.dbquery.DbQuerySqlGuard.Result;
import com.sitemonitor.service.dbquery.DbQuerySqlGuard.Violation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Zaman yer tutucuları (V-C): tarama doğruluk tablosu (dize / yorum / dönüşüm / dizi dilimi sayılmaz), denetim metninin
 * konumları koruması, çalıştırma metni ({@code ?}, PostgreSQL'de {@code ??}), değer çözümü (ilk çalıştırma, gün başı
 * İstanbul), bağlama sırası, gösterim metni ve denetimin bilinmeyen adı reddetmesi.
 */
class DbQueryPlaceholdersTest {

    @BeforeEach
    void reset() {
        DbQuerySqlGuard.clearCache();
    }

    private static List<String> names(String sql, DbType type) {
        return DbQueryPlaceholders.scan(sql, type).occurrences().stream().map(DbQueryPlaceholders.Occurrence::name).toList();
    }

    // ── Tarama ───────────────────────────────────────────────────────────────

    @Test
    void scanFindsKnownPlaceholdersInSourceOrder() {
        String sql = "SELECT count(*) FROM orders WHERE created >= :last_ok_run AND created < :NOW AND x > :last_ok_run";
        assertThat(names(sql, DbType.POSTGRESQL)).containsExactly("last_ok_run", "now", "last_ok_run");
        DbQueryPlaceholders.Scan s = DbQueryPlaceholders.scan(sql, DbType.POSTGRESQL);
        assertThat(s.names()).containsExactly("last_ok_run", "now");
        assertThat(s.hasUnknown()).isFalse();
        for (DbType t : DbType.values()) {
            assertThat(names("SELECT 1 FROM t WHERE a >= :window_start AND b < :today_start AND c > :last_run", t))
                    .as(t.name()).containsExactly("window_start", "today_start", "last_run");
        }
    }

    @Test
    void scanIgnoresCastsSlicesStringsCommentsAndQuotedNames() {
        assertThat(DbQueryPlaceholders.scan("SELECT created::date FROM t", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT arr[lo:hi] FROM t", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT arr[:hi] FROM t", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT arr[1:now] FROM t", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT f(x):now FROM t", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT 'at :now' FROM t", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT 1 -- :now\nFROM t", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT 1 /* :foo */ FROM t", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT \":now\" FROM t", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT $$ :now $$ FROM t", DbType.POSTGRESQL).any()).isFalse();
        // ':' ile ad arasında boşluk → yer tutucu değil
        assertThat(DbQueryPlaceholders.scan("SELECT 1 FROM t WHERE a = : now", DbType.POSTGRESQL).any()).isFalse();
        // MySQL ':=' atama — ':' ardından sözcük yok
        assertThat(DbQueryPlaceholders.scan("SELECT @a := 1", DbType.MYSQL).any()).isFalse();
        // ':' yoksa hiç sözcük çözümleme yok
        assertThat(DbQueryPlaceholders.scan("SELECT 1", DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan(null, DbType.POSTGRESQL).any()).isFalse();
        assertThat(DbQueryPlaceholders.scan("SELECT :now", null).any()).isFalse();
    }

    @Test
    void scanReportsUnknownNameAndTooMany() {
        DbQueryPlaceholders.Scan s = DbQueryPlaceholders.scan("SELECT 1 FROM t WHERE a > :yesterday", DbType.POSTGRESQL);
        assertThat(s.hasUnknown()).isTrue();
        assertThat(s.unknownName()).isEqualTo("yesterday");
        assertThat(s.unknownPos()).isEqualTo("SELECT 1 FROM t WHERE a > ".length());
        assertThat(s.any()).isFalse();

        StringBuilder sb = new StringBuilder("SELECT 1 FROM t WHERE 1 = 1");
        for (int i = 0; i < DbQueryPlaceholders.MAX_OCCURRENCES; i++) sb.append(" AND a > :now");
        assertThat(DbQueryPlaceholders.scan(sb.toString(), DbType.POSTGRESQL).hasUnknown()).isFalse();
        sb.append(" AND a > :now");
        DbQueryPlaceholders.Scan over = DbQueryPlaceholders.scan(sb.toString(), DbType.POSTGRESQL);
        assertThat(over.hasUnknown()).isTrue();
        assertThat(over.unknownName()).isEqualTo("now");
    }

    // ── Denetim / çalıştırma metni ───────────────────────────────────────────

    @Test
    void guardTextKeepsLengthAndPositions() {
        String sql = "SELECT 1 FROM t\nWHERE a >= :last_run AND b < :now";
        DbQueryPlaceholders.Scan s = DbQueryPlaceholders.scan(sql, DbType.POSTGRESQL);
        String g = DbQueryPlaceholders.forGuard(sql, s);
        assertThat(g).hasSameSizeAs(sql).isEqualTo("SELECT 1 FROM t\nWHERE a >= 111111111 AND b < 1111");
        assertThat(DbQueryPlaceholders.forGuard("SELECT 1", DbQueryPlaceholders.scan("SELECT 1", DbType.POSTGRESQL)))
                .isEqualTo("SELECT 1");
    }

    @Test
    void executionTextUsesDriverMarksAndEscapesPostgresQuestionMarks() {
        String sql = "SELECT 1 FROM t WHERE j ? 'k' AND a >= :last_ok_run AND b < :now AND c >= :last_ok_run AND s = '?'";
        DbQueryPlaceholders.Execution pg = DbQueryPlaceholders.forExecution(sql, DbType.POSTGRESQL,
                DbQueryPlaceholders.scan(sql, DbType.POSTGRESQL));
        assertThat(pg.sql()).isEqualTo("SELECT 1 FROM t WHERE j ?? 'k' AND a >= ? AND b < ? AND c >= ? AND s = '?'");
        assertThat(pg.order()).containsExactly("last_ok_run", "now", "last_ok_run");

        String ms = "SELECT COUNT(*) FROM dbo.t WITH (NOLOCK) WHERE d >= :window_start";
        DbQueryPlaceholders.Execution m = DbQueryPlaceholders.forExecution(ms, DbType.MSSQL,
                DbQueryPlaceholders.scan(ms, DbType.MSSQL));
        assertThat(m.sql()).isEqualTo("SELECT COUNT(*) FROM dbo.t WITH (NOLOCK) WHERE d >= ?");
        assertThat(m.order()).containsExactly("window_start");

        DbQueryPlaceholders.Execution none = DbQueryPlaceholders.forExecution("SELECT ?", DbType.POSTGRESQL,
                DbQueryPlaceholders.scan("SELECT ?", DbType.POSTGRESQL));
        assertThat(none.sql()).isEqualTo("SELECT ?");
        assertThat(none.order()).isEmpty();
    }

    // ── Değerler ─────────────────────────────────────────────────────────────

    @Test
    void resolveUsesWindowStartOnFirstRunAndIstanbulMidnight() {
        ZoneId ist = ZoneId.of("Europe/Istanbul");
        Instant now = Instant.parse("2026-12-30T22:30:00Z");                     // İstanbul 31 Aralık 01:30
        DbQueryPlaceholders.Values v = DbQueryPlaceholders.resolve(now, ist, 600, null, null);
        assertThat(v.values().get("now")).isEqualTo(LocalDateTime.of(2026, 12, 31, 1, 30));
        assertThat(v.values().get("window_start")).isEqualTo(LocalDateTime.of(2026, 12, 31, 1, 20));
        assertThat(v.values().get("today_start")).isEqualTo(LocalDateTime.of(2026, 12, 31, 0, 0));
        assertThat(v.values().get("last_run")).isEqualTo(v.values().get("window_start"));
        assertThat(v.values().get("last_ok_run")).isEqualTo(v.values().get("window_start"));
        assertThat(v.lastRunFallback()).isTrue();
        assertThat(v.lastOkFallback()).isTrue();

        Instant prev = Instant.parse("2026-12-30T22:25:00Z");
        Instant ok = Instant.parse("2026-12-30T22:00:00Z");
        DbQueryPlaceholders.Values w = DbQueryPlaceholders.resolve(now, ist, null, prev, ok);
        assertThat(w.values().get("last_run")).isEqualTo(LocalDateTime.of(2026, 12, 31, 1, 25));
        assertThat(w.values().get("last_ok_run")).isEqualTo(LocalDateTime.of(2026, 12, 31, 1, 0));
        assertThat(w.values().get("window_start")).isEqualTo(LocalDateTime.of(2026, 12, 31, 1, 25)); // 300 sn varsayılan
        assertThat(w.lastRunFallback()).isFalse();
        assertThat(w.lastOkFallback()).isFalse();

        // Saat dilimi verilmezse İstanbul
        assertThat(DbQueryPlaceholders.resolve(now, null, 60, null, null).values().get("today_start"))
                .isEqualTo(LocalDateTime.of(2026, 12, 31, 0, 0));
    }

    @Test
    void bindOrderAndShownText() {
        String sql = "SELECT 1 FROM t WHERE a >= :last_ok_run AND b < :now AND c >= :last_ok_run";
        DbQueryPlaceholders.Scan s = DbQueryPlaceholders.scan(sql, DbType.MSSQL);
        DbQueryPlaceholders.Execution ex = DbQueryPlaceholders.forExecution(sql, DbType.MSSQL, s);
        DbQueryPlaceholders.Values v = DbQueryPlaceholders.resolve(Instant.parse("2026-12-31T07:00:00Z"),
                ZoneId.of("Europe/Istanbul"), 300, null, Instant.parse("2026-12-31T06:00:00Z"));
        List<LocalDateTime> p = DbQueryPlaceholders.bind(ex, v);
        assertThat(p).containsExactly(LocalDateTime.of(2026, 12, 31, 9, 0), LocalDateTime.of(2026, 12, 31, 10, 0),
                LocalDateTime.of(2026, 12, 31, 9, 0));
        Map<String, String> shown = v.shown(s.names());
        assertThat(shown).containsExactly(Map.entry("last_ok_run", "2026-12-31 09:00:00"),
                Map.entry("now", "2026-12-31 10:00:00"));
        assertThat(DbQueryPlaceholders.windowText(shown))
                .isEqualTo(":last_ok_run = 2026-12-31 09:00:00 · :now = 2026-12-31 10:00:00");
        assertThat(DbQueryPlaceholders.windowText(Map.of())).isNull();
        assertThat(DbQueryPlaceholders.windowText(null)).isNull();
    }

    // ── Plan metni (inceleme 2026-12-31) ─────────────────────────────────────

    @Test
    void forPlanReplacesOnlyRealPlaceholdersWithTypedLiterals() {
        DbQueryPlaceholders.Values v = DbQueryPlaceholders.resolve(Instant.parse("2026-12-31T07:00:00Z"),
                ZoneId.of("Europe/Istanbul"), 300, null, null);
        String pg = "SELECT created::date, ':now' FROM t /* :now */ WHERE created >= :window_start AND b < :NOW";
        assertThat(DbQueryPlaceholders.forPlan(pg, DbType.POSTGRESQL, DbQueryPlaceholders.scan(pg, DbType.POSTGRESQL), v))
                .isEqualTo("SELECT created::date, ':now' FROM t /* :now */ WHERE created >= "
                        + "CAST('2026-12-31 09:55:00' AS timestamp) AND b < CAST('2026-12-31 10:00:00' AS timestamp)");
        String ms = "SELECT COUNT(*) FROM dbo.t WITH (NOLOCK) WHERE c >= :today_start";
        assertThat(DbQueryPlaceholders.forPlan(ms, DbType.MSSQL, DbQueryPlaceholders.scan(ms, DbType.MSSQL), v))
                .isEqualTo("SELECT COUNT(*) FROM dbo.t WITH (NOLOCK) WHERE c >= CAST('2026-12-31T00:00:00' AS datetime2)");
        String my = "SELECT COUNT(*) FROM t WHERE c >= :last_run";
        assertThat(DbQueryPlaceholders.forPlan(my, DbType.MYSQL, DbQueryPlaceholders.scan(my, DbType.MYSQL), v))
                .isEqualTo("SELECT COUNT(*) FROM t WHERE c >= CAST('2026-12-31 09:55:00' AS DATETIME)");
        // yer tutucusuz metin aynen döner
        String plain = "SELECT 1";
        assertThat(DbQueryPlaceholders.forPlan(plain, DbType.POSTGRESQL, DbQueryPlaceholders.scan(plain, DbType.POSTGRESQL), v))
                .isSameAs(plain);
    }

    // ── Denetim ──────────────────────────────────────────────────────────────

    @Test
    void guardAcceptsKnownPlaceholdersOnEveryDatabase() {
        assertThat(DbQuerySqlGuard.check("SELECT count(*) FROM orders WHERE created >= :last_ok_run AND created < :now",
                DbType.POSTGRESQL).ok()).isTrue();
        assertThat(DbQuerySqlGuard.check(
                "SELECT COUNT(*) FROM dbo.orders WITH (NOLOCK) WHERE created >= :window_start AND created < :now",
                DbType.MSSQL).ok()).isTrue();
        assertThat(DbQuerySqlGuard.check("SELECT COUNT(*) FROM orders WHERE created >= :today_start", DbType.ORACLE).ok())
                .isTrue();
        assertThat(DbQuerySqlGuard.check("SELECT COUNT(*) FROM orders WHERE created >= :last_run", DbType.MYSQL).ok())
                .isTrue();
        // Yer tutucu yasakları atlatmaz: MSSQL NOLOCK kuralı aynen
        assertThat(DbQuerySqlGuard.check("SELECT COUNT(*) FROM dbo.orders WHERE created >= :now", DbType.MSSQL).ok())
                .isFalse();
        // Yer tutucu DML'i geçirmez
        assertThat(DbQuerySqlGuard.check("DELETE FROM orders WHERE created < :now", DbType.POSTGRESQL).ok()).isFalse();
    }

    @Test
    void guardRejectsUnknownPlaceholderWithPosition() {
        Result r = DbQuerySqlGuard.check("SELECT count(*)\nFROM orders WHERE created >= :since", DbType.POSTGRESQL);
        assertThat(r.ok()).isFalse();
        assertThat(r.violations()).extracting(Violation::code).containsExactly(DbQuerySqlGuard.SQL_UNKNOWN_PLACEHOLDER);
        Violation v = r.violations().get(0);
        assertThat(v.token()).isEqualTo(":since");
        assertThat(v.line()).isEqualTo(2);
        assertThat(v.column()).isEqualTo("FROM orders WHERE created >= ".length() + 1);
        assertThat(v.message()).contains(":since");
        assertThat(DbQuerySqlGuard.CODES).contains(DbQuerySqlGuard.SQL_UNKNOWN_PLACEHOLDER);
    }
}
