package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailTokens.Tone;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1 inceleme L4 (2026-12-03) — aylık envanter raporunda ulaşılamayan uçtaki "son görülen sertifika" satırı: hap asla
 * yeşil / mavi olmaz, metin hep "son görülen" der; "En yakın bitiş" cümlesi de bunu söyler.
 */
class CertInventoryMailLastKnownTest {

    private static CertInventoryMail.Cert lastKnown(String domain, Integer days) {
        return new CertInventoryMail.Cert(domain, "Takım A", 2, days, "01.03.2027", "DigiCert Inc",
                CertInventoryMail.LAST_KNOWN_STATUS + " (28.11.2026 tarihinde görüldü)");
    }

    private static CertInventoryMail.Cert live(String domain, Integer days) {
        return new CertInventoryMail.Cert(domain, "Takım A", 2, days, "01.03.2027", "DigiCert Inc", null);
    }

    @Test
    @DisplayName("son görülen satırın hapı: 90 günü aşsa da yeşil değil, 31–90 gün mavi değil — nötr; 8–30 amber, ≤ 7 kırmızı")
    void lastKnownPillNeverGreenOrBlue() {
        assertThat(CertInventoryMail.lastKnownTone(200)).isEqualTo(Tone.NEUTRAL);
        assertThat(CertInventoryMail.lastKnownTone(60)).isEqualTo(Tone.NEUTRAL);
        assertThat(CertInventoryMail.lastKnownTone(20)).isEqualTo(Tone.WARNING);
        assertThat(CertInventoryMail.lastKnownTone(3)).isEqualTo(Tone.DESTRUCTIVE);
        assertThat(CertInventoryMail.lastKnownTone(-2)).isEqualTo(Tone.DESTRUCTIVE);
        assertThat(CertInventoryMail.lastKnownTone(null)).isEqualTo(Tone.NEUTRAL);
        for (int days : new int[] { 200, 60 }) {
            String pill = CertInventoryMail.urgencyPill(lastKnown("a.example.com", days));
            assertThat(pill).contains("son görülen").doesNotContain(Tone.SUCCESS.bg).doesNotContain(Tone.SUCCESS.text)
                    .doesNotContain(Tone.INFO.bg).doesNotContain(Tone.INFO.text);
        }
        // Karşı kanıt: aynı gün sayısı CANLI satırda yeşil / mavi
        assertThat(CertInventoryMail.urgencyPill(live("b.example.com", 200))).contains(Tone.SUCCESS.text);
        assertThat(CertInventoryMail.urgencyPill(live("b.example.com", 60))).contains(Tone.INFO.text);
    }

    @Test
    @DisplayName("düz metin: son görülen satırda 'son görülen sertifika:' öneki; canlı satır aynen")
    void plainTextSaysLastSeen() {
        assertThat(CertInventoryMail.daysText(lastKnown("a.example.com", 45))).startsWith("son görülen sertifika: ");
        assertThat(CertInventoryMail.daysText(live("a.example.com", 45))).isEqualTo(CertInventoryMail.daysText(45));
        assertThat(CertInventoryMail.isLastKnown(live("a.example.com", 45))).isFalse();
        assertThat(CertInventoryMail.isLastKnown(null)).isFalse();
    }

    @Test
    @DisplayName("'En yakın bitiş' cümlesi: en yakın satır son görülen sertifikaysa uçun ulaşılamadığını söyler")
    void nearestExpirySaysUnreachable() {
        CertInventoryMail.Report r = new CertInventoryMail.Report("Kasım 2026", "Tüm kurum", 1, 1, 0, 1,
                CertInventoryMail.Buckets.empty(), 0, List.of(), List.of(lastKnown("dead.example.com", 120)),
                List.of(), 0, List.of(), List.of(), List.of(), null, null);
        MailDoc.Mail m = CertInventoryMail.build(r, "https://sm.example.com", "01.12.2026 09:00");
        assertThat(m.text()).contains("En yakın bitiş (uç ulaşılamıyor — son görülen sertifika): dead.example.com");
        assertThat(m.html()).contains("son görülen sertifika");

        CertInventoryMail.Report r2 = new CertInventoryMail.Report("Kasım 2026", "Tüm kurum", 1, 1, 0, 1,
                CertInventoryMail.Buckets.empty(), 0, List.of(), List.of(live("ok.example.com", 120)),
                List.of(), 0, List.of(), List.of(), List.of(), null, null);
        MailDoc.Mail m2 = CertInventoryMail.build(r2, "https://sm.example.com", "01.12.2026 09:00");
        assertThat(m2.text()).contains("En yakın bitiş: ok.example.com").doesNotContain("son görülen");
    }
}
