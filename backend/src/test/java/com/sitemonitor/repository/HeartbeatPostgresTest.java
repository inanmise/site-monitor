package com.sitemonitor.repository;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sitemonitor.it.PostgresIntegration;
import com.sitemonitor.it.PostgresIt;
import com.sitemonitor.model.HeartbeatEvent;
import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.service.heartbeat.HeartbeatKeys;
import com.sitemonitor.service.heartbeat.HeartbeatMonitorSchemaPatch;
import com.sitemonitor.service.schema.DeferredIndexBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Nabız izlemenin PostgreSQL'e özgü güvenceleri ({@code mvn -Ppostgres-it test}):
 * <ul>
 *   <li>{@code ux_hbm_name_lower} açılıştan sonra yerinde; yama idempotent; büyük-küçük harf farkıyla aynı ad reddedilir.</li>
 *   <li>{@code dedupe_key} tekil: aynı MISSED / çalışma satırı ikinci kez yazılamaz ("zaten kayıtlı").</li>
 *   <li>Canlı durumun koşullu UPDATE'leri yalnız İLERİ gider (sıra dışı sinyal 0 satır), anahtar döndürme okunan özete CAS,
 *       ilk anahtar yalnız anahtarsızken, önbellek vadesi okunan çapaya koşullu.</li>
 *   <li>Plan: geçmiş sayfası (genel plan), izleme başına son sonuç (MAX biçimi) ve izleme başına sınır sayımı bileşik dizinden —
 *       olay tablosu baştan sona taranmaz. Plan bir laboratuvar şemasında (gerçek dizinler + katalog dizinleri, 40 izleme ×
 *       3000 olay) okunur; SQL Hibernate'in ürettiğidir.</li>
 * </ul>
 */
@PostgresIntegration
class HeartbeatPostgresTest {

    private static final String LAB = "hb_plan_" + UUID.randomUUID().toString().substring(0, 8);

    private static JdbcTemplate jdbc() { return PostgresIt.app().jdbc(); }

    private static <T> T bean(Class<T> type) { return PostgresIt.app().bean(type); }

    @BeforeAll
    static void lab() throws Exception {
        CompletableFuture<DeferredIndexBuilder.Result> run = DeferredIndexBuilder.lastRun();
        if (run != null) run.get(5, TimeUnit.MINUTES);
        String live = jdbc().queryForObject("SELECT current_schema()", String.class);
        jdbc().execute("CREATE SCHEMA " + LAB);
        clone(live, "heartbeat_monitors");
        clone(live, "heartbeat_events");
        jdbc().execute("INSERT INTO " + LAB + ".heartbeat_monitors (id, name, active, public_id, grace_seconds, armed_ms)"
                + " SELECT m, 'hb-plan-' || m, true, 'hb_plan' || m, 300, 0 FROM generate_series(901, 940) m");
        // 40 izleme × 3000 olay (10 dk'da bir), zaman sırasıyla iç içe; her 50'de bir START (ok NULL)
        String at = "to_char(timestamp '2026-10-01' + s * interval '600 second', 'YYYY-MM-DD\"T\"HH24:MI:SS')";
        jdbc().execute("INSERT INTO " + LAB + ".heartbeat_events (monitor_id, received_at, received_ms, signal, ok, late)"
                + " SELECT m, " + at + ", 1790000000000 + s * 600000,"
                + " CASE WHEN s % 50 = 0 THEN 'START' WHEN s % 97 = 0 THEN 'FAIL' ELSE 'SUCCESS' END,"
                + " CASE WHEN s % 50 = 0 THEN NULL WHEN s % 97 = 0 THEN false ELSE true END, false"
                + " FROM generate_series(0, 2999) s CROSS JOIN generate_series(901, 940) m ORDER BY s, m");
        jdbc().execute("VACUUM (ANALYZE) " + LAB + ".heartbeat_monitors");
        jdbc().execute("VACUUM (ANALYZE) " + LAB + ".heartbeat_events");
    }

