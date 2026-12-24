package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kuantum paket K-C: "yenilendi, hâlâ etkilenen" kuralı ({@link PqcRenewalTrap}) ve parmak izi geçmişi
 * ({@link PqcRenewalHistory}). Doğruluk tablosu: aday olmayan, geçmiş okunamadı, parmak izi görülmedi, hiç yenileme yok,
 * en yeni yenileme değil, tuzak — bilinmeyen asla tuzak sayılmaz.
 */
class PqcRenewalTrapTest {

    private static CertificateDto cert(String level, List<String> reasons, String fp) {
        CertificateDto c = new CertificateDto();
        c.setDomain("a.com");
        c.setPqcLevel(level);
        c.setPqcReasons(reasons);
        c.setFingerprint(fp);
        return c;
    }

    private static Object[] g(String fp, String firstSeen, String notAfter) {
        return new Object[]{fp, firstSeen, notAfter};
    }

    private static final List<String> P256 = List.of(PqcReadiness.R_CHROME_P256_CA);

    @Test
    @DisplayName("doğruluk tablosu: her durum tek kurala gider")
    void truthTable() {
        List<Object[]> renewed = List.of(
                g("AA", "2026-03-01T00:00:00", "2026-06-01T00:00:00"),
                g("BB", "2026-05-20T00:00:00", "2026-09-01T00:00:00"));
        List<Object[]> noRenewal = List.of(
                g("AA", "2026-03-01T00:00:00", "2026-09-01T00:00:00"),
                // yeni parmak izi ama bitiş UZAMADI → yenileme değil (yeniden yayımlama)
                g("BB", "2026-05-20T00:00:00", "2026-08-01T00:00:00"));

        Object[][] table = {
                // seviye, nedenler, parmak izi, gruplar, okunabilir, beklenen
                {"RISK", P256, "BB", renewed, true, PqcRenewalTrap.NOT_CANDIDATE},
                {"CRITICAL", List.of("NO_TLS13"), "BB", renewed, true, PqcRenewalTrap.NOT_CANDIDATE},
                {"CRITICAL", P256, "BB", renewed, false, PqcRenewalTrap.UNKNOWN},
                {"CRITICAL", P256, "ZZ", renewed, true, PqcRenewalTrap.UNKNOWN},
                {"CRITICAL", P256, null, renewed, true, PqcRenewalTrap.UNKNOWN},
                {"CRITICAL", P256, "BB", null, true, PqcRenewalTrap.UNKNOWN},
                {"CRITICAL", P256, "BB", noRenewal, true, PqcRenewalTrap.NOT_RENEWED},
                {"CRITICAL", P256, "AA", renewed, true, PqcRenewalTrap.NOT_LATEST},
                {"CRITICAL", P256, "BB", renewed, true, PqcRenewalTrap.TRAP},
                {"CRITICAL", P256, "bb ", renewed, true, PqcRenewalTrap.TRAP},   // büyük/küçük harf, boşluk
        };
        for (Object[] r : table) {
            @SuppressWarnings("unchecked")
            List<Object[]> groups = (List<Object[]>) r[3];
            @SuppressWarnings("unchecked")
            List<String> reasons = (List<String>) r[1];
            PqcRenewalTrap.Verdict v = PqcRenewalTrap.evaluate(cert((String) r[0], reasons, (String) r[2]), groups,
                    (Boolean) r[4]);
            assertThat(v.state()).as("satır %s / %s / %s", r[0], r[2], r[5]).isEqualTo(r[5]);
        }
    }

    @Test
    @DisplayName("tuzakta yenileme anı ve önceki sertifikanın bitişi döner; sıra ilk görülmeye göredir")
    void trapCarriesRenewalTime() {
        List<Object[]> groups = new ArrayList<>(List.of(
                g("BB", "2026-05-20T10:00:00", "2026-12-01T00:00:00"),
                g("AA", "2026-01-01T00:00:00", "2026-06-01T00:00:00")));   // sırasız geldi
        PqcRenewalTrap.Verdict v = PqcRenewalTrap.evaluate(cert("CRITICAL", P256, "BB"), groups, true);
        assertThat(v.trap()).isTrue();
        assertThat(v.renewedAt()).isEqualTo(Instant.parse("2026-05-20T10:00:00Z"));
        assertThat(v.previousNotAfter()).isEqualTo(Instant.parse("2026-06-01T00:00:00Z"));
    }

