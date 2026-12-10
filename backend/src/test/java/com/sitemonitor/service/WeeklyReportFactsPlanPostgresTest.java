package com.sitemonitor.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.it.PostgresIntegration;
import com.sitemonitor.it.PostgresIt;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.IncidentPostmortemRepository;
import com.sitemonitor.repository.IncidentRecordRepository;
import com.sitemonitor.service.schema.DeferredIndexBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Haftalık raporun "Sistemden ekle" ve öneri sorgularının planı GERÇEK PostgreSQL'de, üretime benzer veriyle (inceleme
 * 2026-11-26, D9) — {@code mvn -Ppostgres-it test}.
 *
 * <p>Repository metotları gerçekten çağrılır (canlı şemada bu takımın satırı yok — boş döner), Hibernate'in ÜRETTİĞİ SQL
 * yakalanır ({@code org.hibernate.SQL}) ve planı bir LABORATUVAR şemasında okunur: canlı şemanın tabloları + dizinleri +
 * ertelenmiş katalog; 1 yıllık 300 000 alarm (20 000 alan adı, 400 takım, son 200'ü açık), 20 000 envanter satırı, 50 000
 * olay kaydı, 10 000 postmortem. Rapor haftası verinin SON haftalarından biri (rapor düzenlenebilir pencerede — "Sistemden
 * ekle" düzenleyicide kullanılır).
 *
 * <p>Üç kanıt: (1) özel planda büyük tablo baştan sona TARANMAZ; (2) genel planda tarama varsa tahmini maliyeti özel
 * planınkinden yüksektir — PostgreSQL plan önbelleği özel planda kalır ({@code choose_custom_plan}); (3) sorgu GERÇEKTEN
 * çalıştırılır ({@code EXPLAIN ANALYZE}) ve tabloda incelenen satır (döndürülen + süzgeçle elenen) tablonun %10'unu aşmaz.
 * Üçüncüsü özellikle kesinti sorgusu için: {@code ORDER BY created_at DESC LIMIT} geri yönlü dizin taramasını cazip kılar;
 * takımın haftada 201'den az kesintisi olduğunda (olağan durum) böyle bir tarama yılın TÜM alarmlarını okur — salt
 * {@code EXPLAIN} bunu "Seq Scan yok" diye geçirirdi.
 *
 * <p>Bilinen sınır (sapmalar notu): çok eski bir haftada {@code resolved_at >= başlangıç} kolu o haftadan bu yana çözülen
 * tüm alarmları kapsar (Kesinti Takvimi ile aynı pencere kuralı); bu test güncel haftayı ölçer.
 * Diğer testlerin satırlarına ve istatistiklerine dokunulmaz; şema sonda düşürülür.
 */
@PostgresIntegration
class WeeklyReportFactsPlanPostgresTest {

    private static final String LAB = "wr_plan_" + UUID.randomUUID().toString().substring(0, 8);
    /** Canlı şemada satırı olmayan takım — repository çağrıları boş döner. */
    private static final long TEAM = 9_131_007L;
    /** Laboratuvarda 400 takımdan biri. */
    private static final long LAB_TEAM = 137L;
    /** 2026-W46: İstanbul Pzt 2026-11-09 00:00 = 2026-11-08T21:00:00Z → 2026-11-15T21:00:00Z (verinin son haftalarından). */
    private static final String FROM = "2026-11-08T21:00:00";
    private static final String TO = "2026-11-15T21:00:00";
    private static final int ALERTS = 300_000;
    private static final int INVENTORY = 20_000;
    private static final int INCIDENTS = 50_000;
    /** Tabloda incelenebilecek satır payı (gerçek çalıştırma): döndürülen + süzgeçle / yeniden denetimle elenen. */
    private static final double MAX_EXAMINED_SHARE = 0.10;
    private static final Pattern IN_OR_MARK = Pattern.compile("(?i)\\bin\\s*\\(((?:\\s*\\?\\s*,)*\\s*\\?\\s*)\\)|\\?");
    private static final Pattern COST = Pattern.compile("cost=([0-9.]+)\\.\\.([0-9.]+)");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JdbcTemplate jdbc() { return PostgresIt.app().jdbc(); }

    private static <T> T bean(Class<T> type) { return PostgresIt.app().bean(type); }

    @BeforeAll
    static void lab() throws Exception {
        CompletableFuture<DeferredIndexBuilder.Result> run = DeferredIndexBuilder.lastRun();
        if (run != null) run.get(5, TimeUnit.MINUTES);
        String live = jdbc().queryForObject("SELECT current_schema()", String.class);
        jdbc().execute("CREATE SCHEMA " + LAB);
        clone(live, "alert_events");
        clone(live, "certificate_inventory");
        clone(live, "incident_records");
        clone(live, "incident_postmortems");

        // 300 000 alarm, 1 yıl boyunca her 105 sn'de bir (2025-11-20 → ~2026-11-19), alan adları ve takımlar iç içe;
        // üçte biri damgasız (envanterden sahiplenilen türev izleme); 40 dk'da çözülür, son 200'ü hâlâ açık; ayrıca yıl
        // boyunca dağılmış ~1 400 uzun süredir açık alarm (s % 211 = 0 — "haftadan önce açılıp hâlâ açık" parçası)
        String created = "to_char(timestamp '2025-11-20' + s * interval '105 second', 'YYYY-MM-DD\"T\"HH24:MI:SS')";
        String resolvedAt = "to_char(timestamp '2025-11-20' + s * interval '105 second' + interval '40 minute',"
                + " 'YYYY-MM-DD\"T\"HH24:MI:SS')";
        String isResolved = "(s < " + (ALERTS - 200) + " AND s % 211 <> 0)";
        jdbc().execute("INSERT INTO " + LAB + ".alert_events (domain, alert_type, alert_level, team_id, created_at, resolved,"
                + " resolved_at, acknowledged, context_json)"
                + " SELECT 'd' || (s % " + INVENTORY + ") || '.example.test',"
                + " (ARRAY['HTTP_DOWN','PORT_DOWN','PING_DOWN','HTTP_SLOW','KEYWORD_SLOW','DNS_FAILURE'])[1 + s % 6], 'HIGH',"
                + " CASE WHEN s % 3 = 0 THEN NULL ELSE s % 400 END, " + created + ", " + isResolved + ","
                + " CASE WHEN " + isResolved + " THEN " + resolvedAt + " END, false, '{}'"
                + " FROM generate_series(0, " + (ALERTS - 1) + ") s ORDER BY s");
        jdbc().execute("INSERT INTO " + LAB + ".certificate_inventory (domain, port, team_id, ug_team_id, active)"
                + " SELECT 'd' || i || '.example.test', 443, i % 400, (i + 7) % 400, i % 10 <> 0"
                + " FROM generate_series(0, " + (INVENTORY - 1) + ") i ORDER BY i");
        // 50 000 olay kaydı, 1 yıl boyunca her 630 sn'de bir; beşte biri takımsız (açan takımla sayılır)
        String occurred = "to_char(timestamp '2025-11-20' + s * interval '630 second', 'YYYY-MM-DD\"T\"HH24:MI:SS')";
        jdbc().execute("INSERT INTO " + LAB + ".incident_records (title, occurred_at, severity, status, category, team_id,"
                + " created_by_team_id, sla_breached)"
                + " SELECT 'Olay ' || s, " + occurred + ", 'HIGH', 'RESOLVED', 'APPLICATION',"
                + " CASE WHEN s % 5 = 0 THEN NULL ELSE s % 400 END, s % 400, s % 7 = 0"
                + " FROM generate_series(0, " + (INCIDENTS - 1) + ") s ORDER BY s");
        jdbc().execute("INSERT INTO " + LAB + ".incident_postmortems (incident_id, status)"
                + " SELECT id, CASE WHEN id % 2 = 0 THEN 'PUBLISHED' ELSE 'DRAFT' END FROM " + LAB + ".incident_records"
                + " WHERE id % 5 = 0");
        for (String t : List.of("alert_events", "certificate_inventory", "incident_records", "incident_postmortems")) {
            jdbc().execute("VACUUM (ANALYZE) " + LAB + "." + t);
        }
    }

    @AfterAll
    static void dropLab() {
        jdbc().execute("DROP SCHEMA IF EXISTS " + LAB + " CASCADE");
    }

    /** Tabloyu laboratuvara kopyalar: kolonlar (NOT NULL'suz — tohum yalnız gereken kolonları yazar), canlı dizinler, katalog. */
    private static void clone(String live, String table) {
        jdbc().execute("CREATE TABLE " + LAB + "." + table + " (LIKE " + live + "." + table
                + " INCLUDING DEFAULTS INCLUDING IDENTITY)");
        for (String col : jdbc().queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = ?"
                + " AND table_name = ? AND is_nullable = 'NO' AND column_name <> 'id'", String.class, LAB, table)) {
            jdbc().execute("ALTER TABLE " + LAB + "." + table + " ALTER COLUMN \"" + col + "\" DROP NOT NULL");
        }
        for (String def : jdbc().queryForList("SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND tablename = ?",
                String.class, live, table)) {
            jdbc().execute(def.replace(" ON " + live + "." + table + " ", " ON " + LAB + "." + table + " "));
        }
        for (DeferredIndexBuilder.Spec s : DeferredIndexBuilder.CATALOG) {
            if (!s.table().equals(table)) continue;
            jdbc().execute(s.postgresDdl().replaceFirst("(?i)\\s+CONCURRENTLY\\s+", " ")
                    .replace(" ON " + table + "(", " ON " + LAB + "." + table + "("));
        }
    }

    /** Çağrının BU iş parçacığında Hibernate'e ürettirdiği SQL'ler ({@code org.hibernate.SQL} DEBUG). */
    private static List<String> sqlOf(Runnable call) {
        Logger sql = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level prev = sql.getLevel();
        boolean additive = sql.isAdditive();
        ListAppender<ILoggingEvent> app = new ListAppender<>();
        app.start();
        sql.addAppender(app);
        sql.setAdditive(false);
        sql.setLevel(Level.DEBUG);
        String thread = Thread.currentThread().getName();
        try {
            call.run();
        } finally {
            sql.setLevel(prev);
            sql.setAdditive(additive);
            sql.detachAppender(app);
        }
        return app.list.stream().filter(e -> thread.equals(e.getThreadName())).map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** Tabloyu (virgüllü birleşimde de) adıyla anan ilk SELECT. */
    private static String select(List<String> sqls, String table) {
        Pattern named = Pattern.compile("(?<![a-z0-9_])" + Pattern.quote(table) + "(?![a-z0-9_])");
        for (String s : sqls) {
            String l = s.toLowerCase(Locale.ROOT);
            if (l.trim().startsWith("select") && named.matcher(l).find()) return s;
        }
        throw new AssertionError("yakalanmadı (" + table + "): " + sqls);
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

    private static String literal(Object v) {
        return v instanceof Number || v instanceof Boolean ? v.toString() : "'" + v.toString().replace("'", "''") + "'";
    }

    /**
     * Değerleri SQL metnindeki sırayla yerine koyar. {@link List} değer bir {@code in (?, …)} listesini doldurur (Hibernate'in
     * 2'nin kuvvetine dolgusu son değeri tekrarlar); tek {@code ?} yerine gelen liste dizi olur ({@code = any(?)} biçimi).
     * Sayı tutmazsa test durur (Hibernate SQL'i değişti).
     */
    private static String bind(String sql, Object... values) {
        StringBuilder out = new StringBuilder();
        Matcher m = IN_OR_MARK.matcher(sql);
        int last = 0, n = 0;
        while (m.find()) {
            out.append(sql, last, m.start());
            if (n >= values.length) throw new AssertionError("değer eksik (" + values.length + "): " + sql);
            Object v = values[n++];
            if (m.group(1) != null) {
                if (!(v instanceof List<?> list) || list.isEmpty()) throw new AssertionError("liste bekleniyordu (" + n + "): " + sql);
                int marks = (int) m.group(1).chars().filter(c -> c == '?').count();
                List<String> parts = new ArrayList<>();
                for (int i = 0; i < marks; i++) parts.add(literal(list.get(Math.min(i, list.size() - 1))));
                out.append("in (").append(String.join(",", parts)).append(")");
            } else if (v instanceof List<?> list) {
                out.append("ARRAY[").append(String.join(",", list.stream().map(WeeklyReportFactsPlanPostgresTest::literal)
                        .toList())).append("]");
            } else {
                out.append(literal(v));
            }
            last = m.end();
        }
        out.append(sql.substring(last));
        if (n != values.length) throw new AssertionError("fazla değer (" + values.length + " / " + n + "): " + sql);
        return out.toString();
    }

    /** Gerçek değerlerle özel plan (çalıştırmadan). */
    private static String customPlan(String bound) {
        return explain("EXPLAIN " + bound);
    }

    /** Gerçek değerlerle ÇALIŞTIRILAN plan (JSON) — incelenen satır sayısı için. */
    private static String analyzedPlan(String bound) {
        return explain("EXPLAIN (ANALYZE, FORMAT JSON) " + bound);
    }

    /** Genel plan: {@code ?} → {@code $n} (basit sorgu kipinde ayrı oturum — GENERIC_PLAN parametresiz basit sorgu ister). */
    private static String genericPlan(String sql) {
        StringBuilder positional = new StringBuilder();
        int n = 0;
        for (char ch : sql.toCharArray()) {
            if (ch == '?') positional.append('$').append(++n); else positional.append(ch);
        }
        return explain("EXPLAIN (GENERIC_PLAN) " + positional);
    }

    /** Planın kök düğümünün toplam tahmini maliyeti. */
    private static double totalCost(String plan) {
        Matcher m = COST.matcher(plan);
        if (!m.find()) throw new AssertionError("maliyet okunamadı:\n" + plan);
        return Double.parseDouble(m.group(2));
    }

    /**
     * Çalıştırılan planda {@code table} üzerindeki tarama düğümlerinin incelediği satır: (döndürülen + süzgeçle elenen +
     * yeniden denetimle elenen) × döngü. PostgreSQL bu sayıları döngü başına ortalama verir.
     */
    private static long examined(String jsonPlan, String table) {
        try {
            JsonNode root = JSON.readTree(jsonPlan.trim());
            return Math.round(walk(root.get(0).get("Plan"), table));
        } catch (IOException e) {
            throw new IllegalStateException("JSON plan okunamadı:\n" + jsonPlan, e);
        }
    }

    private static double walk(JsonNode node, String table) {
        if (node == null || node.isMissingNode()) return 0;
        double sum = 0;
        if (table.equals(node.path("Relation Name").asText(""))) {
            double loops = node.path("Actual Loops").asDouble(1);
            sum += (node.path("Actual Rows").asDouble(0) + node.path("Rows Removed by Filter").asDouble(0)
                    + node.path("Rows Removed by Index Recheck").asDouble(0)) * loops;
        }
        for (JsonNode child : node.path("Plans")) sum += walk(child, table);
        return sum;
    }

    private static boolean hasLimit(String sql) {
        String l = sql.toLowerCase(Locale.ROOT);
        return l.contains(" limit ?") || l.contains("fetch first ?") || l.contains("offset ?");
    }

    private static Object[] withLimit(String sql, int limit, Object... values) {
        List<Object> v = new ArrayList<>(List.of(values));
        if (hasLimit(sql)) v.add(limit);
        return v.toArray();
    }

    private static void assertNoSeqScan(String what, String plan, String... tables) {
        for (String t : tables) {
            assertThat(plan).as("%s — %s baştan sona taranmamalı:%n%s", what, t, plan).doesNotContain("Seq Scan on " + t);
        }
    }

    /** Genel planda tarama varsa plan önbelleği onu SEÇMEMELİ: tahmini maliyeti özel planınkinden yüksek olmalı. */
    private static void assertGenericNotPreferred(String what, String custom, String generic, String... tables) {
        boolean scans = false;
        for (String t : tables) scans |= generic.contains("Seq Scan on " + t);
        if (!scans) return;
        assertThat(totalCost(generic)).as("%s — genel plan tarıyor ve özel plandan ucuz görünüyor (önbellek onu seçer):%n"
                + "özel:%n%s%ngenel:%n%s", what, custom, generic).isGreaterThan(totalCost(custom));
    }

    /** Gerçek çalıştırmada {@code table}'ın en çok %10'u incelenir (geri yönlü tüm-dizin taraması yakalanır). */
    private static void assertExaminedShare(String what, String bound, String table, int tableRows) {
        String analyzed = analyzedPlan(bound);
        long seen = examined(analyzed, table);
        assertThat(seen).as("%s — %s üzerinde incelenen satır %d / %d (en çok %%%d):%n%s", what, table, seen, tableRows,
                Math.round(MAX_EXAMINED_SHARE * 100), analyzed).isLessThanOrEqualTo(Math.round(tableRows * MAX_EXAMINED_SHARE));
    }

    // ── Kesintiler ─────────────────────────────────────────────────────────────────────────────────────────────────

    private static final List<String> TYPES = OutageCalendarService.DOWN_TYPES;
    private static final List<String> CTX = OutageCalendarService.CONTEXT_TYPES.isEmpty() ? List.of("-")
            : OutageCalendarService.CONTEXT_TYPES;

    /** Üç parçanın Hibernate SQL'i (tavan dolmasın diye canlı şemada boş takım — üç sorgu da koşar). */
    private static List<String> outageParts(AlertEventRepository repo) {
        // Yalnız alert_events sorguları: aynı iş parçacığında araya giren başka bir okuma (ör. LDAP ayar önbelleği
        // yenilemesi) parça sayısını bozmasın (CI 2026-12-03: 4. sorgu ldap_settings'ti).
        List<String> sqls = sqlOf(() -> repo.findWeeklyOutageRows(TYPES, CTX, TEAM, FROM, TO, PageRequest.of(0, 201)))
                .stream().filter(s -> s.toLowerCase(Locale.ROOT).trim().startsWith("select"))
                .filter(s -> s.toLowerCase(Locale.ROOT).contains(" from alert_events "))
                // Yalnız üç parça (sıralı, sınırlı): aynı adlı iş parçacığından araya giren başka bir alert_events okuması
                // (CI 2026-12-10: açık alarm alan adlarının DISTINCT okuması) parça sayısını bozmasın
                .filter(s -> s.toLowerCase(Locale.ROOT).contains("order by ae1_0.created_at desc")).toList();
        assertThat(sqls).as("üç parça, sırayla (hafta içi, hâlâ açık, hafta başından sonra çözülen)").hasSize(3);
        return sqls;
    }

    /** Parça SQL'ine laboratuvar değerleri (sıra JPQL'deki gibi; bkz. {@link AlertEventRepository#findWeeklyOutageRows}). */
    private static String bindPart(int part, String sql, long team, String from, String to, int limit) {
        return switch (part) {
            case 0 -> bind(sql, withLimit(sql, limit, CTX, TYPES, from, to, team, team, team));
            case 1 -> bind(sql, withLimit(sql, limit, CTX, TYPES, from, team, team, team));
            default -> bind(sql, withLimit(sql, limit, CTX, TYPES, from, from, team, team, team));
        };
    }

    /** Bağlanmış SELECT'i laboratuvar şemasında çalıştırır — satırlar sütun sırasıyla. */
    private static List<Object[]> runInLab(String bound) {
        PostgresIt.Config cfg = PostgresIt.config();
        try (Connection c = DriverManager.getConnection(cfg.url(), cfg.user(), cfg.password());
             Statement st = c.createStatement()) {
            st.execute("SET search_path TO " + LAB);
            List<Object[]> out = new ArrayList<>();
            try (ResultSet rs = st.executeQuery(bound)) {
                int n = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    Object[] row = new Object[n];
                    for (int i = 0; i < n; i++) row[i] = rs.getObject(i + 1);
                    out.add(row);
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("laboratuvar sorgusu çalışmadı: " + bound, e);
        }
    }

    private static List<String> keys(List<Object[]> rows) {
        return rows.stream().map(java.util.Arrays::deepToString).toList();
    }

    @Test
    @DisplayName("PostgreSQL: kesinti adaylarının ÜÇ parçası (findWeeklyOutageRows) güncel haftada alarm tablosunu taramaz, yılı okumaz")
    void outageRowsDoNotScan() {
        AlertEventRepository repo = bean(AlertEventRepository.class);
        List<String> parts = outageParts(repo);
        String[] names = { "findWeeklyOutageRowsOpenedIn", "findWeeklyOutageRowsStillOpen", "findWeeklyOutageRowsResolvedSince" };
        for (int p = 0; p < 3; p++) {
            String sql = parts.get(p);
            String bound = bindPart(p, sql, LAB_TEAM, FROM, TO, 201);
            String custom = customPlan(bound);
            // Envanterin EXISTS'i karma alt plan (tek tarama) ya da satır başına dizin araması olabilir — ikisi de ucuz; kanıt
            // alarm tablosu üzerinde.
            assertNoSeqScan(names[p], custom, "alert_events");
            assertGenericNotPreferred(names[p], custom, genericPlan(sql), "alert_events");
            assertExaminedShare(names[p], bound, "alert_events", ALERTS);
        }
        assertThat(repo.findWeeklyOutageRows(TYPES, CTX, TEAM, FROM, TO, PageRequest.of(0, 5))).isEmpty();
    }

    @Test
    @DisplayName("PostgreSQL: üç parçanın birleşimi bölünmeden ÖNCEKİ tek sorguyla BİREBİR aynı (gerçek veri, birkaç takım, tavan, eski hafta)")
    void outagePartsEqualSingleQuery() {
        AlertEventRepository repo = bean(AlertEventRepository.class);
        List<String> parts = outageParts(repo);
        jakarta.persistence.EntityManager em = bean(jakarta.persistence.EntityManagerFactory.class).createEntityManager();
        String single;
        try {
            single = select(sqlOf(() -> em.createQuery(WeeklyReportFactsServiceTest.SINGLE_OUTAGE_JPQL)
                    .setParameter("types", TYPES).setParameter("contextTypes", CTX).setParameter("team", TEAM)
                    .setParameter("start", FROM).setParameter("end", TO).setMaxResults(201).getResultList()), "alert_events");
        } finally {
            em.close();
        }
        String[][] weeks = { { FROM, TO }, { "2026-11-15T21:00:00", "2026-11-22T21:00:00" },
                { "2026-06-14T21:00:00", "2026-06-21T21:00:00" } };
        int checked = 0;
        for (String[] w : weeks) {
            for (long team : new long[] { LAB_TEAM, 5L, 250L, 399L }) {
                for (int limit : new int[] { 1, 7, 50, 201, 5000 }) {
                    // Tek sorgu: CASE … IN (bağlam), alert_type IN (türler), created_at < son, created_at >= baş,
                    // resolved_at >= baş, takım × 3 [, LIMIT]
                    List<Object[]> expected = runInLab(bind(single, withLimit(single, limit, CTX, TYPES, w[1], w[0], w[0],
                            team, team, team)));
                    List<Object[]> a = runInLab(bindPart(0, parts.get(0), team, w[0], w[1], limit));
                    int rest = limit - a.size();
                    List<Object[]> b = rest > 0 ? runInLab(bindPart(1, parts.get(1), team, w[0], w[1], rest)) : List.of();
                    List<Object[]> c = rest > 0 ? runInLab(bindPart(2, parts.get(2), team, w[0], w[1], rest)) : List.of();
                    List<Object[]> actual = AlertEventRepository.mergeWeeklyOutageParts(a, b, c, limit);
                    assertThat(keys(actual)).as("hafta %s takım %d tavan %d", w[0], team, limit)
                            .containsExactlyElementsOf(keys(expected));
                    checked += expected.size();
                }
            }
        }
        assertThat(checked).as("karşılaştırma boş kümelerden ibaret değil").isGreaterThan(500);
    }

    @Test
    @DisplayName("PostgreSQL: kesinti sahipliği (findDomainOwnersInBounded) — olağan aday sayısında alan adı dizini; en çok 200 adayda tek geçiş")
    void domainOwnersUseDomainIndex() {
        CertificateInventoryRepository repo = bean(CertificateInventoryRepository.class);
        // Olağan: haftanın birkaç düzine envanter türevi kesintisi → dizin araması, tablonun küçük payı
        List<String> few = new ArrayList<>();
        for (int i = 0; i < 20; i++) few.add("d" + (i * 37) + ".example.test");
        String sqlFew = select(sqlOf(() -> repo.findDomainOwnersInBounded(few)), "certificate_inventory");
        String boundFew = bind(sqlFew, few);
        assertNoSeqScan("findDomainOwnersInBounded (20)", customPlan(boundFew), "certificate_inventory");
        assertExaminedShare("findDomainOwnersInBounded (20)", boundFew, "certificate_inventory", INVENTORY);
        // Tavan: aday en çok OUTAGE_CANDIDATES_MAX (200) olay → ≤ 200 alan adı. Küçük envanter tablosunda planlayıcı karma
        // ScalarArrayOp ile tek ardışık okumayı seçebilir (~ms) — kabul; şart: alan adı başına döngü YOK (tek geçiş).
        List<String> max = new ArrayList<>();
        for (int i = 0; i < WeeklyReportFactsService.OUTAGE_CANDIDATES_MAX; i++) max.add("d" + (i * 37) + ".example.test");
        String sqlMax = select(sqlOf(() -> repo.findDomainOwnersInBounded(max)), "certificate_inventory");
        assertSinglePass("findDomainOwnersInBounded (200)", bind(sqlMax, max), "certificate_inventory");
    }

    /** Tabloya tek tarama düğümü ve tek döngü (satır başına arama yok). */
    private static void assertSinglePass(String what, String bound, String table) {
        String analyzed = analyzedPlan(bound);
        try {
            List<JsonNode> nodes = new ArrayList<>();
            collect(JSON.readTree(analyzed.trim()).get(0).get("Plan"), table, nodes);
            assertThat(nodes).as("%s — %s üzerinde tek tarama düğümü:%n%s", what, table, analyzed).hasSize(1);
            assertThat(nodes.get(0).path("Actual Loops").asDouble(1)).as("%s — tek döngü:%n%s", what, analyzed)
                    .isLessThanOrEqualTo(1.0);
        } catch (IOException e) {
            throw new IllegalStateException(analyzed, e);
        }
    }

    private static void collect(JsonNode node, String table, List<JsonNode> out) {
        if (node == null || node.isMissingNode()) return;
        if (table.equals(node.path("Relation Name").asText(""))) out.add(node);
        for (JsonNode child : node.path("Plans")) collect(child, table, out);
    }

    // ── Olay kayıtları + öneriler ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("PostgreSQL: haftanın olayları (findWeeklyFacts) ve öneri sayıları olay tablosunu taramaz")
    void incidentQueriesDoNotScan() {
        IncidentRecordRepository repo = bean(IncidentRecordRepository.class);

        String facts = select(sqlOf(() -> repo.findWeeklyFacts(TEAM, FROM, TO, PageRequest.of(0, 51))), "incident_records");
        String boundFacts = bind(facts, withLimit(facts, 51, FROM, TO, LAB_TEAM, LAB_TEAM));
        String customFacts = customPlan(boundFacts);
        assertNoSeqScan("findWeeklyFacts", customFacts, "incident_records");
        assertGenericNotPreferred("findWeeklyFacts", customFacts, genericPlan(facts), "incident_records");
        assertExaminedShare("findWeeklyFacts", boundFacts, "incident_records", INCIDENTS);

        String sla = select(sqlOf(() -> repo.countWeeklySlaBreached(TEAM, FROM, TO)), "incident_records");
        String boundSla = bind(sla, FROM, TO, LAB_TEAM, LAB_TEAM);
        String customSla = customPlan(boundSla);
        assertNoSeqScan("countWeeklySlaBreached", customSla, "incident_records");
        assertGenericNotPreferred("countWeeklySlaBreached", customSla, genericPlan(sla), "incident_records");
        assertExaminedShare("countWeeklySlaBreached", boundSla, "incident_records", INCIDENTS);

        String pm = select(sqlOf(() -> repo.countWeeklyOpenPostmortems(TEAM, FROM, TO)), "incident_records");
        String boundPm = bind(pm, FROM, TO, LAB_TEAM, LAB_TEAM);
        String customPm = customPlan(boundPm);
        assertNoSeqScan("countWeeklyOpenPostmortems", customPm, "incident_records", "incident_postmortems");
        assertGenericNotPreferred("countWeeklyOpenPostmortems", customPm, genericPlan(pm),
                "incident_records", "incident_postmortems");
        assertExaminedShare("countWeeklyOpenPostmortems", boundPm, "incident_records", INCIDENTS);

        assertThat(repo.findWeeklyFacts(TEAM, FROM, TO, PageRequest.of(0, 51))).isEmpty();
        assertThat(repo.countWeeklySlaBreached(TEAM, FROM, TO)).isZero();
        assertThat(repo.countWeeklyOpenPostmortems(TEAM, FROM, TO)).isZero();
    }

    @Test
    @DisplayName("PostgreSQL: postmortem durumları (statusForBounded, ≤ 51 kimlik) olay kimliği dizininden — tek sorgu")
    void postmortemStatusUsesIncidentIdIndex() {
        IncidentPostmortemRepository repo = bean(IncidentPostmortemRepository.class);
        List<Long> ids = new ArrayList<>();
        for (long i = 1; i <= 51; i++) ids.add(i * 25);
        List<String> sqls = sqlOf(() -> repo.statusForBounded(ids));
        assertThat(sqls).as("tek sorgu").hasSize(1);
        String sql = select(sqls, "incident_postmortems");
        assertNoSeqScan("statusForBounded", customPlan(bind(sql, ids)), "incident_postmortems");
        assertNoSeqScan("statusForBounded (genel)", genericPlan(sql), "incident_postmortems");
    }

    // ── Sertifika yenilemeleri ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("PostgreSQL: takımın etkin alan adları (findActiveDomainsOfTeam) takım dizinlerinden — envanter taranmaz")
    void activeDomainsOfTeamUseTeamIndexes() {
        CertificateInventoryRepository repo = bean(CertificateInventoryRepository.class);
        String sql = select(sqlOf(() -> repo.findActiveDomainsOfTeam(TEAM, PageRequest.of(0, 5001))), "certificate_inventory");
        String bound = bind(sql, withLimit(sql, 5001, LAB_TEAM, LAB_TEAM));
        String custom = customPlan(bound);
        assertNoSeqScan("findActiveDomainsOfTeam", custom, "certificate_inventory");
        assertGenericNotPreferred("findActiveDomainsOfTeam", custom, genericPlan(sql), "certificate_inventory");
        // ORDER BY domain LIMIT: alan adı dizininde süzgeçli ileri tarama takımın 100 alan adı için tüm envanteri okurdu
        assertExaminedShare("findActiveDomainsOfTeam", bound, "certificate_inventory", INVENTORY);
        assertThat(repo.findActiveDomainsOfTeam(TEAM, PageRequest.of(0, 10))).isEmpty();
    }
}
