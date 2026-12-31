package com.sitemonitor.service.crypto;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.repository.AppUserRepository;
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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Kabul edilmiş risk kaydı (kuantum paket K-D) — GERÇEK SQL (H2): oluştur / güncelle (yalnız değişen alan), sürüm
 * çakışması, sorumlu kuralı (takımın etkin üyesi), bitiş günü kuralı, bitmiş istisna, özet görüntüsü, liste kapsamı,
 * yaşam döngüsü (envanter silme, takım silme / taşıma).
 */
@DataJpaTest
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PqcExceptionServiceJpaTest {

    static final long NOW = 1_800_000_000_000L;   // 2027-01-15 (İstanbul)

    @Autowired DataSource dataSource;
    @Autowired CertificateInventoryRepository inventoryRepo;
    @Autowired AppUserRepository userRepo;
    @Autowired PlatformTransactionManager tm;
    JdbcTemplate jdbc;
    CertificateService certs;
    PqcExceptionService svc;
    final Map<String, CertificateDto> rows = new HashMap<>();
    long member;
    long passive;
    long outsider;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM pqc_exceptions");
        inventoryRepo.deleteAll();
        userRepo.deleteAll();
        jdbc.update("DELETE FROM teams WHERE id IN (911, 912, 913)");
        jdbc.update("INSERT INTO teams(id, name, active) VALUES (911, 'Kart Ödeme Altyapıları ve Kuantum Geçişi Müdürlüğü', TRUE), "
                + "(912, 'Kurumsal Ağ', TRUE), (913, 'Üçüncü Takım', TRUE)");
        member = user("KD-MEMBER", "Ayşe Yılmaz (Ödeme Sistemleri / Kıdemli Uzman)", 911L, true);
        passive = user("KD-PASSIVE", "Pasif Kişi", 911L, false);
        outsider = user("KD-OUT", "Başka Takım", 912L, true);
        rows.clear();
        certs = mock(CertificateService.class);
        when(certs.getAllLatestForTeams(any())).thenAnswer(inv -> {
            java.util.Collection<Long> teams = inv.getArgument(0);
            List<CertificateDto> out = new ArrayList<>();
            for (CertificateDto c : rows.values()) if (teams == null || teams.contains(c.getTeamId())) out.add(c);
            return out;
        });
        svc = new PqcExceptionService(jdbc, certs);
        svc.setTransactionManager(tm);
        svc.clock = () -> NOW;
    }

    private long user(String name, String display, Long team, boolean active) {
        AppUser u = new AppUser();
        u.setUsername(name);
        u.setSystemRole("USER");
        u.setActive(active);
        u.setDisplayName(display);
        u.setTeamId(team);
        u.setTeamIds(new java.util.LinkedHashSet<>(Set.of(team)));
        return userRepo.save(u).getId();
    }

    private long inv(String domain, Long team, String level) {
        CertificateInventory i = new CertificateInventory();
        i.setDomain(domain); i.setPort(443); i.setTeamId(team); i.setActive(true);
        i.setCreatedAt("2026-01-01T00:00:00"); i.setUpdatedAt("2026-01-01T00:00:00");
        i = inventoryRepo.save(i);
        if (level != null) {
            CertificateDto c = new CertificateDto();
            c.setDomain(domain); c.setTeamId(team); c.setPqcLevel(level);
            c.setPqcReasons(List.of("CHROME_P256_CA"));
            rows.put(domain, c);
        }
        return i.getId();
    }

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> list) {
        return (List<Map<String, Object>>) list.get("items");
    }

    @Test
    @DisplayName("oluştur: üç alan zorunlu, satır yazılır; aynı değerler tekrar → yazılmaz; yalnız değişen alan güncellenir")
    void createAndUpdate() {
        long id = inv("odeme.example.com", 911L, "CRITICAL");
        PqcExceptionService.InventoryRef ref = svc.ref(id);
        assertThatThrownBy(() -> svc.save(ref, body("reason", "Tedarikçi Mart'ta değiştirecek"), null, "Ali"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsKey("owner_user_id"));

        PqcExceptionService.Saved s = svc.save(ref, body("reason", "Tedarikçi Mart'ta değiştirecek",
                "owner_user_id", member, "end_date", "2027-06-30"), member, "Ali Veli");
        assertThat(s.created()).isTrue();
        assertThat(s.exception()).containsEntry("version", 1L).containsEntry("owner_user_id", member)
                .containsEntry("owner_name", "Ayşe Yılmaz (Ödeme Sistemleri / Kıdemli Uzman)").containsEntry("expired", false)
                .containsEntry("end_date", "2027-06-30").containsEntry("team_id", 911L).containsEntry("created_by_name", "Ali Veli");
        assertThat(s.exception().get("days_left")).isEqualTo(166L);

        PqcExceptionService.Saved same = svc.save(ref, body("version", 1, "reason", "Tedarikçi Mart'ta değiştirecek"),
                null, "Ali Veli");
        assertThat(same.changed()).isFalse();

        PqcExceptionService.Saved up = svc.save(ref, body("version", 1, "end_date", "2027-09-30"), null, "Can");
        assertThat(up.changed()).isTrue();
        assertThat(up.changedFields()).containsExactly("end_date");
        assertThat(up.exception()).containsEntry("version", 2L).containsEntry("reason", "Tedarikçi Mart'ta değiştirecek")
                .containsEntry("updated_by_name", "Can");
    }

    @Test
    @DisplayName("sürüm çakışması: eski sürümle yazma / silme → 409 CONCURRENT_MODIFICATION (kim, ne zaman)")
    void versionConflict() {
        long id = inv("odeme.example.com", 911L, "CRITICAL");
        PqcExceptionService.InventoryRef ref = svc.ref(id);
        svc.save(ref, body("reason", "Gerekçe", "owner_user_id", member, "end_date", "2027-06-30"), member, "Ali");
        svc.save(ref, body("version", 1, "reason", "Yeni gerekçe"), null, "Can");
        assertThatThrownBy(() -> svc.save(ref, body("version", 1, "reason", "Eski sekme"), null, "Ali"))
                .isInstanceOfSatisfying(CodedConflictException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("CONCURRENT_MODIFICATION");
                    assertThat(e.getExtra()).containsEntry("current_version", 2L).containsEntry("updated_by", "Can");
                });
        assertThatThrownBy(() -> svc.save(ref, body("reason", "Yok sanan"), null, "Ali"))
                .isInstanceOf(CodedConflictException.class);
        assertThatThrownBy(() -> svc.delete(ref, 1L)).isInstanceOf(CodedConflictException.class);
        assertThat(svc.delete(ref, 2L)).containsEntry("reason", "Yeni gerekçe");
        assertThat(svc.get(id)).isNull();
        assertThat(svc.delete(ref, 2L)).isNull();
    }

    @Test
    @DisplayName("sorumlu: kaydın takımının ETKİN üyesi; pasif ya da başka takım → alan hatası; ek üyelik geçerli")
    void ownerRule() {
        long id = inv("odeme.example.com", 911L, "CRITICAL");
        PqcExceptionService.InventoryRef ref = svc.ref(id);
        Map<String, Object> b = body("reason", "G", "owner_user_id", 1, "end_date", "2027-06-30");
        assertThatThrownBy(() -> svc.save(ref, b, passive, "Ali"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsKey("owner_user_id"));
        assertThatThrownBy(() -> svc.save(ref, b, outsider, "Ali"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsKey("owner_user_id"));
        assertThatThrownBy(() -> svc.save(ref, b, null, "Ali"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsKey("owner_user_id"));
        jdbc.update("INSERT INTO app_user_teams(user_id, team_id) VALUES (?, 911)", outsider);
        assertThat(svc.save(ref, b, outsider, "Ali").created()).isTrue();
    }

    @Test
    @DisplayName("bitiş günü: gerçek gün, geçmiş değil, en çok 2 yıl; gerekçe en çok 500 karakter; etkin olmayan kayıt 409")
    void fieldRules() {
        long id = inv("odeme.example.com", 911L, "CRITICAL");
        PqcExceptionService.InventoryRef ref = svc.ref(id);
        for (String bad : new String[] {"2027-02-30", "30.06.2027", "2027-01-14", "2029-01-16"}) {
            assertThatThrownBy(() -> svc.save(ref, body("reason", "G", "owner_user_id", member, "end_date", bad), member, "A"))
                    .as(bad).isInstanceOfSatisfying(FieldValidationException.class,
                            e -> assertThat(e.getFields()).containsKey("end_date"));
        }
        assertThat(svc.save(ref, body("reason", "G", "owner_user_id", member, "end_date", "2027-01-15"), member, "A")
                .created()).as("bugün geçerli").isTrue();
        assertThatThrownBy(() -> svc.save(ref, body("version", 1, "reason", "x".repeat(501)), null, "A"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsKey("reason"));
        assertThatThrownBy(() -> svc.save(ref, body("version", 1, "end_date", 5), null, "A"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsKey("end_date"));

        long off = inv("pasif.example.com", 911L, null);
        jdbc.update("UPDATE certificate_inventory SET active = FALSE WHERE id = ?", off);
        assertThatThrownBy(() -> svc.save(svc.ref(off), body("reason", "G"), member, "A"))
                .isInstanceOfSatisfying(CodedConflictException.class,
                        e -> assertThat(e.getCode()).isEqualTo("PQC_EXCEPTION_INACTIVE"));
    }

    @Test
    @DisplayName("bitmiş istisna: görüntüde expired, listede sayılır; görüntü alan adı küçük harfle eşler")
    void expiredAndSnapshot() {
        long a = inv("odeme.example.com", 911L, "CRITICAL");
        long b = inv("eski.example.com", 911L, "RISK");
        svc.save(svc.ref(a), body("reason", "G", "owner_user_id", member, "end_date", "2027-02-01"), member, "A");
        svc.save(svc.ref(b), body("reason", "G", "owner_user_id", member, "end_date", "2027-01-20"), member, "A");
        svc.clock = () -> NOW + 10L * 86_400_000L;   // 2027-01-25

        PqcExceptionService.Snapshot snap = svc.snapshot();
        assertThat(snap.ok()).isTrue();
        assertThat(snap.accepted("ODEME.Example.com")).isTrue();
        assertThat(snap.of("ESKI.example.com").expired()).isTrue();
        assertThat(snap.accepted("eski.example.com")).isFalse();
        assertThat(snap.of("odeme.example.com").ownerName()).isEqualTo("Ayşe Yılmaz (Ödeme Sistemleri / Kıdemli Uzman)");
        assertThat(snap.of("yok.example.com")).isNull();

        Map<String, Object> l = svc.list(null);
        assertThat(items(l)).extracting(m -> m.get("domain")).containsExactly("eski.example.com", "odeme.example.com");
        assertThat(items(l).get(0)).containsEntry("expired", true).containsEntry("level", "RISK");
        @SuppressWarnings("unchecked") Map<String, Object> counts = (Map<String, Object>) l.get("counts");
        assertThat(counts).containsEntry("total", 2).containsEntry("active", 1).containsEntry("expired", 1)
                .containsEntry("expiring_soon", 1);
        assertThat(svc.list(List.of(912L)).get("items")).isEqualTo(List.of());
        assertThat(svc.list(List.of()).get("items")).isEqualTo(List.of());
    }

    @Test
    @DisplayName("silinmiş sorumlu: görüntüde ve listede etkin değil; ad yok")
    void deletedOwner() {
        long a = inv("odeme.example.com", 911L, "CRITICAL");
        svc.save(svc.ref(a), body("reason", "G", "owner_user_id", member, "end_date", "2027-02-01"), member, "A");
        jdbc.update("DELETE FROM app_user_teams WHERE user_id = ?", member);
        jdbc.update("DELETE FROM app_users WHERE id = ?", member);
        assertThat(svc.snapshot().of("odeme.example.com").ownerActive()).isFalse();
        assertThat(items(svc.list(null)).get(0)).containsEntry("owner_active", false).containsEntry("owner_deleted", true)
                .as("silinmiş kişi atanmamış sayılmaz").containsEntry("owner_assigned", true);
    }

    @Test
    @DisplayName("yaşam döngüsü: envanter silme siler; takım taşıma kopyayı taşır; takım silme yalnız o takımda kalanı siler")
    void lifecycle() {
        long a = inv("a.example.com", 911L, "CRITICAL");
        long b = inv("b.example.com", 911L, "CRITICAL");
        svc.save(svc.ref(a), body("reason", "G", "owner_user_id", member, "end_date", "2027-02-01"), member, "A");
        svc.save(svc.ref(b), body("reason", "G", "owner_user_id", member, "end_date", "2027-02-01"), member, "A");
        assertThat(svc.countForTeam(911L)).isEqualTo(2);

        assertThat(svc.deleteForInventory(a)).isEqualTo(1);
        assertThat(svc.get(a)).isNull();

        assertThat(svc.moveTeam(911L, 912L)).isEqualTo(new PqcExceptionService.Moved(1, 0));
        assertThat(svc.countForTeam(912L)).isEqualTo(1);

        // b'nin kopyası 912'de ama envanter 911'de kaldı → 912 silinirken envantere eşitlenir, satır korunur
        assertThat(svc.deleteForTeam(912L)).isZero();
        assertThat(svc.countForTeam(911L)).isEqualTo(1);
        assertThat(svc.deleteForTeam(911L)).isEqualTo(1);
        assertThat(svc.get(b)).isNull();
    }

    @Test
    @DisplayName("inceleme 2026-12-31: eşzamanlı ikinci oluşturma (benzersizlik ihlali) → 409 PQC_EXCEPTION_EXISTS + inventory_id")
    void duplicateInsertIsExists() {
        long id = inv("odeme.example.com", 911L, "CRITICAL");
        PqcExceptionService.InventoryRef ref = svc.ref(id);
        svc.save(ref, body("reason", "G", "owner_user_id", member, "end_date", "2027-06-30"), member, "Ali");
        // Okuma anında istisna "yok" görünen ikinci yazıcı (yarış): INSERT benzersizlik kısıtına çarpar.
        PqcExceptionService racer = new PqcExceptionService(jdbc, certs) {
            @Override public Map<String, Object> get(long inventoryId) { return null; }
        };
        racer.setTransactionManager(tm);
        racer.clock = () -> NOW;
        assertThatThrownBy(() -> racer.save(ref, body("reason", "İkinci", "owner_user_id", member, "end_date", "2027-06-30"),
                member, "Can")).isInstanceOfSatisfying(CodedConflictException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("PQC_EXCEPTION_EXISTS");
                    assertThat(e.getExtra()).containsEntry("inventory_id", id);
                });
        assertThat(svc.get(id)).containsEntry("reason", "G");
    }

    @Test
    @DisplayName("inceleme 2026-12-31: kayıt satırı kilit altında yeniden okunur — takımı değiştiyse 409, silindiyse 409 INACTIVE")
    void recordReadUnderLock() {
        long id = inv("odeme.example.com", 911L, "CRITICAL");
        PqcExceptionService.InventoryRef ref = svc.ref(id);
        jdbc.update("UPDATE certificate_inventory SET team_id = 912 WHERE id = ?", id);
        assertThatThrownBy(() -> svc.save(ref, body("reason", "G", "owner_user_id", member, "end_date", "2027-06-30"), member, "A"))
                .isInstanceOfSatisfying(CodedConflictException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("PQC_EXCEPTION_TEAM_CHANGED");
                    assertThat(e.getExtra()).containsEntry("inventory_id", id);
                });
        assertThat(svc.get(id)).isNull();

        long gone = inv("silinen.example.com", 911L, "CRITICAL");
        PqcExceptionService.InventoryRef goneRef = svc.ref(gone);
        jdbc.update("DELETE FROM certificate_inventory WHERE id = ?", gone);
        assertThatThrownBy(() -> svc.save(goneRef, body("reason", "G", "owner_user_id", member, "end_date", "2027-06-30"),
                member, "A")).isInstanceOfSatisfying(CodedConflictException.class,
                        e -> assertThat(e.getCode()).isEqualTo("PQC_EXCEPTION_INACTIVE"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_exceptions WHERE inventory_id = ?", Long.class, gone))
                .as("yetim satır yazılmaz").isZero();
    }

    @Test
    @DisplayName("inceleme 2026-12-31: takım silinirken takımsız kalan kaydın istisnası korunur (kopya takım NULL olur)")
    void deleteForTeamKeepsTeamlessRecord() {
        long id = inv("odeme.example.com", 911L, "CRITICAL");
        svc.save(svc.ref(id), body("reason", "G", "owner_user_id", member, "end_date", "2027-06-30"), member, "A");
        jdbc.update("UPDATE certificate_inventory SET team_id = NULL WHERE id = ?", id);
        assertThat(svc.deleteForTeam(911L)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pqc_exceptions WHERE inventory_id = ? AND team_id IS NULL",
                Long.class, id)).isEqualTo(1);
        // Kaydı hâlâ silinen takımda olan istisna gider.
        long own = inv("kendi.example.com", 911L, "CRITICAL");
        svc.save(svc.ref(own), body("reason", "G", "owner_user_id", member, "end_date", "2027-06-30"), member, "A");
        assertThat(svc.deleteForTeam(911L)).isEqualTo(1);
        assertThat(svc.get(own)).isNull();
    }

    @Test
    @DisplayName("inceleme 2026-12-31: takım taşıma — iki takımın da üyesi olmayan sorumlu temizlenir, sürüm artar, sayısı döner")
    void moveTeamClearsOwnerWhoLeft() {
        long left = user("KD-LEFT", "Ayrılan Kişi", 911L, true);
        long a = inv("a.example.com", 911L, "CRITICAL");
        long b = inv("b.example.com", 911L, "CRITICAL");
        long c = inv("c.example.com", 912L, "CRITICAL");
        svc.save(svc.ref(a), body("reason", "G", "owner_user_id", member, "end_date", "2027-02-01"), member, "A");
        svc.save(svc.ref(b), body("reason", "G", "owner_user_id", left, "end_date", "2027-02-01"), left, "A");
        svc.save(svc.ref(c), body("reason", "G", "owner_user_id", outsider, "end_date", "2027-02-01"), outsider, "A");
        // Sorumlu sonradan takımdan ayrıldı (birincil 913, ek üyelik yok).
        jdbc.update("UPDATE app_users SET team_id = 913 WHERE id = ?", left);
        jdbc.update("DELETE FROM app_user_teams WHERE user_id = ?", left);

        assertThat(svc.moveTeam(911L, 912L)).isEqualTo(new PqcExceptionService.Moved(2, 1));
        assertThat(svc.get(a)).containsEntry("owner_user_id", member).containsEntry("version", 1L);
        assertThat(svc.get(b)).containsEntry("owner_user_id", null).containsEntry("version", 2L)
                .containsEntry("owner_assigned", false).containsEntry("owner_deleted", false);
        assertThat(svc.get(a)).containsEntry("owner_assigned", true);
        assertThat(svc.snapshot().of("b.example.com").ownerActive()).as("atanmamış: etkinlik bilinmiyor değil, yok").isNull();
        assertThat(svc.get(c)).as("hedefin kendi istisnasına dokunulmaz").containsEntry("owner_user_id", outsider);
        assertThat(svc.countForTeam(912L)).isEqualTo(3);
    }

    @Test
    @DisplayName("her deyim kendi zaman aşımlı şablonunda")
    void queryTimeout() {
        assertThat(svc.jdbc).isNotSameAs(jdbc);
        assertThat(svc.jdbc.getQueryTimeout()).isEqualTo(PqcExceptionService.QUERY_TIMEOUT_SECONDS);
    }
}
