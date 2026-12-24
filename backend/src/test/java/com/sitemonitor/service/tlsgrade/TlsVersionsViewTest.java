package com.sitemonitor.service.tlsgrade;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.TlsProfile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Desteklenen TLS sürümleri — satır alanı + süzgeç / sıralama / CSV kuralı (2026-12-24). {@link #TABLE} arayüz modeliyle
 * ORTAK doğruluk tablosudur ({@code frontend/src/test/tlsVersionsModel.test.js} bu kaynağı okur) — iki taraf ayrışamaz.
 */
class TlsVersionsViewTest {

    /**
     * { tür, durum, 1.0, 1.1, 1.2, 1.3, çelişki, legacy_on, no_tls13, tls13_only, unknown, sıra }.
     * Tür: {@code net} = ağdan kontrol edilen satır ({@code tls_versions} durum + sürümlerle; boş hücre = anahtar yok),
     * {@code absent} = ağ satırı, alan yok (eski sunucu), {@code unreadable} = ağ satırı, alan yok ve
     * {@code tls_versions_unreadable} (profil okunamadı), {@code manual} = elle yüklenen sertifika. Çelişki: profilin
     * kapalı dediği hâlde son bağlantının kullandığı sürümler (boşlukla ayrılmış; satır alanında {@code conflict}).
     */
    static final String[][] TABLE = {
        { "net", "OK", "off", "off", "on", "on", "", "0", "0", "0", "0", "2" },
        { "net", "OK", "on", "off", "on", "on", "", "1", "0", "0", "0", "0" },
        { "net", "OK", "off", "on", "on", "off", "", "1", "1", "0", "0", "0" },
        { "net", "OK", "off", "off", "on", "off", "", "0", "1", "0", "0", "1" },
        { "net", "OK", "off", "off", "off", "on", "", "0", "0", "1", "0", "2" },
        { "net", "OK", "on", "off", "off", "on", "", "1", "0", "0", "0", "0" },
        { "net", "OK", "unknown", "off", "off", "on", "", "0", "0", "0", "0", "2" },
        { "net", "OK", "off", "unknown", "off", "on", "", "0", "0", "0", "0", "2" },
        { "net", "OK", "off", "off", "unknown", "on", "", "0", "0", "0", "0", "2" },
        { "net", "PARTIAL", "unknown", "unknown", "on", "unknown", "", "0", "0", "0", "0", "2" },
        { "net", "FAILED", "unknown", "unknown", "unknown", "unknown", "", "0", "0", "0", "1", "3" },
        { "net", "BLOCKED", "unknown", "unknown", "unknown", "unknown", "", "0", "0", "0", "1", "3" },
        { "net", "PENDING", "", "", "", "", "", "0", "0", "0", "1", "3" },
        { "net", "OK", "weird", "off", "on", "on", "", "0", "0", "0", "0", "2" },
        { "net", "OK", "off", "off", "unknown", "on", "1.2", "0", "0", "0", "0", "2" },
        { "net", "OK", "off", "off", "on", "unknown", "1.3", "0", "0", "0", "0", "2" },
        { "net", "OK", "unknown", "off", "on", "on", "1.0", "0", "0", "0", "0", "2" },
        { "absent", "", "", "", "", "", "", "0", "0", "0", "0", "3" },
        { "unreadable", "", "", "", "", "", "", "0", "0", "0", "0", "3" },
        { "manual", "", "", "", "", "", "", "0", "0", "0", "0", "4" },
        { "manual", "OK", "on", "on", "on", "on", "", "0", "0", "0", "0", "4" },
    };

    static CertificateDto row(String[] r) {
        CertificateDto c = new CertificateDto();
        c.setDomain("x.example.com");
        if ("manual".equals(r[0])) c.setCertSource("MANUAL");
        if ("unreadable".equals(r[0])) c.setTlsVersionsUnreadable(Boolean.TRUE);
        if (("net".equals(r[0]) || "manual".equals(r[0])) && !r[1].isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            String[] keys = { "1.0", "1.1", "1.2", "1.3" };
            for (int i = 0; i < 4; i++) if (!r[2 + i].isEmpty()) m.put(keys[i], r[2 + i]);
            m.put("status", r[1]);
            if (!r[6].isEmpty()) m.put(TlsVersionsView.CONFLICT, List.of(r[6].split(" ")));
            c.setTlsVersions(m);
        }
        return c;
    }

    /** Türün ilk satırı (sabit indeks yerine — tabloya satır eklemek testleri kaydırmasın). */
    static String[] first(String kind, String status) {
        for (String[] r : TABLE) if (r[0].equals(kind) && (status == null || r[1].equals(status))) return r;
        throw new AssertionError("tabloda yok: " + kind + " " + status);
    }

    @Test
    @DisplayName("Doğruluk tablosu: legacy_on / no_tls13 / tls13_only / unknown + sıralama anahtarı")
    void truthTable() {
        for (String[] r : TABLE) {
            CertificateDto c = row(r);
            String label = String.join(",", r);
            assertThat(TlsVersionsView.matches(c, "legacy_on")).as(label).isEqualTo("1".equals(r[7]));
            assertThat(TlsVersionsView.matches(c, "no_tls13")).as(label).isEqualTo("1".equals(r[8]));
            assertThat(TlsVersionsView.matches(c, "tls13_only")).as(label).isEqualTo("1".equals(r[9]));
            assertThat(TlsVersionsView.matches(c, "unknown")).as(label).isEqualTo("1".equals(r[10]));
            assertThat(TlsVersionsView.rank(c)).as(label).isEqualTo(Integer.parseInt(r[11]));
            List<String> conflict = r[6].isEmpty() ? List.of() : List.of(r[6].split(" "));
            assertThat(TlsVersionsView.conflicts(c.getTlsVersions())).as(label).isEqualTo(conflict);
            assertThat(TlsVersionsView.unreadable(c)).as(label).isEqualTo("unreadable".equals(r[0]));
        }
    }

    @Test
    @DisplayName("Boş ya da tanınmayan süzgeç değeri = süzgeç yok; büyük harf / boşluk tolere edilir")
    void filterValueRules() {
        CertificateDto manual = row(first("manual", ""));
        assertThat(TlsVersionsView.matches(manual, "")).isTrue();
        assertThat(TlsVersionsView.matches(manual, null)).isTrue();
        assertThat(TlsVersionsView.matches(manual, "bogus")).isTrue();
        assertThat(TlsVersionsView.matches(row(TABLE[1]), "  LEGACY_ON ")).isTrue();
        assertThat(TlsVersionsView.FILTERS).containsExactly("legacy_on", "no_tls13", "tls13_only", "unknown");
    }

    @Test
    @DisplayName("Profil → satır alanı: YES/NO/UNKNOWN eşlemesi, ayrıntılar, uzun şifre adı kırpılır")
    void ofProfile() {
        TlsProfile p = new TlsProfile();
        p.setStatus(TlsProfile.STATUS_OK);
        p.setTls10(TlsProfile.YES);
        p.setTls11(TlsProfile.NO);
        p.setTls12(TlsProfile.YES);
        p.setTls13(TlsProfile.UNKNOWN);
        p.setOcspStapling(TlsProfile.NO);
        p.setWeakCipher(TlsProfile.YES);
        p.setWeakCipherSuite("TLS_RSA_WITH_3DES_EDE_CBC_SHA");
        p.setPreferredCipher("X".repeat(150));
        p.setProbedAt("2026-12-20T08:00:00");
        p.setVia("proxy");
        Map<String, Object> m = TlsVersionsView.of(p, null);
        assertThat(m).containsEntry("1.0", "on").containsEntry("1.1", "off").containsEntry("1.2", "on")
                .containsEntry("1.3", "unknown").containsEntry("status", "OK").containsEntry("ocsp", "off")
                .containsEntry("weak_cipher", "on").containsEntry("weak_cipher_suite", "TLS_RSA_WITH_3DES_EDE_CBC_SHA")
                .containsEntry("probed_at", "2026-12-20T08:00:00").containsEntry("via", "proxy");
        assertThat((String) m.get("preferred_cipher")).hasSize(TlsVersionsView.CIPHER_MAX);
        assertThat(List.copyOf(m.keySet())).startsWith("1.0", "1.1", "1.2", "1.3", "status");

        // Zayıf takım kapalıyken takım adı yazılmaz; boş alanlar yazılmaz
        TlsProfile q = new TlsProfile();
        q.setStatus(TlsProfile.STATUS_FAILED);
        q.setWeakCipher(TlsProfile.NO);
        q.setWeakCipherSuite("TLS_RSA_WITH_RC4_128_SHA");
        Map<String, Object> mq = TlsVersionsView.of(q, null);
        assertThat(mq).doesNotContainKeys("weak_cipher_suite", "preferred_cipher", "probed_at", "via")
                .containsEntry("1.0", "unknown").containsEntry("ocsp", "unknown").containsEntry("weak_cipher", "off");
    }

    @Test
    @DisplayName("Bilinmeyen + anlaşılan sürüm 'on'; KAPALI + anlaşılan sürüm çelişkidir: 'unknown' + conflict listesi")
    void negotiatedInference() {
        TlsProfile p = new TlsProfile();
        p.setStatus(TlsProfile.STATUS_PARTIAL);
        p.setTls12(TlsProfile.UNKNOWN);
        p.setTls13(TlsProfile.NO);
        Map<String, Object> inferred = TlsVersionsView.of(p, "1.2");
        assertThat(inferred).containsEntry("1.2", "on").containsEntry("1.3", "off").doesNotContainKey(TlsVersionsView.CONFLICT);

        Map<String, Object> conflict = TlsVersionsView.of(p, "1.3");
        assertThat(conflict).as("profil kapalı der, son bağlantı 1.3 kullandı — asla 'off' (yeşil) bırakılmaz")
                .containsEntry("1.3", "unknown").containsEntry(TlsVersionsView.CONFLICT, List.of("1.3"));
        assertThat(TlsVersionsView.conflicts(conflict)).containsExactly("1.3");

        // Açık + anlaşılan: çelişki yok
        TlsProfile q = new TlsProfile();
        q.setStatus(TlsProfile.STATUS_OK);
        q.setTls12(TlsProfile.YES);
        assertThat(TlsVersionsView.of(q, "1.2")).containsEntry("1.2", "on").doesNotContainKey(TlsVersionsView.CONFLICT);
        assertThat(TlsVersionsView.of(null, "1.2")).containsExactly(Map.entry("status", "PENDING"));
    }

    @Test
    @DisplayName("Çelişki listesi yalnız tanınan sürümleri okur; bozuk değer yok sayılır")
    void conflictsReader() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(TlsVersionsView.CONFLICT, List.of("1.3", "9.9", 5));
        assertThat(TlsVersionsView.conflicts(m)).containsExactly("1.3");
        m.put(TlsVersionsView.CONFLICT, "1.3");
        assertThat(TlsVersionsView.conflicts(m)).isEmpty();
        assertThat(TlsVersionsView.conflicts(null)).isEmpty();
    }

    @Test
    @DisplayName("Anlaşılan sürüm: TLSv1 → 1.0 … TLSv1.3 → 1.3; SSLv3 / boş → null")
    void negotiatedNormalization() {
        assertThat(TlsVersionsView.negotiated("TLSv1")).isEqualTo("1.0");
        assertThat(TlsVersionsView.negotiated("TLSv1.1")).isEqualTo("1.1");
        assertThat(TlsVersionsView.negotiated("TLSv1.2")).isEqualTo("1.2");
        assertThat(TlsVersionsView.negotiated(" tlsv1.3 ")).isEqualTo("1.3");
        assertThat(TlsVersionsView.negotiated("SSLv3")).isNull();
        assertThat(TlsVersionsView.negotiated("")).isNull();
        assertThat(TlsVersionsView.negotiated(null)).isNull();
    }

    @Test
    @DisplayName("CSV hücresi: elle yüklenen satırda boş, alan yoksa / okunamadıysa 'unknown'")
    void csvState() {
        assertThat(TlsVersionsView.csvState(row(TABLE[1]), "1.0")).isEqualTo("on");
        assertThat(TlsVersionsView.csvState(row(first("absent", null)), "1.0")).isEqualTo("unknown");
        assertThat(TlsVersionsView.csvState(row(first("unreadable", null)), "1.0")).isEqualTo("unknown");
        assertThat(TlsVersionsView.csvState(row(first("manual", "OK")), "1.0")).isEmpty();
    }
}
