package com.sitemonitor.service.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** S1 madde 12 — ara sertifika bitiş e-postası: konu, gün metni, İstanbul günü, CN çıkarımı, bağlantılar, HTML = metin. */
class IntermediateExpiryMailTest {

    private static final IntermediateExpiryMail.Row A =
            new IntermediateExpiryMail.Row("a.example.com", "CN=Ornek Ara CA,O=Ornek", "2026-12-15T21:30:00", 12);
    private static final IntermediateExpiryMail.Row TODAY =
            new IntermediateExpiryMail.Row("b.example.com", null, "2026-12-03T20:00:00", 0);

    @Test
    @DisplayName("konu: tek satırda alan adı + gün; çokta sayı + takım; '[Site Monitor]' önekli")
    void subjects() {
        assertThat(IntermediateExpiryMail.subject("Takım A", List.of(A)))
                .isEqualTo("[Site Monitor] Ara sertifika 12 gün sonra bitiyor: a.example.com");
        assertThat(IntermediateExpiryMail.subject("Takım A", List.of(TODAY)))
                .isEqualTo("[Site Monitor] Ara sertifika bugün bitiyor: b.example.com");
        assertThat(IntermediateExpiryMail.subject("Takım A", List.of(A, TODAY)))
                .isEqualTo("[Site Monitor] Ara sertifika bitişi yaklaşıyor · 2 sertifika · Takım A");
        assertThat(IntermediateExpiryMail.subject(null, List.of(A, TODAY)))
                .isEqualTo("[Site Monitor] Ara sertifika bitişi yaklaşıyor · 2 sertifika");
    }

    @Test
    @DisplayName("gövde: CN, İstanbul günü (UTC 21:30 → ertesi gün), kalan gün, derin bağlantı; HTML ve metin aynı bilgiyi taşır")
    void body() {
        MailDoc.Mail m = IntermediateExpiryMail.build("Takım A", List.of(A, TODAY), "https://sm.example.com/");
        assertThat(m.html()).contains("a.example.com").contains("Ornek Ara CA").contains("16.12.2026").contains("12 gün")
                .contains("Bugün").contains("https://sm.example.com/?tab=dashboard&amp;domain=a.example.com&amp;open=cert")
                .contains("https://sm.example.com/?tab=warnings");
        assertThat(m.text()).contains("a.example.com").contains("Ornek Ara CA").contains("16.12.2026").contains("12 gün")
                .contains("b.example.com").contains("Bugün");
        assertThat(m.html()).doesNotContain("Ornek Ara CA,O=Ornek");
    }

    @Test
    @DisplayName("taban adres yoksa bağlantı ve düğme yok; konu yoksa '—'")
    void noBaseUrl() {
        MailDoc.Mail m = IntermediateExpiryMail.build(null, List.of(TODAY), "");
        assertThat(m.html()).doesNotContain("?tab=").contains("—").contains("b.example.com");
    }

    @Test
    @DisplayName("L12: yalnız yüklenen sertifika → 'yenilenmiş zinciri yükleyin', sunucu kur cümlesi yok; karışık özette ikisi; L9 notu")
    void uploadedRows() {
        IntermediateExpiryMail.Row up = new IntermediateExpiryMail.Row("up.example.com", "CN=Ara", "2026-12-15T09:00:00", 12, true);
        MailDoc.Mail only = IntermediateExpiryMail.build("Takım A", List.of(up), "https://sm.example.com");
        assertThat(only.text()).contains("up.example.com (yüklenen)").contains("yenilenmiş zinciri Site Monitor'e yükleyin")
                .contains("sertifikaların zincirindeki ara sertifika")
                .doesNotContain("sunucuya (yük dengeleyici").doesNotContain("uçların sunduğu");
        assertThat(only.html()).contains("(yüklenen)");
        MailDoc.Mail mixed = IntermediateExpiryMail.build("Takım A", List.of(A, up), "https://sm.example.com");
        assertThat(mixed.text()).contains("sunucuya (yük dengeleyici").contains("yenilenmiş zinciri Site Monitor'e yükleyin");
        MailDoc.Mail server = IntermediateExpiryMail.build("Takım A", List.of(A), "https://sm.example.com");
        assertThat(server.text()).doesNotContain("(yüklenen)").doesNotContain("yenilenmiş zinciri")
                .contains("her ara sertifika için bir kez gider (eşik değiştirilse de yeniden gönderilmez)");
    }

    @Test
    @DisplayName("yardımcılar: CN yoksa konu aynen; bozuk tarih ham; gün metni")
    void helpers() {
        assertThat(IntermediateExpiryMail.shortSubject("O=Ornek,C=TR")).isEqualTo("O=Ornek,C=TR");
        assertThat(IntermediateExpiryMail.shortSubject("cn=kucuk,O=x")).isEqualTo("kucuk");
        assertThat(IntermediateExpiryMail.day("bozuk")).isEqualTo("bozuk");
        assertThat(IntermediateExpiryMail.day(null)).isEqualTo("—");
        assertThat(IntermediateExpiryMail.daysPhrase(-2)).isEqualTo("bugün bitiyor");
        assertThat(IntermediateExpiryMail.daysShort(5)).isEqualTo("5 gün");
    }
}
