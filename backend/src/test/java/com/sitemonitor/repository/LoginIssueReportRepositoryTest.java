package com.sitemonitor.repository;

import com.sitemonitor.model.LoginIssueReport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sorun bildirimi süzgeç sorgusunun ETKİ ayağı (2026-09-28) GERÇEK veritabanında (H2): controller/servis testleri
 * depoyu mock'ladığı için JPQL'in {@code CONCAT(',', r.impacts, ',') LIKE :impact} parçası başka hiçbir yerde
 * koşmaz. Sözleşme: TAM kod eşleşmesi (virgülle sınırlı), eski (null) kayıtlar süzgeç yokken listede kalır.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class LoginIssueReportRepositoryTest {

    @Autowired LoginIssueReportRepository repo;

    private LoginIssueReport report(String at, String impacts) {
        LoginIssueReport r = new LoginIssueReport();
        r.setReportedAt(at);
        r.setMessage("m " + at);
        r.setStatus("OPEN");
        r.setSource("USER_REPORT");
        r.setImpacts(impacts);
        return repo.save(r);
    }

    private List<String> ids(String impactLike) {
        return repo.findFiltered(null, null, null, impactLike, null, null, null, PageRequest.of(0, 50))
                .getContent().stream().map(LoginIssueReport::getReportedAt).toList();
    }

    @Test
    @DisplayName("impact süzgeci: ',KOD,' deseniyle kümenin başı/ortası/sonu eşleşir; başka kod ve null kayıt eşleşmez; süzgeçsiz hepsi")
    void impactFilter_exactCodeWithinCsv() {
        report("2026-09-28T01:00:00", "LOGIN,SLOW");
        report("2026-09-28T02:00:00", "SLOW");
        report("2026-09-28T03:00:00", "PAGE_NOT_LOADING,SAVE_ERROR,OTHER");
        report("2026-09-28T04:00:00", null);   // özellik öncesi kayıt

        assertThat(ids("%,SLOW,%")).containsExactly("2026-09-28T02:00:00", "2026-09-28T01:00:00");
        assertThat(ids("%,LOGIN,%")).containsExactly("2026-09-28T01:00:00");
        assertThat(ids("%,OTHER,%")).containsExactly("2026-09-28T03:00:00");
        assertThat(ids("%,MOBILE,%")).isEmpty();
        assertThat(ids(null)).hasSize(4);
    }

    @Test
    @DisplayName("AUTH-13 (2026-10-22): 'Bildirimlerim' (findMine / countMineByStatus) yalnız oturum içi kaynakları sayar — giriş sayfası (LOGIN) kaydı sahibinin listesine girmez")
    void mineExcludesLoginSource() {
        for (String[] row : new String[][] { {"USER_REPORT", "2026-10-22T01:00:00"}, {"CLIENT_ERROR", "2026-10-22T02:00:00"},
                {"LOGIN", "2026-10-22T03:00:00"} }) {
            LoginIssueReport r = new LoginIssueReport();
            r.setReportedAt(row[1]);
            r.setMessage("m");
            r.setStatus("OPEN");
            r.setSource(row[0]);
            r.setUsername("N12345");
            repo.save(r);
        }
        assertThat(repo.findMine("n12345", null, PageRequest.of(0, 50)).getContent().stream()
                .map(LoginIssueReport::getSource).toList()).containsExactly("CLIENT_ERROR", "USER_REPORT");
        assertThat(repo.countMineByStatus("n12345")).singleElement()
                .satisfies(r -> assertThat(((Number) r[1]).longValue()).isEqualTo(2L));
    }

    private LoginIssueReport dispute(String user, String source, String ref, String at) {
        LoginIssueReport r = new LoginIssueReport();
        r.setReportedAt(at);
        r.setMessage("m");
        r.setStatus("OPEN");
        r.setSource(source);
        r.setUsername(user);
        r.setLinkedReference(ref);
        return repo.save(r);
    }

    @Test
    @DisplayName("inceleme IA (2026-12-25): şüpheli giriş bildirimi — aynı satırın önceki kaydı bulunur (kullanıcı adı büyük/küçük harf duyarsız), saatlik sayım yalnız kendi 'audit#' kayıtlarını sayar")
    void loginDisputeLookupAndHourlyCount() {
        LoginIssueReport own = dispute("N12345", "USER_REPORT", "audit#42", "2026-12-25T10:00:00");
        LoginIssueReport newer = dispute("N12345", "USER_REPORT", "audit#42", "2026-12-25T10:05:00");
        dispute("N12345", "USER_REPORT", "audit#43", "2026-12-25T09:00:00");
        dispute("N12345", "USER_REPORT", "audit#44", "2026-12-25T08:00:00");      // saat penceresinin dışında
        dispute("N12345", "USER_REPORT", "LIR-2026-000001", "2026-12-25T10:10:00"); // çökme köprüsü, sayılmaz
        dispute("N12345", "CLIENT_ERROR", "audit#45", "2026-12-25T10:10:00");    // başka kaynak, sayılmaz
        dispute("N99999", "USER_REPORT", "audit#42", "2026-12-25T10:10:00");     // başka kullanıcı

        List<Object[]> rows = repo.findLoginDisputeRefs("n12345", "audit#42", PageRequest.of(0, 1));
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(((Number) r[0]).longValue()).isEqualTo(newer.getId());
            assertThat(r[1]).isEqualTo("2026-12-25T10:05:00");
        });
        assertThat(own.getId()).isLessThan(newer.getId());
        assertThat(repo.findLoginDisputeRefs("n12345", "audit#99", PageRequest.of(0, 1))).isEmpty();

        assertThat(repo.countLoginDisputesSince("n12345", "2026-12-25T09:00:00")).isEqualTo(3L);
        assertThat(repo.countLoginDisputesSince("n99999", "2026-12-25T09:00:00")).isEqualTo(1L);
    }
}