    @AfterAll
    static void dropLab() {
        jdbc().execute("DROP SCHEMA IF EXISTS " + LAB + " CASCADE");
    }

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

    private static HeartbeatMonitor monitor(String name) {
        HeartbeatMonitor m = new HeartbeatMonitor();
        m.setName(name);
        m.setActive(true);
        m.setTeamId(1L);
        m.setPublicId(HeartbeatKeys.newPublicId());
        m.setArmedMs(0L);
        m.setGraceSeconds(300);
        m.setIntervalSeconds(3600);
        return m;
    }

    // ── Tekillik ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("ux_hbm_name_lower yerinde (yama idempotent); başka takımdan büyük-küçük harf farkıyla aynı ad reddedilir")
    void nameIndexRejectsCaseVariant() {
        assertThat(jdbc().queryForObject("SELECT to_regclass('ux_hbm_name_lower') IS NOT NULL", Boolean.class)).isTrue();
        assertThat(new HeartbeatMonitorSchemaPatch(jdbc()).apply()).as("ikinci uygulama hiçbir şey yapmaz").isFalse();
        HeartbeatMonitorRepository repo = bean(HeartbeatMonitorRepository.class);
        String base = "it-hb-" + UUID.randomUUID();
        try {
            repo.save(monitor(base));
            assertThat(repo.existsDuplicateName(base.toUpperCase(Locale.ROOT), null)).isTrue();
            HeartbeatMonitor other = monitor(base.toUpperCase(Locale.ROOT));
            other.setTeamId(2L);
            assertThatThrownBy(() -> repo.save(other)).isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            jdbc().update("DELETE FROM heartbeat_monitors WHERE LOWER(name) = LOWER(?)", base);
        }
    }

    @Test
    @DisplayName("dedupe_key tekil: aynı MISSED satırı ikinci kez yazılamaz; NULL anahtarlı satırlar serbest")
    void dedupeKeyUnique() {
        HeartbeatEventRepository repo = bean(HeartbeatEventRepository.class);
        String dk = "miss:-77:" + System.nanoTime();
        try {
            repo.saveAndFlush(event(-77L, "MISSED", dk));
            assertThat(repo.existsByDedupeKey(dk)).isTrue();
            assertThatThrownBy(() -> repo.saveAndFlush(event(-77L, "MISSED", dk)))
                    .isInstanceOf(DataIntegrityViolationException.class);
            repo.saveAndFlush(event(-77L, "SUCCESS", null));
            repo.saveAndFlush(event(-77L, "SUCCESS", null));
        } finally {
            jdbc().update("DELETE FROM heartbeat_events WHERE monitor_id = -77");
        }
    }

    private static HeartbeatEvent event(long monitorId, String signal, String dedupe) {
        HeartbeatEvent e = new HeartbeatEvent();
        e.setMonitorId(monitorId);
        e.setReceivedMs(1_800_000_000_000L);
        e.setReceivedAt("2027-01-15T08:00:00");
        e.setSignal(signal);
        e.setOk(!"MISSED".equals(signal));
        e.setDedupeKey(dedupe);
        return e;
    }

    // ── Koşullu yazımlar ─────────────────────────────────────────────────────

