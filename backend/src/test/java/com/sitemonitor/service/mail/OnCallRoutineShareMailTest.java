package com.sitemonitor.service.mail;

import com.sitemonitor.service.PushText;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nöbet rutini "Kişiye bildir" (2026-12-02) e-posta + push metinleri: konu biçimi, bağlantı kuralı (takım dışı kişiye
 * bağlantı yok; yalnız elle bildirim / atamada {@code or_share}), yanıt özeti, push metni sınırı (80) ve bağlantısızlığı.
 */
class OnCallRoutineShareMailTest {

    static final String LONG_TEAM = "Dijital Kanallar Ödeme ve Tahsilat Sistemleri Operasyon Ekibi (Gece)";   // 66+
    static final String LONG_NAME = "Ayşe Gülşen Karaosmanoğlu Yıldırımbeyazıt (Ağ Operasyon / Kıdemli Uzman)";

    static OnCallRoutineShareMail.Share share(String kind, String source, boolean external, String appUrl) {
        return new OnCallRoutineShareMail.Share(kind, source, "Ödeme Sistemleri", 7L, "2026-11-26", "Kuyruklar", "HIGH",
                "Kuyruk 500'ü geçti", "Bakabilir misin?", "Kişi A", external, 42L, 99L, List.of(), 0, appUrl);
    }

    @Test
    @DisplayName("konu: tür ve kaynağa göre etiket, TR + EN")
    void subjects() {
        assertThat(OnCallRoutineShareMail.subject(share("SHARE", "PROBLEM", false, null), false))
                .isEqualTo("[Site Monitor] Nöbet rutini: Ödeme Sistemleri · Sorun: Kuyruklar");
        assertThat(OnCallRoutineShareMail.subject(share("SHARE", "ITEM_NOTE", false, null), false))
                .isEqualTo("[Site Monitor] Nöbet rutini: Ödeme Sistemleri · Görev notu: Kuyruklar");
        assertThat(OnCallRoutineShareMail.subject(share("SHARE", "DAY_NOTE", false, null), false))
                .isEqualTo("[Site Monitor] Nöbet rutini: Ödeme Sistemleri · Gün notu · 26.11.2026");
        assertThat(OnCallRoutineShareMail.subject(share("ASSIGN", "PROBLEM", false, null), false))
                .endsWith("Sorun size atandı: Kuyruklar");
        assertThat(OnCallRoutineShareMail.subject(share("RESOLVED", "PROBLEM", false, null), true))
                .isEqualTo("[Site Monitor] On-call routine: Ödeme Sistemleri · Problem resolved: Kuyruklar");
        OnCallRoutineShareMail.Share replies = new OnCallRoutineShareMail.Share("REPLY", "PROBLEM", "Ödeme Sistemleri", 7L,
                "2026-11-26", null, null, null, null, null, false, 42L, 99L,
                List.of(new OnCallRoutineShareMail.Reply("Kişi B", "2026-11-26T06:31:00", "Baktım")), 3, null);
        assertThat(OnCallRoutineShareMail.subject(replies, false)).endsWith("3 yeni yanıt: Genel sorun");
    }

    @Test
    @DisplayName("bağlantı: taban adres + takım + gün + sorun; or_share yalnız SHARE / ASSIGN; taban adres yoksa yok")
    void links() {
        assertThat(OnCallRoutineShareMail.link(share("SHARE", "PROBLEM", false, "https://sm.example.com//")))
                .isEqualTo("https://sm.example.com/?tab=oncallroutines&or_team=7&or_day=2026-11-26&or_problem=42&or_share=99");
        assertThat(OnCallRoutineShareMail.link(share("RESOLVED", "PROBLEM", false, "https://sm.example.com")))
                .isEqualTo("https://sm.example.com/?tab=oncallroutines&or_team=7&or_day=2026-11-26&or_problem=42");
        assertThat(OnCallRoutineShareMail.link(share("SHARE", "PROBLEM", false, "  "))).isNull();
        assertThat(OnCallRoutineShareMail.link(share("SHARE", "PROBLEM", false, null))).isNull();
    }

