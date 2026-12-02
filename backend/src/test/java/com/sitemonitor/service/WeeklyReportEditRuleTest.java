package com.sitemonitor.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.WeekFields;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Haftalık raporun takımca düzenlenebilirlik zaman kuralı (2026-11-26, P4) — saf kural: hafta penceresi (bu ve bir önceki
 * ISO hafta) ∨ iade süresi ({@code rejected_at} + gün). {@code days = 0} bugünkü kuralla birebir.
 */
class WeeklyReportEditRuleTest {

    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");

    @Test
    @DisplayName("hafta penceresi: içinde bulunulan ve bir önceki ISO hafta; iki hafta önce ve gelecek hafta değil; yıl sınırında weekBasedYear")
    void editWindow() {
        LocalDate wed = LocalDate.of(2026, 11, 25);   // 2026-W48
        assertThat(WeeklyReportEditRule.inEditWindow(2026, 48, wed)).isTrue();
        assertThat(WeeklyReportEditRule.inEditWindow(2026, 47, wed)).isTrue();
        assertThat(WeeklyReportEditRule.inEditWindow(2026, 46, wed)).isFalse();
        assertThat(WeeklyReportEditRule.inEditWindow(2026, 49, wed)).isFalse();
        assertThat(WeeklyReportEditRule.inEditWindow(2025, 48, wed)).isFalse();
        assertThat(WeeklyReportEditRule.inEditWindow(2026, 48, null)).isFalse();

        // 2027-01-01 Cuma = 2026-W53; bir önceki hafta 2026-W52 (weekBasedYear 2026, takvim yılı 2027 değil)
        LocalDate newYear = LocalDate.of(2027, 1, 1);
        assertThat(newYear.get(WeekFields.ISO.weekBasedYear())).isEqualTo(2026);
        assertThat(WeeklyReportEditRule.inEditWindow(2026, 53, newYear)).isTrue();
        assertThat(WeeklyReportEditRule.inEditWindow(2026, 52, newYear)).isTrue();
        assertThat(WeeklyReportEditRule.inEditWindow(2027, 1, newYear)).isFalse();
        // 2027-01-04 Pazartesi = 2027-W01; bir önceki = 2026-W53
        assertThat(WeeklyReportEditRule.inEditWindow(2027, 1, LocalDate.of(2027, 1, 4))).isTrue();
        assertThat(WeeklyReportEditRule.inEditWindow(2026, 53, LocalDate.of(2027, 1, 4))).isTrue();
        assertThat(WeeklyReportEditRule.inEditWindow(2026, 52, LocalDate.of(2027, 1, 4))).isFalse();
    }

    @Test
    @DisplayName("iade süresi: rejected_at + gün (sınır dahil), 0 = kapalı, yoksa / okunamazsa yok; ayar 0–60 kırpılır")
    void grace() {
        String rejected = "2026-11-01T10:00:00";
        Instant at = Instant.parse("2026-11-01T10:00:00Z");
        assertThat(WeeklyReportEditRule.graceUntil(rejected, 7)).isEqualTo(at.plusSeconds(7 * 86_400L));
        assertThat(WeeklyReportEditRule.inGrace(rejected, 7, at.plusSeconds(7 * 86_400L))).isTrue();          // sınır dahil
        assertThat(WeeklyReportEditRule.inGrace(rejected, 7, at.plusSeconds(7 * 86_400L + 1))).isFalse();
        assertThat(WeeklyReportEditRule.inGrace(rejected, 0, at)).isFalse();
        assertThat(WeeklyReportEditRule.graceUntil(rejected, 0)).isNull();
        assertThat(WeeklyReportEditRule.graceUntil(null, 7)).isNull();
        assertThat(WeeklyReportEditRule.graceUntil("bozuk", 7)).isNull();
        assertThat(WeeklyReportEditRule.inGrace(rejected, 7, null)).isFalse();
        // Z / ofsetli biçimler de okunur
        assertThat(WeeklyReportEditRule.graceUntil("2026-11-01T10:00:00Z", 1)).isEqualTo(at.plusSeconds(86_400L));
        assertThat(WeeklyReportEditRule.graceUntil("2026-11-01T13:00:00+03:00", 1)).isEqualTo(at.plusSeconds(86_400L));
        // 60 günden uzun ayar 60'a kırpılır
        assertThat(WeeklyReportEditRule.graceUntil(rejected, 999)).isEqualTo(at.plusSeconds(60 * 86_400L));
        assertThat(WeeklyReportEditRule.clampDays(-3)).isZero();
        assertThat(WeeklyReportEditRule.clampDays(61)).isEqualTo(60);
        assertThat(WeeklyReportEditRule.clampDays(7)).isEqualTo(7);
    }

