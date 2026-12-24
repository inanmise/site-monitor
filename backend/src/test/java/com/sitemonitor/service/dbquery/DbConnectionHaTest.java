package com.sitemonitor.service.dbquery;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V-A okuma kopyası / yüksek erişilebilirlik: ek sunucu listesinin okunması (gevşek + sıkı), PostgreSQL çok adresli URL +
 * {@code targetServerType} + verify-full'da ad → IP eşlemeli soket kilidi, Oracle devretme listesi, MSSQL okuma niyeti ve
 * çok alt ağlı devretme anahtarları. Her ek adres DOĞRULANMIŞ IP'dir; eşlemede olmayan ada asla bağlanılmaz.
 */
class DbConnectionHaTest {

    private static DbConnectionSpec pg(String ssl, DbConnectionHa ha) {
        return new DbConnectionSpec(DbType.POSTGRESQL, "pg1.internal", 5432, "app", null, null, "u", "p", ssl,
                false, false, 1_000, null, false, ha);
    }

    @Test
    @DisplayName("ek sunucu listesi: gevşek okuma bozuk parçayı atlar (≤ 4); sıkı okuma hatayı söyler; biçim geri döner")
    void parseExtraHosts() {
        List<DbConnectionHa.HostPort> l = DbConnectionHa.parseLenient("pg2.internal:5433, [::1]:6000, bad host, pg4", 5432);
        assertThat(l).extracting(DbConnectionHa.HostPort::toString)
                .containsExactly("pg2.internal:5433", "[::1]:6000", "pg4:5432");
        assertThat(DbConnectionHa.parseLenient("a,b,c,d,e,f", 1)).hasSize(DbConnectionHa.MAX_EXTRA_HOSTS);
        assertThat(DbConnectionHa.format(l)).isEqualTo("pg2.internal:5433,[::1]:6000,pg4:5432");
        assertThat(DbConnectionHa.format(List.of())).isNull();

        assertThat(DbConnectionHa.parseStrict("PG2.Internal:5433", 5432).get(0).host()).isEqualTo("pg2.internal");
        assertThatThrownBy(() -> DbConnectionHa.parseStrict("a,b,c,d,e", 1)).hasMessage("too_many");
        assertThatThrownBy(() -> DbConnectionHa.parseStrict("a,,b", 1)).hasMessage("empty");
        assertThatThrownBy(() -> DbConnectionHa.parseStrict("host:99999", 1)).hasMessageStartingWith("invalid:");
        assertThatThrownBy(() -> DbConnectionHa.parseStrict("fe80::1:5432", 1)).as("köşeli parantezsiz IPv6")
                .hasMessageStartingWith("invalid:");
        assertThatThrownBy(() -> DbConnectionHa.parseStrict("evil/host", 1)).hasMessageStartingWith("invalid:");
        assertThat(DbConnectionHa.parseStrict("  ", 1)).isEmpty();
    }

    @Test
    @DisplayName("hedef sunucu türü: yalnız bilinen dört değer (büyük/küçük harf serbest); MSSQL okuma niyeti null = açık")
    void targetTypeAndIntent() {
        assertThat(new DbConnectionHa(List.of(), "PREFERSECONDARY", null, false).effectiveTargetServerType())
                .isEqualTo("preferSecondary");
        assertThat(new DbConnectionHa(List.of(), "master", null, false).effectiveTargetServerType()).isNull();
        assertThat(new DbConnectionHa(List.of(), null, null, false).readOnlyIntent()).isTrue();
        assertThat(new DbConnectionHa(List.of(), null, false, false).readOnlyIntent()).isFalse();
    }

    @Test
    @DisplayName("PostgreSQL ek sunucular: kilitsiz kiplerde URL'de doğrulanmış IP'ler + targetServerType")
    void postgresMultiHostWithIps() throws Exception {
        DbConnectionHa ha = new DbConnectionHa(List.of(new DbConnectionHa.HostPort("pg2.internal", 5433)), "secondary", null, false);
        DbJdbcUrls.Target t = DbJdbcUrls.build(pg("require", ha), InetAddress.getByName("10.0.0.1"),
                List.of(new DbJdbcUrls.Extra(new DbConnectionHa.HostPort("pg2.internal", 5433), InetAddress.getByName("10.0.0.2"))), 10);
        assertThat(t.url()).isEqualTo("jdbc:postgresql://10.0.0.1:5432,10.0.0.2:5433/app");
        assertThat(t.props().getProperty("targetServerType")).isEqualTo("secondary");
        assertThat(t.props().getProperty("socketFactory")).isNull();
        // ek sunucusuz tanım bugünkü URL'nin aynısı, hedef türü yok
        DbJdbcUrls.Target plain = DbJdbcUrls.build(pg("require", DbConnectionHa.NONE), InetAddress.getByName("10.0.0.1"), 10);
        assertThat(plain.url()).isEqualTo("jdbc:postgresql://10.0.0.1:5432/app");
        assertThat(plain.props().getProperty("targetServerType")).isNull();
    }

