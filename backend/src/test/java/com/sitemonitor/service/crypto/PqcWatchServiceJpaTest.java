package com.sitemonitor.service.crypto;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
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
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tedarikçi izleme listesi (paket B, 2026-12-11) — GERÇEK SQL (H2, PostgreSQL kipi): ekleme / tekillik / takım tavanı / not
 * kuralı, liste kapsamı + 30 günlük geçmiş + değişiklik, günlük turun ana bilgisayar × gün talebi (iki pod aynı anda → her
 * ana bilgisayar BİR kez ölçülür), yarıda kalan talebin INTERRUPTED kapanıp yeniden alınması, budama, silme.
 */
@DataJpaTest
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PqcWatchServiceJpaTest {

    static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    static final long NOW = 1_800_000_000_000L;   // 2027-01-15

    @Autowired DataSource dataSource;
    JdbcTemplate jdbc;
    PqcHostProbe probe;
    PqcWatchService svc;
    final Map<String, AtomicInteger> probes = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM pqc_watch_daily");
        jdbc.update("DELETE FROM pqc_watch_hosts");
        jdbc.update("DELETE FROM teams WHERE id IN (901, 902)");
        jdbc.update("INSERT INTO teams(id, name, active) VALUES (901, 'Tedarik A', TRUE), (902, 'Tedarik B', TRUE)");
        probes.clear();
        probe = mock(PqcHostProbe.class);
        when(probe.probe(anyString(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            String host = inv.getArgument(0);
            probes.computeIfAbsent(host, k -> new AtomicInteger()).incrementAndGet();
            Map<String, Object> raw = Map.of("status", "valid", "tls13_supported", true,
                    "pq_key_exchange", host.startsWith("ready") ? "SUPPORTED" : "NOT_SUPPORTED",
                    "chrome_p256_ca", "OK", "public_key_algorithm", "RSA", "public_key_size", 2048);
            return PqcHostProbe.compact(host, inv.getArgument(1), raw);
        });
        svc = new PqcWatchService(jdbc, probe);
        svc.clock = () -> NOW;
    }

    @Test
    @DisplayName("ekleme: ad normalleştirilir, takımda tekil, geçersiz ad alan hatası, not 200 karakter")
    void addRules() {
        PqcWatchService.Saved s = svc.add(901L, "HTTPS://Api.Example.com:8443/x", true, "  Ödeme sağlayıcısı ", "Ayşe");
        assertThat(s.host()).containsEntry("host", "api.example.com").containsEntry("port", 8443)
                .containsEntry("use_proxy", true).containsEntry("note", "Ödeme sağlayıcısı");
        assertThatThrownBy(() -> svc.add(901L, "api.example.com:8443", false, null, "Ayşe"))
                .isInstanceOf(CodedConflictException.class)
                .satisfies(e -> assertThat(((CodedConflictException) e).getCode()).isEqualTo("PQC_WATCH_EXISTS"));
        assertThat(svc.add(902L, "api.example.com:8443", false, null, "B").host()).isNotNull();   // başka takım olur
        assertThatThrownBy(() -> svc.add(901L, "bad_host", false, null, "A"))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("host"));
        assertThatThrownBy(() -> svc.add(901L, "n.example.com", false, "x".repeat(201), "A"))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("note"));
    }

    @Test
    @DisplayName("takım tavanı: 200'üncüden sonra 409 PQC_WATCH_LIMIT")
    void teamCap() {
        for (int i = 0; i < PqcWatchService.MAX_PER_TEAM; i++) {
            jdbc.update("INSERT INTO pqc_watch_hosts(team_id, host, port, use_proxy, created_ms, updated_ms) "
                    + "VALUES (901, ?, 443, FALSE, 1, 1)", "h" + i + ".example.com");
        }
        assertThatThrownBy(() -> svc.add(901L, "extra.example.com", false, null, "A"))
                .isInstanceOf(CodedConflictException.class)
                .satisfies(e -> assertThat(((CodedConflictException) e).getCode()).isEqualTo("PQC_WATCH_LIMIT"));
    }

    @Test
    @DisplayName("güncelleme yalnız gönderilen alanları değiştirir; aynı değer değişiklik sayılmaz")
    void updateOnlySent() {
        long id = ((Number) svc.add(901L, "u.example.com", false, "eski", "A").host().get("id")).longValue();
        assertThat(svc.update(id, false, false, null).changed()).isFalse();
        PqcWatchService.Saved s = svc.update(id, true, false, null);
        assertThat(s.changed()).isTrue();
        assertThat(s.host()).containsEntry("use_proxy", true).containsEntry("note", "eski");
        assertThat(svc.update(id, null, true, "  ").host()).containsEntry("note", null);
        assertThat(svc.update(999_999L, true, false, null)).isNull();
    }

    @Test
    @DisplayName("ekleme: takım yoksa satır yazılmaz (alan team_id); sınır yarışında iki eşzamanlı ekleme 200'ü aşamaz")
    void addLocksTeamRow() throws Exception {
        svc.setTransactionManager(new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        assertThatThrownBy(() -> svc.add(999_123L, "x.example.com", false, null, "A"))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("team_id"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_watch_hosts", Integer.class)).isZero();
        for (int i = 0; i < PqcWatchService.MAX_PER_TEAM - 1; i++) {
            jdbc.update("INSERT INTO pqc_watch_hosts(team_id, host, port, use_proxy, created_ms, updated_ms) "
                    + "VALUES (901, ?, 443, FALSE, 1, 1)", "h" + i + ".example.com");
        }
        CompletableFuture<Object> a = CompletableFuture.supplyAsync(() -> {
            try { return svc.add(901L, "race1.example.com", false, null, "A"); } catch (RuntimeException e) { return e; }
        });
        CompletableFuture<Object> b = CompletableFuture.supplyAsync(() -> {
            try { return svc.add(901L, "race2.example.com", false, null, "A"); } catch (RuntimeException e) { return e; }
        });
        List<Object> got = List.of(a.get(), b.get());
        assertThat(got).filteredOn(o -> o instanceof PqcWatchService.Saved).hasSize(1);
        assertThat(got).filteredOn(o -> o instanceof CodedConflictException).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_watch_hosts WHERE team_id = 901", Integer.class))
                .isEqualTo(PqcWatchService.MAX_PER_TEAM);
    }

    @Test
    @DisplayName("güncelleme yalnız DEĞİŞEN sütunu yazar — eşzamanlı not düzenlemesi proxy değişiminde ezilmez")
    void updateWritesOnlyChangedColumn() {
        long id = ((Number) svc.add(901L, "c.example.com", false, "ilk", "A").host().get("id")).longValue();
        JdbcTemplate spy = org.mockito.Mockito.spy(jdbc);
        PqcWatchService s2 = new PqcWatchService(spy, probe);
        s2.clock = () -> NOW;
        s2.update(id, true, false, null);
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(spy, org.mockito.Mockito.atLeastOnce())
                .update(sql.capture(), (Object[]) org.mockito.ArgumentMatchers.any(Object[].class));
        assertThat(sql.getAllValues()).filteredOn(q -> q.startsWith("UPDATE pqc_watch_hosts"))
                .singleElement().satisfies(q -> assertThat(q).contains("use_proxy").doesNotContain("note"));
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("liste tavanı: LIST_MAX'tan fazlası kesilir, truncated işaretlenir")
    void listCap() {
        for (int i = 0; i < PqcWatchService.LIST_MAX + 3; i++) {
            jdbc.update("INSERT INTO pqc_watch_hosts(team_id, host, port, use_proxy, created_ms, updated_ms) "
                    + "VALUES (?, ?, 443, FALSE, 1, 1)", i % 2 == 0 ? 901 : 902, "l" + i + ".example.com");
        }
        Map<String, Object> out = svc.list(null, null, NOW);
        assertThat((List<Object>) out.get("hosts")).hasSize(PqcWatchService.LIST_MAX);
        assertThat(out.get("truncated")).isEqualTo(true);
        assertThat(svc.list(List.of(901L), null, NOW).get("truncated")).isEqualTo(false);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("günlük tur: iki pod aynı anda → her ana bilgisayar bir kez; liste geçmiş + son sonuç taşır")
    void dailyRunClaimsOnce() throws Exception {
        svc.add(901L, "ready.example.com", false, null, "A");
        svc.add(901L, "risk.example.com", false, null, "A");
        svc.add(902L, "other.example.com", false, null, "B");
        assertThat(svc.anyDue(NOW)).isTrue();
        PqcWatchService other = new PqcWatchService(jdbc, probe);
        other.clock = () -> NOW;
        CompletableFuture<PqcWatchService.RunReport> a = CompletableFuture.supplyAsync(() -> svc.runDue(NOW, () -> false));
        CompletableFuture<PqcWatchService.RunReport> b = CompletableFuture.supplyAsync(() -> other.runDue(NOW, () -> false));
        PqcWatchService.RunReport ra = a.get();
        PqcWatchService.RunReport rb = b.get();
        assertThat(ra.scanned() + rb.scanned()).isEqualTo(3);
        assertThat(probes.values()).allSatisfy(c -> assertThat(c.get()).isEqualTo(1));
        assertThat(svc.anyDue(NOW)).isFalse();
        assertThat(svc.runDue(NOW, () -> false).due()).isZero();

        String today = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(NOW), IST).toString();
        Map<String, Object> list = svc.list(List.of(901L), null, NOW);
        List<Map<String, Object>> hosts = (List<Map<String, Object>>) list.get("hosts");
        assertThat(hosts).hasSize(2).allSatisfy(h -> {
            assertThat(h.get("team_name")).isEqualTo("Tedarik A");
            assertThat(h.get("last_status")).isEqualTo("OK");
            assertThat((List<Map<String, Object>>) h.get("history")).singleElement()
                    .satisfies(d -> assertThat(d.get("day")).isEqualTo(today));
            assertThat(h.get("change")).isNull();
        });
        assertThat(hosts).filteredOn(h -> "ready.example.com".equals(h.get("host")))
                .singleElement().satisfies(h -> {
                    assertThat(h.get("last_level")).isEqualTo("READY");
                    assertThat((Map<String, Object>) h.get("last")).containsEntry("level", "READY");
                });
        assertThat((List<?>) svc.list(List.of(), null, NOW).get("hosts")).isEmpty();
        assertThat((List<?>) svc.list(null, 902L, NOW).get("hosts")).hasSize(1);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("değişiklik: son iki ÖLÇÜLMÜŞ gün farklıysa yön; ölçülemeyen gün karşılaştırılmaz")
    void changeFromHistory() {
        long id = ((Number) svc.add(901L, "c.example.com", false, null, "A").host().get("id")).longValue();
        String d1 = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(NOW), IST).minusDays(2).toString();
        String d2 = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(NOW), IST).minusDays(1).toString();
        String d3 = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(NOW), IST).toString();
        jdbc.update("INSERT INTO pqc_watch_daily(host_id, team_id, scan_day, status, level, claimed_ms) VALUES "
                + "(?, 901, ?, 'OK', 'READY', 1), (?, 901, ?, 'OK', 'CRITICAL', 1), (?, 901, ?, 'ERROR', 'UNKNOWN', 1)",
                id, d1, id, d2, id, d3);
        Map<String, Object> h = ((List<Map<String, Object>>) svc.list(null, null, NOW).get("hosts")).get(0);
        assertThat((Map<String, Object>) h.get("change")).containsEntry("from", "READY").containsEntry("to", "CRITICAL")
                .containsEntry("direction", "worse").containsEntry("day", d2);
        assertThat(PqcWatchService.change(List.of(Map.of("day", d1, "status", "OK", "level", "RISK"),
                Map.of("day", d2, "status", "OK", "level", "READY")))).containsEntry("direction", "better");
        assertThat(PqcWatchService.change(List.of(Map.of("day", d1, "status", "TIMEOUT", "level", "UNKNOWN")))).isNull();
    }

    @Test
    @DisplayName("yarıda kalan SCANNING 30 dk sonra INTERRUPTED; sonraki tur koşullu olarak yeniden alır")
    void interruptedIsReclaimed() {
        long id = ((Number) svc.add(901L, "i.example.com", false, null, "A").host().get("id")).longValue();
        String today = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(NOW), IST).toString();
        jdbc.update("INSERT INTO pqc_watch_daily(host_id, team_id, scan_day, status, claimed_ms, claimed_by) "
                + "VALUES (?, 901, ?, 'SCANNING', ?, 'pod-dead')", id, today, NOW - PqcWatchService.STALE_MS - 1);
        assertThat(svc.anyDue(NOW)).isTrue();
        PqcWatchService.RunReport r = svc.runDue(NOW, () -> false);
        assertThat(r.scanned()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM pqc_watch_daily WHERE host_id = ?", String.class, id)).isEqualTo("OK");
        assertThat(probes.get("i.example.com").get()).isEqualTo(1);
    }

    @Test
    @DisplayName("durdurma sorusu ilk dilimde: talep edilmiş ama bitmemiş satır INTERRUPTED kalır, SCANNING kalmaz")
    void stopLeavesNoScanning() {
        for (int i = 0; i < 8; i++) svc.add(901L, "s" + i + ".example.com", false, null, "A");
        when(probe.probe(anyString(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            Thread.sleep(5_000);
            return Map.of();
        });
        AtomicInteger asks = new AtomicInteger();
        svc.runDue(NOW, () -> asks.incrementAndGet() > 3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_watch_daily WHERE status = 'SCANNING'", Integer.class)).isZero();
    }

    @Test
    @DisplayName("silme günlükleriyle birlikte; 400 günden eski günlük satırları budanır")
    void deleteAndPrune() {
        long id = ((Number) svc.add(901L, "d.example.com", false, null, "A").host().get("id")).longValue();
        String old = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(NOW), IST).minusDays(PqcWatchService.KEEP_DAYS + 1).toString();
        jdbc.update("INSERT INTO pqc_watch_daily(host_id, team_id, scan_day, status, claimed_ms) VALUES (?, 901, ?, 'OK', 1)", id, old);
        assertThat(svc.pruneOld(NOW)).isEqualTo(1);
        jdbc.update("INSERT INTO pqc_watch_daily(host_id, team_id, scan_day, status, claimed_ms) VALUES (?, 901, '2027-01-01', 'OK', 1)", id);
        assertThat(svc.delete(id)).isTrue();
        assertThat(svc.delete(id)).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_watch_daily", Integer.class)).isZero();
    }

    @Test
    @DisplayName("takım silinirken yalnız o takımın listesi ve günlükleri silinir")
    void deleteForTeam() {
        long id = ((Number) svc.add(901L, "e.example.com", false, null, "A").host().get("id")).longValue();
        svc.add(902L, "f.example.com", false, null, "B");
        jdbc.update("INSERT INTO pqc_watch_daily(host_id, team_id, scan_day, status, claimed_ms) VALUES (?, 901, '2027-01-01', 'OK', 1)", id);
        assertThat(svc.deleteForTeam(901L)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_watch_hosts WHERE team_id = 902", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_watch_daily", Integer.class)).isZero();
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("paket K-B: ssh:// ve mx: girdileri türüyle saklanır, günlük turda kendi denetimiyle ölçülür; karar geçmişte çözülür")
    void sshAndMailEntries() {
        SshPqService ssh = mock(SshPqService.class);
        when(ssh.probe(anyString(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            probes.computeIfAbsent("ssh:" + inv.getArgument(0), k -> new AtomicInteger()).incrementAndGet();
            Map<String, Object> m = PqcProtocols.unmeasured(PqcHostList.KIND_SSH, inv.getArgument(0), inv.getArgument(1), "ok", null);
            m.remove("reason");
            m.put("ssh_verdict", PqcProtocols.CLASSIC_ONLY);
            return m;
        });
        PqcMailProbe mail = mock(PqcMailProbe.class);
        when(mail.probe(anyString(), anyBoolean(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            probes.computeIfAbsent("mx:" + inv.getArgument(0), k -> new AtomicInteger()).incrementAndGet();
            Map<String, Object> m = PqcProtocols.unmeasured(PqcHostList.KIND_MAIL, inv.getArgument(0), PqcHostList.SMTP_PORT, "ok", null);
            m.remove("reason");
            m.put("mail_verdict", PqcProtocols.PARTIAL);
            return m;
        });
        svc.setSsh(ssh);
        svc.setMail(mail);
        Map<String, Object> s1 = svc.add(901L, "ssh://bastion.example.com", false, null, "A").host();
        assertThat(s1).containsEntry("kind", PqcHostList.KIND_SSH).containsEntry("port", 22);
        Map<String, Object> s2 = svc.add(901L, "MX:Example.org", false, null, "A").host();
        assertThat(s2).containsEntry("kind", PqcHostList.KIND_MAIL).containsEntry("host", "example.org").containsEntry("port", 25);
        // e-posta girdisi TLS "example.org:25" ile aynı satır (takım × ana bilgisayar × port tekil) — açık 409
        assertThatThrownBy(() -> svc.add(901L, "example.org:25", false, null, "A"))
                .isInstanceOf(CodedConflictException.class);
        Map<String, Object> s3 = svc.add(901L, "https://tls22.example.com:22", false, null, "A").host();
        assertThat(s3).containsEntry("kind", PqcHostList.KIND_TLS).containsEntry("port", 22);
        // paket öncesi satır: scan_kind NULL + port 22 → SSH ölçülür
        jdbc.update("INSERT INTO pqc_watch_hosts(team_id, host, port, use_proxy, created_ms, updated_ms) "
                + "VALUES (901, 'legacy.example.com', 22, FALSE, 1, 1)");
        assertThat(jdbc.queryForObject("SELECT scan_kind FROM pqc_watch_hosts WHERE host = 'tls22.example.com'", String.class))
                .isEqualTo(PqcHostList.KIND_TLS);

        PqcWatchService.RunReport r = svc.runDue(NOW, () -> false);
        assertThat(r.scanned()).isEqualTo(4);
        assertThat(probes).containsOnlyKeys("ssh:bastion.example.com", "ssh:legacy.example.com", "mx:example.org", "tls22.example.com");
        assertThat(probes.values()).allSatisfy(c -> assertThat(c.get()).isEqualTo(1));

        List<Map<String, Object>> hosts = (List<Map<String, Object>>) svc.list(List.of(901L), null, NOW).get("hosts");
        assertThat(hosts).filteredOn(h -> "bastion.example.com".equals(h.get("host"))).singleElement().satisfies(h -> {
            assertThat(h.get("kind")).isEqualTo(PqcHostList.KIND_SSH);
            assertThat(h.get("last_level")).isNull();
            assertThat(h.get("last_verdict")).isEqualTo(PqcProtocols.CLASSIC_ONLY);
            assertThat((List<Map<String, Object>>) h.get("history")).singleElement().satisfies(d -> {
                assertThat(d.get("verdict")).isEqualTo(PqcProtocols.CLASSIC_ONLY);
                assertThat(d.get("kind")).isEqualTo(PqcHostList.KIND_SSH);
                assertThat(d.get("level")).isNull();
            });
        });
        assertThat(hosts).filteredOn(h -> "example.org".equals(h.get("host"))).singleElement()
                .satisfies(h -> assertThat(h.get("last_verdict")).isEqualTo(PqcProtocols.PARTIAL));
        assertThat(hosts).filteredOn(h -> "legacy.example.com".equals(h.get("host"))).singleElement()
                .satisfies(h -> assertThat(h.get("kind")).isEqualTo(PqcHostList.KIND_SSH));
        assertThat(hosts).filteredOn(h -> "tls22.example.com".equals(h.get("host"))).singleElement().satisfies(h -> {
            assertThat(h.get("kind")).isEqualTo(PqcHostList.KIND_TLS);
            assertThat(h.get("last_level")).isEqualTo("RISK");
            assertThat(h.get("last_verdict")).isNull();
        });
        assertThat(jdbc.queryForObject("SELECT level FROM pqc_watch_daily d JOIN pqc_watch_hosts h ON h.id = d.host_id "
                + "WHERE h.host = 'example.org'", String.class)).isEqualTo("M:PARTIAL");
    }

    @Test
    @DisplayName("paket K-B: karar değişikliği yalnız aynı türün ölçülmüş günleri arasında; bilinmeyen karar karşılaştırılmaz")
    void protocolChange() {
        Map<String, Object> classic = Map.of("day", "2027-01-13", "status", "OK", "verdict", "CLASSIC_ONLY", "kind", "ssh");
        Map<String, Object> hybrid = Map.of("day", "2027-01-14", "status", "OK", "verdict", "PQ_HYBRID", "kind", "ssh");
        assertThat(PqcWatchService.change(List.of(classic, hybrid))).containsEntry("direction", "better")
                .containsEntry("from", "CLASSIC_ONLY").containsEntry("to", "PQ_HYBRID").containsEntry("kind", "ssh");
        assertThat(PqcWatchService.change(List.of(hybrid, Map.of("day", "2027-01-15", "status", "OK", "verdict", "PARTIAL",
                "kind", "ssh")))).containsEntry("direction", "worse");
        // eski TLS günü ↔ yeni SSH günü karşılaştırılmaz
        assertThat(PqcWatchService.change(List.of(Map.of("day", "2027-01-13", "status", "OK", "level", "READY"), hybrid))).isNull();
        // bilinmeyen karar (ölçüldü ama UNKNOWN) yön üretmez
        assertThat(PqcWatchService.change(List.of(classic, Map.of("day", "2027-01-14", "status", "OK", "verdict", "UNKNOWN",
                "kind", "ssh")))).isNull();
        assertThat(PqcWatchService.effectiveKind(null, 22)).isEqualTo(PqcHostList.KIND_SSH);
        assertThat(PqcWatchService.effectiveKind(null, 443)).isEqualTo(PqcHostList.KIND_TLS);
        assertThat(PqcWatchService.effectiveKind("bogus", 25)).isEqualTo(PqcHostList.KIND_TLS);
        assertThat(PqcWatchService.storedKind(PqcHostList.KIND_TLS, 22)).isEqualTo(PqcHostList.KIND_TLS);
        assertThat(PqcWatchService.storedKind(PqcHostList.KIND_TLS, 443)).isNull();
    }
}