    @Test
    @DisplayName("takım dışı alıcı: düğme yok, açıklama notu var; takım içi: düğme var")
    void externalHasNoButton() {
        MailDoc.Mail inside = OnCallRoutineShareMail.mail(share("SHARE", "PROBLEM", false, "https://sm.example.com"), false);
        MailDoc.Mail outside = OnCallRoutineShareMail.mail(share("SHARE", "PROBLEM", true, "https://sm.example.com"), false);
        assertThat(inside.html()).contains("or_problem=42").contains("or_share=99").doesNotContain("bağlantı eklenmedi");
        assertThat(outside.html()).doesNotContain("or_problem=").doesNotContain("or_share=").contains("bağlantı eklenmedi");
        assertThat(outside.text()).contains("Bakabilir misin?").contains("Kuyruk 500");
    }

    @Test
    @DisplayName("yanıt özeti: son 10 yanıt + '+N yanıt daha'; yanıt 500 karakterde kesilir")
    void replyDigest() {
        List<OnCallRoutineShareMail.Reply> rs = new ArrayList<>();
        for (int i = 1; i <= 12; i++) rs.add(new OnCallRoutineShareMail.Reply("Kişi " + i, "2026-11-26T06:" + (10 + i) + ":00",
                i == 12 ? "x".repeat(600) : "yanıt " + i));
        OnCallRoutineShareMail.Share s = new OnCallRoutineShareMail.Share("REPLY", "PROBLEM", "Ödeme Sistemleri", 7L,
                "2026-11-26", "Kuyruklar", "LOW", null, null, null, false, 42L, 99L, rs, 12, null);
        MailDoc.Mail m = OnCallRoutineShareMail.mail(s, false);
        assertThat(m.text()).contains("Kişi 3 ·").doesNotContain("Kişi 2 ·").doesNotContain("Kişi 1 ·")
                .contains("+2 yanıt daha").doesNotContain("x".repeat(500));
        assertThat(m.html()).contains("12 yeni yanıt").doesNotContain("or_share=");
    }

    @Test
    @DisplayName("push: her tür / kaynak / önem, TR + EN, uzun takım + kişi adıyla en düşük sınıra (80) sığar; bağlantı yok")
    void pushFitsAndHasNoLink() {
        List<String> all = new ArrayList<>();
        for (boolean en : new boolean[] {false, true}) {
            for (String kind : new String[] {"SHARE", "ASSIGN", "RESOLVED"}) {
                for (String src : new String[] {"PROBLEM", "ITEM_NOTE", "DAY_NOTE"}) {
                    for (String sev : new String[] {null, "LOW", "MEDIUM", "HIGH"}) {
                        all.add(OnCallRoutineShareMail.push(kind, src, LONG_TEAM, LONG_NAME, sev, en, 80));
                    }
                }
            }
            all.add(OnCallRoutineShareMail.pushReply(LONG_TEAM, LONG_NAME, en, 80));
            all.add(OnCallRoutineShareMail.pushReminder(LONG_TEAM, LONG_NAME, en, 80));
            all.add(OnCallRoutineShareMail.pushReminder(null, null, en, 80));
        }
        for (String p : all) {
            assertThat(p.length()).as(p).isLessThanOrEqualTo(80);
            assertThat(p).as(p).doesNotContain("http").doesNotContain("Bakabilir");
            assertThat(PushText.pushSafe(p)).as(p).isEqualTo(p);
        }
        // geniş sınırda takım adı tam görünür
        assertThat(OnCallRoutineShareMail.push("SHARE", "PROBLEM", "Ödeme Sistemleri", "Kişi A", "HIGH", false, 200))
                .isEqualTo("Ödeme Sistemleri - Kişi A sizinle bir nöbet rutini sorunu paylaştı (Yüksek)");
        assertThat(OnCallRoutineShareMail.pushReminder("Ödeme Sistemleri", "Kişi A", false, 200))
                .startsWith("Hatırlatma: Ödeme Sistemleri - ");
    }
}