    @Test
    @DisplayName("yenilemeden sonra yeniden yayımlanan (bitişi uzatmayan) sertifika tuzak sayılmaz: UNKNOWN, tarih yok")
    void reissueAfterRenewal() {
        List<Object[]> groups = List.of(
                g("AA", "2026-01-01T00:00:00", "2026-06-01T00:00:00"),
                g("BB", "2026-05-20T00:00:00", "2026-12-01T00:00:00"),
                g("CC", "2026-07-01T00:00:00", "2026-11-01T00:00:00"));
        PqcRenewalTrap.Verdict v = PqcRenewalTrap.evaluate(cert("CRITICAL", P256, "CC"), groups, true);
        // CC yenilemenin kendisi değil; "yenilendi 20 Mayıs, önceki bitiş 1 Haziran" BB'yi anlatırdı.
        assertThat(v.state()).isEqualTo(PqcRenewalTrap.UNKNOWN);
        assertThat(v.renewedAt()).isNull();
        assertThat(v.previousNotAfter()).isNull();
        // Yenilemenin kendisi (BB) sunuluyorsa tuzaktır; tarihler BB'yi anlatır.
        PqcRenewalTrap.Verdict bb = PqcRenewalTrap.evaluate(cert("CRITICAL", P256, "BB"), groups, true);
        assertThat(bb.state()).isEqualTo(PqcRenewalTrap.TRAP);
        assertThat(bb.renewedAt()).isEqualTo(Instant.parse("2026-05-20T00:00:00Z"));
        assertThat(bb.previousNotAfter()).isEqualTo(Instant.parse("2026-06-01T00:00:00Z"));
    }

    @Test
    @DisplayName("yüklenen (elle) sertifika aday değildir")
    void uploadedIsNotCandidate() {
        CertificateDto c = cert("CRITICAL", P256, "BB");
        c.setCertSource("MANUAL");
        assertThat(PqcRenewalTrap.candidate(c)).isFalse();
        c.setCertSource(null);
        c.setVia(com.sitemonitor.service.CertificateHealthRules.VIA_UPLOAD);
        assertThat(PqcRenewalTrap.candidate(c)).isFalse();
    }

    @Test
    @DisplayName("geçmiş: okunamayan ilk görülme atlanır, bitiş okunamazsa yenileme sayılmaz, tavan döngüyü sınırlar")
    void historyRules() {
        List<PqcRenewalHistory.Group> gs = PqcRenewalHistory.of(List.of(
                g("AA", "bozuk", "2026-06-01T00:00:00"),
                g("BB", "2026-02-01T00:00:00", null),
                g("CC", "2026-03-01T00:00:00", "2026-09-01T00:00:00"),
                new Object[]{"kısa"}));
        assertThat(gs).extracting(PqcRenewalHistory.Group::fingerprint).containsExactly("BB", "CC");
        assertThat(gs.get(1).renewal()).isFalse();   // önceki bitiş bilinmiyor → iddia yok
        assertThat(PqcRenewalHistory.lastRenewal(gs)).isEqualTo(-1);
        assertThat(PqcRenewalHistory.of(null)).isEmpty();

        List<Object[]> many = new ArrayList<>();
        for (int i = 0; i < PqcRenewalHistory.MAX_GROUPS + 50; i++) {
            many.add(g("F" + i, "2026-01-01T00:00:00", "2026-02-01T00:00:00"));
        }
        assertThat(PqcRenewalHistory.of(many)).hasSize(PqcRenewalHistory.MAX_GROUPS);
    }
}
