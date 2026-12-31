package com.sitemonitor.service.dbquery;

import com.sitemonitor.service.SsrfGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V-C zaman yer tutucuları çalıştırıcıda: değerler BAĞLI TIMESTAMP parametresidir (metne eklenmez), PostgreSQL oturum saat
 * dilimi bağlı {@code set_config} ile yerel dilime alınır, çıplak {@code ?} {@code ??} olur; yer tutucusuz sorgu bugünkü
 * yoldan (Statement) çalışır; plan okuması yer tutuculu sorguda yapılmaz.
 */
class DbQueryRunnerPlaceholderTest {

    private Connection conn;
    private Statement setup;
    private Statement query;
    private PreparedStatement tz;
    private PreparedStatement prepared;
    private DbQueryRunner runner;

    @BeforeEach
    void setUp() throws Exception {
        SsrfGuard ssrf = mock(SsrfGuard.class);
        when(ssrf.validate("db.example")).thenReturn(List.of(InetAddress.getByName("10.0.0.5")));
        conn = mock(Connection.class);
        setup = mock(Statement.class);
        query = mock(Statement.class);
        tz = mock(PreparedStatement.class);
        prepared = mock(PreparedStatement.class);
        when(conn.createStatement()).thenReturn(setup);
        when(conn.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(query);
        when(conn.prepareStatement(DbQueryRunner.PG_SET_TIMEZONE)).thenReturn(tz);
        when(tz.executeQuery()).thenReturn(mock(ResultSet.class));
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(prepared);
        DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(md.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(md.getDatabaseProductVersion()).thenReturn("16.4");
        when(conn.getMetaData()).thenReturn(md);
        runner = new DbQueryRunner(ssrf, (u, p) -> conn);
    }

    private static DbConnectionSpec spec(DbType type) {
        return new DbConnectionSpec(type, "db.example", type.defaultPort(), "app", "SERVICE", null, "appuser",
                "S3cr3t!pw", null, false, false, 5_000);
    }

    private static FakeJdbc.Rs oneRow() {
        return FakeJdbc.resultSet(List.of(new FakeJdbc.Col("n", Types.INTEGER, 10)), List.<Object[]>of(new Object[] {3}));
    }

    @Test
    void postgresBindsTimestampsAndSetsSessionZone() throws Exception {
        when(prepared.executeQuery()).thenReturn(oneRow().resultSet());
        ZoneId ist = ZoneId.of("Europe/Istanbul");
        DbQueryPlaceholders.Values v = DbQueryPlaceholders.resolve(Instant.parse("2026-12-31T07:00:00Z"), ist, 300,
                Instant.parse("2026-12-31T06:55:00Z"), Instant.parse("2026-12-31T06:00:00Z"));
        DbQueryRunner.RunOptions opts = new DbQueryRunner.RunOptions(Set.of(), false, false, false).withPlaceholders(v, ist);

        DbQueryRunner.QueryResult r = runner.run(spec(DbType.POSTGRESQL),
                "SELECT count(*) AS n FROM orders WHERE meta ? 'k' AND created >= :last_ok_run AND created < :now;",
                30, 100, opts);

        assertThat(r.ok()).isTrue();
        assertThat(r.rows().get(0).get(0)).isEqualTo(BigDecimal.valueOf(3));
        InOrder o = inOrder(setup, tz, prepared);
        o.verify(setup).execute("SET LOCAL standard_conforming_strings = on");
        o.verify(tz).setString(1, "Europe/Istanbul");
        o.verify(tz).executeQuery();
        verify(conn).prepareStatement(
                "/* SiteMonitor */ SELECT count(*) AS n FROM orders WHERE meta ?? 'k' AND created >= ? AND created < ?",
                ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        verify(prepared).setEscapeProcessing(false);
        verify(prepared).setQueryTimeout(30);
        verify(prepared).setMaxRows(101);
        verify(prepared).setObject(1, LocalDateTime.of(2026, 12, 31, 9, 0));
        verify(prepared).setObject(2, LocalDateTime.of(2026, 12, 31, 10, 0));
        verify(query, never()).executeQuery(anyString());
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void mssqlBindsWithoutSessionZoneStatement() throws Exception {
        when(prepared.executeQuery()).thenReturn(oneRow().resultSet());
        DbQueryPlaceholders.Values v = DbQueryPlaceholders.resolve(Instant.parse("2026-12-31T07:00:00Z"),
                ZoneId.of("Europe/Istanbul"), 600, null, null);
        DbQueryRunner.QueryResult r = runner.run(spec(DbType.MSSQL),
                "SELECT COUNT(*) AS n FROM dbo.orders WITH (NOLOCK) WHERE created >= :last_run",
                10, 5, DbQueryRunner.RunOptions.DEFAULT.withPlaceholders(v, ZoneId.of("Europe/Istanbul")));
        assertThat(r.ok()).isTrue();
        verify(conn, never()).prepareStatement(DbQueryRunner.PG_SET_TIMEZONE);
        // İlk çalıştırma: :last_run = :window_start = now − 600 sn (İstanbul duvar saati)
        verify(prepared).setObject(1, LocalDateTime.of(2026, 12, 31, 9, 50));
    }

    @Test
    void valuesResolvedAtRunTimeWhenNoneGiven() throws Exception {
        when(prepared.executeQuery()).thenReturn(oneRow().resultSet());
        DbQueryRunner.QueryResult r = runner.run(spec(DbType.POSTGRESQL),
                "SELECT count(*) AS n FROM orders WHERE created >= :today_start", 30, 100);
        assertThat(r.ok()).isTrue();
        verify(tz).setString(1, DbQueryRunner.PLACEHOLDER_DEFAULT_ZONE.getId());
        verify(prepared).setObject(anyInt(), any(LocalDateTime.class));
    }

    @Test
    void plainQueryKeepsTodaysStatementPath() throws Exception {
        when(query.executeQuery(anyString())).thenReturn(oneRow().resultSet());
        DbQueryRunner.QueryResult r = runner.run(spec(DbType.POSTGRESQL), "SELECT created::date AS n FROM orders", 30, 100);
        assertThat(r.ok()).isTrue();
        verify(query).executeQuery("/* SiteMonitor */ SELECT created::date AS n FROM orders");
        verify(conn, never()).prepareStatement(anyString(), anyInt(), anyInt());
        verify(conn, never()).prepareStatement(DbQueryRunner.PG_SET_TIMEZONE);
    }

    @Test
    void planIsNotReadForPlaceholderQuery() {
        DbQueryRunner.PlanResult p = runner.plan(spec(DbType.POSTGRESQL),
                "SELECT count(*) FROM orders WHERE created >= :window_start", 10);
        assertThat(p.supported()).isFalse();
        assertThat(p.ok()).isFalse();
    }
}
