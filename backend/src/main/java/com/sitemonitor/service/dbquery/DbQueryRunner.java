package com.sitemonitor.service.dbquery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.service.SsrfGuard;
import com.sitemonitor.util.Msg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * JDBC çalıştırıcı (sözleşme §2b, §2c): bağlantı alanlardan kurulur (URL kullanıcıdan alınmaz), salt-okur oturum, zaman aşımı,
 * satır sınırı, iptal bekçisi, her durumda rollback + kapat. Havuz YOK. Asla fırlatmaz (hata {@code ok=false} + kod).
 *
 * <p>Katmanlar: (1) ana makine {@link SsrfGuard} ile doğrulanır, doğrulanan IP'ye bağlanılır; (2) sürücü özellikleri
 * ({@link DbJdbcUrls}) bağlantı / okuma zaman aşımı ve salt-okur niyet taşır; (3) oturum SİSTEMİN ifadeleriyle salt-okur
 * kurulur — PostgreSQL {@code SET TRANSACTION READ ONLY} + {@code SET LOCAL statement_timeout / lock_timeout} +
 * {@code standard_conforming_strings = on} (güvenlik denetimi düz metni böyle okur); MSSQL {@code READ UNCOMMITTED},
 * {@code SET LOCK_TIMEOUT 2000}, {@code SET DEADLOCK_PRIORITY LOW}; Oracle {@code SET TRANSACTION READ ONLY};
 * (4) ifade ileri-yalnız + salt-okur, JDBC kaçış işleme KAPALI, {@code setQueryTimeout}, {@code setMaxRows(max + 1)};
 * (5) bekçi: zaman aşımı + {@value #CANCEL_GRACE_SECONDS} sn'de {@code cancel}, + {@value #ABORT_GRACE_SECONDS} sn'de
 * {@code abort}; (6) en çok {@value #MAX_COLUMNS} kolon, hücre ≤ {@value #MAX_CELL_CHARS} karakter, toplam bellek bütçesi
 * {@value #MEMORY_BUDGET_CHARS} karakter (aşılınca satırlar sayılır ama saklanmaz).
 *
 * <p>Hata metni maskelenir (parola, kullanıcı adı, {@code password=}) ve ≤ 500 karakterdir. Sorgu hatalarında ayrıca
 * VERİ temizlenir (bağımsız inceleme Y1): sürücü iletisinin yalnız ilk satırı, PostgreSQL {@code DETAIL / HINT / Where /
 * Position} satırları atılır, kullanıcının SQL'inde geçmeyen her tırnaklı parça {@code …} olur (ör. {@code CAST((SELECT
 * gizli) AS integer)} değeri hata metnine taşınamaz), ≤ {@value DbQueryErrors#MAX_QUERY_ERROR_CHARS} karakter; SQLSTATE
 * korunur.
 *
 * <p>PostgreSQL {@code verify-full}: sertifika ana makine ADIYLA doğrulanır ama soket {@link PinnedAddressSocketFactory} ile
 * SSRF'den geçmiş IP'ye kilitlenir — sürücü adı yeniden çözse de başka adrese gidemez (DNS yeniden bağlama, inceleme O2).
 *
 * <p><b>Bilinen sınır (inceleme O4 / O5):</b> salt-okur oturum ve güvenlik denetimi, hesabın EXECUTE edebildiği bir
 * fonksiyonun kendi (otonom) işlemiyle yazmasını ya da sayısal ölçümün dar bir veri kanalı olarak kullanılmasını tümüyle
 * engelleyemez. İzleme hesabı EN AZ AYRICALIKLI, EXECUTE yetkisi OLMAYAN salt-okur bir hesap OLMALIDIR.
 */
@Service
public class DbQueryRunner {

    private static final Logger log = LoggerFactory.getLogger(DbQueryRunner.class);

    static final int MAX_COLUMNS = 100, MAX_CELL_CHARS = 4_000;
    static final long MEMORY_BUDGET_CHARS = 8_000_000L;
    static final long CANCEL_GRACE_SECONDS = 5, ABORT_GRACE_SECONDS = 15;
    static final long BINARY_COUNT_CAP = 16L << 20;
    static final int TEST_TIMEOUT_SECONDS = 10, SETUP_TIMEOUT_SECONDS = 10;
    static final int MAX_PLAN_CHARS = 4_000_000;
    /**
     * Sürücüye özgü saat dilimli tür kodları (r177): Oracle TIMESTAMP WITH (LOCAL) TIME ZONE, MSSQL datetimeoffset. Hücre
     * METNİ sürücünün metni olarak kalır (r177 öncesiyle aynı — metin kuralları / mail satırları değişmesin, ikinci tur
     * D-6); tazelik kuralı için an ayrıca okunur ({@link QueryResult#instants}).
     */
    static final int ORACLE_TIMESTAMPTZ = -101, ORACLE_TIMESTAMPLTZ = -102, MSSQL_DATETIMEOFFSET = -155;

    /** Bağlanıcı tohumu — üretimde {@link DriverManager} sürücüsü, testlerde sahte. */
    @FunctionalInterface
    interface Connector {
        Connection connect(String url, Properties props) throws SQLException;

        /**
         * Kurulmuş hedefe bağlanır. Varsayılan: URL + özellikler; üretim bağlanıcısı Oracle TCPS'i sürücünün bağlantı
         * kurucusuyla açar ({@link #oracleTcpsConnect}).
         */
        default Connection connect(DbJdbcUrls.Target target) throws SQLException {
            return connect(target.url(), target.props());
        }
    }

    /** Üretim bağlanıcısı: düz hedef {@link #driverConnect}; Oracle TCPS {@link #oracleTcpsConnect}. */
    static final Connector PRODUCTION = new Connector() {
        @Override
        public Connection connect(String url, Properties props) throws SQLException {
            return driverConnect(url, props);
        }

        @Override
        public Connection connect(DbJdbcUrls.Target target) throws SQLException {
            if (target.tcps() != null) return oracleTcpsConnect(target);
            return driverConnect(target.url(), target.props());
        }
    };

    /** Sürücü bulunamadı / bağlantıyı kabul etmedi — SQL hatası değil (sınıflandırma DB_DRIVER). */
    static final class DriverUnavailableException extends RuntimeException {
        DriverUnavailableException(String m) { super(m); }
    }

    /** Bağlantı tanımı geçersiz (ad, port, ssl kipi) — sınıflandırma DB_DRIVER. */
    static final class InvalidSpecException extends RuntimeException {
        InvalidSpecException(String m) { super(m); }
    }

    private static final ScheduledExecutorService WATCHDOG = watchdog();
    private static final ExecutorService ABORTER =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("dbquery-abort-", 0).factory());
    private static final ObjectMapper JSON = new ObjectMapper();

    /** @param type JDBC tür adı (VARCHAR, NUMERIC, TIMESTAMP …). */
    public record Column(String name, String type) {}

    /**
     * Veritabanı saati (r177, tazelik kuralı): çalıştırma başında aynı oturumda okunan an ({@code now}) ve oturumun /
     * sunucunun saat dilimi farkı ({@code offset} — dilimsiz zaman damgaları bununla yorumlanır). PostgreSQL {@code now()} +
     * oturum dilimi (pgjdbc oturum dilimini SiteMonitor'ün JVM dilimine ayarlar), MSSQL {@code SYSUTCDATETIME()} +
     * {@code SYSDATETIMEOFFSET()} farkı (sunucu yerel saati, {@code GETDATE()} ile aynı), Oracle {@code SYSTIMESTAMP} (sunucu
     * işletim sistemi dilimi, {@code SYSDATE} ile aynı).
     */
    public record DbClock(java.time.Instant now, java.time.ZoneOffset offset) {}

    /**
     * Çalıştırma seçenekleri (r177).
     *
     * @param discardColumns değeri hiç OKUNMAYACAK kolonlar (küçük harf) — maskeli olup hiçbir kuralın kullanmadığı kolonlar
     * @param dbClock        veritabanı saatini de oku (yalnız tazelik kuralı varsa — çalıştırma başına tek ek sorgu)
     * @param refuseWritable önce hesap yetkisini denetle; yazabilen / yönetici hesapsa kullanıcının sorgusu ÇALIŞMAZ
     *                       ({@value DbQueryErrors#DB_ACCOUNT_WRITABLE}); denetim okunamazsa engellemez
     */
    public record RunOptions(Set<String> discardColumns, boolean dbClock, boolean refuseWritable,
                             boolean readPasswordExpiry, DbQueryPlaceholders.Values placeholders,
                             java.time.ZoneId zone) {
        public static final RunOptions DEFAULT = new RunOptions(Set.of(), false, false, false);

        public RunOptions {
            discardColumns = discardColumns == null ? Set.of() : discardColumns;
        }

        /** V-A biçimi (zaman yer tutucusu değeri verilmez — sorguda yer tutucu varsa çalıştırma anında çözülür). */
        public RunOptions(Set<String> discardColumns, boolean dbClock, boolean refuseWritable, boolean readPasswordExpiry) {
            this(discardColumns, dbClock, refuseWritable, readPasswordExpiry, null, null);
        }

        /** V-C: aynı seçenekler + zaman yer tutucularının değerleri (yalnız sorguda yer tutucu varken kullanılır). */
        public RunOptions withPlaceholders(DbQueryPlaceholders.Values values, java.time.ZoneId zoneId) {
            return new RunOptions(discardColumns, dbClock, refuseWritable, readPasswordExpiry, values, zoneId);
        }

        /** r177 biçimi (parola süresi okunmaz). */
        public RunOptions(Set<String> discardColumns, boolean dbClock, boolean refuseWritable) {
            this(discardColumns, dbClock, refuseWritable, false);
        }
    }

    /**
     * @param rows             okunan satırlar (≤ maxRows; hücre: sayı → BigDecimal, mantıksal → Boolean, diğer → String
     *                         (tarih / saat ISO-8601), ikili → "&lt;binary N bytes&gt;", null); hücre ≤ 4000 karakter
     * @param rowCount         okunan satır sayısı (≤ maxRows)
     * @param rowCountCapped   sorgu maxRows'tan fazla satır döndürdü ("≥ rowCount")
     * @param valuesTruncated  bellek bütçesi doldu: sayılan ama saklanmayan satır var / hücre kısaltıldı / 100'den çok kolon
     * @param failureReason    DB_UNREACHABLE | DB_DNS | DB_TIMEOUT | DB_AUTH | DB_SQL_ERROR | DB_DRIVER | DB_BLOCKED | null
     * @param error            maskeli kısa hata metni (≤ 500) ya da null
     */
    /**
     * @param instants saat dilimli zaman damgası kolonlarının ANLARI (kolon sırası → satır başına epoch ms, değer yoksa
     *                 null; r177 ikinci tur O-1): PostgreSQL {@code timestamptz}, MSSQL {@code datetimeoffset}, Oracle
     *                 {@code TIMESTAMP WITH (LOCAL) TIME ZONE}. Hücre metni bundan bağımsızdır. Diğer kolonlarda yok.
     */
    public record QueryResult(boolean ok, long durationMs, int rowCount, boolean rowCountCapped, List<Column> columns,
                              List<List<Object>> rows, boolean valuesTruncated, String error, String failureReason,
                              String serverVersion, DbClock dbClock, DbAccountPrivileges.Result privileges,
                              java.util.Map<Integer, List<Long>> instants, DbPasswordExpiry.Result passwordExpiry) {
        public QueryResult {
            instants = instants == null ? java.util.Map.of() : instants;
        }

        /** r177 ikinci tur biçimi (parola süresi okunmadı — V-A öncesi). */
        public QueryResult(boolean ok, long durationMs, int rowCount, boolean rowCountCapped, List<Column> columns,
                           List<List<Object>> rows, boolean valuesTruncated, String error, String failureReason,
                           String serverVersion, DbClock dbClock, DbAccountPrivileges.Result privileges,
                           java.util.Map<Integer, List<Long>> instants) {
            this(ok, durationMs, rowCount, rowCountCapped, columns, rows, valuesTruncated, error, failureReason,
                    serverVersion, dbClock, privileges, instants, null);
        }

        /** Eski on alanlı biçim (veritabanı saati ve yetki denetimi yok). */
        public QueryResult(boolean ok, long durationMs, int rowCount, boolean rowCountCapped, List<Column> columns,
                           List<List<Object>> rows, boolean valuesTruncated, String error, String failureReason,
                           String serverVersion) {
            this(ok, durationMs, rowCount, rowCountCapped, columns, rows, valuesTruncated, error, failureReason,
                    serverVersion, null, null, null, null);
        }

        /** r177 ilk tur biçimi (an kanalı yok). */
        public QueryResult(boolean ok, long durationMs, int rowCount, boolean rowCountCapped, List<Column> columns,
                           List<List<Object>> rows, boolean valuesTruncated, String error, String failureReason,
                           String serverVersion, DbClock dbClock, DbAccountPrivileges.Result privileges) {
            this(ok, durationMs, rowCount, rowCountCapped, columns, rows, valuesTruncated, error, failureReason,
                    serverVersion, dbClock, privileges, null, null);
        }
    }

    /**
     * @param privileges hesap yetki denetimi (r177; istenmediyse {@link DbAccountPrivileges.Result#NOT_CHECKED})
     * @param steps      adım adım teşhis (2026-11-05, dbq2 A3 — {@link DbConnectionSteps}); deneme çalıştırıcıya hiç
     *                   ulaşmadıysa null (API altı adımı {@code skip} yazar)
     */
    public record ConnectionTest(boolean ok, long durationMs, String serverVersion, String error, String failureReason,
                                 DbAccountPrivileges.Result privileges, List<DbConnectionSteps.Step> steps,
                                 DbPasswordExpiry.Result passwordExpiry) {
        public ConnectionTest(boolean ok, long durationMs, String serverVersion, String error, String failureReason) {
            this(ok, durationMs, serverVersion, error, failureReason, DbAccountPrivileges.Result.NOT_CHECKED, null, null);
        }

        /** dbq2 biçimi (parola süresi okunmadı — V-A öncesi). */
        public ConnectionTest(boolean ok, long durationMs, String serverVersion, String error, String failureReason,
                              DbAccountPrivileges.Result privileges, List<DbConnectionSteps.Step> steps) {
            this(ok, durationMs, serverVersion, error, failureReason, privileges, steps, null);
        }

        /** r177 biçimi (adımlar yok). */
        public ConnectionTest(boolean ok, long durationMs, String serverVersion, String error, String failureReason,
                              DbAccountPrivileges.Result privileges) {
            this(ok, durationMs, serverVersion, error, failureReason, privileges, null, null);
        }
    }

    /**
     * Bağlantı denemesinin TCP adımı (dbq2 A3): SSRF denetiminden geçmiş IP'ye düz soket bağlantısı açıp kapatır — sürücüden
     * ÖNCE "port açık mı" ayrı söylenebilsin. Üretimde gerçek soket; sahte sürücülü testlerde {@link #ASSUME_OPEN}.
     */
    @FunctionalInterface
    interface TcpProbe {
        void connect(InetAddress ip, int port, int timeoutMs) throws java.io.IOException;

        /** Sahte bağlanıcılı testler: ağ yok — port açık varsayılır. */
        TcpProbe ASSUME_OPEN = (ip, port, timeoutMs) -> { };

        /** Gerçek soket (sürücülerin açtığı gibi varsayılan soket; bağlantı zaman aşımı sınırlı). */
        TcpProbe SOCKET = (ip, port, timeoutMs) -> {
            try (java.net.Socket so = new java.net.Socket()) {
                so.connect(new java.net.InetSocketAddress(ip, port), Math.max(1, timeoutMs));
            }
        };
    }

    /** @param supported false = bu tür için plan okunamaz (Oracle); cost / rows planın tahmini. */
    /** {@code failureReason} = bağlanma / oturum hatası sınıfı ({@link DbQueryErrors}; V-A devre kararı için), yoksa null. */
    public record PlanResult(boolean supported, boolean ok, Double cost, Double rows, String error, String failureReason) {
        public PlanResult(boolean supported, boolean ok, Double cost, Double rows, String error) {
            this(supported, ok, cost, rows, error, null);
        }
    }

    private final SsrfGuard ssrf;
    private final Connector connector;
    private final TcpProbe tcp;
    /** Bekçi payları (ms) — testler kısaltır. */
    private volatile long cancelGraceMs = CANCEL_GRACE_SECONDS * 1_000L, abortGraceMs = ABORT_GRACE_SECONDS * 1_000L;

    @Autowired
    public DbQueryRunner(SsrfGuard ssrf) {
        this(ssrf, PRODUCTION, TcpProbe.SOCKET);
    }

    /** Sahte bağlanıcılı testler: TCP adımı ağa çıkmaz ({@link TcpProbe#ASSUME_OPEN}). */
    DbQueryRunner(SsrfGuard ssrf, Connector connector) {
        this(ssrf, connector, TcpProbe.ASSUME_OPEN);
    }

    DbQueryRunner(SsrfGuard ssrf, Connector connector, TcpProbe tcp) {
        this.ssrf = ssrf;
        this.connector = connector;
        this.tcp = tcp == null ? TcpProbe.ASSUME_OPEN : tcp;
    }

    /** Testler: bekçi paylarını kısaltır. */
    void setWatchdogGraceForTests(long cancelMs, long abortMs) {
        this.cancelGraceMs = cancelMs;
        this.abortGraceMs = abortMs;
    }

    /** Tek daemon iş parçacığı; iptal edilen (zamanında biten) görevler kuyruktan hemen düşer — birikmez. */
    private static ScheduledExecutorService watchdog() {
        java.util.concurrent.ScheduledThreadPoolExecutor ex = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "dbquery-watchdog");
            t.setDaemon(true);
            return t;
        });
        ex.setRemoveOnCancelPolicy(true);
        return ex;
    }

    /** Üretim bağlanıcısı: küresel {@code DriverManager.setLoginTimeout} KULLANILMAZ — zaman aşımları özelliklerde. */
    static Connection driverConnect(String url, Properties props) throws SQLException {
        Driver d;
        try {
            d = DriverManager.getDriver(url);
        } catch (SQLException e) {
            throw new DriverUnavailableException("JDBC sürücüsü bulunamadı");
        }
        Connection c = d.connect(url, props);
        if (c == null) throw new DriverUnavailableException("JDBC sürücüsü bağlantı adresini kabul etmedi");
        return c;
    }

    /**
     * Oracle TCPS (r177, Ö-2): sürücünün bağlantı kurucusu ({@code OracleDataSource.createConnectionBuilder()}) ile açılır —
     * {@code sslContext} = kurum CA paketi + JVM cacerts zinciri + ANA MAKİNE ADI doğrulaması ({@link DbTrustManager}),
     * {@code hostnameResolver} = URL'deki adı YALNIZ SSRF denetiminden geçmiş IP'ye çözer (DNS yeniden bağlama kapalı; ad
     * sertifika eşleşmesi için URL'de kalır). Sürücü çalışma zamanı bağımlılığıdır (derleme bağımlılığı yok) — yansıma.
     */
    static Connection oracleTcpsConnect(DbJdbcUrls.Target target) throws SQLException {
        DbJdbcUrls.OracleTcps tcps = target.tcps();
        Properties props = target.props();
        try {
            ClassLoader cl = DbQueryRunner.class.getClassLoader();
            Class<?> dsCls = Class.forName("oracle.jdbc.pool.OracleDataSource", true, cl);
            Object ds = dsCls.getConstructor().newInstance();
            dsCls.getMethod("setURL", String.class).invoke(ds, target.url());
            Properties conn = new Properties();
            for (String k : props.stringPropertyNames()) {
                if (!"user".equals(k) && !"password".equals(k)) conn.setProperty(k, props.getProperty(k));
            }
            dsCls.getMethod("setConnectionProperties", Properties.class).invoke(ds, conn);
            Object builder = dsCls.getMethod("createConnectionBuilder").invoke(ds);
            Class<?> bCls = Class.forName("oracle.jdbc.OracleConnectionBuilder", true, cl);
            Class<?> resolverCls = Class.forName("oracle.jdbc.OracleHostnameResolver", true, cl);
            InetAddress pinned = tcps.pinned();
            Object resolver = java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[]{resolverCls}, (proxy, m, args) -> {
                if ("getAllByName".equals(m.getName())) return new InetAddress[]{pinned};
                if ("toString".equals(m.getName())) return "PinnedResolver";
                if ("hashCode".equals(m.getName())) return System.identityHashCode(proxy);
                if ("equals".equals(m.getName())) return proxy == (args == null ? null : args[0]);
                return null;
            });
            javax.net.ssl.SSLContext ctx = DbTls.sslContext(new DbTrustManager(tcps.host()));
            if (props.getProperty("user") != null) bCls.getMethod("user", String.class).invoke(builder, props.getProperty("user"));
            if (props.getProperty("password") != null) bCls.getMethod("password", String.class).invoke(builder, props.getProperty("password"));
            bCls.getMethod("sslContext", javax.net.ssl.SSLContext.class).invoke(builder, ctx);
            bCls.getMethod("hostnameResolver", resolverCls).invoke(builder, resolver);
            Object c = bCls.getMethod("build").invoke(builder);
            if (!(c instanceof Connection connection)) throw new DriverUnavailableException("Oracle sürücüsü bağlantı döndürmedi");
            return connection;
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof SQLException se) throw se;
            if (cause instanceof RuntimeException re) throw re;
            throw new SQLException(cause == null ? "Oracle TCPS bağlantısı kurulamadı" : cause.getMessage(), cause);
        } catch (ReflectiveOperationException e) {
            throw new DriverUnavailableException("Oracle sürücüsü TCPS bağlantı kurucusunu sunmuyor");
        }
    }

    // ── Çalıştırma ───────────────────────────────────────────────────────────

    public QueryResult run(DbConnectionSpec spec, String sql, int timeoutSeconds, int maxRows) {
        return run(spec, sql, timeoutSeconds, maxRows, RunOptions.DEFAULT);
    }

    /**
     * @param discardColumns değeri hiç OKUNMAYACAK kolonlar (küçük harf) — maskeli olup hiçbir kuralın kullanmadığı kolonlar;
     *                       değer belleğe bile alınmaz, hücre null kalır
     */
    public QueryResult run(DbConnectionSpec spec, String sql, int timeoutSeconds, int maxRows, Set<String> discardColumns) {
        return run(spec, sql, timeoutSeconds, maxRows, new RunOptions(discardColumns, false, false));
    }

    /**
     * Tek çalıştırma (r177 seçenekleri {@link RunOptions}). Gönderilen metin = {@code /* <uygulama adı> *}{@code /} + kullanıcının
     * (denetlenmiş) sorgusu: DBA {@code pg_stat_activity} / {@code sys.dm_exec_requests} / {@code v$sql} içinde hangi izlemenin
     * attığını görür; yorum KOŞUCUDA eklenir, güvenlik denetimi kullanıcının metnini denetler.
     */
    public QueryResult run(DbConnectionSpec spec, String sql, int timeoutSeconds, int maxRows, RunOptions options) {
        RunOptions opts = options == null ? RunOptions.DEFAULT : options;
        int timeout = Math.max(1, timeoutSeconds);
        int limit = Math.max(1, maxRows);
        Session s;
        try {
            s = open(spec, timeout);
        } catch (Throwable e) {
            return failed(spec, e, DbQueryErrors.Phase.CONNECT, false, 0, sql);
        }
        long t0 = System.nanoTime();
        try {
            DbAccountPrivileges.Result privileges = null;
            if (opts.refuseWritable()) {
                privileges = DbAccountPrivileges.check(s.conn, spec.type());
                if (privileges.writable()) {
                    return new QueryResult(false, elapsedMs(t0), 0, false, List.of(), List.of(), false,
                            msgAccountWritable(), DbQueryErrors.DB_ACCOUNT_WRITABLE, s.version, null, privileges);
                }
            }
            // Hesabın parola süresi (V-A): günün ilk başarılı çalıştırmasında, kullanıcının sorgusundan ÖNCE — sınırlı, asla
            // fırlatmaz; okunamazsa "bilinmiyor" (çalıştırmayı engellemez)
            DbPasswordExpiry.Result expiry = null;
            if (opts.readPasswordExpiry()) {
                expiry = passwordExpiry.read(s.conn, spec.type(), java.time.LocalDate.now(DbPasswordExpiry.ORG_ZONE));
                if (expiry == null) expiry = DbPasswordExpiry.Result.UNKNOWN_RESULT;
            }
            DbClock clock = opts.dbClock() ? dbClock(s, spec.type()) : null;
            String base = DbQuerySqlGuard.executableSql(sql, spec.type());
            DbQueryPlaceholders.Scan ph = DbQueryPlaceholders.scan(base, spec.type());
            if (ph.any()) {
                return runBound(s, spec, base, ph, opts, timeout, limit, t0, clock, privileges, expiry);
            }
            String exec = tagged(spec, base);
            try (Statement st = s.conn.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                s.stmt = st;
                st.setEscapeProcessing(false);
                st.setQueryTimeout(timeout);
                st.setMaxRows(limit + 1);
                st.setFetchSize(Math.min(limit + 1, 500));
                try (ResultSet rs = st.executeQuery(exec)) {
                    Read r = read(rs, limit, opts.discardColumns());
                    long ms = elapsedMs(t0);
                    return new QueryResult(true, ms, r.count, r.capped, List.copyOf(r.columns), r.rows, r.truncated,
                            null, null, s.version, clock, privileges, r.instants(), expiry);
                }
            }
        } catch (Throwable e) {
            return failed(spec, e, DbQueryErrors.Phase.QUERY, s.fired, elapsedMs(t0), sql);
        } finally {
            s.close();
        }
    }

    /** Ayarlanmamış yerel saat dilimi (yer tutucu değeri verilmeden çalıştırılan sorgu için). */
    static final java.time.ZoneId PLACEHOLDER_DEFAULT_ZONE = java.time.ZoneId.of("Europe/Istanbul");

    /** PostgreSQL: yer tutuculu sorguda oturum saat dilimi işlem içinde yerel dilime alınır (değer bağlı, metne eklenmez). */
    static final String PG_SET_TIMEZONE = "SELECT set_config('TimeZone', ?, true)";

    /**
     * V-C: zaman yer tutuculu sorgu — değerler bağlı TIMESTAMP parametresidir, asla SQL metnine eklenmez. Yer tutucuların
     * yerini sürücü yer tutucusu ({@code ?}) alır; PostgreSQL'de çıplak {@code ?} işleci {@code ??} yapılır. Sürücü bağlı
     * {@code LocalDateTime} değerini "saat dilimsiz zaman" olarak gönderir: PostgreSQL'de oturum saat dilimi yerel dilime
     * alındığı için {@code timestamptz} karşılaştırması da doğrudur; diğer türlerde saat dilimli kolon karşılaştırması
     * veritabanı oturumunun saat dilimini kullanır (yardım metni söyler).
     */
    private QueryResult runBound(Session s, DbConnectionSpec spec, String base, DbQueryPlaceholders.Scan ph, RunOptions opts,
                                 int timeout, int limit, long t0, DbClock clock, DbAccountPrivileges.Result privileges,
                                 DbPasswordExpiry.Result expiry) throws SQLException {
        java.time.ZoneId zone = opts.zone() == null ? PLACEHOLDER_DEFAULT_ZONE : opts.zone();
        DbQueryPlaceholders.Values values = opts.placeholders() != null ? opts.placeholders()
                : DbQueryPlaceholders.resolve(java.time.Instant.now(), zone, null, null, null);
        DbQueryPlaceholders.Execution ex = DbQueryPlaceholders.forExecution(base, spec.type(), ph);
        List<java.time.LocalDateTime> params = DbQueryPlaceholders.bind(ex, values);
        if (spec.type() == DbType.POSTGRESQL) {
            try (java.sql.PreparedStatement tz = s.conn.prepareStatement(PG_SET_TIMEZONE)) {
                s.stmt = tz;
                tz.setQueryTimeout(SETUP_TIMEOUT_SECONDS);
                tz.setString(1, zone.getId());
                try (ResultSet ignored = tz.executeQuery()) {
                    // değer okunmaz
                }
            }
        }
        String exec = tagged(spec, ex.sql());
        try (java.sql.PreparedStatement st = s.conn.prepareStatement(exec, ResultSet.TYPE_FORWARD_ONLY,
                ResultSet.CONCUR_READ_ONLY)) {
            s.stmt = st;
            st.setEscapeProcessing(false);
            st.setQueryTimeout(timeout);
            st.setMaxRows(limit + 1);
            st.setFetchSize(Math.min(limit + 1, 500));
            for (int i = 0; i < params.size(); i++) st.setObject(i + 1, params.get(i));
            try (ResultSet rs = st.executeQuery()) {
                Read r = read(rs, limit, opts.discardColumns());
                long ms = elapsedMs(t0);
                return new QueryResult(true, ms, r.count, r.capped, List.copyOf(r.columns), r.rows, r.truncated,
                        null, null, s.version, clock, privileges, r.instants(), expiry);
            }
        }
    }

    /** Sorgunun başına DBA izlenebilirliği yorumu ({@link DbConnectionSpec#safeAppName} — yorumu kapatan karakter yok). */
    static String tagged(DbConnectionSpec spec, String sql) {
        if (sql == null) return null;
        String name = spec == null ? DbConnectionSpec.DEFAULT_APP_NAME : spec.safeAppName();
        return "/* " + name + " */ " + sql;
    }

    static final String PG_CLOCK = "SELECT now(), CAST(EXTRACT(TIMEZONE FROM now()) AS integer)";
    static final String MSSQL_CLOCK = "SELECT SYSUTCDATETIME(), DATEPART(TZOFFSET, SYSDATETIMEOFFSET())";
    static final String ORACLE_CLOCK = "SELECT SYS_EXTRACT_UTC(SYSTIMESTAMP), EXTRACT(TIMEZONE_HOUR FROM SYSTIMESTAMP), "
            + "EXTRACT(TIMEZONE_MINUTE FROM SYSTIMESTAMP) FROM dual";
    /** MySQL / MariaDB: UTC anı + oturum saat diliminin UTC'den farkı (dakika; ikisi de ifadenin başlangıç anı). */
    static final String MYSQL_CLOCK = "SELECT UTC_TIMESTAMP(6), TIMESTAMPDIFF(MINUTE, UTC_TIMESTAMP(), NOW())";

    /**
     * Veritabanı saati (sınıf belgesi {@link DbClock}) — kullanıcının sorgusundan ÖNCE, aynı salt-okur oturumda. Okunamazsa
     * null (tazelik kuralı "veritabanı saati okunamadı" der; sorgu yine çalışır). PostgreSQL'de başarısız ifade işlemi
     * bozmasın diye kayıt noktası içinde.
     */
    private static DbClock dbClock(Session s, DbType type) {
        java.sql.Savepoint sp = null;
        boolean ok = false;
        try {
            if (type == DbType.POSTGRESQL) sp = s.conn.setSavepoint();
            String sql = switch (type) {
                case POSTGRESQL -> PG_CLOCK;
                case MSSQL -> MSSQL_CLOCK;
                case ORACLE -> ORACLE_CLOCK;
                case MYSQL -> MYSQL_CLOCK;
            };
            try (Statement st = s.conn.createStatement()) {
                s.stmt = st;
                st.setEscapeProcessing(false);
                st.setQueryTimeout(SETUP_TIMEOUT_SECONDS);
                try (ResultSet rs = st.executeQuery(sql)) {
                    if (!rs.next()) return null;
                    DbClock c = switch (type) {
                        case POSTGRESQL -> {
                            OffsetDateTime now = rs.getObject(1, OffsetDateTime.class);
                            int off = rs.getInt(2);
                            yield now == null ? null : new DbClock(now.toInstant(), java.time.ZoneOffset.ofTotalSeconds(off));
                        }
                        case MSSQL, MYSQL -> {
                            java.time.LocalDateTime utc = rs.getObject(1, java.time.LocalDateTime.class);
                            int minutes = rs.getInt(2);
                            yield utc == null ? null : new DbClock(utc.toInstant(java.time.ZoneOffset.UTC),
                                    java.time.ZoneOffset.ofTotalSeconds(minutes * 60));
                        }
                        case ORACLE -> {
                            java.time.LocalDateTime utc = rs.getObject(1, java.time.LocalDateTime.class);
                            int h = rs.getInt(2), m = rs.getInt(3);
                            yield utc == null ? null : new DbClock(utc.toInstant(java.time.ZoneOffset.UTC),
                                    java.time.ZoneOffset.ofHoursMinutes(h, h < 0 ? -Math.abs(m) : Math.abs(m)));
                        }
                    };
                    ok = c != null;
                    return c;
                }
            }
        } catch (Throwable e) {
            return null;
        } finally {
            if (sp != null) {
                try {
                    if (ok) s.conn.releaseSavepoint(sp);
                    else s.conn.rollback(sp);
                } catch (Throwable ignored) {
                    // oturum kapanınca kayıt noktası da gider
                }
            }
        }
    }

    private static String msgAccountWritable() {
        return Msg.t("Bağlantı hesabı yazma / yönetici yetkisine sahip; sorgu çalıştırılmadı · Yönetici ayarı yazabilen "
                        + "hesapların kullanımını engelliyor · DBA'dan yalnız okuma yetkili bir hesap isteyin ve bağlantıya girin.",
                "The connection account has write / administrator rights; the query did not run · An administrator setting "
                        + "blocks accounts that can write · Ask your DBA for a read-only account and enter it in the connection.");
    }

    /** Bağlantı denemesi: bağlan + {@code SELECT 1} (Oracle {@code FROM dual}) + sunucu sürümü. */
    public ConnectionTest test(DbConnectionSpec spec) {
        return test(spec, false);
    }

    /**
     * Bağlantı denemesi; {@code privileges} ise ardından hesabın yazma / yönetici yetkileri OKUNUR (r177 —
     * {@link DbAccountPrivileges}). Yetki denetimi deneme sonucunu bozmaz (okunamazsa {@code CHECK_FAILED}).
     *
     * <p>Adım adım (2026-11-05, dbq2 A3 — {@link DbConnectionSteps}): DNS (SSRF çözümü) → TCP (doğrulanmış IP'ye düz soket)
     * → TLS + oturum açma (sürücü bağlantısı + salt-okur oturum kurulumu; hata zincirden TLS'e ya da oturum açmaya eşlenir)
     * → {@code SELECT 1} → yetki denetimi. İlk başarısız adımdan sonrakiler {@code skip}. Üst düzey alanlar ({@code ok},
     * {@code failureReason}, {@code error}) eskisi gibi: aynı aşama ve sınıflandırma (TCP hatası {@code DB_UNREACHABLE}).
     */
    public ConnectionTest test(DbConnectionSpec spec, boolean privileges) {
        long t0 = System.nanoTime();
        if (spec == null || spec.type() == null) {
            QueryResult f = failed(spec, new InvalidSpecException("bağlantı türü yok"), DbQueryErrors.Phase.CONNECT, false, 0, null);
            return new ConnectionTest(false, elapsedMs(t0), null, f.error(), f.failureReason(),
                    DbAccountPrivileges.Result.NOT_CHECKED, DbConnectionSteps.allSkipped());
        }
        List<DbConnectionSteps.Step> steps = new ArrayList<>(DbConnectionSteps.KEYS.size());
        // 1. DNS — SSRF denetimi (engelli hedef / çözülemeyen ad)
        long d0 = System.nanoTime();
        List<InetAddress> addrs;
        Endpoint ep;
        try {
            addrs = resolve(spec);
            ep = endpoint(spec, addrs);
        } catch (Throwable e) {
            QueryResult f = failed(spec, e, DbQueryErrors.Phase.CONNECT, false, 0, null);
            steps.add(new DbConnectionSteps.Step(DbConnectionSteps.DNS, DbConnectionSteps.FAIL, elapsedMs(d0), f.failureReason(), f.error()));
            return stepsFailed(t0, null, f, steps);
        }
        InetAddress ip = ep.ip();
        String shownIp = DbJdbcUrls.bareAddress(ip) + (addrs.size() > 1 ? " (+" + (addrs.size() - 1) + ")" : "")
                + (ep.extras().isEmpty() ? "" : " · +" + ep.extras().size() + " ek sunucu");
        steps.add(new DbConnectionSteps.Step(DbConnectionSteps.DNS, DbConnectionSteps.OK, elapsedMs(d0), null, shownIp));
        // 2. TCP — porta düz bağlantı (ret / zaman aşımı / yol yok ayrı kod; üst düzey DB_UNREACHABLE)
        long c0 = System.nanoTime();
        if (spec.port() < 1 || spec.port() > 65_535) {
            QueryResult f = failed(spec, new InvalidSpecException("geçersiz port"), DbQueryErrors.Phase.CONNECT, false, 0, null);
            steps.add(new DbConnectionSteps.Step(DbConnectionSteps.TCP, DbConnectionSteps.FAIL, null, f.failureReason(), f.error()));
            return stepsFailed(t0, null, f, steps);
        }
        String address = DbJdbcUrls.hostLiteral(ip) + ":" + spec.port();
        try {
            address = tcpFirstReachable(spec, ep);
        } catch (Throwable e) {
            String code = DbConnectionSteps.tcpCode(e);
            String msg = DbQueryErrors.mask(DbConnectionSteps.tcpMessage(code, address), spec);
            steps.add(new DbConnectionSteps.Step(DbConnectionSteps.TCP, DbConnectionSteps.FAIL, elapsedMs(c0), code, msg));
            if (log.isDebugEnabled()) log.debug("Bağlantı denemesi TCP adımında düştü ({}): {}", code, e.getClass().getSimpleName());
            return new ConnectionTest(false, elapsedMs(t0), null, msg, DbQueryErrors.DB_UNREACHABLE,
                    DbAccountPrivileges.Result.NOT_CHECKED, DbConnectionSteps.completed(steps));
        }
        steps.add(new DbConnectionSteps.Step(DbConnectionSteps.TCP, DbConnectionSteps.OK, elapsedMs(c0), null, address));
        // 3 + 4. TLS + oturum açma (sürücü bağlantısı + salt-okur oturum kurulumu — eski open() ile aynı aşama)
        long l0 = System.nanoTime();
        Session s;
        try {
            s = login(spec, ep, TEST_TIMEOUT_SECONDS);
        } catch (Throwable e) {
            return loginFailed(t0, l0, spec, e, steps);
        }
        try {
            setupSession(s, spec.type(), TEST_TIMEOUT_SECONDS);
        } catch (Throwable e) {
            s.close();
            return loginFailed(t0, l0, spec, e, steps);
        }
        steps.add(DbConnectionSteps.tlsOutcome(spec));
        steps.add(new DbConnectionSteps.Step(DbConnectionSteps.LOGIN, DbConnectionSteps.OK, elapsedMs(l0), null, s.version));
        // 5. SELECT 1
        long q0 = System.nanoTime();
        try (Statement st = s.conn.createStatement()) {
            s.stmt = st;
            st.setEscapeProcessing(false);
            st.setQueryTimeout(TEST_TIMEOUT_SECONDS);
            try (ResultSet rs = st.executeQuery(tagged(spec, spec.type() == DbType.ORACLE ? "SELECT 1 FROM dual" : "SELECT 1"))) {
                rs.next();
            }
        } catch (Throwable e) {
            QueryResult f = failed(spec, e, DbQueryErrors.Phase.QUERY, s.fired, 0, null);
            steps.add(new DbConnectionSteps.Step(DbConnectionSteps.QUERY, DbConnectionSteps.FAIL, elapsedMs(q0), f.failureReason(), f.error()));
            s.close();
            return stepsFailed(t0, s.version, f, steps);
        }
        steps.add(new DbConnectionSteps.Step(DbConnectionSteps.QUERY, DbConnectionSteps.OK, elapsedMs(q0), null, null));
        long ms = elapsedMs(t0);
        // 6. Yetki denetimi (ayar kapalıysa atlandı) — AYRI try (dbq2 inceleme D8): denetim beklenmedik biçimde fırlatırsa
        // deneme yine başarılıdır, adımlar yine tam altı (yetki = uyarı CHECK_FAILED), ikinci bir "query" adımı yazılmaz.
        long p0 = System.nanoTime();
        DbAccountPrivileges.Result priv;
        DbPasswordExpiry.Result expiry = null;
        try {
            priv = privileges ? privilegeCheck.check(s.conn, spec.type()) : DbAccountPrivileges.Result.NOT_CHECKED;
            if (priv == null) priv = privileges ? PRIVILEGES_FAILED : DbAccountPrivileges.Result.NOT_CHECKED;
        } catch (Throwable e) {
            log.debug("Bağlantı denemesi: yetki denetimi düştü — {}", e.getClass().getSimpleName());
            priv = PRIVILEGES_FAILED;
        }
        long privMs = elapsedMs(p0);
        // Parola süresi (V-A) — AYRI try: okunamazsa "bilinmiyor", deneme sonucu bozulmaz
        try {
            expiry = passwordExpiry.read(s.conn, spec.type(), java.time.LocalDate.now(DbPasswordExpiry.ORG_ZONE));
        } catch (Throwable e) {
            log.debug("Bağlantı denemesi: parola süresi okunamadı — {}", e.getClass().getSimpleName());
        } finally {
            s.close();
        }
        if (expiry == null) expiry = DbPasswordExpiry.Result.UNKNOWN_RESULT;
        steps.add(DbConnectionSteps.privileges(priv, privileges ? privMs : null));
        return new ConnectionTest(true, ms, s.version, null, null, priv, DbConnectionSteps.completed(steps), expiry);
    }

    /** Yetki denetimi düştü: denetlendi, salt-okurluk bilinmiyor ({@code CHECK_FAILED} — engellemez). */
    static final DbAccountPrivileges.Result PRIVILEGES_FAILED = new DbAccountPrivileges.Result(true, null,
            List.of(new DbAccountPrivileges.Finding(DbAccountPrivileges.CHECK_FAILED, null)));

    /** Bağlantı denemesinin yetki denetimi (testte değiştirilebilir — düşme yolu). */
    interface PrivilegeCheck {
        DbAccountPrivileges.Result check(Connection c, DbType type);
    }

    PrivilegeCheck privilegeCheck = DbAccountPrivileges::check;

    /** Parola süresi okuması (V-A; testte değiştirilebilir). Asla fırlatmaz; okunamazsa null. */
    interface PasswordExpiryRead {
        DbPasswordExpiry.Result read(Connection c, DbType type, java.time.LocalDate today);
    }

    PasswordExpiryRead passwordExpiry = DbPasswordExpiry::read;

    /** TCP adımının bağlantı zaman aşımı — sürücüyle aynı sınır (1–30 sn, varsayılan 10 sn). */
    static int tcpTimeoutMs(DbConnectionSpec spec) {
        int ms = spec == null || spec.connectTimeoutMs() <= 0 ? 10_000 : spec.connectTimeoutMs();
        return Math.max(1_000, Math.min(30_000, ms));
    }

    /**
     * Sürücü bağlantısı ya da oturum kurulumu düştü: üst düzey eski aşama / sınıflandırma (CONNECT); adım zincirden TLS'e
     * ya da oturum açmaya eşlenir. Oturum açma hatasında TLS adımı yalnız sunucu protokol düzeyinde yanıt verdiyse (kimlik,
     * veritabanı yok) yapılandırmadan yazılır — diğerlerinde el sıkışmanın bitip bitmediği bilinmez ({@code skip}).
     */
    private ConnectionTest loginFailed(long t0, long l0, DbConnectionSpec spec, Throwable e, List<DbConnectionSteps.Step> steps) {
        QueryResult f = failed(spec, e, DbQueryErrors.Phase.CONNECT, false, 0, null);
        DbConnectionSteps.Placement p = e instanceof DriverUnavailableException || e instanceof InvalidSpecException
                ? new DbConnectionSteps.Placement(DbConnectionSteps.LOGIN, DbQueryErrors.DB_DRIVER)
                : DbConnectionSteps.loginFailure(e, f.failureReason());
        long ms = elapsedMs(l0);
        if (DbConnectionSteps.TLS.equals(p.step())) {
            steps.add(new DbConnectionSteps.Step(DbConnectionSteps.TLS, DbConnectionSteps.FAIL, null, p.code(), f.error()));
        } else {
            boolean answered = DbQueryErrors.DB_AUTH.equals(p.code()) || DbConnectionSteps.DB_NOT_FOUND.equals(p.code());
            steps.add(answered ? DbConnectionSteps.tlsOutcome(spec)
                    : new DbConnectionSteps.Step(DbConnectionSteps.TLS, DbConnectionSteps.SKIP, null, null, null));
            steps.add(new DbConnectionSteps.Step(DbConnectionSteps.LOGIN, DbConnectionSteps.FAIL, ms, p.code(), f.error()));
        }
        return stepsFailed(t0, null, f, steps);
    }

    private static ConnectionTest stepsFailed(long t0, String version, QueryResult f, List<DbConnectionSteps.Step> steps) {
        return new ConnectionTest(false, elapsedMs(t0), version, f.error(), f.failureReason(),
                DbAccountPrivileges.Result.NOT_CHECKED, DbConnectionSteps.completed(steps));
    }

    /**
     * Maliyet ön kontrolü (sorgu ÇALIŞTIRILMAZ): PostgreSQL {@code EXPLAIN (FORMAT JSON)} → Total Cost / Plan Rows; MSSQL
     * {@code SET SHOWPLAN_XML ON} → StatementSubTreeCost / StatementEstRows (en büyük ifade); MySQL / MariaDB
     * {@code EXPLAIN FORMAT=JSON} → query_cost / cost, en büyük satır tahmini ({@link #parseMysqlPlan}); Oracle desteklenmez.
     * Çağıran sorguyu önce güvenlik denetiminden geçirir.
     */
    public PlanResult plan(DbConnectionSpec spec, String sql, int timeoutSeconds) {
        if (spec == null || spec.type() == null) return new PlanResult(false, false, null, null, null);
        if (spec.type() == DbType.ORACLE) return new PlanResult(false, false, null, null, null);
        int timeout = Math.max(1, timeoutSeconds);
        Session s;
        try {
            s = open(spec, timeout);
        } catch (Throwable e) {
            QueryResult f = failed(spec, e, DbQueryErrors.Phase.CONNECT, false, 0, sql);
            return new PlanResult(true, false, null, null, f.error(), f.failureReason());
        }
        try {
            String exec = DbQuerySqlGuard.executableSql(sql, spec.type());
            // V-C: yer tutuculu sorgu planlanırken her yer tutucu türlü bir zaman sabitine döner (EXPLAIN / SHOWPLAN
            // sorguyu çalıştırmaz; çalıştırma her zaman bağlı parametredir). Önceden plan hiç okunmuyordu — sorguya bir
            // yer tutucu eklemek BLOCK maliyet sınırını atlatıyordu (inceleme 2026-12-31).
            DbQueryPlaceholders.Scan ph = DbQueryPlaceholders.scan(exec, spec.type());
            if (ph.any()) {
                exec = DbQueryPlaceholders.forPlan(exec, spec.type(), ph, DbQueryPlaceholders.resolve(
                        java.time.Instant.now(), PLACEHOLDER_DEFAULT_ZONE, null, null, null));
            }
            if (spec.type() == DbType.POSTGRESQL) {
                try (Statement st = s.conn.createStatement()) {
                    s.stmt = st;
                    st.setEscapeProcessing(false);
                    st.setQueryTimeout(timeout);
                    try (ResultSet rs = st.executeQuery("EXPLAIN (FORMAT JSON) " + tagged(spec, exec))) {
                        if (!rs.next()) return new PlanResult(true, false, null, null, null);
                        return parsePgPlan(clip(rs.getString(1), MAX_PLAN_CHARS));
                    }
                }
            }
            if (spec.type() == DbType.MYSQL) {
                // EXPLAIN sorguyu çalıştırmaz; yine de salt-okur, süre sınırlı oturumda (eski sürümlerde türetilmiş tablo
                // EXPLAIN sırasında doldurulabilir — oturum sınırları onu da keser)
                try (Statement st = s.conn.createStatement()) {
                    s.stmt = st;
                    st.setEscapeProcessing(false);
                    st.setQueryTimeout(timeout);
                    try (ResultSet rs = st.executeQuery("EXPLAIN FORMAT=JSON " + tagged(spec, exec))) {
                        if (!rs.next()) return new PlanResult(true, false, null, null, null);
                        return parseMysqlPlan(clip(rs.getString(1), MAX_PLAN_CHARS));
                    }
                }
            }
            try (Statement on = s.conn.createStatement()) {
                s.stmt = on;
                on.setEscapeProcessing(false);
                on.setQueryTimeout(timeout);
                on.execute("SET SHOWPLAN_XML ON");
            }
            try (Statement st = s.conn.createStatement()) {
                s.stmt = st;
                st.setEscapeProcessing(false);
                st.setQueryTimeout(timeout);
                try (ResultSet rs = st.executeQuery(tagged(spec, exec))) {
                    if (!rs.next()) return new PlanResult(true, false, null, null, null);
                    return parseShowplan(clip(rs.getString(1), MAX_PLAN_CHARS));
                }
            } finally {
                try (Statement off = s.conn.createStatement()) {
                    off.setQueryTimeout(SETUP_TIMEOUT_SECONDS);
                    off.execute("SET SHOWPLAN_XML OFF");
                } catch (Throwable ignored) {
                    // bağlantı zaten kapanacak — oturum ayarı bağlantıyla ölür
                }
            }
        } catch (Throwable e) {
            QueryResult f = failed(spec, e, DbQueryErrors.Phase.QUERY, s.fired, 0, sql);
            return new PlanResult(true, false, null, null, f.error(), f.failureReason());
        } finally {
            s.close();
        }
    }

    // ── Oturum ───────────────────────────────────────────────────────────────

    /** Açık bağlantı + bekçi. {@link #close} her durumda rollback + kapat; bekçiyi durdurur. */
    private static final class Session {
        final Connection conn;
        volatile Statement stmt;
        volatile boolean fired;
        String version;
        ScheduledFuture<?> cancelTask, abortTask;

        Session(Connection conn) { this.conn = conn; }

        void arm(int timeoutSeconds, long cancelGraceMs, long abortGraceMs) {
            long base = timeoutSeconds * 1_000L;
            // İptal tek iş parçacıklı bekçide KOŞMAZ (2026-10-31 inceleme D5): PostgreSQL'de cancel() yeni bir bağlantı açar
            // (cancelSignalTimeout ~10 sn); kara delik ağda bekçiyi bloklar, öteki oturumların iptal / abort'u gecikirdi.
            // Bekçi yalnız işaretler ve iptali sanal iş parçacığına verir; abort zamanı bundan bağımsız gelir.
            cancelTask = WATCHDOG.schedule(() -> {
                fired = true;
                Statement st = stmt;
                if (st != null) {
                    try {
                        ABORTER.execute(() -> {
                            try { st.cancel(); } catch (Throwable ignored) { /* bekçi asla fırlatmaz */ }
                        });
                    } catch (Throwable ignored) { /* reddedildi — abort yine gelir */ }
                }
            }, base + cancelGraceMs, TimeUnit.MILLISECONDS);
            abortTask = WATCHDOG.schedule(() -> {
                fired = true;
                try { conn.abort(ABORTER); } catch (Throwable ignored) { /* bekçi asla fırlatmaz */ }
            }, base + abortGraceMs, TimeUnit.MILLISECONDS);
        }

        void close() {
            if (cancelTask != null) cancelTask.cancel(false);
            if (abortTask != null) abortTask.cancel(false);
            try { conn.rollback(); } catch (Throwable ignored) { /* kapalı / iptal edilmiş bağlantı */ }
            try { conn.close(); } catch (Throwable ignored) { /* kapalı / iptal edilmiş bağlantı */ }
        }
    }

    private Session open(DbConnectionSpec spec, int timeoutSeconds) throws SQLException {
        if (spec == null || spec.type() == null) throw new InvalidSpecException("bağlantı türü yok");
        Session s = login(spec, endpoint(spec, resolve(spec)), timeoutSeconds);
        try {
            setupSession(s, spec.type(), timeoutSeconds);
            return s;
        } catch (Throwable e) {
            s.close();
            throw e;
        }
    }

    /** SSRF denetimi + çözüm (boş liste → çözülemeyen ad). */
    private List<InetAddress> resolve(DbConnectionSpec spec) {
        List<InetAddress> addrs = ssrf.validate(spec.host());
        if (addrs == null || addrs.isEmpty()) throw new SsrfGuard.UnresolvableHostException(SsrfGuard.UNRESOLVABLE_PREFIX + spec.host());
        return addrs;
    }

    /**
     * Bağlanılacak uç (V-A): birincil adres + doğrulanmış ek sunucular. Her ek sunucu AYRICA SSRF denetiminden geçer;
     * çözülemeyen ek sunucu atlanır (devretme listesinde yok sayılır), ENGELLİ bir ek sunucu bağlantının tamamını düşürür
     * (yasak hedefe asla yönlendirilmez). MSSQL çok alt ağlı devretmede birincil adın çözdüğü adreslerden (≤ 8) ilk
     * erişilebilen paralel, sınırlı TCP yoklamasıyla seçilir; hiçbiri yanıt vermezse ilk adres (sürücü kendi hatasını verir).
     */
    record Endpoint(InetAddress ip, List<DbJdbcUrls.Extra> extras) {}

    static final int MAX_FAILOVER_ADDRESSES = 8;

    private Endpoint endpoint(DbConnectionSpec spec, List<InetAddress> addrs) {
        InetAddress primary = addrs.get(0);
        DbConnectionHa ha = spec.ha();
        // MySQL / MariaDB: ek sunucu yok (devretme listesi bu türde desteklenmez) — yalnız birincil adres
        if (spec.type() == DbType.MYSQL) return new Endpoint(primary, List.of());
        if (spec.type() == DbType.MSSQL) {
            if (!ha.mssqlMultiSubnetFailover() || addrs.size() < 2) return new Endpoint(primary, List.of());
            return new Endpoint(firstReachable(addrs, spec), List.of());
        }
        if (ha.extraHosts().isEmpty()) return new Endpoint(primary, List.of());
        List<DbJdbcUrls.Extra> extras = new ArrayList<>(ha.extraHosts().size());
        for (DbConnectionHa.HostPort hp : ha.extraHosts()) {
            if (extras.size() >= DbConnectionHa.MAX_EXTRA_HOSTS) break;
            List<InetAddress> a;
            try {
                a = ssrf.validate(hp.host());
            } catch (SsrfGuard.UnresolvableHostException e) {
                continue;   // çözülemeyen ek sunucu: listede yok sayılır
            }
            if (a == null || a.isEmpty()) continue;
            extras.add(new DbJdbcUrls.Extra(hp, a.get(0)));
        }
        return new Endpoint(primary, List.copyOf(extras));
    }

    /** MSSQL çok alt ağlı devretme: ilk TCP'den yanıt veren adres (paralel, sınırlı). */
    private InetAddress firstReachable(List<InetAddress> addrs, DbConnectionSpec spec) {
        List<InetAddress> cand = addrs.subList(0, Math.min(addrs.size(), MAX_FAILOVER_ADDRESSES));
        int timeoutMs = tcpTimeoutMs(spec);
        java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<java.util.concurrent.Callable<InetAddress>> tasks = new ArrayList<>(cand.size());
            for (InetAddress a : cand) tasks.add(() -> { tcp.connect(a, spec.port(), timeoutMs); return a; });
            return ex.invokeAny(tasks, timeoutMs + 1_000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return cand.get(0);
        } catch (Exception e) {
            return cand.get(0);
        } finally {
            ex.shutdownNow();
        }
    }

    /**
     * Bağlantı denemesinin TCP adımı: birincil, sonra sırayla ek sunucular — ilk açılan adresi döndürür; hepsi düşerse
     * BİRİNCİLİN hatası fırlatılır (kod / ileti birincile göre).
     */
    private String tcpFirstReachable(DbConnectionSpec spec, Endpoint ep) throws Exception {
        int timeoutMs = tcpTimeoutMs(spec);
        try {
            tcp.connect(ep.ip(), spec.port(), timeoutMs);
            return DbJdbcUrls.hostLiteral(ep.ip()) + ":" + spec.port();
        } catch (Exception first) {
            for (DbJdbcUrls.Extra e : ep.extras()) {
                try {
                    tcp.connect(e.ip(), e.hostPort().port(), timeoutMs);
                    return DbJdbcUrls.hostLiteral(e.ip()) + ":" + e.hostPort().port();
                } catch (Exception ignored) {
                    // sonraki ek sunucu
                }
            }
            throw first;
        }
    }

    /** Sürücü bağlantısı (TLS + oturum açma) + bekçi + sunucu sürümü; oturum kurulumu ({@link #setupSession}) çağıranda. */
    private Session login(DbConnectionSpec spec, Endpoint ep, int timeoutSeconds) throws SQLException {
        DbJdbcUrls.Target target;
        try {
            target = DbJdbcUrls.build(spec, ep.ip(), ep.extras(), timeoutSeconds);
        } catch (IllegalArgumentException e) {
            throw new InvalidSpecException(e.getMessage());
        }
        Connection c = connector.connect(target);
        if (c == null) throw new DriverUnavailableException("JDBC sürücüsü bağlantı adresini kabul etmedi");
        Session s = new Session(c);
        s.arm(timeoutSeconds, cancelGraceMs, abortGraceMs);
        s.version = serverVersion(c);   // asla fırlatmaz
        return s;
    }

    /** SİSTEMİN oturum ifadeleri (kullanıcı SQL'i değil): salt-okur, kısa kilit bekleme, zaman aşımı. */
    private static void setupSession(Session s, DbType type, int timeoutSeconds) throws SQLException {
        Connection c = s.conn;
        // Oracle'da setReadOnly kendi SET TRANSACTION'ını açabilir; aşağıdaki açık ifade "ilk ifade" olmazdı (ORA-01453).
        // Orada salt-okurluğu YALNIZ açık ifade kurar; diğer türlerde sürücü niyeti de verilir (PostgreSQL BEGIN READ ONLY).
        if (type != DbType.ORACLE) c.setReadOnly(true);
        c.setAutoCommit(false);
        switch (type) {
            case POSTGRESQL -> {
                exec(s, "SET TRANSACTION READ ONLY");
                exec(s, "SET LOCAL statement_timeout = " + (long) timeoutSeconds * 1_000L);
                exec(s, "SET LOCAL lock_timeout = '2s'");
                exec(s, "SET LOCAL standard_conforming_strings = on");
            }
            case MSSQL -> {
                c.setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
                exec(s, "SET TRANSACTION ISOLATION LEVEL READ UNCOMMITTED");
                exec(s, "SET LOCK_TIMEOUT 2000");
                exec(s, "SET DEADLOCK_PRIORITY LOW");
            }
            case ORACLE -> exec(s, "SET TRANSACTION READ ONLY");
            case MYSQL -> setupMysql(s, timeoutSeconds);
        }
    }

    /**
     * MySQL / MariaDB oturumu (SİSTEMİN ifadeleri): önce {@code sql_mode}'dan sözcük çözümlemesini değiştiren kipler
     * düşürülür — {@code NO_BACKSLASH_ESCAPES} ters bölüyü kaçış saymaz, {@code ANSI_QUOTES} çift tırnağı ad yapar; ikisi de
     * güvenlik denetiminin sözcük ayrıştırıcısıyla sunucunun aynı metni FARKLI bölmesine (denetimi atlatmaya) yol açardı.
     * Sonra READ COMMITTED, salt-okur oturum + işlem, 2 sn kilit bekleme ({@code innodb_lock_wait_timeout} satır kilidi,
     * {@code lock_wait_timeout} üst veri kilidi) ve tür ayrımlı ifade süre sınırı (MySQL {@code max_execution_time} ms,
     * MariaDB {@code max_statement_time} sn; değişken yoksa JDBC sorgu zaman aşımı yine geçerli). Okunamayan / geçersiz
     * {@code sql_mode} → oturum kurulamaz (sorgu çalışmaz).
     */
    static void setupMysql(Session s, int timeoutSeconds) throws SQLException {
        String mode = readSqlMode(s);
        String clean = cleanSqlMode(mode);
        if (clean == null) throw new SQLException("Oturumun sql_mode değeri okunamadı");
        if (!clean.equals(mode)) exec(s, "SET SESSION sql_mode = '" + clean + "'");
        s.conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        exec(s, "SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED");
        exec(s, "SET SESSION TRANSACTION READ ONLY");
        exec(s, "SET SESSION innodb_lock_wait_timeout = 2");
        exec(s, "SET SESSION lock_wait_timeout = 2");
        long seconds = Math.max(1, timeoutSeconds);
        String mysqlLimit = "SET SESSION max_execution_time = " + seconds * 1_000L;
        String mariaLimit = "SET SESSION max_statement_time = " + seconds;
        boolean maria = isMariaDb(s.version);
        if (!trySessionVar(s, maria ? mariaLimit : mysqlLimit)) trySessionVar(s, maria ? mysqlLimit : mariaLimit);
        exec(s, "START TRANSACTION READ ONLY");
    }

    /** Sunucu sürüm metninde MariaDB izi (ürün adı ya da sürüm soneki); bilinmiyorsa false (MySQL değişkeni önce denenir). */
    static boolean isMariaDb(String version) {
        return version != null && version.toLowerCase(java.util.Locale.ROOT).contains("mariadb");
    }

    /** Bilinmeyen sistem değişkeni (1193) → false; başka her hata yayılır (oturum kurulamaz). */
    private static boolean trySessionVar(Session s, String sql) throws SQLException {
        try {
            exec(s, sql);
            return true;
        } catch (SQLException e) {
            if (e.getErrorCode() == MYSQL_UNKNOWN_VARIABLE) return false;
            throw e;
        }
    }

    static final int MYSQL_UNKNOWN_VARIABLE = 1193;
    /** {@code sql_mode} metni sınırı (sunucunun izin verdiği tüm kiplerin toplamından çok daha uzun). */
    static final int MAX_SQL_MODE_CHARS = 2_000;
    /** Sözcük çözümlemesini değiştiren kipler (ve onları içeren eski bileşik kipler) — oturumdan düşürülür. */
    static final java.util.Set<String> UNSAFE_SQL_MODES = java.util.Set.of("NO_BACKSLASH_ESCAPES", "ANSI_QUOTES", "ANSI",
            "DB2", "MAXDB", "MSSQL", "ORACLE", "POSTGRESQL", "MYSQL323", "MYSQL40");

    private static String readSqlMode(Session s) throws SQLException {
        try (Statement st = s.conn.createStatement()) {
            s.stmt = st;
            st.setEscapeProcessing(false);
            st.setQueryTimeout(SETUP_TIMEOUT_SECONDS);
            try (ResultSet rs = st.executeQuery("SELECT @@SESSION.sql_mode")) {
                if (!rs.next()) throw new SQLException("Oturumun sql_mode değeri okunamadı");
                String v = rs.getString(1);
                return v == null ? "" : v;
            }
        }
    }

    /**
     * Güvensiz kipler düşürülmüş {@code sql_mode}; değer beklenen biçimde değilse (yalnız {@code [A-Z0-9_]} adlar, virgülle)
     * null. Sıra korunur; eşleşme büyük harfe çevrilerek yapılır.
     */
    static String cleanSqlMode(String mode) {
        if (mode == null || mode.length() > MAX_SQL_MODE_CHARS) return null;
        if (mode.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        int start = 0, n = mode.length();
        while (start <= n) {
            int comma = mode.indexOf(',', start);
            int end = comma < 0 ? n : comma;
            String name = mode.substring(start, end).trim().toUpperCase(java.util.Locale.ROOT);
            if (name.isEmpty()) return null;
            for (int i = 0; i < name.length(); i++) {
                char ch = name.charAt(i);
                if (!((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_')) return null;
            }
            if (!UNSAFE_SQL_MODES.contains(name)) {
                if (!out.isEmpty()) out.append(',');
                out.append(name);
            }
            if (comma < 0) break;
            start = comma + 1;
        }
        return out.toString();
    }

    private static void exec(Session s, String sql) throws SQLException {
        try (Statement st = s.conn.createStatement()) {
            s.stmt = st;
            st.setEscapeProcessing(false);
            st.setQueryTimeout(SETUP_TIMEOUT_SECONDS);
            st.execute(sql);
        }
    }

    private static String serverVersion(Connection c) {
        try {
            DatabaseMetaData md = c.getMetaData();
            String v = (md.getDatabaseProductName() + " " + md.getDatabaseProductVersion()).trim();
            return clip(DbQueryErrors.collapse(v), 200);
        } catch (Throwable e) {
            return null;
        }
    }

    // ── Sonuç okuma ──────────────────────────────────────────────────────────

    private static final class Read {
        final List<Column> columns = new ArrayList<>();
        final List<List<Object>> rows = new ArrayList<>();
        /** Saat dilimli kolonların anları (kolon sırası → satır başına epoch ms). */
        final java.util.Map<Integer, List<Long>> instants = new java.util.LinkedHashMap<>();
        int count;
        boolean capped, truncated;

        java.util.Map<Integer, List<Long>> instants() {
            if (instants.isEmpty()) return java.util.Map.of();
            java.util.Map<Integer, List<Long>> out = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<Integer, List<Long>> e : instants.entrySet())
                out.put(e.getKey(), java.util.Collections.unmodifiableList(e.getValue()));
            return java.util.Collections.unmodifiableMap(out);
        }
    }

    /**
     * Kolon saat dilimli bir zaman damgası mı: JDBC {@code TIMESTAMP_WITH_TIMEZONE}, MSSQL datetimeoffset, Oracle TIMESTAMP
     * WITH (LOCAL) TIME ZONE ya da pgjdbc'nin {@code TIMESTAMP} diye bildirdiği {@code timestamptz}.
     */
    static boolean zonedTimestamp(int type, String typeName) {
        if (type == Types.TIMESTAMP_WITH_TIMEZONE || type == MSSQL_DATETIMEOFFSET || type == ORACLE_TIMESTAMPTZ
                || type == ORACLE_TIMESTAMPLTZ) return true;
        return type == Types.TIMESTAMP && typeName != null && typeName.trim().equalsIgnoreCase("timestamptz");
    }

    /** Saat dilimli hücrenin ANI (epoch ms) — okunamazsa null (tazelik "zaman damgası değil" der). Asla fırlatmaz. */
    static Long instantOf(ResultSet rs, int i, int type) {
        try {
            if (type == Types.TIMESTAMP || type == ORACLE_TIMESTAMPLTZ) {
                java.sql.Timestamp t = rs.getTimestamp(i);
                return t == null ? null : t.getTime();
            }
            OffsetDateTime o = rs.getObject(i, OffsetDateTime.class);
            return o == null ? null : o.toInstant().toEpochMilli();
        } catch (Throwable e) {
            return null;
        }
    }

    private static Read read(ResultSet rs, int limit, Set<String> discard) throws SQLException {
        Read r = new Read();
        ResultSetMetaData md = rs.getMetaData();
        int total = md.getColumnCount();
        int cols = Math.min(total, MAX_COLUMNS);
        if (total > MAX_COLUMNS) r.truncated = true;
        int[] types = new int[cols];
        int[] precision = new int[cols];
        boolean[] skip = new boolean[cols];
        boolean[] zoned = new boolean[cols];
        Set<String> drop = new HashSet<>();
        for (String d : discard) if (d != null) drop.add(d.trim().toLowerCase(Locale.ROOT));
        for (int i = 0; i < cols; i++) {
            String label = md.getColumnLabel(i + 1);
            if (label == null || label.isBlank()) label = md.getColumnName(i + 1);
            String name = label == null ? "" : label;
            String typeName = md.getColumnTypeName(i + 1);
            r.columns.add(new Column(name, typeName));
            types[i] = md.getColumnType(i + 1);
            zoned[i] = zonedTimestamp(types[i], typeName);
            try { precision[i] = md.getPrecision(i + 1); } catch (Throwable e) { precision[i] = 0; }
            skip[i] = drop.contains(name.toLowerCase(Locale.ROOT));
            if (zoned[i] && !skip[i]) r.instants.put(i, new ArrayList<>());
        }
        long budget = MEMORY_BUDGET_CHARS;
        boolean exhausted = false;
        while (rs.next()) {
            if (r.count >= limit) {
                r.capped = true;
                break;
            }
            r.count++;
            if (exhausted) continue;
            List<Object> row = new ArrayList<>(cols);
            for (int i = 0; i < cols; i++) {
                if (skip[i]) {
                    row.add(null);
                    continue;
                }
                Cell cell = readCell(rs, i + 1, types[i], precision[i]);
                if (zoned[i]) r.instants.get(i).add(cell.value == null ? null : instantOf(rs, i + 1, types[i]));
                if (cell.truncated) r.truncated = true;
                budget -= cell.chars;
                row.add(cell.value);
            }
            r.rows.add(java.util.Collections.unmodifiableList(row));
            if (budget <= 0) {
                exhausted = true;
                r.truncated = true;
            }
        }
        if (exhausted && r.rows.size() < r.count) r.truncated = true;
        return r;
    }

    private record Cell(Object value, long chars, boolean truncated) {
        static final Cell NULL = new Cell(null, 1, false);
    }

    private static Cell readCell(ResultSet rs, int i, int type, int precision) throws SQLException {
        switch (type) {
            case Types.BIT, Types.BOOLEAN -> {
                boolean b = rs.getBoolean(i);
                return rs.wasNull() ? Cell.NULL : new Cell(b, 5, false);
            }
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> {
                long v = rs.getLong(i);
                return rs.wasNull() ? Cell.NULL : new Cell(BigDecimal.valueOf(v), 20, false);
            }
            case Types.NUMERIC, Types.DECIMAL -> {
                BigDecimal v = rs.getBigDecimal(i);
                return v == null ? Cell.NULL : new Cell(v, 40, false);
            }
            case Types.REAL, Types.FLOAT, Types.DOUBLE -> {
                double d = rs.getDouble(i);
                if (rs.wasNull()) return Cell.NULL;
                return Double.isFinite(d) ? new Cell(BigDecimal.valueOf(d), 30, false) : new Cell(String.valueOf(d), 10, false);
            }
            case Types.DATE -> {
                java.sql.Date d = rs.getDate(i);
                return d == null ? Cell.NULL : new Cell(d.toLocalDate().toString(), 10, false);
            }
            case Types.TIME -> {
                java.sql.Time t = rs.getTime(i);
                return t == null ? Cell.NULL : new Cell(t.toLocalTime().toString(), 12, false);
            }
            case Types.TIMESTAMP -> {
                java.sql.Timestamp t = rs.getTimestamp(i);
                return t == null ? Cell.NULL : new Cell(t.toLocalDateTime().toString(), 26, false);
            }
            case Types.TIMESTAMP_WITH_TIMEZONE, Types.TIME_WITH_TIMEZONE -> {
                String s;
                try {
                    OffsetDateTime o = rs.getObject(i, OffsetDateTime.class);
                    s = o == null ? null : o.toString();
                } catch (Throwable e) {
                    s = rs.getString(i);
                }
                return s == null ? Cell.NULL : text(s);
            }
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY -> {
                try (InputStream in = rs.getBinaryStream(i)) {
                    if (in == null) return Cell.NULL;
                    long n = countBytes(in);
                    return new Cell(binaryText(n), 30, false);
                } catch (java.io.IOException e) {
                    return new Cell("<binary>", 10, false);
                }
            }
            case Types.BLOB -> {
                Blob b = rs.getBlob(i);
                if (b == null) return Cell.NULL;
                try {
                    return new Cell(binaryText(b.length()), 30, false);
                } finally {
                    try { b.free(); } catch (Throwable ignored) { /* bazı sürücüler desteklemez */ }
                }
            }
            case Types.CLOB, Types.NCLOB, Types.LONGVARCHAR, Types.LONGNVARCHAR, Types.SQLXML -> {
                return stream(rs, i);
            }
            default -> {
                if (precision <= 0 || precision > 8_000) return stream(rs, i);
                String s = rs.getString(i);
                return s == null ? Cell.NULL : text(s);
            }
        }
    }

    /** Büyük metin: en çok {@value #MAX_CELL_CHARS} + 1 karakter okunur (tamamı belleğe alınmaz). */
    private static Cell stream(ResultSet rs, int i) throws SQLException {
        Reader r;
        try {
            r = rs.getCharacterStream(i);
        } catch (SQLException | RuntimeException e) {
            String s = rs.getString(i);
            return s == null ? Cell.NULL : text(s);
        }
        if (r == null) return Cell.NULL;
        try (Reader reader = r) {
            char[] buf = new char[MAX_CELL_CHARS + 1];
            int n = 0;
            while (n < buf.length) {
                int k = reader.read(buf, n, buf.length - n);
                if (k < 0) break;
                n += k;
            }
            return text(new String(buf, 0, n));
        } catch (java.io.IOException e) {
            return new Cell(null, 1, true);
        }
    }

    private static Cell text(String s) {
        if (s.length() <= MAX_CELL_CHARS) return new Cell(s, s.length(), false);
        return new Cell(s.substring(0, MAX_CELL_CHARS - 1) + "…", MAX_CELL_CHARS, true);
    }

    private static long countBytes(InputStream in) throws java.io.IOException {
        byte[] buf = new byte[8_192];
        long n = 0;
        while (n <= BINARY_COUNT_CAP) {
            int k = in.read(buf);
            if (k < 0) break;
            n += k;
        }
        return n;
    }

    static String binaryText(long n) {
        return n > BINARY_COUNT_CAP ? "<binary > " + BINARY_COUNT_CAP + " bytes>" : "<binary " + n + " bytes>";
    }

    // ── Plan okuma ───────────────────────────────────────────────────────────

    static PlanResult parsePgPlan(String json) {
        if (json == null) return new PlanResult(true, false, null, null, null);
        try {
            JsonNode root = JSON.readTree(json);
            JsonNode plan = root.isArray() && !root.isEmpty() ? root.get(0).path("Plan") : root.path("Plan");
            if (plan.isMissingNode()) return new PlanResult(true, false, null, null, null);
            Double cost = plan.path("Total Cost").isNumber() ? plan.path("Total Cost").asDouble() : null;
            Double rows = plan.path("Plan Rows").isNumber() ? plan.path("Plan Rows").asDouble() : null;
            return new PlanResult(true, cost != null, cost, rows, null);
        } catch (Exception e) {
            return new PlanResult(true, false, null, null, null);
        }
    }

    /** EXPLAIN FORMAT=JSON gezisinde en çok düğüm (sınırlı; daha büyük plan kısmen okunur). */
    static final int MAX_PLAN_NODES = 20_000;

    /**
     * MySQL / MariaDB {@code EXPLAIN FORMAT=JSON}: maliyet = MySQL {@code query_block.cost_info.query_cost}, yoksa MariaDB
     * 11+ {@code query_block.cost}, yoksa MySQL yeni biçim {@code estimated_total_cost}, yoksa (UNION) ağaçtaki tüm
     * {@code query_cost} toplamı; satır = ağaçtaki en büyük {@code rows_produced_per_join} / {@code estimated_rows} /
     * MariaDB {@code rows}. Maliyet bulunamazsa (MariaDB 10.x) ok=false → karar "bilinmiyor" (kayıt engellenmez).
     */
    static PlanResult parseMysqlPlan(String json) {
        if (json == null) return new PlanResult(true, false, null, null, null);
        try {
            JsonNode root = JSON.readTree(json);
            if (root == null || !root.isObject()) return new PlanResult(true, false, null, null, null);
            JsonNode qb = root.path("query_block");
            Double cost = planNumber(qb.path("cost_info").path("query_cost"));
            if (cost == null) cost = planNumber(qb.path("cost"));
            if (cost == null) cost = planNumber(root.path("estimated_total_cost"));
            Double rows = null, costSum = null;
            java.util.ArrayDeque<JsonNode> todo = new java.util.ArrayDeque<>();
            todo.add(root);
            int seen = 0;
            while (!todo.isEmpty() && seen < MAX_PLAN_NODES) {
                JsonNode n = todo.poll();
                seen++;
                if (n.isObject()) {
                    for (var it = n.properties().iterator(); it.hasNext(); ) {
                        var e = it.next();
                        String k = e.getKey();
                        JsonNode v = e.getValue();
                        if ("rows_produced_per_join".equals(k) || "estimated_rows".equals(k) || "rows".equals(k)) {
                            Double d = planNumber(v);
                            if (d != null && (rows == null || d > rows)) rows = d;
                        } else if ("query_cost".equals(k)) {
                            Double d = planNumber(v);
                            if (d != null) costSum = costSum == null ? d : costSum + d;
                        }
                        if (v.isContainerNode()) todo.add(v);
                    }
                } else if (n.isArray()) {
                    for (JsonNode c : n) if (c.isContainerNode()) todo.add(c);
                }
            }
            if (cost == null) cost = costSum;
            return new PlanResult(true, cost != null, cost, rows, null);
        } catch (Exception e) {
            return new PlanResult(true, false, null, null, null);
        }
    }

    /** Sayı ya da sayı metni ("1.25"); sonlu değilse / bozuksa null. */
    private static Double planNumber(JsonNode v) {
        if (v == null || v.isMissingNode() || v.isNull()) return null;
        double d;
        if (v.isNumber()) {
            d = v.asDouble();
        } else if (v.isTextual() && v.textValue().length() <= 40) {
            try {
                d = Double.parseDouble(v.textValue().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        } else {
            return null;
        }
        return Double.isFinite(d) && d >= 0 ? d : null;
    }

    /** SHOWPLAN XML'inden en büyük StatementSubTreeCost / StatementEstRows (doğrusal; XML ayrıştırıcısı yok → XXE yok). */
    static PlanResult parseShowplan(String xml) {
        if (xml == null) return new PlanResult(true, false, null, null, null);
        Double cost = maxAttr(xml, "StatementSubTreeCost=\"");
        Double rows = maxAttr(xml, "StatementEstRows=\"");
        return new PlanResult(true, cost != null, cost, rows, null);
    }

    private static Double maxAttr(String xml, String key) {
        Double best = null;
        int from = 0;
        while (true) {
            int i = xml.indexOf(key, from);
            if (i < 0) break;
            int v = i + key.length();
            int e = xml.indexOf('"', v);
            if (e < 0 || e - v > 40) break;
            try {
                double d = Double.parseDouble(xml.substring(v, e));
                if (Double.isFinite(d) && (best == null || d > best)) best = d;
            } catch (NumberFormatException ignored) {
                // bozuk öznitelik atlanır
            }
            from = e + 1;
        }
        return best;
    }

    // ── Hata ─────────────────────────────────────────────────────────────────

    /**
     * Hata sonucu. Sürücü / veritabanı iletisi her yolda {@link DbQueryErrors#scrub} ile değerlerinden ayıklanır
     * (kullanıcının SQL'i + bağlantı tanımı izinli belirteçlerdir) ve SQLSTATE eklenir; sonra parola / kullanıcı maskelenir.
     */
    private static QueryResult failed(DbConnectionSpec spec, Throwable e, DbQueryErrors.Phase phase, boolean fired,
                                      long ms, String sql) {
        DbType type = spec == null ? null : spec.type();
        String raw = DbQueryErrors.scrub(DbQueryErrors.describe(e), DbQueryErrors.allowTokens(sql, spec),
                DbQueryErrors.valueBearing(e, type));
        String code = e instanceof DriverUnavailableException || e instanceof InvalidSpecException
                ? DbQueryErrors.DB_DRIVER : DbQueryErrors.classify(e, phase, fired, type);
        String text = switch (code) {
            case DbQueryErrors.DB_DNS -> Msg.t("Veritabanı sunucusunun adı çözülemedi (DNS) · Ad yanlış ya da DNS kaydı yok · "
                    + "Bağlantıdaki sunucu adını denetleyin.", "The database server name could not be resolved (DNS) · The name "
                    + "is wrong or there is no DNS record · Check the server name of the connection.");
            case DbQueryErrors.DB_BLOCKED -> Msg.t("Bu sunucuya bağlanmaya izin verilmiyor · Ağ güvenlik kuralı (iç ağ / "
                    + "yerel adres / bulut üst verisi) hedefi engelliyor · Yöneticinizle izinli hedefleri gözden geçirin.",
                    "Connecting to this server is not allowed · A network safety rule (internal network / local address / "
                    + "cloud metadata) blocks the target · Review the allowed targets with your administrator.");
            case DbQueryErrors.DB_DRIVER -> e instanceof InvalidSpecException
                    ? (type == DbType.MYSQL
                    ? Msg.t("Bağlantı tanımı geçersiz (" + e.getMessage() + ") · MySQL / MariaDB veritabanı adı yalnız harf, "
                    + "rakam, '_', '$', '-' içerebilir (en çok 64) · Bağlantıyı düzeltin.", "The connection definition is invalid ("
                    + e.getMessage() + ") · A MySQL / MariaDB database name may contain only letters, digits, '_', '$', '-' "
                    + "(at most 64) · Fix the connection.")
                    : Msg.t("Bağlantı tanımı geçersiz (" + e.getMessage() + ") · Veritabanı / servis adı yalnız harf, rakam, "
                    + "'_', '.', '$', '#', '-' içerebilir · Bağlantıyı düzeltin.", "The connection definition is invalid ("
                    + e.getMessage() + ") · Database / service names may contain only letters, digits, '_', '.', '$', '#', "
                    + "'-' · Fix the connection."))
                    : Msg.t("Veritabanı sürücüsü çalışmadı (" + raw + ") · Sürücü eksik ya da bağlantı "
                    + "biçimini kabul etmedi · Yöneticinize bildirin.", "The database driver failed ("
                    + raw + ") · The driver is missing or rejected the connection format · Tell your "
                    + "administrator.");
            default -> raw + DbQueryErrors.sqlStateSuffix(e, type);
        };
        if (DbQueryErrors.DB_TIMEOUT.equals(code) && fired) {
            text = Msg.t("Sorgu süre sınırını aştı ve iptal edildi · Veritabanı yanıt vermedi · Sorguyu hızlandırın ya da zaman "
                    + "aşımını artırın.", "The query exceeded the time limit and was cancelled · The database did not answer "
                    + "· Speed up the query or raise the timeout.");
        }
        if (log.isDebugEnabled()) log.debug("Veritabanı sorgusu başarısız ({} {}): {}", code, phase, e.getClass().getSimpleName());
        return new QueryResult(false, ms, 0, false, List.of(), List.of(), false, DbQueryErrors.mask(text, spec), code, null);
    }

    private static long elapsedMs(long t0) {
        return Math.max(0, (System.nanoTime() - t0) / 1_000_000L);
    }

    private static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** Hücrenin metin biçimi (mail / alarm satırları için) — sayı düz yazımla. */
    static String cellToText(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal bd) return bd.toPlainString();
        if (v instanceof BigInteger bi) return bi.toString();
        return String.valueOf(v);
    }
}
