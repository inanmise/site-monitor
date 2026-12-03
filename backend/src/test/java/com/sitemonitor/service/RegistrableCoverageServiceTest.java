package com.sitemonitor.service;

import com.sitemonitor.model.Team;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.DomainMonitorRepository;
import com.sitemonitor.repository.TeamRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S1 madde 3 — kayıt alanı (registrar) kapsaması: PSL ile gruplama, IP / çözülemeyen ayrımı, kapsam durumları, görüş
 * kapsamı (başka takımın izlemesi ad vermez, gizli takımın satırı görünmez), oluşturma takımları, sıralama, bellek.
 */
class RegistrableCoverageServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-03T09:00:00Z");

    private CertificateInventoryRepository inventoryRepo;
    private DomainMonitorRepository domainRepo;
    private TeamRepository teamRepo;
    private RegistrableCoverageService service;
    private final List<Object[]> invRows = new ArrayList<>();
    private final List<Object[]> monRows = new ArrayList<>();

    @BeforeEach
    void setUp() {
        inventoryRepo = mock(CertificateInventoryRepository.class);
        domainRepo = mock(DomainMonitorRepository.class);
        teamRepo = mock(TeamRepository.class);
        PublicSuffixService psl = new PublicSuffixService();
        psl.load();
        service = new RegistrableCoverageService(inventoryRepo, domainRepo, teamRepo, psl);
        when(inventoryRepo.findRegistrableCoverageRows()).thenReturn(invRows);
        when(domainRepo.findCoverageRows()).thenReturn(monRows);
        Team a = new Team(); a.setId(1L); a.setName("Ödeme Kanalları (Uzun Bölüm Adı / Birim)");
        Team b = new Team(); b.setId(2L); b.setName("Altyapı");
        Team c = new Team(); c.setId(3L); c.setName("Gizli Takım");
        when(teamRepo.findAll()).thenReturn(List.of(a, b, c));
    }

    /** id, domain, teamId, ugTeamId, expiry, checkedAt, registrar, group */
    private void inv(long id, String domain, Long team, Long ug, String expiry, String checkedAt, String registrar, String group) {
        invRows.add(new Object[] {id, domain, team, ug, expiry, checkedAt, registrar, group});
    }

    /** id, name, domain, active, teamId */
    private void mon(long id, String name, String domain, boolean active, Long team) {
        monRows.add(new Object[] {id, name, domain, active, team});
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> v) {
        return (List<Map<String, Object>>) v.get("items");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summary(Map<String, Object> v) {
        return (Map<String, Object>) v.get("summary");
    }

    private static Map<String, Object> item(Map<String, Object> v, String reg) {
        return items(v).stream().filter(i -> reg.equals(i.get("registrable"))).findFirst().orElse(null);
    }

    @Test
    @DisplayName("PSL gruplaması: com.tr iki etiketli sonek, alt alanlar tek kayıt alanında; IP ve tek etiket çözülemez")
    void groupingAndUnresolvable() {
        inv(1, "api.ornek.com.tr", 1L, null, "2027-01-10T00:00:00", "2026-12-01T05:00:00", "Registrar A", "Ödeme");
        inv(2, "www.ornek.com.tr", 1L, null, null, null, null, "Ödeme");
        inv(3, "10.0.0.5", 1L, null, null, null, null, null);
        inv(4, "intranet", 1L, null, null, null, null, null);
        inv(5, "portal.example.com", 2L, null, "2026-12-20T00:00:00", "2026-12-02T05:00:00", "Registrar B", "Altyapı");
        Map<String, Object> v = service.view(null, t -> true, false, NOW);
        assertThat(items(v)).extracting(i -> i.get("registrable")).containsExactly("example.com", "ornek.com.tr");
        assertThat(item(v, "ornek.com.tr")).containsEntry("host_count", 2).containsEntry("registrar", "Registrar A")
                .containsEntry("days", 38).containsEntry("default_group", "Ödeme");
        assertThat(summary(v)).containsEntry("unresolvable_hosts", 2).containsEntry("total", 2).containsEntry("unmonitored", 2)
                .containsEntry("nearest_unmonitored", "example.com").containsEntry("nearest_unmonitored_days", 17);
    }

    @Test
    @DisplayName("durumlar: görülen etkin → monitored; başka takımın etkin izlemesi → monitored_other (adı / kimliği YOK); yalnız duraklatılmış → paused")
    void states() {
        inv(1, "a.covered.com", 1L, null, null, null, null, null);
        inv(2, "b.other.com", 1L, null, null, null, null, null);
        inv(3, "c.paused.com", 1L, null, null, null, null, null);
        inv(4, "d.none.com", 1L, null, null, null, null, null);
        mon(10, "Kapsayan", "covered.com", true, 1L);
        mon(11, "Gizli izleme", "www.other.com", true, 3L);   // alt alan da kayıt alanına indirgenir
        mon(12, "Durdurulmuş", "paused.com", false, 1L);
        Map<String, Object> v = service.view(t -> t == 1L, t -> t == 1L, false, NOW);
        assertThat(item(v, "covered.com")).containsEntry("state", "monitored").containsEntry("can_create", false);
        assertThat(((Map<String, Object>) item(v, "covered.com").get("monitor"))).containsEntry("name", "Kapsayan");
        Map<String, Object> other = item(v, "other.com");
        assertThat(other).containsEntry("state", "monitored_other").doesNotContainKey("monitor").containsEntry("can_create", false);
        // S1 inceleme L8: duraklatılmış izleme varken "oluştur" önerilmez (aynı takımda 400 "zaten izleniyor" ile düşerdi);
        // satır izlemeyi açtırır (monitor kimliği)
        assertThat(item(v, "paused.com")).containsEntry("state", "paused").containsEntry("can_create", false)
                .containsEntry("create_team_ids", List.of());
        assertThat((Map<String, Object>) item(v, "paused.com").get("monitor")).containsEntry("id", 12L).containsEntry("active", false);
        assertThat(item(v, "none.com")).containsEntry("state", "none").containsEntry("create_team_ids", List.of(1L));
        assertThat(items(v)).extracting(i -> i.get("state")).containsExactly("none", "paused", "monitored_other", "monitored");
        assertThat(summary(v)).containsEntry("unmonitored", 2).containsEntry("monitored_other", 1).containsEntry("monitored", 1);
    }

    @Test
    @DisplayName("S1 inceleme L8: yalnız paylaşımla yazılan takım create_team_locked_ids'de (7/24 sorusu sorulmaz); kendi takımı orada değil; "
            + "bilinmiyorsa (eski 4 değişkenli çağrı) liste boş")
    void grantOnlyCreateTeamsAreLocked() {
        inv(1, "a.shared.com", 5L, 1L, null, null, null, null);
        Map<String, Object> v = service.view(null, t -> t == 1L || t == 5L, t -> t == 1L, false, NOW);
        assertThat(item(v, "shared.com").get("create_team_ids")).isEqualTo(List.of(5L, 1L));
        assertThat(item(v, "shared.com").get("create_team_locked_ids")).isEqualTo(List.of(5L));
        Map<String, Object> legacy = service.view(null, t -> true, false, NOW);
        assertThat(item(legacy, "shared.com").get("create_team_locked_ids")).isEqualTo(List.of());
    }

    @Test
    @DisplayName("görüş kapsamı: gizli takımın satırı listelenmez; UG takımı görüyorsa görünür; takımsız yalnız org geneline")
    void scope() {
        inv(1, "x.hidden.com", 3L, null, null, null, null, null);
        inv(2, "y.ug.com", 3L, 1L, null, null, null, null);
        inv(3, "z.teamless.com", null, null, null, null, null, null);
        inv(4, "q.mixed.com", 1L, null, null, null, null, null);
        inv(5, "r.mixed.com", 3L, null, null, null, null, null);
        Map<String, Object> scoped = service.view(t -> t == 1L, t -> t == 1L, false, NOW);
        assertThat(items(scoped)).extracting(i -> i.get("registrable")).containsExactlyInAnyOrder("ug.com", "mixed.com");
        // Görülmeyen satırın host'u sızmaz
        assertThat(item(scoped, "mixed.com")).containsEntry("host_count", 1);
        assertThat(item(scoped, "ug.com").get("create_team_ids")).isEqualTo(List.of(1L));
        Map<String, Object> all = service.view(null, t -> false, false, NOW);
        assertThat(items(all)).hasSize(4);
        assertThat(item(all, "teamless.com")).containsEntry("can_create", false);
    }

    @Test
    @DisplayName("bitiş: en yeni denetlenen satırın değeri; bilinmeyen bitiş sonda ve unknown_expiry'de sayılır (asla 0 değil)")
    void expiryNewestAndUnknown() {
        inv(1, "a.ex.com", 1L, null, "2027-03-01T00:00:00", "2026-11-01T00:00:00", "Eski", null);
        inv(2, "b.ex.com", 1L, null, "2027-06-01T00:00:00", "2026-12-02T00:00:00", "Yeni", null);
        inv(3, "c.unknown.com", 1L, null, null, null, null, null);
        Map<String, Object> v = service.view(null, t -> true, false, NOW);
        assertThat(item(v, "ex.com")).containsEntry("expiry", "2027-06-01T00:00:00").containsEntry("registrar", "Yeni");
        assertThat(item(v, "unknown.com")).containsEntry("days", null);
        assertThat(items(v).get(items(v).size() - 1).get("registrable")).isEqualTo("unknown.com");
        assertThat(summary(v)).containsEntry("unknown_expiry", 1);
    }

    @Test
    @DisplayName("bellek: aynı dakika içinde iki çağrı tek hesap; fresh en çok 5 sn'de bir yeniden hesaplar")
    void memo() {
        inv(1, "a.ex.com", 1L, null, null, null, null, null);
        service.view(null, t -> true, false, NOW);
        service.view(t -> t == 1L, t -> true, false, NOW);
        verify(inventoryRepo, times(1)).findRegistrableCoverageRows();
        service.view(null, t -> true, true, NOW);
        service.view(null, t -> true, true, NOW);
        verify(inventoryRepo, times(2)).findRegistrableCoverageRows();
    }

    @Test
    @DisplayName("M5: kurum içi kökler (.local, .internal, .corp, .lan …) kayıt edilebilir alan sayılmaz — çözülemeyen listesine düşer")
    void privateTldsAreNotRegistrable() {
        inv(1, "app.bank.local", 1L, null, null, null, null, null);
        inv(2, "portal.internal", 1L, null, null, null, null, null);
        inv(3, "srv.corp", 1L, null, null, null, null, null);
        inv(4, "nas.home.lan", 1L, null, null, null, null, null);
        inv(5, "web.intranet.", 1L, null, null, null, null, null);
        inv(6, "x.TEST", 1L, null, null, null, null, null);
        inv(7, "router.home.arpa", 1L, null, null, null, null, null);
        inv(8, "api.ornek.com.tr", 1L, null, null, null, null, null);
        Map<String, Object> v = service.view(null, t -> true, false, NOW);
        assertThat(items(v)).extracting(i -> i.get("registrable")).containsExactly("ornek.com.tr");
        assertThat(summary(v)).containsEntry("unresolvable_hosts", 7).containsEntry("total", 1);
        assertThat(service.registrable("app.bank.local")).isNull();
        assertThat(service.registrable("portal.internal")).isNull();
        // Gerçek kökler etkilenmez (bankacılık .bank, kısa ülke kökleri)
        assertThat(service.registrable("www.example.com")).isEqualTo("example.com");
        assertThat(service.registrable("a.b.ornek.az")).isEqualTo("ornek.az");
        assertThat(RegistrableCoverageService.privateTld("foo.localhost")).isTrue();
        assertThat(RegistrableCoverageService.privateTld("foo.localization.com")).isFalse();
    }

    @Test
    @DisplayName("L11: invalidate() sonraki okumayı yeniden hesaplatır (fresh kısıtına takılmadan); öncesinde başlamış hesap eski anahtara yazar")
    void invalidateForcesRecompute() {
        inv(1, "a.ex.com", 1L, null, null, null, null, null);
        service.view(null, t -> true, false, NOW);
        service.view(null, t -> true, true, NOW);   // fresh: ilk fresh, yeniden hesap
        verify(inventoryRepo, times(2)).findRegistrableCoverageRows();
        mon(9, "ex", "ex.com", true, 1L);
        service.invalidate();
        Map<String, Object> v = service.view(null, t -> true, true, NOW);   // fresh 5 sn kısıtında, ama kuşak değişti
        verify(inventoryRepo, times(3)).findRegistrableCoverageRows();
        assertThat(item(v, "ex.com")).containsEntry("state", RegistrableCoverageService.STATE_MONITORED);
        service.view(null, t -> true, false, NOW);
        verify(inventoryRepo, times(3)).findRegistrableCoverageRows();
    }

    @Test
    @DisplayName("host listesi en çok 20; host_count gerçek sayıyı söyler; takımlar SY sıklığıyla, adlarıyla")
    void hostCapAndTeams() {
        for (int i = 0; i < 25; i++) inv(i, "h" + i + ".big.com", i < 20 ? 2L : 1L, i == 0 ? 1L : null, null, null, null, null);
        Map<String, Object> v = service.view(null, t -> true, false, NOW);
        Map<String, Object> big = item(v, "big.com");
        assertThat(big).containsEntry("host_count", 25);
        assertThat((List<?>) big.get("hosts")).hasSize(RegistrableCoverageService.MAX_HOSTS);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> teams = (List<Map<String, Object>>) big.get("teams");
        assertThat(teams).extracting(t -> t.get("id")).containsExactly(2L, 1L);
        assertThat(teams.get(1)).containsEntry("name", "Ödeme Kanalları (Uzun Bölüm Adı / Birim)").containsEntry("role", "sy");
        assertThat((List<Object>) big.get("create_team_ids")).containsExactlyInAnyOrder(1L, 2L);
    }
}
