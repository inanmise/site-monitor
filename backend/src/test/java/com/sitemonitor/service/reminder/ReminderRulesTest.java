package com.sitemonitor.service.reminder;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReminderRulesTest {

    static final LocalTime NINE = LocalTime.of(9, 0);

    static Instant ist(String localDateTime) {
        return ZonedDateTime.of(java.time.LocalDateTime.parse(localDateTime), ReminderRules.ZONE).toInstant();
    }

    // ── Tekrar: hedeften İLERİ, bir sonraki gelecek ızgara tarihi ─────────────────────────────────

    @ParameterizedTest
    @CsvSource({
            // çapa,      birim, her, tamamlanan, bugün,      beklenen
            "2026-01-31, MONTH, 1, 2026-01-31, 2026-02-02, 2026-02-28",   // ay sonu: ayın son günü
            "2026-01-15, MONTH, 1, 2026-01-15, 2026-01-10, 2026-02-15",   // erken tamamlandı → bir sonraki ay
            "2026-01-15, MONTH, 3, 2026-01-15, 2026-08-01, 2026-10-15",   // çok gecikti → geleceğe ilk ızgara (atlanan dönem)
            "2024-02-29, YEAR, 1, 2024-02-29, 2024-03-01, 2025-02-28",    // artık gün
            "2026-06-01, YEAR, 2, 2026-06-01, 2026-06-01, 2028-06-01",
            "2026-03-10, MONTH, 1, 2026-04-10, 2026-04-12, 2026-05-10",   // ileri alınmış hedef tamamlandı
    })
    void nextTargetIsForwardFromTarget(String anchor, String unit, int every, String done, String today, String expected) {
        assertThat(ReminderRules.nextTarget(LocalDate.parse(anchor), unit, every, LocalDate.parse(done), LocalDate.parse(today)))
                .isEqualTo(LocalDate.parse(expected));
    }

    @Test
    void nextTargetOneOffIsNull() {
        LocalDate d = LocalDate.of(2026, 1, 1);
        assertThat(ReminderRules.nextTarget(d, "NONE", null, d, d)).isNull();
        assertThat(ReminderRules.nextTarget(d, "MONTH", 0, d, d)).isNull();
    }

    @Test
    void nextTargetBeyondMaxDateIsNull() {
        LocalDate d = LocalDate.of(2099, 6, 1);
        assertThat(ReminderRules.nextTarget(d, "YEAR", 5, d, d)).isNull();
    }

    // ── Bildirim planı: düşmüş anların EN SONU, scheduledAt tabanı ────────────────────────────────

    @Test
    void preWarningAtSameTimeTightestPassed() {
        LocalDate due = LocalDate.of(2027, 3, 1);
        List<Integer> leads = List.of(90, 30, 7);
        // 30 gün öncesi 14:30 geçti, 7 gün öncesi gelmedi → PRE 30
        ReminderRules.Moment m = ReminderRules.mainDue(due, "14:30", NINE, leads, null, ist("2027-01-30T14:31"));
        assertThat(m.kind()).isEqualTo("PRE");
        assertThat(m.ref()).isEqualTo("pre:30:2027-03-01T14:30");
        assertThat(m.at()).isEqualTo(ist("2027-01-30T14:30"));
        // aynı gün ama saat gelmeden: henüz 90'lık son geçen
        ReminderRules.Moment early = ReminderRules.mainDue(due, "14:30", NINE, leads, null, ist("2027-01-30T14:29"));
        assertThat(early.ref()).isEqualTo("pre:90:2027-03-01T14:30");
    }

    @Test
    void missedDaysSendOnlyLatestMoment() {
        // pod 3 gün kapalıydı: yalnız EN SON düşen an (OVERDUE 2. gün) — sel yok
        ReminderRules.Moment m = ReminderRules.mainDue(LocalDate.of(2027, 3, 1), "09:00", NINE, List.of(7), null,
                ist("2027-03-03T10:00"));
        assertThat(m.kind()).isEqualTo("OVERDUE");
        assertThat(m.ref()).isEqualTo("over:2027-03-01T09:00:2");
    }

    @Test
    void dueMomentAndScheduledFloor() {
        LocalDate due = LocalDate.of(2027, 3, 1);
        ReminderRules.Moment m = ReminderRules.mainDue(due, null, NINE, List.of(), null, ist("2027-03-01T09:00"));
        assertThat(m.kind()).isEqualTo("DUE");
        assertThat(m.ref()).isEqualTo("due:2027-03-01");   // saatsiz: anahtar yalnız gün
        // geçmişte bir tarihle OLUŞTURULDU (scheduledAt = şimdi) → bugünkü ana kadar hiçbir şey
        Instant created = ist("2027-03-05T10:00");
        assertThat(ReminderRules.mainDue(due, null, NINE, List.of(7), created, created)).isNull();
        // ertesi gün 09:00 → OVERDUE gün 5
        ReminderRules.Moment next = ReminderRules.mainDue(due, null, NINE, List.of(7), created, ist("2027-03-06T09:00"));
        assertThat(next.ref()).isEqualTo("over:2027-03-01:5");
        // ön uyarı tabanın altında kalırsa gönderilmez
        Instant late = ist("2027-02-25T00:00");
        assertThat(ReminderRules.mainDue(due, null, NINE, List.of(7), late, ist("2027-02-26T00:00"))).isNull();
    }

    @Test
    void escalationAfterThreeDays() {
        LocalDate due = LocalDate.of(2027, 3, 1);
        assertThat(ReminderRules.escalation(due, "10:00", NINE, null, ist("2027-03-04T09:59"))).isNull();
        ReminderRules.Moment e = ReminderRules.escalation(due, "10:00", NINE, null, ist("2027-03-04T10:00"));
        assertThat(e.kind()).isEqualTo("ESCALATE");
        assertThat(e.ref()).isEqualTo("esc:2027-03-01T10:00");
        // tabandan önceki yükseltme hiç gönderilmez
        assertThat(ReminderRules.escalation(due, "10:00", NINE, ist("2027-03-10T00:00"), ist("2027-03-10T00:01"))).isNull();
    }

    @Test
    void untimedKeyIgnoresSendTime() {
        // Saatsiz kayıt: genel gönderim saati 09:00 → 10:00 değişse de aynı an AYNI anahtar (ikinci bildirim yok)
        LocalDate due = LocalDate.of(2027, 3, 1);
        ReminderRules.Moment a = ReminderRules.mainDue(due, null, NINE, List.of(), null, ist("2027-03-01T09:30"));
        ReminderRules.Moment b = ReminderRules.mainDue(due, null, java.time.LocalTime.of(10, 0), List.of(), null, ist("2027-03-01T10:30"));
        assertThat(a.ref()).isEqualTo(b.ref()).isEqualTo("due:2027-03-01");
        assertThat(ReminderRules.escalation(due, null, NINE, null, ist("2027-03-04T09:30")).ref())
                .isEqualTo(ReminderRules.escalation(due, null, java.time.LocalTime.of(10, 0), null, ist("2027-03-04T10:30")).ref());
        // saatli kayıt anahtarı saati taşır (saat değişince yeni zincir)
        assertThat(ReminderRules.mainDue(due, "14:30", NINE, List.of(), null, ist("2027-03-01T14:31")).ref())
                .isEqualTo("due:2027-03-01T14:30");
    }

    @Test
    void validityOnlyYearlyOrUndated() {
        assertThat(ReminderRules.validityApplies("YEAR", LocalDate.of(2027, 3, 1))).isTrue();
        assertThat(ReminderRules.validityApplies("NONE", null)).isTrue();
        assertThat(ReminderRules.validityApplies("NONE", LocalDate.of(2027, 3, 1))).isFalse();
        assertThat(ReminderRules.validityApplies("MONTH", LocalDate.of(2027, 3, 1))).isFalse();
    }

    @Test
    void validityAfterAYear() {
        LocalDate anchor = LocalDate.of(2026, 1, 10);
        assertThat(ReminderRules.validity(anchor, NINE, ist("2027-01-05T09:00"))).isNull();
        ReminderRules.Moment v = ReminderRules.validity(anchor, NINE, ist("2027-01-10T09:00"));
        assertThat(v).isNotNull();
        assertThat(v.ref()).isEqualTo("val:2026-01-10");
    }

    @ParameterizedTest
    @CsvSource({
            "ACTIVE, , , 2027-03-01T10:00, undated",
            "DONE, 2027-03-01, 10:00, 2027-03-01T10:00, done",
            "ACTIVE, 2027-03-01, 10:00, 2027-03-01T09:59, due_today",
            "ACTIVE, 2027-03-01, 10:00, 2027-03-01T10:00, overdue",
            "ACTIVE, 2027-03-01, , 2027-02-28T23:00, due_soon",
            "ACTIVE, 2027-03-20, , 2027-03-01T10:00, upcoming",
            "ACTIVE, 2027-03-01, , 2027-03-02T00:00, overdue",
    })
    void stateTable(String status, String date, String time, String now, String expected) {
        assertThat(ReminderRules.state(status, date == null ? null : LocalDate.parse(date), time, NINE, ist(now)))
                .isEqualTo(expected);
    }

    // ── Alan kuralları ───────────────────────────────────────────────────────────────────────────

    @Test
    void leadsSortedUniqueAndCapped() {
        assertThat(ReminderRules.leads(null)).containsExactly(90, 30, 7);
        assertThat(ReminderRules.leads(List.of(7, 30, 7, 0))).containsExactly(30, 7);
        assertThat(ReminderRules.leads("1, 2,3")).containsExactly(3, 2, 1);
        assertThat(ReminderRules.leads(List.of())).isEmpty();
        assertThatThrownBy(() -> ReminderRules.leads(List.of(1, 2, 3, 4, 5, 6, 7)))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> ReminderRules.leads(List.of(3651))).isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> ReminderRules.leads(List.of(-1))).isInstanceOf(FieldValidationException.class);
        assertThat(ReminderRules.storedLeads("30,abc,7,99999")).containsExactly(30, 7);
    }

    @Test
    void tagsFoldDuplicatesAndLimits() {
        assertThat(ReminderRules.tags(List.of("Lisans", "lisans", " Yenileme "))).containsExactly("Lisans", "Yenileme");
        assertThat(ReminderRules.tags("a,b,,c")).containsExactly("a", "b", "c");
        String[] many = new String[21];
        for (int i = 0; i < many.length; i++) many[i] = "t" + i;
        assertThatThrownBy(() -> ReminderRules.tags(Arrays.asList(many))).isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> ReminderRules.tags(List.of("x".repeat(51)))).isInstanceOf(FieldValidationException.class);
    }

    @Test
    void urlOnlyHttpWithHost() {
        assertThat(ReminderRules.url("https://wiki.example.com/a?b=1")).isEqualTo("https://wiki.example.com/a?b=1");
        assertThat(ReminderRules.url("  ")).isNull();
        for (String bad : List.of("javascript:alert(1)", "ftp://x", "https://", "http://a b", "/relative")) {
            assertThatThrownBy(() -> ReminderRules.url(bad)).as(bad).isInstanceOf(FieldValidationException.class);
        }
    }

    @Test
    void titleNotesAndPriority() {
        assertThat(ReminderRules.title("  Sözleşme yenile \n")).isEqualTo("Sözleşme yenile");
        assertThatThrownBy(() -> ReminderRules.title(" ")).isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> ReminderRules.title("x".repeat(201))).isInstanceOf(FieldValidationException.class);
        assertThat(ReminderRules.notes("satır 1\nsatır 2")).isEqualTo("satır 1\nsatır 2");
        assertThat(ReminderRules.priority("high")).isEqualTo("HIGH");
        assertThat(ReminderRules.priority(null)).isEqualTo("NONE");
        assertThatThrownBy(() -> ReminderRules.priority("URGENT")).isInstanceOf(FieldValidationException.class);
        assertThat(ReminderRules.priorityRank("HIGH")).isGreaterThan(ReminderRules.priorityRank("LOW"));
    }

    @Test
    void dueAtIsUtcConvertedToIstanbulMinute() {
        // SmartDateTimeField: UTC, bölge eki yok
        assertThat(ReminderRules.dueAt("2027-03-01T06:30:00")).isEqualTo(java.time.LocalDateTime.parse("2027-03-01T09:30"));
        assertThat(ReminderRules.dueAt("2027-03-01T06:30:00Z")).isEqualTo(java.time.LocalDateTime.parse("2027-03-01T09:30"));
        assertThat(ReminderRules.dueAt("2027-03-01T09:30:00+03:00")).isEqualTo(java.time.LocalDateTime.parse("2027-03-01T09:30"));
        assertThatThrownBy(() -> ReminderRules.dueAt("1999-01-01T00:00:00")).isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> ReminderRules.dueAt("x".repeat(41))).isInstanceOf(FieldValidationException.class);
    }

    @Test
    void timeAndRepeatValidation() {
        assertThat(ReminderRules.time("07:05")).isEqualTo("07:05");
        assertThat(ReminderRules.time("")).isNull();
        assertThatThrownBy(() -> ReminderRules.time("24:00")).isInstanceOf(FieldValidationException.class);
        assertThat(ReminderRules.repeatEvery(12, "MONTH")).isEqualTo(12);
        assertThatThrownBy(() -> ReminderRules.repeatEvery(121, "MONTH")).isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> ReminderRules.repeatEvery(51, "YEAR")).isInstanceOf(FieldValidationException.class);
        assertThat(ReminderRules.repeatEvery(5, "NONE")).isNull();
        assertThat(ReminderRules.validTime("9:00")).isFalse();
        assertThat(ReminderRules.validTime("09:00")).isTrue();
    }
}
