package com.sitemonitor.service.mail;

import com.sitemonitor.service.PushText;
import com.sitemonitor.service.crypto.PqcReadiness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Kuantum geçişi paket E — geri sayım / gerileme e-postası ve push metinleri. */
class PqcNoticeMailTest {

    private static List<PqcNoticeMail.Row> rows(int n, String from) {
        List<PqcNoticeMail.Row> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new PqcNoticeMail.Row("uc" + i + ".example.com", 443, 1, from, PqcReadiness.CRITICAL, "Ornek ECC CA"));
        }
        return out;
    }

    @Test
    @DisplayName("geri sayım: konu, kalan gün, 30 satır + \"ve N daha\", Kuantum Geçişi bağlantısı; TR ve EN")
    void countdown() {
        List<PqcNoticeMail.Row> r = rows(32, null);
        MailDoc.Mail tr = PqcNoticeMail.countdown("Dijital Kanallar", 30, 30, r, r.size(), "https://sm.example.com", false);
        assertThat(PqcNoticeMail.countdownSubject("Dijital Kanallar", 30, 32, false))
                .isEqualTo("[Site Monitor] Kuantum geçişi: Chrome kuralına 30 gün · 32 kritik sertifika · Dijital Kanallar");
        assertThat(tr.text()).contains("uc29.example.com").doesNotContain("uc30.example.com").contains("Ve 2 sertifika daha");
        assertThat(tr.html()).contains("https://sm.example.com/?tab=quantum").contains("30 GÜN KALDI");

        MailDoc.Mail en = PqcNoticeMail.countdown("", 14, 14, r.subList(0, 1), 1, "", true);
        assertThat(PqcNoticeMail.countdownSubject(null, 14, 1, true))
                .isEqualTo("[Site Monitor] Quantum transition: 14 days to the Chrome rule · 1 critical certificate");
        assertThat(en.text()).contains("14 DAYS LEFT").doesNotContain("more —");
        assertThat(en.html()).doesNotContain("?tab=quantum");
    }

    @Test
    @DisplayName("gerileme: tek sertifikada konu eski → yeni seviyeyi söyler; çok sertifikada adet")
    void regression() {
        List<PqcNoticeMail.Row> one = rows(1, PqcReadiness.READY);
        assertThat(PqcNoticeMail.regressionSubject("T", one, false))
                .isEqualTo("[Site Monitor] Kuantum hazırlığı geriledi: uc0.example.com Hazır → Kritik");
        assertThat(PqcNoticeMail.regressionSubject("T", rows(3, PqcReadiness.RISK), true))
                .isEqualTo("[Site Monitor] Quantum readiness dropped · 3 certificates · T");
        MailDoc.Mail m = PqcNoticeMail.regression("T", rows(31, PqcReadiness.PARTIAL), "https://sm.example.com/", false);
        assertThat(m.text()).contains("Kısmen hazır").contains("Ve 1 sertifika daha");
        assertThat(m.html()).contains("https://sm.example.com/?tab=quantum");
    }

    @Test
    @DisplayName("push metinleri bağlantı taşımaz ve push güvenli karakterlere çevrilir")
    void pushTexts() {
        for (String s : List.of(PqcNoticeMail.countdownPush(30, 5, false), PqcNoticeMail.countdownPush(1, 1, true),
                PqcNoticeMail.regressionPush(rows(1, PqcReadiness.READY), false),
                PqcNoticeMail.regressionPush(rows(1, PqcReadiness.READY), true),
                PqcNoticeMail.regressionPush(rows(4, PqcReadiness.RISK), false))) {
            assertThat(s).doesNotContain("http").doesNotContain("www.");
            assertThat(PushText.pushSafe(s)).doesNotContain("→");
        }
        assertThat(PqcNoticeMail.countdownPush(1, 1, true)).isEqualTo("1 day to the Chrome P-256 rule: 1 certificate is critical");
        assertThat(PqcNoticeMail.levelName("X", false)).isEqualTo("X");
        assertThat(PqcNoticeMail.levelName(null, true)).isEqualTo("—");
    }
}