    @Test
    @DisplayName("PostgreSQL verify-full + ek sunucu: URL'de adlar, soket fabrikası ad → IP eşlemesiyle; sürücü fabrikayı kurar")
    void postgresVerifyFullMapsEveryHost() throws Exception {
        DbConnectionHa ha = new DbConnectionHa(List.of(new DbConnectionHa.HostPort("pg2.internal", 5433)), "primary", null, false);
        DbJdbcUrls.Target t = DbJdbcUrls.build(pg("verify-full", ha), InetAddress.getByName("10.0.0.1"),
                List.of(new DbJdbcUrls.Extra(new DbConnectionHa.HostPort("pg2.internal", 5433), InetAddress.getByName("10.0.0.2"))), 10);
        assertThat(t.url()).isEqualTo("jdbc:postgresql://pg1.internal:5432,pg2.internal:5433/app");
        assertThat(t.props().getProperty(PinnedAddressSocketFactory.ARG)).isEqualTo("pg1.internal=10.0.0.1,pg2.internal=10.0.0.2");
        PinnedAddressSocketFactory f = (PinnedAddressSocketFactory) org.postgresql.core.SocketFactoryFactory.getSocketFactory(t.props());
        assertThat(f.pinnedFor("pg1.internal")).isEqualTo(InetAddress.getByName("10.0.0.1"));
        assertThat(f.pinnedFor("PG2.INTERNAL")).isEqualTo(InetAddress.getByName("10.0.0.2"));
        assertThatThrownBy(() -> f.pinnedFor("evil.example")).isInstanceOf(IOException.class);
    }

