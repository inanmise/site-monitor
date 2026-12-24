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
    void catchUpSendsOneNoticeOnTheFloorsDay() {
        // 2026-12-17 inceleme: geçmiş tarihli hatırlatma bugün 08:00'de oluşturuldu, gönderim saati 09:00. Eski kural 08:00'de
        // geçmiş günün bildirimini (DUE ya da over:k), 09:00'da bugününkini (over:k+1) gönderiyordu — aynı gün iki bildirim.
        // Şimdi bugünün anı gelene dek hiçbir şey; bugünün anında TEK bildirim, gün sayısı takvim günü.
        Instant created = ist("2027-03-05T08:00");
        LocalDate yesterday = LocalDate.of(2027, 3, 4);
        assertThat(ReminderRules.mainDue(yesterday, null, NINE, List.of(), created, created)).isNull();
        ReminderRules.Moment y = ReminderRules.mainDue(yesterday, null, NINE, List.of(), created, ist("2027-03-05T09:00"));
        assertThat(y.kind()).isEqualTo("OVERDUE");
        assertThat(y.ref()).isEqualTo("over:2027-03-04:1");
        assertThat(y.at()).isEqualTo(ist("2027-03-05T09:00"));

        LocalDate fiveAgo = LocalDate.of(2027, 2, 28);
        assertThat(ReminderRules.mainDue(fiveAgo, null, NINE, List.of(7), created, created)).isNull();
        assertThat(ReminderRules.mainDue(fiveAgo, null, NINE, List.of(7), created, ist("2027-03-05T08:59"))).isNull();
        ReminderRules.Moment f = ReminderRules.mainDue(fiveAgo, null, NINE, List.of(7), created, ist("2027-03-05T09:00"));
        assertThat(f.ref()).isEqualTo("over:2027-02-28:5");

        // saatli: hedef 14:00, 10:00'da oluşturuldu → 14:00'e dek yok, 14:00'te over:5 (taban bugünün anından önce)
        Instant at10 = ist("2027-03-06T10:00");
        LocalDate due = LocalDate.of(2027, 3, 1);
        assertThat(ReminderRules.mainDue(due, "14:00", NINE, List.of(), at10, at10)).isNull();
        ReminderRules.Moment t = ReminderRules.mainDue(due, "14:00", NINE, List.of(), at10, ist("2027-03-06T14:00"));
        assertThat(t.ref()).isEqualTo("over:2027-03-01T14:00:5");
        assertThat(t.at()).isEqualTo(ist("2027-03-06T14:00"));
    }

    @Test
    void dueOnlyOnTheTargetDayAndCalendarDayCount() {
        // 23:30'luk hedef: ertesi gün 00:30'da (bugünün 23:30'u gelmedi) geçmiş günün DUE'su dönmez; gün sayısı takvim günü
        LocalDate due = LocalDate.of(2027, 3, 1);
        assertThat(ReminderRules.mainDue(due, "23:30", NINE, List.of(), null, ist("2027-03-01T23:30")).kind()).isEqualTo("DUE");
        assertThat(ReminderRules.mainDue(due, "23:30", NINE, List.of(), null, ist("2027-03-02T00:30"))).isNull();
        ReminderRules.Moment o = ReminderRules.mainDue(due, "23:30", NINE, List.of(), null, ist("2027-03-02T23:45"));
        assertThat(o.ref()).isEqualTo("over:2027-03-01T23:30:1");
        // kesintiden dönüş: aynı saat aralığında bir önceki günün anı bugün gönderilmez, bugünün anında tek bildirim
        assertThat(ReminderRules.mainDue(due, "23:30", NINE, List.of(), null, ist("2027-03-05T12:00"))).isNull();
        assertThat(ReminderRules.mainDue(due, "23:30", NINE, List.of(), null, ist("2027-03-05T23:31")).ref())
                .isEqualTo("over:2027-03-01T23:30:4");
    }

    @Test
    void dueMomentAndScheduledFloor() {
        LocalDate due = LocalDate.of(2027, 3, 1);
        ReminderRules.Moment m = ReminderRules.mainDue(due, null, NINE, List.of(), null, ist("2027-03-01T09:00"));
        assertThat(m.kind()).isEqualTo("DUE");
        assertThat(m.ref()).isEqualTo("due:2027-03-01");   // saatsiz: anahtar yalnız gün
        // geçmişte bir tarihle OLUŞTURULDU (scheduledAt = şimdi) → en son düşmüş an (OVERDUE gün 4) tabanda BİR kez —
        // ilk bildirim ertesi güne kalmaz; geçmiş günler sel yapmaz (tek an)
        Instant created = ist("2027-03-05T10:00");
        ReminderRules.Moment catchUp = ReminderRules.mainDue(due, null, NINE, List.of(7), created, created);
        assertThat(catchUp.kind()).isEqualTo("OVERDUE");
        assertThat(catchUp.ref()).isEqualTo("over:2027-03-01:4");
        assertThat(catchUp.at()).isEqualTo(created);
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
        // tabandan 3 gün geçmeden yükseltme yok
        assertThat(ReminderRules.escalation(due, "10:00", NINE, ist("2027-03-10T00:00"), ist("2027-03-10T00:01"))).isNull();
    }

    @Test
    void escalationAfterLateCreateIsNotLost() {
        // Hatırlatma bitişten 9 gün sonra oluşturuldu / yeniden açıldı: bitiş + 3 gün tabandan önce kaldı. Eski kural yükseltmeyi
        // hiç göndermiyordu; şimdi tabandan 3 gün sonra (hangisi geç ise) — başvuru hedefe bağlı, hedef başına bir kez.
        LocalDate due = LocalDate.of(2027, 3, 1);
        Instant created = ist("2027-03-10T10:00");
        assertThat(ReminderRules.escalation(due, "09:00", NINE, created, ist("2027-03-13T09:59"))).isNull();
        ReminderRules.Moment e = ReminderRules.escalation(due, "09:00", NINE, created, ist("2027-03-13T10:00"));
        assertThat(e).isNotNull();
        assertThat(e.at()).isEqualTo(ist("2027-03-13T10:00"));
        assertThat(e.ref()).isEqualTo("esc:2027-03-01T09:00");
        // günler sonra da AYNI başvuru (tekil talep bir kez gönderir)
        assertThat(ReminderRules.escalation(due, "09:00", NINE, created, ist("2027-03-20T10:00")).ref()).isEqualTo(e.ref());
        // taban bitişten önceyse eski kural aynen: bitiş + 3 gün
        assertThat(ReminderRules.escalation(due, "09:00", NINE, ist("2027-02-01T00:00"), ist("2027-03-04T09:00")).at())
                .isEqualTo(ist("2027-03-04T09:00"));
    }

    @Test
    void refTargetAndTargetKey() {
        assertThat(ReminderRules.refTarget("due:2027-03-01T14:30")).isEqualTo("2027-03-01T14:30");
        assertThat(ReminderRules.refTarget("esc:2027-03-01")).isEqualTo("2027-03-01");
        assertThat(ReminderRules.refTarget("pre:30:2027-03-01T14:30")).isEqualTo("2027-03-01T14:30");
        assertThat(ReminderRules.refTarget("over:2027-03-01T14:30:12")).isEqualTo("2027-03-01T14:30");
        assertThat(ReminderRules.refTarget("over:2027-03-01:3")).isEqualTo("2027-03-01");
        assertThat(ReminderRules.refTarget("val:2026-01-10")).isNull();
        assertThat(ReminderRules.refTarget(null)).isNull();
        LocalDate due = LocalDate.of(2027, 3, 1);
        assertThat(ReminderRules.targetKey(due, "14:30", NINE)).isEqualTo("2027-03-01T14:30");
        assertThat(ReminderRules.targetKey(due, null, NINE)).isEqualTo("2027-03-01");
        assertThat(ReminderRules.targetKey(due, null, LocalTime.of(10, 0))).isEqualTo("2027-03-01");   // gönderim saati değişse de
        assertThat(ReminderRules.targetKey(null, null, NINE)).isNull();
        // planlanan her ana başvurunun hedefi = hatırlatmanın hedef anahtarı
        Instant created = ist("2027-01-01T00:00");
        for (String at : List.of("2027-01-30T14:30", "2027-03-01T14:30", "2027-03-05T14:30")) {
            ReminderRules.Moment m = ReminderRules.mainDue(due, "14:30", NINE, List.of(30), created, ist(at));
            assertThat(ReminderRules.refTarget(m.ref())).as(at).isEqualTo(ReminderRules.targetKey(due, "14:30", NINE));
        }
    }

    @Test
    void staleWarningNeverResendsLooserPreWarning() {
        LocalDate due = LocalDate.of(2027, 4, 30);
        ReminderRules.Moment pre30 = ReminderRules.mainDue(due, "09:00", NINE, List.of(30), null, ist("2027-04-24T09:00"));
        assertThat(pre30.ref()).isEqualTo("pre:30:2027-04-30T09:00");
        // 7 günlük uyarı gitti, sonra 7 listeden çıkarıldı (eski talep satırları saklama süresiyle silindi): 30 bir daha düşmez
        assertThat(ReminderRules.staleWarning(pre30, "pre:7:2027-04-30T09:00")).isTrue();
        assertThat(ReminderRules.staleWarning(pre30, "due:2027-04-30T09:00")).isTrue();
        assertThat(ReminderRules.staleWarning(pre30, "over:2027-04-30T09:00:2")).isTrue();
        // daha gevşek uyarı gitmişse daha sıkı olan gider; başka hedef (tarih değişti) engellemez
        assertThat(ReminderRules.staleWarning(pre30, "pre:90:2027-04-30T09:00")).isFalse();
        assertThat(ReminderRules.staleWarning(pre30, "pre:7:2027-05-30T09:00")).isFalse();
        assertThat(ReminderRules.staleWarning(pre30, null)).isFalse();
        // hedef / gecikme bildirimleri hiç "eski uyarı" sayılmaz
        ReminderRules.Moment due0 = ReminderRules.mainDue(due, "09:00", NINE, List.of(), null, ist("2027-04-30T09:00"));
        assertThat(ReminderRules.staleWarning(due0, "pre:7:2027-04-30T09:00")).isFalse();
    }

    @Test
    void nextTargetComparesMomentsNotDays() {
        LocalDate anchor = LocalDate.of(2026, 11, 15);
        // 15 Kasım dönemi gecikmiş; 15 Aralık 10:00'da tamamlandı, 15 Aralık dönemi 17:00'de → sonraki hedef 15 Aralık
        assertThat(ReminderRules.nextTarget(anchor, "MONTH", 1, anchor, ist("2026-12-15T10:00"), "17:00", NINE))
                .isEqualTo(LocalDate.of(2026, 12, 15));
        // 17:30'da tamamlandı: 15 Aralık dönemi de geçti → 15 Ocak
        assertThat(ReminderRules.nextTarget(anchor, "MONTH", 1, anchor, ist("2026-12-15T17:30"), "17:00", NINE))
                .isEqualTo(LocalDate.of(2027, 1, 15));
        // saatsiz: bugünün dönemi bütün gün sırada (sözleşme 2)
        assertThat(ReminderRules.nextTarget(anchor, "MONTH", 1, anchor, ist("2026-12-15T22:00"), null, NINE))
                .isEqualTo(LocalDate.of(2026, 12, 15));
        // zamanında tamamlanan dönem: bir sonraki ızgara (ileri)
        assertThat(ReminderRules.nextTarget(anchor, "MONTH", 1, anchor, ist("2026-11-15T08:00"), "17:00", NINE))
                .isEqualTo(LocalDate.of(2026, 12, 15));
        // ay sonu ızgarası korunur: çapa 31 Ocak, hedef 28 Şubat tamamlandı → 31 Mart
        assertThat(ReminderRules.nextTarget(LocalDate.of(2027, 1, 31), "MONTH", 1, LocalDate.of(2027, 2, 28),
                ist("2027-02-28T12:00"), "10:00", NINE)).isEqualTo(LocalDate.of(2027, 3, 31));
        assertThat(ReminderRules.nextTarget(anchor, "NONE", null, anchor, ist("2026-12-15T10:00"), null, NINE)).isNull();
        // eski gün kuralı aynı durumda 15 Aralık'ı atlıyordu (bu yüzden tamamlama ANLARLA çalışır)
        assertThat(ReminderRules.nextTarget(anchor, "MONTH", 1, anchor, LocalDate.of(2026, 12, 15)))
                .isEqualTo(LocalDate.of(2027, 1, 15));
    }

    @Test
    void cutNameKeepsSurrogatePairs() {
        assertThat(ReminderRules.cutName(null)).isNull();
        assertThat(ReminderRules.cutName("Ad Soyad")).isEqualTo("Ad Soyad");
        String longName = "A".repeat(255);
        assertThat(ReminderRules.cutName(longName)).hasSize(200);
        // 200. karakter bir vekil çiftinin ilk yarısı: çift bölünmez
        String emoji = "A".repeat(199) + "😀" + "B".repeat(20);
        String cut = ReminderRules.cutName(emoji);
        assertThat(cut).hasSize(199);
        assertThat(Character.isHighSurrogate(cut.charAt(cut.length() - 1))).isFalse();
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
            // sözleşme 2: saatsiz hatırlatma kendi gününde gönderim saati geçse de BÜTÜN gün "bugün"
            "ACTIVE, 2027-03-01, , 2027-03-01T20:00, due_today",
            "ACTIVE, 2027-03-01, , 2027-03-01T09:00, due_today",
            "ACTIVE, 2027-03-01, , 2027-03-01T23:59, due_today",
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

    @Test
    void yearlyFeb29AnchorReturnsToFeb29() {
        LocalDate anchor = LocalDate.of(2024, 2, 29);
        // ara yıllarda 28 Şubat, artık yılda yeniden 29 Şubat (ızgara çapadan hesaplanır, kayan tarih değil)
        LocalDate y25 = ReminderRules.nextTarget(anchor, "YEAR", 1, anchor, ist("2024-03-01T10:00"), null, NINE);
        assertThat(y25).isEqualTo(LocalDate.of(2025, 2, 28));
        LocalDate y26 = ReminderRules.nextTarget(anchor, "YEAR", 1, y25, ist("2025-03-01T10:00"), null, NINE);
        assertThat(y26).isEqualTo(LocalDate.of(2026, 2, 28));
        LocalDate y27 = ReminderRules.nextTarget(anchor, "YEAR", 1, y26, ist("2026-03-01T10:00"), null, NINE);
        assertThat(y27).isEqualTo(LocalDate.of(2027, 2, 28));
        assertThat(ReminderRules.nextTarget(anchor, "YEAR", 1, y27, ist("2027-03-01T10:00"), null, NINE))
                .isEqualTo(LocalDate.of(2028, 2, 29));
        // saatli kayıt + gün kuralı da aynı ızgarayı verir; 4 yılda bir tekrar hep 29 Şubat
        assertThat(ReminderRules.nextTarget(anchor, "YEAR", 1, LocalDate.of(2027, 2, 28), LocalDate.of(2027, 3, 1)))
                .isEqualTo(LocalDate.of(2028, 2, 29));
        assertThat(ReminderRules.nextTarget(anchor, "YEAR", 4, anchor, ist("2024-03-01T10:00"), "17:00", NINE))
                .isEqualTo(LocalDate.of(2028, 2, 29));
    }

    @Test
    void fmtWritesDateOnlyForUntimedReminder() {
        LocalDate d = LocalDate.of(2027, 3, 1);
        // saatsiz: sistemin gönderim saati metne saat olarak yazılmaz
        assertThat(ReminderRules.fmt(d, null)).isEqualTo("01.03.2027");
        assertThat(ReminderRules.fmt(d, " ")).isEqualTo("01.03.2027");
        assertThat(ReminderRules.fmt(d, "25:00")).isEqualTo("01.03.2027");
        assertThat(ReminderRules.fmt(d, "17:05")).isEqualTo("01.03.2027 17:05");
        assertThat(ReminderRules.fmt(null, "17:05")).isEmpty();
    }

    @Test
    void overdueDayParsesRefCount() {
        assertThat(ReminderRules.overdueDay("over:2027-03-02T14:30:3")).isEqualTo(3L);
        assertThat(ReminderRules.overdueDay("over:2027-03-02:12")).isEqualTo(12L);
        assertThat(ReminderRules.overdueDay("due:2027-03-02")).isNull();
        assertThat(ReminderRules.overdueDay("over:2027-03-02:")).isNull();
        assertThat(ReminderRules.overdueDay("over:2027-03-02:x")).isNull();
        assertThat(ReminderRules.overdueDay(null)).isNull();
    }
}
