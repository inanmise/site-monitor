package com.sitemonitor.service.crypto;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.service.CertificateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Kuantum tedarikçi takibi (paket G2, 2026-12-12) — GERÇEK SQL (H2): kim listelenir (dış + CRITICAL / RISK, talebi olan
 * iyileşmiş kayıt), kapsam, durum sayıları; yalnız değişen alan, sürüm çakışması (iki iş parçacığı → biri 409), alan
 * kuralları, dış olmayan kayıt, takım silme / taşıma, envanter silme temizliği.
 */
@DataJpaTest
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PqcVendorServiceJpaTest {

    static final long NOW = 1_800_000_000_000L;   // 2027-01-15 (İstanbul)

    @Autowired DataSource dataSource;
    @Autowired CertificateInventoryRepository inventoryRepo;
    @Autowired PlatformTransactionManager tm;
    JdbcTemplate jdbc;
    CertificateService certs;
    PqcVendorService svc;
    final Map<String, CertificateDto> rows = new HashMap<>();

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM pqc_vendor_requests");
        inventoryRepo.deleteAll();
        jdbc.update("DELETE FROM teams WHERE id IN (901, 902)");
        jdbc.update("INSERT INTO teams(id, name, active) VALUES (901, 'Ödeme Sistemleri ve Dijital Kanallar Direktörlüğü', TRUE), "
                + "(902, 'Tedarik B', TRUE)");
        rows.clear();
        certs = mock(CertificateService.class);
        when(certs.getAllLatestForTeams(any())).thenAnswer(inv -> {
            java.util.Collection<Long> teams = inv.getArgument(0);
            List<CertificateDto> out = new ArrayList<>();
            for (CertificateDto c : rows.values()) if (teams == null || teams.contains(c.getTeamId())) out.add(c);
            return out;
        });
        svc = new PqcVendorService(jdbc, certs);
        svc.setTransactionManager(tm);
        svc.clock = () -> NOW;
    }

    private long inv(String domain, Long team, boolean external, String level) {
        CertificateInventory i = new CertificateInventory();
        i.setDomain(domain); i.setPort(443); i.setTeamId(team); i.setActive(true); i.setExternalVendor(external);
        i.setCreatedAt("2026-01-01T00:00:00"); i.setUpdatedAt("2026-01-01T00:00:00");
        i = inventoryRepo.save(i);
        if (level != null) {
            CertificateDto c = new CertificateDto();
            c.setDomain(domain); c.setTeamId(team); c.setPqcLevel(level);
            c.setPqcReasons(List.of("CHAIN_P256"));
            c.setIssuerCn("Örnek Kök CA");
            rows.put(domain, c);
        }
        return i.getId();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> list) {
        return (List<Map<String, Object>>) list.get("items");
    }

    @Test
    @DisplayName("her deyim kendi zaman aşımlı şablonunda (paylaşılan şablon değişmez)")
    void queryTimeout() {
        org.assertj.core.api.Assertions.assertThat(svc.jdbc).isNotSameAs(jdbc);
        org.assertj.core.api.Assertions.assertThat(svc.jdbc.getQueryTimeout()).isEqualTo(PqcVendorService.QUERY_TIMEOUT_SECONDS);
        org.assertj.core.api.Assertions.assertThat(jdbc.getQueryTimeout()).isNotEqualTo(PqcVendorService.QUERY_TIMEOUT_SECONDS);
    }

    @Test
    @DisplayName("liste: yalnız dış + CRITICAL / RISK; dış olmayan ya da hazır kayıt yok; talebi olan iyileşmiş kayıt kalır")
    void listRules() {
        long crit = inv("odeme.example.com", 901L, true, "CRITICAL");
        inv("risk.example.com", 901L, true, "RISK");
        inv("hazir.example.com", 901L, true, "READY");
        inv("icerde.example.com", 901L, false, "CRITICAL");
        long improved = inv("duzeldi.example.com", 901L, true, "PARTIAL");
        inv("olcusuz.example.com", 901L, true, null);
        svc.save(svc.ref(improved), Map.of("status", "DONE"), "Ayşe");

        Map<String, Object> l = svc.list(null);
        List<String> domains = items(l).stream().map(m -> (String) m.get("domain")).toList();
        assertThat(domains).containsExactly("odeme.example.com", "risk.example.com", "duzeldi.example.com");
        Map<String, Object> first = items(l).get(0);
        assertThat(first).containsEntry("inventory_id", crit).containsEntry("level", "CRITICAL")
                .containsEntry("active_issue", true).containsEntry("team_name", "Ödeme Sistemleri ve Dijital Kanallar Direktörlüğü")
                .containsEntry("issuer_cn", "Örnek Kök CA");
        assertThat(first.get("request")).isNull();
        assertThat(items(l).get(2)).containsEntry("active_issue", false);
        Map<String, Object> counts = (Map<String, Object>) l.get("counts");
        assertThat(counts).containsEntry("total", 3).containsEntry("active", 2).containsEntry("resolved", 1);
        assertThat((Map<String, Integer>) counts.get("by_status")).containsEntry("NOT_CONTACTED", 2).containsEntry("DONE", 1)
                .containsOnlyKeys(PqcVendorService.STATUSES);
        assertThat(l).containsEntry("external_total", 5);
    }

    @Test
    @DisplayName("paket H: ölçülemeyen / uygulanmayan talepli kayıt 'çözüldü' sayılmaz — active_issue null, sayımda unknown")
    void unknownLevelIsNotResolved() {
        inv("kritik.example.com", 901L, true, "CRITICAL");
        long unknown = inv("bilinmeyen.example.com", 901L, true, "UNKNOWN");
        long na = inv("yuklenen.example.com", 901L, true, "NOT_APPLICABLE");
        long gone = inv("olcumsuz.example.com", 901L, true, null);
        long ready = inv("hazir.example.com", 901L, true, "READY");
        for (long id : new long[] {unknown, na, gone, ready}) svc.save(svc.ref(id), Map.of("status", "CONTACTED"), "Ayşe");

        Map<String, Object> l = svc.list(null);
        Map<String, Map<String, Object>> byDomain = new java.util.HashMap<>();
        for (Map<String, Object> m : items(l)) byDomain.put((String) m.get("domain"), m);
        assertThat(byDomain.get("kritik.example.com")).containsEntry("active_issue", true);
        assertThat(byDomain.get("bilinmeyen.example.com")).containsEntry("active_issue", null);
        assertThat(byDomain.get("yuklenen.example.com")).containsEntry("active_issue", null);
        assertThat(byDomain.get("olcumsuz.example.com")).containsEntry("active_issue", null);
        assertThat(byDomain.get("hazir.example.com")).containsEntry("active_issue", false);
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) l.get("counts");
        assertThat(counts).containsEntry("total", 5).containsEntry("active", 1).containsEntry("resolved", 1)
                .containsEntry("unknown", 3);
        // sıra: etkin sorun → bilinmeyen → çözülmüş
        List<Object> order = items(l).stream().map(m -> m.get("active_issue")).toList();
        assertThat(order.get(0)).isEqualTo(true);
        assertThat(order.get(order.size() - 1)).isEqualTo(false);
        assertThat(PqcVendorService.activeIssue("PARTIAL")).isFalse();
        assertThat(PqcVendorService.activeIssue("RISK")).isTrue();
        assertThat(PqcVendorService.activeIssue("UNKNOWN")).isNull();
    }

    @Test
    @DisplayName("kapsam: takım listesi süzer, boş liste sorgusuz boş, null hepsi")
    void listScope() {
        inv("a.example.com", 901L, true, "CRITICAL");
        inv("b.example.com", 902L, true, "RISK");
        assertThat(items(svc.list(List.of(902L)))).extracting(m -> m.get("domain")).containsExactly("b.example.com");
        assertThat(items(svc.list(List.of()))).isEmpty();
        assertThat(items(svc.list(null))).hasSize(2);
    }

    @Test
    @DisplayName("kayıt: ilk kayıt oluşturur (sürüm 1), yalnız gönderilen alan yazılır, değişmeyen değer yazmaz, sürüm farkı 409")
    void saveRules() {
        long id = inv("odeme.example.com", 901L, true, "CRITICAL");
        PqcVendorService.Saved s = svc.save(svc.ref(id), Map.of("status", "contacted", "vendor_name", "  Örnek Yazılım A.Ş.\n",
                "last_contact_date", "2027-01-10"), "Ayşe");
        assertThat(s.changed()).isTrue();
        assertThat(s.changedFields()).containsExactly("status", "vendor_name", "last_contact_date");
        assertThat(s.request()).containsEntry("status", "CONTACTED").containsEntry("vendor_name", "Örnek Yazılım A.Ş.")
                .containsEntry("version", 1L).containsEntry("updated_by_name", "Ayşe");

        // yalnız not: tedarikçi adı korunur
        PqcVendorService.Saved s2 = svc.save(svc.ref(id), Map.of("version", 1, "note", "Satır 1\nSatır 2"), "Mehmet");
        assertThat(s2.changedFields()).containsExactly("note");
        assertThat(s2.request()).containsEntry("vendor_name", "Örnek Yazılım A.Ş.").containsEntry("note", "Satır 1\nSatır 2")
                .containsEntry("version", 2L);

        // değişmeyen değer: yazma yok, sürüm aynı
        PqcVendorService.Saved same = svc.save(svc.ref(id), Map.of("version", 2, "status", "CONTACTED"), "Mehmet");
        assertThat(same.changed()).isFalse();
        assertThat(svc.request(id)).containsEntry("version", 2L);

        // eski sürüm → 409 + güncel sürüm / güncelleyen
        assertThatThrownBy(() -> svc.save(svc.ref(id), Map.of("version", 1, "status", "PLANNED"), "Zeynep"))
                .isInstanceOf(CodedConflictException.class)
                .satisfies(e -> {
                    CodedConflictException ce = (CodedConflictException) e;
                    assertThat(ce.getCode()).isEqualTo("CONCURRENT_MODIFICATION");
                    assertThat(ce.getExtra()).containsEntry("current_version", 2L).containsEntry("updated_by", "Mehmet");
                });
        // alanı boş metinle temizleme
        assertThat(svc.save(svc.ref(id), Map.of("version", 2, "vendor_name", "   "), "Z").request().get("vendor_name")).isNull();
    }

    @Test
    @DisplayName("alan kuralları: durum, uzunluk, gün biçimi, gelecekte son temas, tür; değişmeyen eski değer yeniden doğrulanmaz")
    void fieldRules() {
        long id = inv("odeme.example.com", 901L, true, "CRITICAL");
        PqcVendorService.InventoryRef ref = svc.ref(id);
        assertField(() -> svc.save(ref, Map.of("status", "WAITING"), "A"), "status");
        assertField(() -> svc.save(ref, Map.of("vendor_name", "x".repeat(201)), "A"), "vendor_name");
        assertField(() -> svc.save(ref, Map.of("vendor_contact", "y".repeat(301)), "A"), "vendor_contact");
        assertField(() -> svc.save(ref, Map.of("note", "z".repeat(1001)), "A"), "note");
        assertField(() -> svc.save(ref, Map.of("expected_date", "2027-02-30"), "A"), "expected_date");
        assertField(() -> svc.save(ref, Map.of("expected_date", "15.03.2027"), "A"), "expected_date");
        assertField(() -> svc.save(ref, Map.of("last_contact_date", "2027-01-16"), "A"), "last_contact_date");
        assertField(() -> svc.save(ref, Map.of("vendor_name", 42), "A"), "vendor_name");
        assertField(() -> svc.save(ref, Map.of("version", "1", "status", "DONE"), "A"), "version");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_vendor_requests", Integer.class)).isZero();

        // 1000 karakterlik not (çok baytlı) geçer
        assertThat(svc.save(ref, Map.of("note", "ş".repeat(1000)), "A").changed()).isTrue();
        // eski (artık geçmeyecek) son temas günü: başka alan yazılırken yeniden doğrulanmaz
        jdbc.update("UPDATE pqc_vendor_requests SET last_contact_date = '2099-01-01'");
        assertThat(svc.save(ref, Map.of("version", 1, "last_contact_date", "2099-01-01", "status", "RESPONDED"), "A")
                .changedFields()).containsExactly("status");
    }

    private static void assertField(org.assertj.core.api.ThrowableAssert.ThrowingCallable c, String field) {
        assertThatThrownBy(c).isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey(field));
    }

    @Test
    @DisplayName("dış taraf olmayan ya da pasif kayıt → 409 PQC_VENDOR_NOT_EXTERNAL, satır yazılmaz")
    void notExternal() {
        long id = inv("icerde.example.com", 901L, false, "CRITICAL");
        assertThatThrownBy(() -> svc.save(svc.ref(id), Map.of("status", "CONTACTED"), "A"))
                .isInstanceOf(CodedConflictException.class)
                .satisfies(e -> assertThat(((CodedConflictException) e).getCode()).isEqualTo("PQC_VENDOR_NOT_EXTERNAL"));
        assertThat(svc.ref(999_999L)).isNull();
    }

    @Test
    @DisplayName("eşzamanlı: aynı sürümle iki kayıt / iki ilk kayıt → biri yazar, öteki 409 (ezme yok)")
    void concurrentWrites() throws Exception {
        long id = inv("odeme.example.com", 901L, true, "CRITICAL");
        for (int round = 0; round < 5; round++) {
            jdbc.update("DELETE FROM pqc_vendor_requests");
            List<Object> results = race(id, null, "CONTACTED", "PLANNED");
            assertThat(results.stream().filter(r -> r instanceof PqcVendorService.Saved).count()).isEqualTo(1);
            assertThat(results.stream().filter(r -> r instanceof CodedConflictException).count()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_vendor_requests", Integer.class)).isEqualTo(1);
            List<Object> second = race(id, 1, "RESPONDED", "DONE");
            assertThat(second.stream().filter(r -> r instanceof PqcVendorService.Saved).count()).isEqualTo(1);
            assertThat(svc.request(id)).containsEntry("version", 2L);
        }
    }

    private List<Object> race(long id, Integer version, String s1, String s2) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        List<CompletableFuture<Object>> fs = new ArrayList<>();
        for (String st : List.of(s1, s2)) {
            fs.add(CompletableFuture.supplyAsync(() -> {
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                    Map<String, Object> b = new HashMap<>(Map.of("status", st));
                    if (version != null) b.put("version", version);
                    return svc.save(svc.ref(id), b, st);
                } catch (CodedConflictException e) {
                    return e;
                } catch (Exception e) {
                    return e;
                }
            }));
        }
        List<Object> out = new ArrayList<>();
        for (CompletableFuture<Object> f : fs) out.add(f.get(30, TimeUnit.SECONDS));
        return out;
    }

    @Test
    @DisplayName("takım taşıma ve silme: kopya takım taşınır; kayıt başka takıma geçtiyse silmede korunur; envanter silme temizler")
    void teamLifecycle() {
        long a = inv("a.example.com", 901L, true, "CRITICAL");
        long b = inv("b.example.com", 901L, true, "CRITICAL");
        svc.save(svc.ref(a), Map.of("status", "CONTACTED"), "A");
        svc.save(svc.ref(b), Map.of("status", "CONTACTED"), "A");
        assertThat(svc.countForTeam(901L)).isEqualTo(2);
        assertThat(svc.moveTeam(901L, 902L)).isEqualTo(2);
        assertThat(svc.countForTeam(902L)).isEqualTo(2);

        // a'nın envanteri başka takıma (901) geçti, kopya hâlâ 902 — 902 silinince a korunur, b silinir
        jdbc.update("UPDATE certificate_inventory SET team_id = 901 WHERE id = ?", a);
        jdbc.update("UPDATE certificate_inventory SET team_id = 902 WHERE id = ?", b);
        assertThat(svc.deleteForTeam(902L)).isEqualTo(1);
        assertThat(svc.request(a)).containsEntry("status", "CONTACTED");
        assertThat(svc.request(b)).isNull();
        assertThat(jdbc.queryForObject("SELECT team_id FROM pqc_vendor_requests WHERE inventory_id = ?", Long.class, a))
                .isEqualTo(901L);
        assertThat(svc.deleteForInventory(a)).isEqualTo(1);
        assertThat(svc.request(a)).isNull();
    }
}