    @Test
    @DisplayName("eşlemeli soket: her ad yalnız kendi IP'sine gider; eşlemede olmayan ada / adrese bağlanmaz; sınır 5")
    void pinnedMapConnects() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Properties p = new Properties();
            p.setProperty(PinnedAddressSocketFactory.ARG, "pg1.internal=127.0.0.1,pg2.internal=192.0.2.10");
            PinnedAddressSocketFactory f = new PinnedAddressSocketFactory(p);
            try (Socket s = f.createSocket()) {
                s.connect(InetSocketAddress.createUnresolved("pg1.internal", port), 2_000);
                assertThat(s.getInetAddress().getHostAddress()).isEqualTo("127.0.0.1");
            }
            try (Socket s = f.createSocket()) {
                assertThatThrownBy(() -> s.connect(InetSocketAddress.createUnresolved("other.internal", port), 2_000))
                        .isInstanceOf(IOException.class);
            }
            assertThatThrownBy(() -> f.createSocket(InetAddress.getByName("192.0.2.99"), port)).isInstanceOf(IOException.class);
            try (Socket s = f.createSocket(InetAddress.getByName("127.0.0.1"), port)) {
                assertThat(s.getInetAddress().getHostAddress()).isEqualTo("127.0.0.1");
            }
        }
        Properties tooMany = new Properties();
        tooMany.setProperty(PinnedAddressSocketFactory.ARG, "a=10.0.0.1,b=10.0.0.2,c=10.0.0.3,d=10.0.0.4,e=10.0.0.5,f=10.0.0.6");
        assertThatThrownBy(() -> new PinnedAddressSocketFactory(tooMany)).isInstanceOf(IllegalArgumentException.class);
        Properties notLiteral = new Properties();
        notLiteral.setProperty(PinnedAddressSocketFactory.ARG, "a=localhost");
        assertThatThrownBy(() -> new PinnedAddressSocketFactory(notLiteral)).isInstanceOf(IllegalArgumentException.class);
        Properties broken = new Properties();
        broken.setProperty(PinnedAddressSocketFactory.ARG, "a=10.0.0.1,=10.0.0.2");
        assertThatThrownBy(() -> new PinnedAddressSocketFactory(broken)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Oracle devretme listesi: servis kipinde ADDRESS_LIST FAILOVER=on, IP literalleri; SID / TCPS ile reddedilir")
    void oracleFailoverList() throws Exception {
        DbConnectionHa ha = new DbConnectionHa(List.of(new DbConnectionHa.HostPort("ora2", 1522)), null, null, false);
        List<DbJdbcUrls.Extra> extra = List.of(new DbJdbcUrls.Extra(new DbConnectionHa.HostPort("ora2", 1522),
                InetAddress.getByName("10.0.0.20")));
        DbConnectionSpec svc = new DbConnectionSpec(DbType.ORACLE, "ora1", 1521, "ORCLPDB", "SERVICE", null, "u", "p", null,
                false, false, 5_000, null, false, ha);
        DbJdbcUrls.Target t = DbJdbcUrls.build(svc, InetAddress.getByName("10.0.0.10"), extra, 10);
        assertThat(t.url()).contains("(ADDRESS_LIST=(FAILOVER=on)(LOAD_BALANCE=off)(ADDRESS=(PROTOCOL=TCP)(HOST=10.0.0.10)(PORT=1521))"
                + "(ADDRESS=(PROTOCOL=TCP)(HOST=10.0.0.20)(PORT=1522)))").contains("(SERVICE_NAME=ORCLPDB)")
                .doesNotContain("ora2");
        DbConnectionSpec sid = new DbConnectionSpec(DbType.ORACLE, "ora1", 1521, "ORCL", "SID", null, "u", "p", null,
                false, false, 5_000, null, false, ha);
        assertThatThrownBy(() -> DbJdbcUrls.build(sid, InetAddress.getByName("10.0.0.10"), extra, 10))
                .isInstanceOf(IllegalArgumentException.class);
        // ek sunucusuz: bugünkü tek adres
        DbJdbcUrls.Target one = DbJdbcUrls.build(svc, InetAddress.getByName("10.0.0.10"), List.of(), 10);
        assertThat(one.url()).doesNotContain("ADDRESS_LIST");
    }

    @Test
    @DisplayName("inceleme 2026-12-24: Oracle devretme listesinde bağlanma süresi adres başına bölünür, yeniden deneme kapalı; "
            + "tek adreste bugünkü süre")
    void oracleFailoverConnectTimeoutIsSplit() throws Exception {
        List<DbJdbcUrls.Extra> four = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++)
            four.add(new DbJdbcUrls.Extra(new DbConnectionHa.HostPort("ora" + (i + 2), 1521),
                    InetAddress.getByName("10.0.0." + (21 + i))));
        DbConnectionHa ha = new DbConnectionHa(four.stream().map(DbJdbcUrls.Extra::hostPort).toList(), null, null, false);
        DbConnectionSpec svc = new DbConnectionSpec(DbType.ORACLE, "ora1", 1521, "ORCLPDB", "SERVICE", null, "u", "p", null,
                false, false, 20_000, null, false, ha);
        // 5 adres × 20 sn değil: toplam 20 sn / 5 = 4 sn adres başına
        DbJdbcUrls.Target t = DbJdbcUrls.build(svc, InetAddress.getByName("10.0.0.10"), four, 10);
        assertThat(t.url()).startsWith("jdbc:oracle:thin:@(DESCRIPTION=(CONNECT_TIMEOUT=4)(RETRY_COUNT=0)(ADDRESS_LIST=");
        assertThat(t.props().getProperty("oracle.net.CONNECT_TIMEOUT")).isEqualTo("4000");

        // kısa toplam süre: alt sınır 2 sn adres başına
        DbConnectionSpec quick = new DbConnectionSpec(DbType.ORACLE, "ora1", 1521, "ORCLPDB", "SERVICE", null, "u", "p",
                null, false, false, 5_000, null, false, ha);
        DbJdbcUrls.Target q = DbJdbcUrls.build(quick, InetAddress.getByName("10.0.0.10"), four, 10);
        assertThat(q.url()).contains("(CONNECT_TIMEOUT=2)(RETRY_COUNT=0)");
        assertThat(q.props().getProperty("oracle.net.CONNECT_TIMEOUT")).isEqualTo("2000");

        // tek adres: süre bölünmez, RETRY_COUNT eklenmez (bugünkü URL)
        DbJdbcUrls.Target one = DbJdbcUrls.build(svc, InetAddress.getByName("10.0.0.10"), List.of(), 10);
        assertThat(one.url()).startsWith("jdbc:oracle:thin:@(DESCRIPTION=(CONNECT_TIMEOUT=20)(ADDRESS=").doesNotContain("RETRY_COUNT");
        assertThat(one.props().getProperty("oracle.net.CONNECT_TIMEOUT")).isEqualTo("20000");

        assertThat(DbJdbcUrls.oraclePerAddressConnectMs(10_000, 1)).isEqualTo(10_000);
        assertThat(DbJdbcUrls.oraclePerAddressConnectMs(10_000, 2)).isEqualTo(5_000);
        assertThat(DbJdbcUrls.oraclePerAddressConnectMs(1_000, 3)).isEqualTo(1_000);   // toplamdan fazla değil
    }

    @Test
    @DisplayName("MSSQL: okuma niyeti varsayılan açık (bugünkü davranış), kapatılabilir; çok alt ağlı devretme anahtarı")
    void mssqlFlags() throws Exception {
        DbConnectionSpec def = new DbConnectionSpec(DbType.MSSQL, "sql1", 1433, "orders", null, null, "u", "p", null,
                true, true, 5_000, null, false, DbConnectionHa.NONE);
        DbJdbcUrls.Target a = DbJdbcUrls.build(def, InetAddress.getByName("10.0.0.30"), 10);
        assertThat(a.props().getProperty("applicationIntent")).isEqualTo("ReadOnly");
        assertThat(a.props().getProperty("multiSubnetFailover")).isNull();
        DbConnectionSpec ha = new DbConnectionSpec(DbType.MSSQL, "sql1", 1433, "orders", null, null, "u", "p", null,
                true, true, 5_000, null, false, new DbConnectionHa(List.of(), null, false, true));
        DbJdbcUrls.Target b = DbJdbcUrls.build(ha, InetAddress.getByName("10.0.0.30"), 10);
        assertThat(b.props().getProperty("applicationIntent")).isNull();
        assertThat(b.props().getProperty("multiSubnetFailover")).isEqualTo("true");
        assertThat(b.props().getProperty("serverName")).as("adres yine doğrulanmış IP").isEqualTo("10.0.0.30");
    }
}
