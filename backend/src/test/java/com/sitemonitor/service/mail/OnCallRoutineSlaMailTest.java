package com.sitemonitor.service.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Nöbet rutini çözüm süresi e-posta + push metni (2026-12-11, paket B). */
class OnCallRoutineSlaMailTest {

    static OnCallRoutineSlaMail.Info info(String team) {
        return new OnCallRoutineSlaMail.Info(team, 7L, 901L, "HIGH", "Kuyruklar", "Kart işlemlerinde zaman aşımı",
                Instant.parse("2026-11-26T06:30:00Z"), 4, Instant.parse("2026-11-26T15:10:00Z"), "Kişi A", "https://sm.example.com/");
    }

    @Test
    @DisplayName("konu + gövde: takım, görev, önem, açık süre, sorumlu, düğme bağlantısı; EN ayrı metin")
    void mail() {
        var tr = OnCallRoutineSlaMail.managerMail(info("Ödeme Sistemleri"), false);
        assertThat(OnCallRoutineSlaMail.managerSubject(info("Ödeme Sistemleri"), false))
                .isEqualTo("[Site Monitor] Sorun çözüm süresinin iki katını aştı: Ödeme Sistemleri · Kuyruklar");
        assertThat(tr.text()).contains("Yüksek").contains("8 sa").contains("Kişi A").contains("Kart işlemlerinde zaman aşımı");
        assertThat(tr.html()).contains("https://sm.example.com/?tab=oncallroutines&amp;or_team=7&amp;or_problem=901");
        var en = OnCallRoutineSlaMail.managerMail(info("Payments"), true);
        assertThat(en.text()).contains("High").contains("Kişi A").doesNotContain("Yüksek");
    }

    @Test
    @DisplayName("push: bağlantı ve not YOK, canlı sınıra sığar; çok uzun takım adı kısalır, öz kalır")
    void pushFits() {
        String longTeam = "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme ve Operasyon Destek Takımı (İstanbul)";
        for (int limit : new int[] {80, 120, 200}) {
            String o = OnCallRoutineSlaMail.pushOverdue(info(longTeam), false, limit);
            String e = OnCallRoutineSlaMail.pushEscalated(info(longTeam), true, limit);
            assertThat(o.length()).isLessThanOrEqualTo(limit);
            assertThat(e.length()).isLessThanOrEqualTo(limit);
            assertThat(o).contains("çözüm süresi doldu").doesNotContain("http").doesNotContain("zaman aşımı");
            assertThat(e).contains("twice").contains("8 h");
        }
        assertThat(OnCallRoutineSlaMail.hoursText(26, false)).isEqualTo("1 gün 2 sa");
        assertThat(OnCallRoutineSlaMail.hoursText(48, true)).isEqualTo("2 d");
    }
}