    @Test
    @DisplayName("timeAllows: pencere VEYA iade süresi; days=0 → yalnız pencere (bugünkü kural); hafta bilinmiyorsa yalnız iade süresi")
    void timeAllows() {
        Instant now = LocalDate.of(2026, 11, 25).atTime(12, 0).atZone(IST).toInstant();   // 2026-W48
        String rejected3DaysAgo = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC).format(now.minusSeconds(3 * 86_400L));
        // pencere içi (her iki gün ayarında)
        assertThat(WeeklyReportEditRule.timeAllows(2026, 47, null, 0, now)).isTrue();
        // pencere dışı, iade yok → kapalı
        assertThat(WeeklyReportEditRule.timeAllows(2026, 40, null, 7, now)).isFalse();
        // pencere dışı, 3 gün önce iade, 7 gün süre → açık; süre 0 → kapalı (bugünkü kural)
        assertThat(WeeklyReportEditRule.timeAllows(2026, 40, rejected3DaysAgo, 7, now)).isTrue();
        assertThat(WeeklyReportEditRule.timeAllows(2026, 40, rejected3DaysAgo, 0, now)).isFalse();
        assertThat(WeeklyReportEditRule.timeAllows(2026, 40, rejected3DaysAgo, 2, now)).isFalse();
        // hafta bilinmiyor → yalnız iade süresi
        assertThat(WeeklyReportEditRule.timeAllows(null, null, rejected3DaysAgo, 7, now)).isTrue();
        assertThat(WeeklyReportEditRule.timeAllows(null, null, null, 7, now)).isFalse();
        assertThat(WeeklyReportEditRule.timeAllows(2026, 48, null, 7, null)).isFalse();
    }

    @Test
    @DisplayName("D3 graceRejectedAt: iade SON kararsa iade anı; sonradan yeniden gönderilmiş / onaylanmış ya da başka durumda null; okunamayan karşı damga temkinli null")
    void graceOnlyWhenRejectionIsTheLatestDecision() {
        String rej = "2026-11-20T10:00:00";
        // iade son karar: REJECTED, ya da ilk kayıtla DRAFT'a dönmüş; gönderim / onay iadeden önce ya da yok
        assertThat(WeeklyReportEditRule.graceRejectedAt("REJECTED", rej, "2026-11-19T09:00:00", null)).isEqualTo(rej);
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, "2026-11-19T09:00:00", null)).isEqualTo(rej);
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, null, null)).isEqualTo(rej);
        assertThat(WeeklyReportEditRule.graceRejectedAt("REJECTED", rej, rej, null)).as("aynı an = sonra değil").isEqualTo(rej);
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, "  ", "")).as("boş damga = yok").isEqualTo(rej);
        // iadeden SONRA yeniden gönderilmiş (onay bekliyor) → süre yok
        assertThat(WeeklyReportEditRule.graceRejectedAt("PENDING_APPROVAL", rej, "2026-11-21T09:00:00", null)).isNull();
        // iadeden sonra yeniden gönderilip geri çekilmiş (DRAFT, gönderim iadeden sonra) → süre yok
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, "2026-11-21T09:00:00", null)).isNull();
        // iadeden sonra onaylanıp revizyona açılmış (DRAFT, onay iadeden sonra) → süre yok
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, "2026-11-19T09:00:00", "2026-11-22T09:00:00")).isNull();
        // onaylı rapor süreyle açılmaz
        assertThat(WeeklyReportEditRule.graceRejectedAt("APPROVED", rej, null, null)).isNull();
        // iade yok / okunamıyor / karşı damga okunamıyor → temkinli null
        assertThat(WeeklyReportEditRule.graceRejectedAt("REJECTED", null, null, null)).isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt("REJECTED", "bozuk", null, null)).isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt("REJECTED", rej, "bozuk", null)).isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt("REJECTED", rej, null, "bozuk")).isNull();
        // Z / ofsetli karşı damga da karşılaştırılır (13:00+03:00 = 10:00Z → sonra değil)
        assertThat(WeeklyReportEditRule.graceRejectedAt("REJECTED", rej, "2026-11-20T13:00:00+03:00", null)).isEqualTo(rej);
        assertThat(WeeklyReportEditRule.graceRejectedAt("REJECTED", rej, "2026-11-20T10:00:01Z", null)).isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt(null, rej, null, null)).isNull();
    }
}