    @Test
    @DisplayName("canlı durum yalnız ileri: sıra dışı sonuç / başlangıç 0 satır; vade önbelleği okunan çapaya koşullu")
    void forwardOnlyStateUpdates() {
        HeartbeatMonitorRepository repo = bean(HeartbeatMonitorRepository.class);
        HeartbeatMonitor m = repo.save(monitor("it-hb-cas-" + UUID.randomUUID()));
        try {
            assertThat(repo.recordSuccess(m.getId(), 1_000L, false, null, null, 0, null, "10.0.0.1", 3_601_000L)).isEqualTo(1);
            assertThat(repo.recordSuccess(m.getId(), 500L, false, null, null, 0, null, "10.0.0.1", 9L)).isZero();
            assertThat(repo.recordFail(m.getId(), 900L, null, null, 1, "x", "10.0.0.1", 9L)).isZero();
            assertThat(repo.recordFail(m.getId(), 2_000L, "r", 50L, 3, "disk dolu", "10.0.0.2", 3_602_000L)).isEqualTo(1);
            assertThat(repo.recordStart(m.getId(), 3_000L, "r2", "10.0.0.3")).isEqualTo(1);
            assertThat(repo.recordStart(m.getId(), 2_500L, "r1", "10.0.0.3")).isZero();
            HeartbeatMonitor r = repo.findById(m.getId()).orElseThrow();
            assertThat(r.getLastTerminalMs()).isEqualTo(2_000L);
            assertThat(r.getLastSuccessMs()).isEqualTo(1_000L);
            assertThat(r.getLastFailMs()).isEqualTo(2_000L);
            assertThat(r.getLastStartMs()).isEqualTo(3_000L);
            assertThat(r.getLastSignal()).isEqualTo("START");
            assertThat(r.getLastPingMs()).isEqualTo(3_000L);
            assertThat(r.getLastExitCode()).isEqualTo(3);

            assertThat(repo.updateDueIfAnchor(m.getId(), 7_000L, 1_000L, 0L)).as("eski çapa").isZero();
            assertThat(repo.updateDueIfAnchor(m.getId(), 7_000L, 2_000L, 99L)).as("başka kurulma anı").isZero();
            assertThat(repo.updateDueIfAnchor(m.getId(), 7_000L, 2_000L, 0L)).isEqualTo(1);
            assertThat(repo.findById(m.getId()).orElseThrow().getDueMs()).isEqualTo(7_000L);
            assertThat(repo.rearm(m.getId(), 50_000L)).isEqualTo(1);
            HeartbeatMonitor re = repo.findById(m.getId()).orElseThrow();
            assertThat(re.getArmedMs()).isEqualTo(50_000L);
            assertThat(re.getDueMs()).isNull();
        } finally {
            jdbc().update("DELETE FROM heartbeat_monitors WHERE id = ?", m.getId());
        }
    }

    @Test
    @DisplayName("anahtar: ilk anahtar yalnız anahtarsızken; döndürme okunan özete CAS (eşzamanlı döndürme 0 satır); önceki anahtar bitirilir")
    void keyCas() {
        HeartbeatMonitorRepository repo = bean(HeartbeatMonitorRepository.class);
        HeartbeatMonitor m = repo.save(monitor("it-hb-key-" + UUID.randomUUID()));
        try {
            String h1 = HeartbeatKeys.hash(HeartbeatKeys.newKey()), h2 = HeartbeatKeys.hash(HeartbeatKeys.newKey());
            assertThat(repo.setFirstKey(m.getId(), h1, "enc:v1:bir", "…aaaa", "2027-01-15T08:00:00", "Test", 77_000L)).isEqualTo(1);
            HeartbeatMonitor first = repo.findById(m.getId()).orElseThrow();
            assertThat(first.getKeyEnc()).as("görüntüleme kopyası özetle aynı UPDATE'te").isEqualTo("enc:v1:bir");
            assertThat(first.getArmedMs()).as("ilk anahtar izlemeyi yeniden kurar").isEqualTo(77_000L);
            assertThat(first.getDueMs()).isNull();
            assertThat(repo.setFirstKey(m.getId(), h2, "enc:v1:iki", "…bbbb", "2027-01-15T08:00:00", "Test", 88_000L)).isZero();
            assertThat(repo.findById(m.getId()).orElseThrow().getArmedMs()).as("ikinci deneme yazmaz").isEqualTo(77_000L);
            assertThat(repo.rotateKeyIfHash(m.getId(), h2, h2, "enc:v1:iki", "…bbbb", "2027-01-15T09:00:00", "Test", h1, 99L))
                    .as("okunan özet değişmiş").isZero();
            assertThat(repo.findById(m.getId()).orElseThrow().getKeyEnc()).as("kaybeden CAS kopyayı yazmaz").isEqualTo("enc:v1:bir");
            assertThat(repo.rotateKeyIfHash(m.getId(), h1, h2, "enc:v1:iki", "…bbbb", "2027-01-15T09:00:00", "Test", h1, 99L)).isEqualTo(1);
            HeartbeatMonitor r = repo.findById(m.getId()).orElseThrow();
            assertThat(r.getKeyHash()).isEqualTo(h2);
            assertThat(r.getKeyEnc()).isEqualTo("enc:v1:iki");
            // Şifreleyici yokken (null) kopya NULL yazılır — PostgreSQL null bağlamayı kabul eder
            String h3 = HeartbeatKeys.hash(HeartbeatKeys.newKey());
            assertThat(repo.rotateKeyIfHash(m.getId(), h2, h3, null, "…cccc", "2027-01-15T10:00:00", "Test", null, null)).isEqualTo(1);
            assertThat(repo.findById(m.getId()).orElseThrow().getKeyEnc()).isNull();
            assertThat(repo.rotateKeyIfHash(m.getId(), h3, h2, "enc:v1:iki", "…bbbb", "2027-01-15T11:00:00", "Test", h1, 99L)).isEqualTo(1);
            assertThat(r.getPrevKeyHash()).isEqualTo(h1);
            assertThat(r.getPrevKeyExpiresMs()).isEqualTo(99L);
            assertThat(repo.revokePreviousKey(m.getId())).isEqualTo(1);
            assertThat(repo.revokePreviousKey(m.getId())).isZero();
            assertThat(repo.findById(m.getId()).orElseThrow().getPrevKeyHash()).isNull();
        } finally {
            jdbc().update("DELETE FROM heartbeat_monitors WHERE id = ?", m.getId());
        }
    }

