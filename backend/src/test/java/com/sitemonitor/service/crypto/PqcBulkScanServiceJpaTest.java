package com.sitemonitor.service.crypto;

import com.sitemonitor.service.lockout.RateLimitCounterService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Kuantum geçişi toplu taraması (paket B, 2026-12-11) — GERÇEK SQL (H2, PostgreSQL kipi): başlatma, kişi başına tek koşan
 * tarama, sonuçların artımlı okunması, sahip dışına 404, iptal, nabzı ölmüş taramanın kapanması, ölçülmeyen hedeflerin adıyla
 * listelenmesi, saatlik sınır ve pod yuvası, 30 günlük budama.
 */
@DataJpaTest
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PqcBulkScanServiceJpaTest {

    @Autowired DataSource dataSource;
    JdbcTemplate jdbc;
    PqcHostProbe probe;
    PqcBulkScanService svc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM pqc_bulk_results");
        jdbc.update("DELETE FROM pqc_bulk_scans");
        probe = mock(PqcHostProbe.class);
        when(probe.probe(anyString(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            String host = inv.getArgument(0);
            Map<String, Object> raw = Map.of("status", "valid", "tls13_supported", true,
                    "pq_key_exchange", host.startsWith("ready") ? "SUPPORTED" : "NOT_SUPPORTED",
                    "chrome_p256_ca", "OK", "public_key_algorithm", "RSA", "public_key_size", 2048);
            return PqcHostProbe.compact(host, inv.getArgument(1), raw);
        });
        svc = new PqcBulkScanService(jdbc, probe);
    }

    @AfterEach
    void tearDown() {
        svc.destroy();
    }

    private Map<String, Object> awaitDone(long owner, long id) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Map<String, Object> g = svc.get(owner, id, 0);
            if (Boolean.TRUE.equals(g.get("complete"))) return g;
            Thread.sleep(50);
        }
        throw new AssertionError("tarama 10 sn içinde bitmedi");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("başlat → ölçülür → artımlı okuma; satır hataları ve yinelenenler sayılır")
    void startAndRead() throws Exception {
        PqcBulkScanService.StartResult r = svc.start(7L, "Ayşe Yılmaz", "ready.example.com\nrisk.example.com:8443\n"
                + "ready.example.com\nbad_host\n", false);
        assertThat(r.outcome()).isEqualTo(PqcBulkScanService.Outcome.STARTED);
        assertThat(r.parsed().entries()).hasSize(2);
        assertThat(r.parsed().duplicates()).isEqualTo(1);
        assertThat(r.parsed().errors()).hasSize(1);
        long id = r.runningId();
        Map<String, Object> g = awaitDone(7L, id);
        Map<String, Object> scan = (Map<String, Object>) g.get("scan");
        assertThat(scan.get("status")).isEqualTo("DONE");
        assertThat(scan.get("total")).isEqualTo(2);
        assertThat(scan.get("done")).isEqualTo(2);
        assertThat(scan.get("invalid_count")).isEqualTo(1);
        List<Map<String, Object>> res = (List<Map<String, Object>>) g.get("results");
        assertThat(res).extracting(m -> m.get("host")).containsExactlyInAnyOrder("ready.example.com", "risk.example.com");
        assertThat(res).filteredOn(m -> "ready.example.com".equals(m.get("host")))
                .singleElement().satisfies(m -> assertThat(m.get("level")).isEqualTo("READY"));
        assertThat(res).filteredOn(m -> "risk.example.com".equals(m.get("host")))
                .singleElement().satisfies(m -> {
                    assertThat(m.get("level")).isEqualTo("RISK");
                    assertThat(m.get("port")).isEqualTo(8443);
                });
        assertThat((List<?>) g.get("not_scanned")).isEmpty();

        long last = ((Number) g.get("last_id")).longValue();
        Map<String, Object> again = svc.get(7L, id, last);
        assertThat((List<?>) again.get("results")).isEmpty();

        // başkası görmez
        assertThat(svc.get(8L, id, 0)).isNull();
        assertThat(svc.list(8L)).isEmpty();
        List<Map<String, Object>> mine = svc.list(7L);
        assertThat(mine).singleElement().satisfies(s -> {
            Map<String, Integer> levels = (Map<String, Integer>) s.get("levels");
            assertThat(levels.get("READY")).isEqualTo(1);
            assertThat(levels.get("RISK")).isEqualTo(1);
            assertThat(levels.get("CRITICAL")).isZero();
            assertThat(s).doesNotContainKey("owner_user_id");
        });
    }

    @Test
    @DisplayName("ölçülebilecek ad yoksa başlamaz; kişi başına tek koşan tarama")
    void noHostsAndOneRunning() throws Exception {
        assertThat(svc.start(7L, "A", "bad_host\n# yorum", false).outcome()).isEqualTo(PqcBulkScanService.Outcome.NO_HOSTS);
        CountDownLatch gate = new CountDownLatch(1);
        when(probe.probe(anyString(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            gate.await(5, TimeUnit.SECONDS);
            return PqcHostProbe.unmeasured(inv.getArgument(0), inv.getArgument(1), "error", "x");
        });
        PqcBulkScanService.StartResult first = svc.start(7L, "A", "a.example.com", false);
        assertThat(first.outcome()).isEqualTo(PqcBulkScanService.Outcome.STARTED);
        PqcBulkScanService.StartResult second = svc.start(7L, "A", "b.example.com", false);
        assertThat(second.outcome()).isEqualTo(PqcBulkScanService.Outcome.RUNNING_EXISTS);
        assertThat(second.runningId()).isEqualTo(first.runningId());
        gate.countDown();
        awaitDone(7L, first.runningId());
        assertThat(svc.start(7L, "A", "b.example.com", false).outcome()).isEqualTo(PqcBulkScanService.Outcome.STARTED);
    }

    @Test
    @DisplayName("başkasının iptal isteği taramayı durdurmaz (yerel bayrak yalnız sahibin isteğiyle kurulur)")
    void otherOwnersCancelDoesNotStopScan() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        when(probe.probe(anyString(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            gate.await(5, TimeUnit.SECONDS);
            return PqcHostProbe.unmeasured(inv.getArgument(0), inv.getArgument(1), "error", "x");
        });
        long id = svc.start(7L, "A", "a.example.com\nb.example.com\n", false).runningId();
        assertThat(svc.cancel(8L, id)).isFalse();
        Thread.sleep(300);                                   // durdurma bayrağı kurulsaydı koordinatör burada biterdi
        assertThat(jdbc.queryForObject("SELECT status FROM pqc_bulk_scans WHERE id = ?", String.class, id))
                .isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT cancel_requested FROM pqc_bulk_scans WHERE id = ?", Boolean.class, id))
                .isFalse();
        gate.countDown();
        @SuppressWarnings("unchecked")
        Map<String, Object> scan = (Map<String, Object>) awaitDone(7L, id).get("scan");
        assertThat(scan.get("status")).isEqualTo("DONE");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("iptal: koşan ölçüm kesilir, ölçülmeyen hedefler adıyla 'taranmadı' listelenir")
    void cancelListsNotScanned() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        when(probe.probe(anyString(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            gate.await(5, TimeUnit.SECONDS);
            return PqcHostProbe.unmeasured(inv.getArgument(0), inv.getArgument(1), "error", "x");
        });
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) sb.append("h").append(i).append(".example.com\n");
        long id = svc.start(7L, "A", sb.toString(), false).runningId();
        assertThat(svc.cancel(8L, id)).isFalse();          // başkasının
        assertThat(svc.cancel(7L, id)).isTrue();
        Map<String, Object> g = awaitDone(7L, id);
        gate.countDown();
        Map<String, Object> scan = (Map<String, Object>) g.get("scan");
        assertThat(scan.get("status")).isEqualTo("CANCELLED");
        assertThat(scan.get("end_reason")).isEqualTo("CANCELLED");
        List<Map<String, Object>> missing = (List<Map<String, Object>>) g.get("not_scanned");
        assertThat(missing).hasSize(10).allSatisfy(m -> {
            assertThat(m.get("status")).isEqualTo("not_scanned");
            assertThat(m.get("level")).isEqualTo("UNKNOWN");
            assertThat(m.get("reason")).isEqualTo("cancelled");
        });
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("nabzı ölmüş RUNNING satırı okunurken INTERRUPTED / STALE kapanır; yeni tarama başlayabilir")
    void staleSettles() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        svc.clock = now::get;
        jdbc.update("INSERT INTO pqc_bulk_scans(owner_user_id, owner_name, active_owner, status, use_proxy, total_count, "
                + "done_count, invalid_count, targets_json, cancel_requested, pod, created_ms, heartbeat_ms) "
                + "VALUES (7, 'A', 7, 'RUNNING', FALSE, 2, 1, 0, '[{\"i\":0,\"h\":\"a.example.com\",\"p\":443},"
                + "{\"i\":1,\"h\":\"b.example.com\",\"p\":443}]', FALSE, 'pod-x', ?, ?)", now.get(), now.get());
        long id = jdbc.queryForObject("SELECT id FROM pqc_bulk_scans", Long.class);
        jdbc.update("INSERT INTO pqc_bulk_results(scan_id, idx, host, port, level, status, result_json, created_ms) "
                + "VALUES (?, 0, 'a.example.com', 443, 'READY', 'ok', '{\"host\":\"a.example.com\",\"level\":\"READY\"}', ?)",
                id, now.get());
        Map<String, Object> g = svc.get(7L, id, 0);
        assertThat(((Map<String, Object>) g.get("scan")).get("status")).isEqualTo("RUNNING");
        now.addAndGet(PqcBulkScanService.STALE_MS + 1);
        g = svc.get(7L, id, 0);
        Map<String, Object> scan = (Map<String, Object>) g.get("scan");
        assertThat(scan.get("status")).isEqualTo("INTERRUPTED");
        assertThat(scan.get("end_reason")).isEqualTo("STALE");
        assertThat((List<Map<String, Object>>) g.get("not_scanned")).singleElement()
                .satisfies(m -> assertThat(m.get("host")).isEqualTo("b.example.com"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_bulk_scans WHERE active_owner IS NOT NULL", Integer.class)).isZero();
    }

    @Test
    @DisplayName("saatlik sınır (sayaç) ve pod yuvası; yuva doluysa sayaç geri verilir")
    void rateAndBusy() throws Exception {
        RateLimitCounterService limiter = mock(RateLimitCounterService.class);
        List<Integer> attempts = new ArrayList<>(List.of(PqcBulkScanService.PER_HOUR + 1));
        when(limiter.hit(anyString(), any())).thenAnswer(inv ->
                new RateLimitCounterService.State(attempts.remove(0), 1_000_000_000L + 3_600_000L, false));
        svc.setLimiter(limiter);
        svc.clock = () -> 1_000_000_000L;
        PqcBulkScanService.StartResult r = svc.start(7L, "A", "a.example.com", false);
        assertThat(r.outcome()).isEqualTo(PqcBulkScanService.Outcome.RATE_LIMITED);
        assertThat(r.retryAfterSeconds()).isEqualTo(3600L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_bulk_scans", Integer.class)).isZero();
        // reddedilen deneme sayılmaz: sayaç geri verilir
        org.mockito.Mockito.verify(limiter).release(anyString(), any(), any());
    }

    @Test
    @DisplayName("paket H: gerçek sayaçla saatte TAM OLARAK PER_HOUR tarama — sonraki reddedilir, sınır bir eksik / fazla değil")
    void hourlyLimitIsExact() throws Exception {
        svc.setLimiter(RateLimitCounterService.memoryOnly());
        for (int i = 1; i <= PqcBulkScanService.PER_HOUR; i++) {
            PqcBulkScanService.StartResult r = svc.start(7L, "A", "ready.example.com", false);
            assertThat(r.outcome()).as("tarama %d", i).isEqualTo(PqcBulkScanService.Outcome.STARTED);
            awaitDone(7L, r.runningId());
        }
        PqcBulkScanService.StartResult over = svc.start(7L, "A", "ready.example.com", false);
        assertThat(over.outcome()).isEqualTo(PqcBulkScanService.Outcome.RATE_LIMITED);
        assertThat(over.retryAfterSeconds()).isPositive();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_bulk_scans WHERE owner_user_id = 7", Integer.class))
                .isEqualTo(PqcBulkScanService.PER_HOUR);
        // başka kişi etkilenmez
        assertThat(svc.start(8L, "B", "ready.example.com", false).outcome()).isEqualTo(PqcBulkScanService.Outcome.STARTED);
    }

    @Test
    @DisplayName("blok sürerken deneme sayılmaz (hit çağrılmaz) — reddedilen istek bloğu uzatmaz")
    void blockedDoesNotCount() {
        RateLimitCounterService limiter = mock(RateLimitCounterService.class);
        when(limiter.blockedSeconds(anyString())).thenReturn(1200L);
        svc.setLimiter(limiter);
        PqcBulkScanService.StartResult r = svc.start(7L, "A", "a.example.com", false);
        assertThat(r.outcome()).isEqualTo(PqcBulkScanService.Outcome.RATE_LIMITED);
        assertThat(r.retryAfterSeconds()).isEqualTo(1200L);
        org.mockito.Mockito.verify(limiter, org.mockito.Mockito.never()).hit(anyString(), any());
    }

    @Test
    @DisplayName("süpürme: sahibi hiç dönmeyen bayat RUNNING satırı da kapanır, kilit kalkar; canlı tarama dokunulmaz")
    void sweepSettlesStaleOfAnyOwner() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        svc.clock = now::get;
        String ins = "INSERT INTO pqc_bulk_scans(owner_user_id, owner_name, active_owner, status, use_proxy, total_count, "
                + "done_count, invalid_count, targets_json, cancel_requested, pod, created_ms, heartbeat_ms) "
                + "VALUES (?, 'A', ?, 'RUNNING', FALSE, 1, 0, 0, '[]', FALSE, 'pod-x', ?, ?)";
        jdbc.update(ins, 7L, 7L, now.get(), now.get() - PqcBulkScanService.STALE_MS - 1);
        jdbc.update(ins, 8L, 8L, now.get(), now.get());
        svc.sweep();
        assertThat(jdbc.queryForObject("SELECT status FROM pqc_bulk_scans WHERE owner_user_id = 7", String.class))
                .isEqualTo("INTERRUPTED");
        assertThat(jdbc.queryForObject("SELECT active_owner FROM pqc_bulk_scans WHERE owner_user_id = 7", Long.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM pqc_bulk_scans WHERE owner_user_id = 8", String.class))
                .isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("kapanışta yeni tarama başlamaz; 30 günden eski bitmiş tarama sonuçlarıyla silinir")
    void closingAndPrune() {
        svc.onContextClosed();
        assertThat(svc.start(7L, "A", "a.example.com", false).outcome()).isEqualTo(PqcBulkScanService.Outcome.CLOSING);
        long old = 1_000L;
        jdbc.update("INSERT INTO pqc_bulk_scans(owner_user_id, owner_name, active_owner, status, use_proxy, total_count, "
                + "done_count, invalid_count, targets_json, cancel_requested, pod, created_ms, heartbeat_ms, finished_ms) "
                + "VALUES (7, 'A', NULL, 'DONE', FALSE, 1, 1, 0, '[]', FALSE, 'p', ?, ?, ?)", old, old, old);
        long id = jdbc.queryForObject("SELECT id FROM pqc_bulk_scans", Long.class);
        jdbc.update("INSERT INTO pqc_bulk_results(scan_id, idx, host, port, level, status, result_json, created_ms) "
                + "VALUES (?, 0, 'a.example.com', 443, 'READY', 'ok', '{}', ?)", id, old);
        assertThat(svc.prune(old + PqcBulkScanService.KEEP_MS + 1)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_bulk_results", Integer.class)).isZero();
    }

    @Test
    @DisplayName("2026-12-24 prod kapısı: koordinatör yazımları dahil her deyim sorgu zaman aşımlı kendi şablonundan; paylaşılan şablona dokunulmaz")
    void everyStatementCarriesTheQueryTimeout() throws Exception {
        assertThat(jdbc.getQueryTimeout()).isEqualTo(-1);
        assertThat(svc.queryTimeoutSeconds()).isEqualTo(PqcBulkScanService.QUERY_TIMEOUT_SECONDS);
        assertThat(PqcBulkScanService.QUERY_TIMEOUT_SECONDS).isBetween(1, 30);
        // Davranış: zaman aşımlı şablonla da tarama baştan sona koşar (nabız, sonuç, bitiş yazımları)
        PqcBulkScanService.StartResult r = svc.start(7L, "A", "ready.example.com", false);
        assertThat(r.outcome()).isEqualTo(PqcBulkScanService.Outcome.STARTED);
        long id = r.runningId();
        awaitDone(7L, id);
        assertThat(jdbc.queryForObject("SELECT status FROM pqc_bulk_scans WHERE id = ?", String.class, id))
                .isEqualTo(PqcBulkScanService.DONE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_bulk_results WHERE scan_id = ?", Integer.class, id)).isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("paket K-B: SSH ve e-posta girdileri kendi denetimleriyle ölçülür; level sütunu S:/M:, TLS seviyeleri ayrı sayılır")
    void sshAndMailEntries() throws Exception {
        SshPqService ssh = mock(SshPqService.class);
        when(ssh.probe(anyString(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            Map<String, Object> m = PqcProtocols.unmeasured(PqcHostList.KIND_SSH, inv.getArgument(0), inv.getArgument(1), "ok", null);
            m.remove("reason");
            m.put("ssh_verdict", PqcProtocols.PQ_HYBRID);
            m.put("pq_kex", List.of("mlkem768x25519-sha256"));
            return m;
        });
        PqcMailProbe mail = mock(PqcMailProbe.class);
        List<Long> budgets = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<Boolean> grants = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(mail.probe(anyString(), anyBoolean(), anyLong(), any(), any())).thenAnswer(inv -> {
            budgets.add(inv.getArgument(2));
            java.util.function.BooleanSupplier grant = inv.getArgument(3);
            grants.add(grant.getAsBoolean());
            Map<String, Object> m = PqcProtocols.unmeasured(PqcHostList.KIND_MAIL, inv.getArgument(0), PqcHostList.SMTP_PORT, "ok", null);
            m.remove("reason");
            m.put("mail_verdict", PqcProtocols.CLASSIC_ONLY);
            m.put("mx_measured", 1);
            m.put("mx_total", 2);
            return m;
        });
        svc.setSsh(ssh);
        svc.setMail(mail);
        PqcBulkScanService.StartResult r = svc.start(7L, "A",
                "ready.example.com\nssh://bastion.example.com\nmx:example.org\nexample.com:22\n", false);
        assertThat(r.outcome()).isEqualTo(PqcBulkScanService.Outcome.STARTED);
        assertThat(r.parsed().entries()).extracting(PqcHostList.Entry::kind)
                .containsExactly(PqcHostList.KIND_TLS, PqcHostList.KIND_SSH, PqcHostList.KIND_MAIL, PqcHostList.KIND_SSH);
        long id = r.runningId();
        Map<String, Object> g = awaitDone(7L, id);
        assertThat(((Map<String, Object>) g.get("scan")).get("status")).isEqualTo("DONE");
        List<Map<String, Object>> res = (List<Map<String, Object>>) g.get("results");
        assertThat(res).hasSize(4);
        assertThat(res).filteredOn(m -> "bastion.example.com".equals(m.get("host"))).singleElement()
                .satisfies(m -> {
                    assertThat(m.get("kind")).isEqualTo(PqcHostList.KIND_SSH);
                    assertThat(m.get("ssh_verdict")).isEqualTo(PqcProtocols.PQ_HYBRID);
                    assertThat(m.get("port")).isEqualTo(22);
                });
        assertThat(res).filteredOn(m -> "example.org".equals(m.get("host"))).singleElement()
                .satisfies(m -> assertThat(m.get("mail_verdict")).isEqualTo(PqcProtocols.CLASSIC_ONLY));
        org.mockito.Mockito.verify(probe).probe("ready.example.com", 443, false);
        org.mockito.Mockito.verify(probe, org.mockito.Mockito.never()).probe(org.mockito.ArgumentMatchers.eq("bastion.example.com"), anyInt(), anyBoolean());
        org.mockito.Mockito.verify(ssh).probe("example.com", 22, false);
        // level sütunu türe göre önekli; TLS seviye sayıları protokol satırlarını içermez
        assertThat(jdbc.queryForObject("SELECT level FROM pqc_bulk_results WHERE scan_id = ? AND host = 'bastion.example.com'",
                String.class, id)).isEqualTo("S:PQ_HYBRID");
        assertThat(jdbc.queryForObject("SELECT level FROM pqc_bulk_results WHERE scan_id = ? AND host = 'example.org'",
                String.class, id)).isEqualTo("M:CLASSIC_ONLY");
        assertThat(svc.list(7L)).singleElement().satisfies(s -> {
            Map<String, Integer> levels = (Map<String, Integer>) s.get("levels");
            assertThat(levels.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
            assertThat(levels.get("READY")).isEqualTo(1);
            Map<String, Map<String, Integer>> protocols = (Map<String, Map<String, Integer>>) s.get("protocols");
            assertThat(protocols).containsOnlyKeys(PqcHostList.KIND_SSH, PqcHostList.KIND_MAIL);
            assertThat(protocols.get(PqcHostList.KIND_SSH).get(PqcProtocols.PQ_HYBRID)).isEqualTo(2);
            assertThat(protocols.get(PqcHostList.KIND_MAIL).get(PqcProtocols.CLASSIC_ONLY)).isEqualTo(1);
            assertThat(protocols.get(PqcHostList.KIND_MAIL).get(PqcProtocols.UNKNOWN)).isZero();
        });
        // e-posta bütçesi ana bilgisayar tavanının altında; ek MX yuvası havuzdan verildi (200 − 4 hedef)
        assertThat(budgets).singleElement().satisfies(b -> assertThat(b).isBetween(1L, PqcBulkScanService.HOST_CAP_MS - 5_000L));
        assertThat(grants).containsExactly(true);
    }

    @Test
    @DisplayName("paket K-B: ek MX havuzu tükenince yuva verilmez (havuz 0'ın altına inmez)")
    void mxPoolSlots() {
        java.util.concurrent.atomic.AtomicInteger pool = new java.util.concurrent.atomic.AtomicInteger(2);
        assertThat(PqcBulkScanService.takeSlot(pool)).isTrue();
        assertThat(PqcBulkScanService.takeSlot(pool)).isTrue();
        assertThat(PqcBulkScanService.takeSlot(pool)).isFalse();
        assertThat(pool.get()).isZero();
        assertThat(PqcBulkScanService.protocolCounts(Map.of("READY", 3, "S:PARTIAL", 1, "M:BOGUS", 2)))
                .containsOnlyKeys(PqcHostList.KIND_SSH, PqcHostList.KIND_MAIL)
                .satisfies(m -> {
                    assertThat(m.get(PqcHostList.KIND_SSH).get(PqcProtocols.PARTIAL)).isEqualTo(1);
                    assertThat(m.get(PqcHostList.KIND_MAIL).get(PqcProtocols.UNKNOWN)).isEqualTo(2);
                });
        assertThat(PqcBulkScanService.protocolCounts(Map.of("READY", 3))).isEmpty();
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("paket K-B: bitmiş taramada ölçülmeyen SSH / e-posta hedefi türüyle 'taranmadı' listelenir (asla yeşil değil)")
    void notScannedKeepsKind() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        svc.clock = now::get;
        jdbc.update("INSERT INTO pqc_bulk_scans(owner_user_id, owner_name, active_owner, status, use_proxy, total_count, "
                + "done_count, invalid_count, targets_json, cancel_requested, pod, created_ms, heartbeat_ms) "
                + "VALUES (7, 'A', 7, 'RUNNING', FALSE, 2, 0, 0, '[{\"i\":0,\"h\":\"example.org\",\"p\":25,\"k\":\"mail\"},"
                + "{\"i\":1,\"h\":\"bastion.example.com\",\"p\":22,\"k\":\"ssh\"}]', FALSE, 'pod-x', ?, ?)",
                now.get(), now.get());
        long id = jdbc.queryForObject("SELECT id FROM pqc_bulk_scans", Long.class);
        now.addAndGet(PqcBulkScanService.STALE_MS + 1);
        Map<String, Object> g = svc.get(7L, id, 0);
        List<Map<String, Object>> missing = (List<Map<String, Object>>) g.get("not_scanned");
        assertThat(missing).hasSize(2);
        assertThat(missing.get(0)).containsEntry("kind", PqcHostList.KIND_MAIL).containsEntry("mail_verdict", PqcProtocols.UNKNOWN)
                .containsEntry("status", "not_scanned").containsEntry("reason", "stale");
        assertThat(missing.get(1)).containsEntry("kind", PqcHostList.KIND_SSH).containsEntry("ssh_verdict", PqcProtocols.UNKNOWN)
                .containsEntry("port", 22);
    }
}
