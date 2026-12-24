package com.sitemonitor.service.mail;

import com.sitemonitor.service.PushText;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Hatırlatma postası / push metni — inceleme 2026-12-24 düzeltmeleri. */
class ReminderMailTest {

    static ReminderMail.Info team(String kind, long days, String title, String when, String notes) {
        return new ReminderMail.Info(kind, 7L, title, notes, null, null, "NONE", true, when, days, "Ağ Ekibi", false, 0, 0, null);
    }

    static ReminderMail.Info personal(String kind, long days, String title, String when) {
        return new ReminderMail.Info(kind, 8L, title, null, null, null, "NONE", true, when, days, null, true, 0, 0, null);
    }

    @Test
    void englishSingularDay() {
        assertThat(ReminderMail.subject(team("PRE", 1, "Lisans", "01.03.2027", null), true)).contains("Reminder in 1 day:")
                .doesNotContain("1 days");
        assertThat(ReminderMail.subject(team("OVERDUE", -1, "Lisans", "01.03.2027", null), true)).contains("overdue 1 day:");
        assertThat(ReminderMail.subject(personal("PRE", 1, "x", "01.03.2027"), true)).contains("in 1 day:");
        assertThat(ReminderMail.subject(personal("OVERDUE", -1, "x", "01.03.2027"), true)).contains("overdue 1 day:");
        assertThat(ReminderMail.pushText(team("PRE", 1, "Lisans", "01.03.2027", null), true)).endsWith("(in 1 day)");
        assertThat(ReminderMail.lead(team("PRE", 1, "Lisans", "01.03.2027", null), true)).startsWith("Due in 1 day (");
        assertThat(ReminderMail.lead(team("OVERDUE", -1, "Lisans", "01.03.2027", null), true)).startsWith("It was due 1 day ago");
        // çoğul aynen
        assertThat(ReminderMail.subject(team("PRE", 3, "Lisans", "01.03.2027", null), true)).contains("Reminder in 3 days:");
        assertThat(ReminderMail.lead(team("OVERDUE", -4, "Lisans", "01.03.2027", null), true)).startsWith("It was due 4 days ago");
        // Türkçe değişmez
        assertThat(ReminderMail.subject(team("PRE", 1, "Lisans", "01.03.2027", null), false)).contains("Hatırlatma: 1 gün kaldı");
    }

    @Test
    void longTitleIsFittedToPushLimitKeepingDateAndState() {
        String title = "Kurumsal antivirüs lisansı yenileme sözleşmesi — tedarikçi ile görüşme ve satınalma onayı süreci";
        assertThat(title.length()).isGreaterThanOrEqualTo(90);
        ReminderMail.Info in = team("PRE", 3, title, "01.03.2027 09:00", null);
        for (boolean en : new boolean[] { false, true }) {
            String msg = ReminderMail.pushMessage(in, en, 80);
            String safe = PushText.pushSafe(msg);
            assertThat(safe.length()).isLessThanOrEqualTo(80);
            // servis tavanla keser: sığdırılmış metin AYNEN gider, tarih + durum kaybolmaz
            assertThat(PushText.truncate(safe, 80)).isEqualTo(safe);
            assertThat(safe).contains("01.03.2027 09:00").endsWith(en ? "(in 3 days)" : "(3 gün kaldı)");
            assertThat(safe).startsWith(en ? "URGENT: Kurumsal" : "ACİL: Kurumsal");
        }
        // eski davranış: uzun metni servis sondan keser → tarih / durum düşerdi
        assertThat(PushText.truncate(PushText.pushSafe(ReminderMail.pushText(in, false)), 80)).doesNotContain("(3 gün kaldı)");
        // tavan bilinmiyor (0) ya da metin zaten sığıyor: aynen
        assertThat(ReminderMail.pushMessage(in, false, 0)).isEqualTo(ReminderMail.pushText(in, false));
        ReminderMail.Info shortOne = team("DUE", 0, "Kısa", "01.03.2027 09:00", null);
        assertThat(ReminderMail.pushMessage(shortOne, false, 80)).isEqualTo(ReminderMail.pushText(shortOne, false));
    }

    @Test
    void personalPushStaysTitleless() {
        String title = "Gizli doktor randevusu " + "x".repeat(80);
        String msg = ReminderMail.pushMessage(personal("OVERDUE", -2, title, "01.03.2027 09:00"), false, 80);
        assertThat(msg).doesNotContain("Gizli").startsWith("ACİL: Kişisel hatırlatma");
        assertThat(PushText.pushSafe(msg).length()).isLessThanOrEqualTo(80);
    }

    @Test
    void notesCutNeverSplitsSurrogatePair() {
        // 1999 ASCII + bir emoji (iki char) → 2000. karakter yüksek vekil
        String notes = "a".repeat(1999) + "\uD83D\uDE00" + "b".repeat(50);
        MailDoc.Mail m = ReminderMail.build(team("DUE", 0, "Lisans", "01.03.2027", notes), false);
        assertThat(hasLoneSurrogate(m.text())).isFalse();
        assertThat(hasLoneSurrogate(m.html())).isFalse();
        assertThat(ReminderMail.cut(notes, 2000)).hasSize(1999);
        // başlık kesimi de çifti bölmez
        String t = "a".repeat(139) + "\uD83D\uDE00";
        assertThat(hasLoneSurrogate(ReminderMail.oneLine(t, 140))).isFalse();
    }

    static boolean hasLoneSurrogate(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) return true;
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return true;
            }
        }
        return false;
    }
}