    // ── Planlar ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("plan: geçmiş sayfası genel planda bileşik dizinden — olay tablosu baştan sona taranmaz")
    void historyUsesIndex() {
        HeartbeatEventRepository repo = bean(HeartbeatEventRepository.class);
        String sql = select(sqlOf(() -> repo.findHistory(901L, "2026-10-05T00:00:00", "2026-10-06T00:00:00",
                PageRequest.of(0, 50))), "heartbeat_events");
        String plan = genericPlan(sql);
        assertNoSeqScan("geçmiş", plan);
        String problem = select(sqlOf(() -> repo.findProblemHistory(901L, "2026-10-05T00:00:00", null,
                PageRequest.of(0, 50))), "heartbeat_events");
        assertNoSeqScan("sorunlu geçmiş", genericPlan(problem));
    }

    @Test
    @DisplayName("plan: izleme başına sınır sayımı ve son sonuç (MAX biçimi) dizinden")
    void countAndLatestUseIndex() {
        HeartbeatEventRepository repo = bean(HeartbeatEventRepository.class);
        String count = select(sqlOf(() -> repo.countPingsSince(901L, "2026-10-20T00:00:00")), "heartbeat_events");
        assertNoSeqScan("izleme başına sınır", genericPlan(count));
        String latest = select(sqlOf(repo::findLatestTerminalPerMonitor), "heartbeat_events");
        assertNoSeqScan("izleme başına son sonuç", explain("EXPLAIN " + latest));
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

    private static String select(List<String> sqls, String table) {
        for (String s : sqls) {
            String l = s.toLowerCase(Locale.ROOT);
            if (l.trim().startsWith("select") && l.contains(table)) return s;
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

    /** Genel plan: {@code ?} → {@code $n} (basit sorgu kipinde ayrı oturum). */
    private static String genericPlan(String sql) {
        StringBuilder positional = new StringBuilder();
        int n = 0;
        for (char ch : sql.toCharArray()) {
            if (ch == '?') positional.append('$').append(++n); else positional.append(ch);
        }
        return explain("EXPLAIN (GENERIC_PLAN) " + positional);
    }

    private static void assertNoSeqScan(String what, String plan) {
        assertThat(plan).as("%s — olay tablosu baştan sona taranmamalı:%n%s", what, plan)
                .doesNotContain("Seq Scan on heartbeat_events");
    }
}
