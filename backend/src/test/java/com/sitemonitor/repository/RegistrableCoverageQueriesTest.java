package com.sitemonitor.repository;

import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.DomainMonitor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.TestPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1 madde 3 — kayıt alanı kapsamasının iki dar sorgusu gerçek H2 (PostgreSQL kipi) üstünde: envanterde yalnız etkin,
 * silinmemiş AĞ satırları (MANUAL yüklenen sertifika takip adı alan adı değildir) alan adına göre sıralı; alan adı
 * izlemeleri etkin / duraklatılmış hepsi. Sütun sırası servisin okuduğu sıradır.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:regcov;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE",
        "spring.datasource.driver-class-name=org.h2.Driver"})
class RegistrableCoverageQueriesTest {

    @Autowired CertificateInventoryRepository inventory;
    @Autowired DomainMonitorRepository domainMonitors;

    private void inv(String domain, boolean active, String source, String deletedAt) {
        CertificateInventory i = new CertificateInventory();
        i.setDomain(domain);
        i.setPort(443);
        i.setActive(active);
        i.setTeamId(7L);
        i.setUgTeamId(8L);
        i.setCertSource(source);
        i.setDeletedAt(deletedAt);
        i.setGroupName("Ödeme");
        i.setDomainExpiry("2027-01-10T00:00:00");
        i.setDomainExpiryCheckedAt("2026-12-01T05:00:00");
        i.setDomainRegistrar("Registrar A");
        inventory.save(i);
    }

    @Test
    @DisplayName("envanter: etkin + silinmemiş + ağ satırları, alan adı sırası, 8 sütun")
    void inventoryRows() {
        inv("b.example.com", true, null, null);
        inv("a.example.com", true, null, null);
        inv("paused.example.com", false, null, null);
        inv("gone.example.com", true, null, "2026-11-01T00:00:00");
        inv("client-cert-manuel", true, CertificateInventory.SOURCE_MANUAL, null);
        List<Object[]> rows = inventory.findRegistrableCoverageRows();
        assertThat(rows).extracting(r -> r[1]).containsExactly("a.example.com", "b.example.com");
        Object[] a = rows.get(0);
        assertThat(a).hasSize(8);
        assertThat(a[2]).isEqualTo(7L);
        assertThat(a[3]).isEqualTo(8L);
        assertThat(a[4]).isEqualTo("2027-01-10T00:00:00");
        assertThat(a[5]).isEqualTo("2026-12-01T05:00:00");
        assertThat(a[6]).isEqualTo("Registrar A");
        assertThat(a[7]).isEqualTo("Ödeme");
    }

    @Test
    @DisplayName("alan adı izlemeleri: etkin ve duraklatılmış hepsi, 5 sütun (id, ad, alan adı, etkin, takım)")
    void monitorRows() {
        DomainMonitor m = new DomainMonitor();
        m.setName("Ornek kaydı");
        m.setDomain("ornek.com.tr");
        m.setTeamId(7L);
        m.setActive(false);
        domainMonitors.save(m);
        List<Object[]> rows = domainMonitors.findCoverageRows();
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r).hasSize(5);
            assertThat(r[1]).isEqualTo("Ornek kaydı");
            assertThat(r[2]).isEqualTo("ornek.com.tr");
            assertThat(r[3]).isEqualTo(false);
            assertThat(r[4]).isEqualTo(7L);
        });
    }
}
