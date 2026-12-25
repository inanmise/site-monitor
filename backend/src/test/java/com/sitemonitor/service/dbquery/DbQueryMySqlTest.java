package com.sitemonitor.service.dbquery;

import com.sitemonitor.service.SsrfGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mariadb.jdbc.Configuration;
import org.mariadb.jdbc.HostAddress;
import org.mariadb.jdbc.client.impl.ConnectionHelper;
import org.mariadb.jdbc.export.SslMode;
import org.mariadb.jdbc.plugin.TlsSocketPlugin;
import org.mariadb.jdbc.plugin.tls.TlsSocketPluginLoader;
import org.mockito.InOrder;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.util.List;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * MySQL / MariaDB (V-B, 2026-12-25) — çalıştırıcı, URL / sürücü özellikleri, oturum kurulumu, plan, soket kilidi, TLS eklentisi,
 * hata sınıflandırma. Gerçek bir MySQL / MariaDB sunucusu yok: oturum sahte JDBC ile, sürücü özellikleri GERÇEK MariaDB
 * Connector/J ayrıştırıcısıyla ({@link Configuration#parse}) ve soket kilidi GERÇEK sürücünün soket yardımcısıyla yerel bir
 * dinleyiciye karşı denetlenir.
 */
class DbQueryMySqlTest {

    private SsrfGuard ssrf;
    private Connection conn;
    private Statement setup;
    private Statement query;
    private DatabaseMetaData md;
    private final AtomicReference<String> url = new AtomicReference<>();
    private final AtomicReference<Properties> props = new AtomicReference<>();
    private DbQueryRunner runner;
    private String sqlMode = "STRICT_TRANS_TABLES,NO_ENGINE_SUBSTITUTION";
    private boolean sqlModeRow = true;
    private String planJson;

    @BeforeEach
    void setUp() throws Exception {
        ssrf = mock(SsrfGuard.class);
        when(ssrf.validate("db.example")).thenReturn(List.of(InetAddress.getByName("10.0.0.5")));
        conn = mock(Connection.class);
        setup = mock(Statement.class);
        query = mock(Statement.class);
        when(conn.createStatement()).thenReturn(setup);
        when(conn.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(query);
        md = mock(DatabaseMetaData.class);
        when(md.getDatabaseProductName()).thenReturn("MySQL");
        when(md.getDatabaseProductVersion()).thenReturn("8.0.36");
        when(conn.getMetaData()).thenReturn(md);
        // Her çağrıda taze sonuç kümesi (bir ResultSet bir kez okunur)
        when(setup.executeQuery(anyString())).thenAnswer(inv -> {
            String q = inv.getArgument(0);
            if (q.equals("SELECT @@SESSION.sql_mode")) {
                List<Object[]> rows = sqlModeRow ? List.<Object[]>of(new Object[] {sqlMode}) : List.of();
                return FakeJdbc.resultSet(List.of(new FakeJdbc.Col("m", Types.VARCHAR, 0)), rows).resultSet();
            }
            if (q.startsWith("EXPLAIN FORMAT=JSON")) {
                List<Object[]> rows = planJson == null ? List.of() : List.<Object[]>of(new Object[] {planJson});
                return FakeJdbc.resultSet(List.of(new FakeJdbc.Col("EXPLAIN", Types.VARCHAR, 0)), rows).resultSet();
            }
            return FakeJdbc.resultSet(List.of(new FakeJdbc.Col("1", Types.INTEGER, 10)),
                    List.<Object[]>of(new Object[] {1})).resultSet();
        });
        runner = new DbQueryRunner(ssrf, (u, p) -> {
            url.set(u);
            props.set(p);
            return conn;
        });
    }

    private static DbConnectionSpec spec(String db, String ssl) {
        return new DbConnectionSpec(DbType.MYSQL, "db.example", 3306, db, null, null, "appuser",
                "S3cr3t!pw", ssl, false, false, 5_000);
    }

    private void returnsOneRow() throws SQLException {
        when(query.executeQuery(anyString())).thenReturn(FakeJdbc.resultSet(
                List.of(new FakeJdbc.Col("n", Types.INTEGER, 10)), List.<Object[]>of(new Object[] {7})).resultSet());
    }

    // ── Oturum ───────────────────────────────────────────────────────────────

    @Test
    void mysqlSessionIsReadOnlyNonLockingAndTimeLimited() throws Exception {
        returnsOneRow();
        DbQueryRunner.QueryResult r = runner.run(spec("app", null), "SELECT 7 AS n;", 30, 100);
        assertThat(r.ok()).isTrue();
        assertThat(r.serverVersion()).isEqualTo("MySQL 8.0.36");
        InOrder o = inOrder(conn, setup, query);
        o.verify(conn).setReadOnly(true);
        o.verify(conn).setAutoCommit(false);
        o.verify(setup).executeQuery("SELECT @@SESSION.sql_mode");
        o.verify(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        o.verify(setup).execute("SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED");
        o.verify(setup).execute("SET SESSION TRANSACTION READ ONLY");
        o.verify(setup).execute("SET SESSION innodb_lock_wait_timeout = 2");
        o.verify(setup).execute("SET SESSION lock_wait_timeout = 2");
        o.verify(setup).execute("SET SESSION max_execution_time = 30000");
        o.verify(setup).execute("START TRANSACTION READ ONLY");
        o.verify(query).executeQuery("/* SiteMonitor */ SELECT 7 AS n");
        o.verify(conn).rollback();
        o.verify(conn).close();
        // Temiz sql_mode yeniden yazılmaz; MariaDB değişkeni denenmez
        verify(setup, never()).execute(startsWith("SET SESSION sql_mode"));
        verify(setup, never()).execute(startsWith("SET SESSION max_statement_time"));
        // Her oturum ifadesi kaçış işlemesiz koşar (ifade nesnesi sahte ortamda paylaşılıyor)
        verify(setup, atLeastOnce()).setEscapeProcessing(false);
        verify(setup, never()).setEscapeProcessing(true);
        verify(query).setEscapeProcessing(false);
        verify(query).setQueryTimeout(30);
        verify(query).setMaxRows(101);
    }

    @Test
    void unsafeSqlModesAreDroppedBeforeTheQuery() throws Exception {
        returnsOneRow();
        sqlMode = "ANSI_QUOTES,STRICT_TRANS_TABLES,NO_BACKSLASH_ESCAPES";
        assertThat(runner.run(spec("app", null), "SELECT 7 AS n", 30, 100).ok()).isTrue();
        verify(setup).execute("SET SESSION sql_mode = 'STRICT_TRANS_TABLES'");

        sqlMode = "ANSI";
        assertThat(runner.run(spec("app", null), "SELECT 7 AS n", 30, 100).ok()).isTrue();
        verify(setup).execute("SET SESSION sql_mode = ''");
    }

    @Test
    void unreadableSqlModeStopsBeforeTheQuery() throws Exception {
        returnsOneRow();
        sqlMode = "A;B";
        assertThat(runner.run(spec("app", null), "SELECT 7 AS n", 30, 100).ok()).isFalse();
        sqlMode = "X".repeat(2_001);
        assertThat(runner.run(spec("app", null), "SELECT 7 AS n", 30, 100).ok()).isFalse();
        sqlModeRow = false;
        assertThat(runner.run(spec("app", null), "SELECT 7 AS n", 30, 100).ok()).isFalse();
        verify(query, never()).executeQuery(anyString());
        verify(setup, never()).execute(startsWith("SET SESSION sql_mode"));
    }

    @Test
    void mariaDbUsesMaxStatementTime() throws Exception {
        returnsOneRow();
        when(md.getDatabaseProductName()).thenReturn("MariaDB");
        when(md.getDatabaseProductVersion()).thenReturn("10.11.6-MariaDB");
        DbQueryRunner.QueryResult r = runner.run(spec("app", null), "SELECT 7 AS n", 30, 100);
        assertThat(r.ok()).isTrue();
        verify(setup).execute("SET SESSION max_statement_time = 30");
        verify(setup, never()).execute(startsWith("SET SESSION max_execution_time"));
    }

    @Test
    void unknownTimeVariableFallsBackToTheOther() throws Exception {
        returnsOneRow();
        when(setup.execute("SET SESSION max_execution_time = 30000"))
                .thenThrow(new SQLException("Unknown system variable 'max_execution_time'", "HY000", 1193));
        assertThat(runner.run(spec("app", null), "SELECT 7 AS n", 30, 100).ok()).isTrue();
        verify(setup).execute("SET SESSION max_statement_time = 30");
        verify(query).executeQuery("/* SiteMonitor */ SELECT 7 AS n");
    }

    @Test
    void otherSessionErrorFailsTheRunWithoutQuerying() throws Exception {
        returnsOneRow();
        when(setup.execute("SET SESSION TRANSACTION READ ONLY"))
                .thenThrow(new SQLException("Access denied; you need the SUPER privilege", "42000", 1227));
        DbQueryRunner.QueryResult r = runner.run(spec("app", null), "SELECT 7 AS n", 30, 100);
        assertThat(r.ok()).isFalse();
        verify(query, never()).executeQuery(anyString());
        verify(conn).close();
    }

    // ── URL + sürücü özellikleri ─────────────────────────────────────────────

    @Test
    void urlAndDriverPropertiesFromFieldsOnly() throws Exception {
        returnsOneRow();
        assertThat(runner.run(spec("app", null), "SELECT 7 AS n", 30, 100).ok()).isTrue();
        assertThat(url.get()).isEqualTo("jdbc:mariadb://db.example:3306/app");
        Properties p = props.get();
        assertThat(p.getProperty("user")).isEqualTo("appuser");
        assertThat(p.getProperty("password")).isEqualTo("S3cr3t!pw");
        assertThat(p.getProperty("socketFactory")).isEqualTo(MariaDbPinnedSocketFactory.class.getName());
        assertThat(p.getProperty(MariaDbPinnedSocketFactory.ARG)).isEqualTo("10.0.0.5");
        assertThat(p.getProperty("sslMode")).isEqualTo("verify-full");
        assertThat(p.getProperty("tlsSocketType")).isEqualTo(MariaDbTlsPlugin.TYPE);
        assertThat(p.getProperty("restrictedAuth")).isEqualTo(DbJdbcUrls.MYSQL_RESTRICTED_AUTH);
        assertThat(p.getProperty("restrictedAuth")).doesNotContain("mysql_clear_password").doesNotContain("dialog");
        for (String k : List.of("permitRedirect", "allowLocalInfile", "allowMultiQueries", "allowPublicKeyRetrieval",
                "transactionReplay", "useServerPrepStmts", "dumpQueriesOnException", "tinyInt1isBit", "yearIsDateType"))
            assertThat(p.getProperty(k)).as(k).isEqualTo("false");
        assertThat(p.getProperty("connectTimeout")).isEqualTo("5000");
        assertThat(p.getProperty("socketTimeout")).isEqualTo("40000");
        assertThat(p.getProperty("connectionAttributes")).isEqualTo("program_name:SiteMonitor");
    }

    @Test
    void realDriverParsesEveryPropertyAsAKnownOption() throws Exception {
        DbJdbcUrls.Target t = DbJdbcUrls.build(spec("app", null), InetAddress.getByName("10.0.0.5"), 30);
        Configuration c = Configuration.parse(t.url(), t.props());
        assertThat(c.database()).isEqualTo("app");
        assertThat(c.addresses()).hasSize(1);
        assertThat(c.addresses().get(0).host).isEqualTo("db.example");
        assertThat(c.addresses().get(0).port).isEqualTo(3306);
        assertThat(c.sslMode()).isEqualTo(SslMode.VERIFY_FULL);
        assertThat(c.socketFactory()).isEqualTo(MariaDbPinnedSocketFactory.class.getName());
        assertThat(c.tlsSocketType()).isEqualTo(MariaDbTlsPlugin.TYPE);
        assertThat(c.restrictedAuth()).isEqualTo(DbJdbcUrls.MYSQL_RESTRICTED_AUTH);
        assertThat(c.allowLocalInfile()).isFalse();
        assertThat(c.allowMultiQueries()).isFalse();
        assertThat(c.allowPublicKeyRetrieval()).isFalse();
        assertThat(c.transactionReplay()).isFalse();
        assertThat(c.useServerPrepStmts()).isFalse();
        assertThat(c.dumpQueriesOnException()).isFalse();
        assertThat(c.permitRedirect()).isFalse();
        assertThat(c.tinyInt1isBit()).isFalse();
        assertThat(c.yearIsDateType()).isFalse();
        assertThat(c.connectTimeout()).isEqualTo(5_000);
        assertThat(c.socketTimeout()).isEqualTo(40_000);
        assertThat(c.connectionAttributes()).isEqualTo("program_name:SiteMonitor");
        // Kilitli IP sürücünün tanımadığı tek özellik: fabrika onu buradan okur
        assertThat(c.nonMappedOptions().getProperty(MariaDbPinnedSocketFactory.ARG)).isEqualTo("10.0.0.5");
        for (String k : List.of("socketFactory", "sslMode", "tlsSocketType", "restrictedAuth", "permitRedirect",
                "allowLocalInfile", "allowMultiQueries", "allowPublicKeyRetrieval", "transactionReplay"))
            assertThat(c.nonMappedOptions().containsKey(k)).as(k + " sürücü seçeneği olmalı").isFalse();
    }

    @Test
    void realDriverLoadsOurTlsPlugin() throws Exception {
        TlsSocketPlugin p = TlsSocketPluginLoader.get(MariaDbTlsPlugin.TYPE);
        assertThat(p).isInstanceOf(MariaDbTlsPlugin.class);
        boolean found = false;
        for (TlsSocketPlugin x : ServiceLoader.load(TlsSocketPlugin.class)) if (x instanceof MariaDbTlsPlugin) found = true;
        assertThat(found).isTrue();
    }

    @Test
    void nonVerifyingModesConnectToTheIpLiteralWithoutTheTrustPlugin() throws Exception {
        for (String ssl : List.of("trust", "disable")) {
            DbJdbcUrls.Target t = DbJdbcUrls.build(spec("app", ssl), InetAddress.getByName("10.0.0.5"), 30);
            assertThat(t.url()).isEqualTo("jdbc:mariadb://10.0.0.5:3306/app");
            assertThat(t.props().getProperty("sslMode")).isEqualTo(ssl);
            assertThat(t.props().getProperty("tlsSocketType")).isNull();
        }
        DbJdbcUrls.Target ca = DbJdbcUrls.build(spec("app", "VERIFY-CA"), InetAddress.getByName("10.0.0.5"), 30);
        assertThat(ca.url()).isEqualTo("jdbc:mariadb://db.example:3306/app");
        assertThat(ca.props().getProperty("tlsSocketType")).isEqualTo(MariaDbTlsPlugin.TYPE);
        DbJdbcUrls.Target v6 = DbJdbcUrls.build(spec(null, "disable"), InetAddress.getByName("fd00::5"), 30);
        assertThat(v6.url()).isEqualTo("jdbc:mariadb://[fd00:0:0:0:0:0:0:5]:3306/");
        assertThat(v6.props().getProperty(MariaDbPinnedSocketFactory.ARG)).isEqualTo("fd00:0:0:0:0:0:0:5");
    }

    @Test
    void invalidDatabaseNameOrSslModeIsRefused() throws Exception {
        InetAddress ip = InetAddress.getByName("10.0.0.5");
        for (String db : List.of("a/b", "a?x=1", "a;b", "a b", "a&allowLocalInfile=true", "x".repeat(65), "çay",
                "mysql", "SYS", " Mysql "))
            assertThatThrownBy(() -> DbJdbcUrls.build(spec(db, null), ip, 10)).as(db).isInstanceOf(IllegalArgumentException.class);
        for (String ssl : List.of("require", "prefer", "verify_full", "true"))
            assertThatThrownBy(() -> DbJdbcUrls.build(spec("app", ssl), ip, 10)).as(ssl).isInstanceOf(IllegalArgumentException.class);
        assertThat(DbJdbcUrls.build(spec("my_db-1$", null), ip, 10).url()).endsWith("/my_db-1$");
        assertThat(DbJdbcUrls.build(spec("mysql_app", null), ip, 10).url()).endsWith("/mysql_app");
        assertThat(DbJdbcUrls.isMysqlSystemDatabase("information_schema")).isFalse();
        assertThat(DbJdbcUrls.build(spec("   ", null), ip, 10).url()).endsWith(":3306/");
        DbQueryRunner.QueryResult r = runner.run(spec("a/b", null), "SELECT 1", 10, 10);
        assertThat(r.ok()).isFalse();
        assertThat(r.failureReason()).isEqualTo("DB_DRIVER");
        assertThat(url.get()).isNull();
    }

    // ── Saf kurallar ─────────────────────────────────────────────────────────

    @Test
    void cleanSqlModeTable() {
        assertThat(DbQueryRunner.cleanSqlMode("")).isEqualTo("");
        assertThat(DbQueryRunner.cleanSqlMode("STRICT_TRANS_TABLES")).isEqualTo("STRICT_TRANS_TABLES");
        assertThat(DbQueryRunner.cleanSqlMode(" strict_trans_tables , no_zero_date ")).isEqualTo("STRICT_TRANS_TABLES,NO_ZERO_DATE");
        assertThat(DbQueryRunner.cleanSqlMode("PIPES_AS_CONCAT,ANSI_QUOTES,IGNORE_SPACE,ONLY_FULL_GROUP_BY"))
                .isEqualTo("PIPES_AS_CONCAT,IGNORE_SPACE,ONLY_FULL_GROUP_BY");
        for (String u : List.of("NO_BACKSLASH_ESCAPES", "ANSI_QUOTES", "ANSI", "DB2", "MAXDB", "MSSQL", "ORACLE",
                "POSTGRESQL", "MYSQL323", "MYSQL40"))
            assertThat(DbQueryRunner.cleanSqlMode("STRICT_ALL_TABLES," + u)).as(u).isEqualTo("STRICT_ALL_TABLES");
        assertThat(DbQueryRunner.cleanSqlMode(null)).isNull();
        assertThat(DbQueryRunner.cleanSqlMode("A,,B")).isNull();
        assertThat(DbQueryRunner.cleanSqlMode("A';DROP")).isNull();
        assertThat(DbQueryRunner.cleanSqlMode("A B")).isNull();
        assertThat(DbQueryRunner.cleanSqlMode("X".repeat(2_001))).isNull();
    }

    @Test
    void mariaDbDetection() {
        assertThat(DbQueryRunner.isMariaDb("MariaDB 10.11.6-MariaDB")).isTrue();
        assertThat(DbQueryRunner.isMariaDb("MySQL 5.5.5-10.6.12-mariadb-log")).isTrue();
        assertThat(DbQueryRunner.isMariaDb("MySQL 8.0.36")).isFalse();
        assertThat(DbQueryRunner.isMariaDb(null)).isFalse();
    }

    @Test
    void mysqlPlanShapes() {
        DbQueryRunner.PlanResult mysql = DbQueryRunner.parseMysqlPlan(
                "{\"query_block\":{\"select_id\":1,\"cost_info\":{\"query_cost\":\"1.25\"},"
                        + "\"table\":{\"table_name\":\"t\",\"rows_examined_per_scan\":10,\"rows_produced_per_join\":10}}}");
        assertThat(mysql.ok()).isTrue();
        assertThat(mysql.cost()).isEqualTo(1.25);
        assertThat(mysql.rows()).isEqualTo(10.0);

        DbQueryRunner.PlanResult maria = DbQueryRunner.parseMysqlPlan(
                "{\"query_block\":{\"select_id\":1,\"cost\":0.01,\"nested_loop\":[{\"table\":{\"table_name\":\"t\",\"rows\":42}}]}}");
        assertThat(maria.ok()).isTrue();
        assertThat(maria.cost()).isEqualTo(0.01);
        assertThat(maria.rows()).isEqualTo(42.0);

        DbQueryRunner.PlanResult tree = DbQueryRunner.parseMysqlPlan(
                "{\"query\":\"x\",\"estimated_total_cost\":12.5,\"estimated_rows\":3,\"inputs\":[{\"estimated_rows\":300}]}");
        assertThat(tree.cost()).isEqualTo(12.5);
        assertThat(tree.rows()).isEqualTo(300.0);

        DbQueryRunner.PlanResult union = DbQueryRunner.parseMysqlPlan(
                "{\"query_block\":{\"union_result\":{\"query_specifications\":["
                        + "{\"query_block\":{\"cost_info\":{\"query_cost\":\"2.0\"}}},"
                        + "{\"query_block\":{\"cost_info\":{\"query_cost\":\"3.5\"}}}]}}}");
        assertThat(union.cost()).isEqualTo(5.5);

        assertThat(DbQueryRunner.parseMysqlPlan(null).ok()).isFalse();
        assertThat(DbQueryRunner.parseMysqlPlan("not json").ok()).isFalse();
        assertThat(DbQueryRunner.parseMysqlPlan("[1,2]").ok()).isFalse();
        // MariaDB 10.x: maliyet yok → bilinmiyor (kayıt engellenmez)
        assertThat(DbQueryRunner.parseMysqlPlan("{\"query_block\":{\"select_id\":1,\"table\":{\"rows\":5}}}").ok()).isFalse();
        // Bozuk sayılar maliyet sayılmaz
        assertThat(DbQueryRunner.parseMysqlPlan("{\"query_block\":{\"cost_info\":{\"query_cost\":\"-1\"}}}").cost()).isNull();
        assertThat(DbQueryRunner.parseMysqlPlan("{\"query_block\":{\"cost_info\":{\"query_cost\":\"NaN\"}}}").cost()).isNull();
    }

    @Test
    void planRunsExplainJsonInsideTheReadOnlySession() throws Exception {
        planJson = "{\"query_block\":{\"cost_info\":{\"query_cost\":\"7.5\"},\"table\":{\"rows_produced_per_join\":120}}}";
        DbQueryRunner.PlanResult r = runner.plan(spec("app", null), "SELECT a FROM t;", 10);
        assertThat(r.supported()).isTrue();
        assertThat(r.ok()).isTrue();
        assertThat(r.cost()).isEqualTo(7.5);
        assertThat(r.rows()).isEqualTo(120.0);
        InOrder o = inOrder(setup, conn);
        o.verify(setup).execute("START TRANSACTION READ ONLY");
        o.verify(setup).executeQuery("EXPLAIN FORMAT=JSON /* SiteMonitor */ SELECT a FROM t");
        o.verify(conn).rollback();
        verify(query, never()).executeQuery(anyString());

        planJson = null;
        DbQueryRunner.PlanResult none = runner.plan(spec("app", null), "SELECT a FROM t", 10);
        assertThat(none.supported()).isTrue();
        assertThat(none.ok()).isFalse();
    }

    @Test
    void connectionTestSucceedsWithServerVersionAndUnknownPasswordExpiry() throws Exception {
        runner.privilegeCheck = (c, t) -> new DbAccountPrivileges.Result(true, true, List.of());
        DbQueryRunner.ConnectionTest t = runner.test(spec("app", null), true);
        assertThat(t.ok()).isTrue();
        assertThat(t.serverVersion()).isEqualTo("MySQL 8.0.36");
        assertThat(t.passwordExpiry().state()).isEqualTo(DbPasswordExpiry.UNKNOWN);
        assertThat(t.steps()).extracting(DbConnectionSteps.Step::status)
                .containsExactly("ok", "ok", "ok", "ok", "ok", "ok");
        verify(setup).executeQuery("/* SiteMonitor */ SELECT 1");
    }

    @Test
    void connectionTestUnknownDatabaseIsPlacedOnLogin() throws Exception {
        runner = new DbQueryRunner(ssrf, (u, p) -> {
            throw new SQLException("Unknown database 'nope'", "42000", 1049);
        });
        DbQueryRunner.ConnectionTest t = runner.test(spec("nope", null));
        assertThat(t.ok()).isFalse();
        DbConnectionSteps.Step login = t.steps().stream().filter(s -> s.key().equals(DbConnectionSteps.LOGIN)).findFirst().orElseThrow();
        assertThat(login.status()).isEqualTo(DbConnectionSteps.FAIL);
        assertThat(login.code()).isEqualTo(DbConnectionSteps.DB_NOT_FOUND);
    }

    // ── Soket kilidi ─────────────────────────────────────────────────────────

    @Test
    void pinnedSocketFactoryRules() throws Exception {
        MariaDbPinnedSocketFactory f = new MariaDbPinnedSocketFactory();
        assertThatThrownBy(f::createSocket).isInstanceOf(IOException.class).hasMessageContaining("kilitli IP verilmedi");
        f.setPinned("db.example");
        assertThat(f.pinned()).isNull();
        assertThatThrownBy(f::createSocket).isInstanceOf(IOException.class).hasMessageContaining("geçersiz");
        f.setPinned("  ");
        assertThat(f.pinned()).isNull();
        f.setPinned(" 10.0.0.5 ");
        assertThat(f.pinned()).isEqualTo(InetAddress.getByName("10.0.0.5"));
        f.setPinned("fd00::5");
        assertThat(f.pinned()).isEqualTo(InetAddress.getByName("fd00::5"));

        f.setPinned("127.0.0.1");
        try (Socket s = f.createSocket()) {
            assertThatThrownBy(() -> s.connect(new InetSocketAddress("127.0.0.1", 0), 1_000))
                    .isInstanceOf(IOException.class).hasMessageContaining("port");
            assertThatThrownBy(() -> s.connect(new SocketAddress() {}, 1_000))
                    .isInstanceOf(IOException.class).hasMessageContaining("adres");
        }
    }

    @Test
    void pinnedSocketIgnoresTheTargetHostAndReachesOnlyThePinnedIp() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            MariaDbPinnedSocketFactory f = new MariaDbPinnedSocketFactory();
            f.setPinned("127.0.0.1");
            // Çözümlenmemiş başka bir ad: soket yine kilitli IP'ye gider
            try (Socket s = f.createSocket("evil.example", server.getLocalPort()); Socket accepted = server.accept()) {
                assertThat(s.isConnected()).isTrue();
                assertThat(s.getInetAddress()).isEqualTo(InetAddress.getLoopbackAddress());
                assertThat(accepted.getInetAddress().isLoopbackAddress()).isTrue();
            }
        }
    }

    @Test
    void realDriverSocketHelperUsesThePinnedIp() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            Properties p = new Properties();
            p.setProperty("socketFactory", MariaDbPinnedSocketFactory.class.getName());
            p.setProperty(MariaDbPinnedSocketFactory.ARG, "127.0.0.1");
            p.setProperty("sslMode", "disable");
            p.setProperty("connectTimeout", "3000");
            // 192.0.2.1 (TEST-NET-1) yönlendirilemez; sürücü gerçekten oraya gitseydi zaman aşımına düşerdi
            Configuration c = Configuration.parse("jdbc:mariadb://192.0.2.1:" + port + "/app", p);
            try (Socket s = ConnectionHelper.connectSocket(c, HostAddress.from("192.0.2.1", port));
                 Socket accepted = server.accept()) {
                assertThat(s).isInstanceOf(MariaDbPinnedSocketFactory.PinnedSocket.class);
                assertThat(s.isConnected()).isTrue();
                assertThat(s.getInetAddress()).isEqualTo(InetAddress.getLoopbackAddress());
                assertThat(accepted.getInetAddress().isLoopbackAddress()).isTrue();
            }
            // Kilitli IP verilmezse sürücü bağlanamaz (serbest bağlantıya düşmez)
            Properties noPin = new Properties();
            noPin.setProperty("socketFactory", MariaDbPinnedSocketFactory.class.getName());
            noPin.setProperty("sslMode", "disable");
            Configuration c2 = Configuration.parse("jdbc:mariadb://127.0.0.1:" + port + "/app", noPin);
            assertThatThrownBy(() -> ConnectionHelper.connectSocket(c2, HostAddress.from("127.0.0.1", port)))
                    .isInstanceOfAny(SQLException.class, java.io.IOException.class);
        }
    }

    // ── TLS eklentisi ────────────────────────────────────────────────────────

    @Test
    void tlsPluginRules() throws Exception {
        MariaDbTlsPlugin p = new MariaDbTlsPlugin();
        assertThat(p.type()).isEqualTo(MariaDbTlsPlugin.TYPE);
        assertThatThrownBy(() -> MariaDbTlsPlugin.trustManager(SslMode.VERIFY_FULL, " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(MariaDbTlsPlugin.trustManager(SslMode.VERIFY_FULL, "db.example")).isInstanceOf(DbTrustManager.class);
        assertThat(MariaDbTlsPlugin.trustManager(SslMode.VERIFY_CA, "db.example")).isNotNull()
                .isNotInstanceOf(DbTrustManager.class);
        assertThat(p.getKeyManager(null, null)).isNull();
        SSLSession session = mock(SSLSession.class);
        assertThatThrownBy(() -> p.verify(" ", session, 1L)).isInstanceOf(SSLException.class);
        assertThatThrownBy(() -> p.verify("db.example", null, 1L)).isInstanceOf(SSLException.class);
        when(session.getPeerCertificates()).thenThrow(new javax.net.ssl.SSLPeerUnverifiedException("yok"));
        assertThatThrownBy(() -> p.verify("db.example", session, 1L)).isInstanceOf(SSLException.class);
        SSLSession empty = mock(SSLSession.class);
        when(empty.getPeerCertificates()).thenReturn(new java.security.cert.Certificate[0]);
        assertThatThrownBy(() -> p.verify("db.example", empty, 1L)).isInstanceOf(SSLException.class);
    }

    // ── Hata sınıflandırma + adımlar ─────────────────────────────────────────

    @Test
    void mysqlErrorClassification() {
        assertThat(cls(new SQLException("Access denied for user", "28000", 1045), DbQueryErrors.Phase.CONNECT))
                .isEqualTo(DbQueryErrors.DB_AUTH);
        assertThat(cls(new SQLException("Access denied to database", "42000", 1044), DbQueryErrors.Phase.CONNECT))
                .isEqualTo(DbQueryErrors.DB_AUTH);
        assertThat(cls(new SQLException("Host is not allowed", "HY000", 1130), DbQueryErrors.Phase.CONNECT))
                .isEqualTo(DbQueryErrors.DB_AUTH);
        assertThat(cls(new SQLException("Query execution was interrupted, maximum statement execution time exceeded",
                "HY000", 3024), DbQueryErrors.Phase.QUERY)).isEqualTo(DbQueryErrors.DB_TIMEOUT);
        assertThat(cls(new SQLException("Query execution was interrupted (max_statement_time exceeded)", "70100", 1969),
                DbQueryErrors.Phase.QUERY)).isEqualTo(DbQueryErrors.DB_TIMEOUT);
        assertThat(cls(new SQLException("Lock wait timeout exceeded", "HY000", 1205), DbQueryErrors.Phase.QUERY))
                .isEqualTo(DbQueryErrors.DB_TIMEOUT);
        assertThat(cls(new SQLException("Communications link failure", "08S01", 0), DbQueryErrors.Phase.CONNECT))
                .isEqualTo(DbQueryErrors.DB_UNREACHABLE);
        assertThat(cls(new SQLException("You have an error in your SQL syntax", "42000", 1064), DbQueryErrors.Phase.QUERY))
                .isEqualTo(DbQueryErrors.DB_SQL_ERROR);
        assertThat(cls(new SQLException("Unknown column 'x'", "42S22", 1054), DbQueryErrors.Phase.QUERY))
                .isEqualTo(DbQueryErrors.DB_SQL_ERROR);
    }

    private static String cls(SQLException e, DbQueryErrors.Phase phase) {
        return DbQueryErrors.classify(e, phase, false, DbType.MYSQL);
    }

    @Test
    void loginFailurePlacement() {
        assertThat(DbConnectionSteps.loginFailure(new SQLException("Unknown database 'x'", "42000", 1049),
                DbQueryErrors.DB_SQL_ERROR)).isEqualTo(new DbConnectionSteps.Placement(DbConnectionSteps.LOGIN,
                DbConnectionSteps.DB_NOT_FOUND));
        assertThat(DbConnectionSteps.loginFailure(new SQLException("Access denied for user", "28000", 1045),
                DbQueryErrors.DB_AUTH).code()).isEqualTo(DbQueryErrors.DB_AUTH);
        assertThat(DbConnectionSteps.loginFailure(new SQLException("TLS failure",
                "08000", 0, new SSLException("PKIX path building failed")), DbQueryErrors.DB_UNREACHABLE).step())
                .isEqualTo(DbConnectionSteps.TLS);
    }

    @Test
    void tlsOutcomePerMode() {
        DbConnectionSteps.Step full = DbConnectionSteps.tlsOutcome(spec("app", null));
        assertThat(full.status()).isEqualTo(DbConnectionSteps.OK);
        assertThat(DbConnectionSteps.tlsOutcome(spec("app", "verify-ca")).status()).isEqualTo(DbConnectionSteps.OK);
        DbConnectionSteps.Step trust = DbConnectionSteps.tlsOutcome(spec("app", "trust"));
        assertThat(trust.status()).isEqualTo(DbConnectionSteps.WARN);
        assertThat(trust.code()).isEqualTo(DbConnectionProfileService.SEC_SSL_NOT_VERIFIED);
        DbConnectionSteps.Step off = DbConnectionSteps.tlsOutcome(spec("app", "disable"));
        assertThat(off.status()).isEqualTo(DbConnectionSteps.WARN);
        assertThat(off.code()).isEqualTo(DbConnectionProfileService.SEC_SSL_DISABLED);
    }

    @Test
    void passwordExpiryIsUnknownWithoutAnyStatement() {
        Connection c = mock(Connection.class);
        assertThat(DbPasswordExpiry.read(c, DbType.MYSQL, LocalDate.of(2026, 12, 25)))
                .isEqualTo(DbPasswordExpiry.Result.UNKNOWN_RESULT);
        verifyNoInteractions(c);
    }

    @Test
    void typeAliasAndRowLimitFix() {
        assertThat(DbType.parse("mariadb")).isEqualTo(DbType.MYSQL);
        assertThat(DbType.parse("MySQL")).isEqualTo(DbType.MYSQL);
        assertThat(DbType.MYSQL.defaultPort()).isEqualTo(3306);
        DbQuerySqlFix.Result r = DbQuerySqlFix.fixes("SELECT a FROM t", DbType.MYSQL, 1000);
        DbQuerySqlFix.Fix fix = r.fixes().stream().filter(x -> x.code().equals("ADD_ROW_LIMIT")).findFirst().orElseThrow();
        assertThat(fix.sql()).endsWith(" LIMIT 1000");
        assertThat(DbQuerySqlGuard.check(fix.sql(), DbType.MYSQL).ok()).isTrue();
    }
}
