package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.oncallroutine.OnCallRoutineConditions.AlertDays;
import com.sitemonitor.service.oncallroutine.OnCallRoutineConditions.Occurrences;
import com.sitemonitor.service.oncallroutine.OnCallRoutineConditions.Sources;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Facts;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Item;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Row;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Sheet;
import com.sitemonitor.service.oncallroutine.OnCallRoutineSettings.Settings;
import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Template;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Esnek görevler (2026-12-24, N-A): tek seferlik görev ({@code ONCE} + {@code once_date}), koşullu günlük görev
 * ({@code condition}) ve bakım günü görevi — şablonun katı / esnek okuması ve kanonik JSON'u, planın doğruluk tabloları
 * (Y / N / U), koşul kaynaklarının kuralları ve gün anlık görüntüsünün birleştirme kuralı.
 */
class OnCallRoutineFlexibleTasksTest {

    static final Settings S = OnCallRoutineSettings.defaults();
    static final LocalDate FRI = LocalDate.parse("2026-11-27");
    static final LocalDate MON = LocalDate.parse("2026-11-30");
    static final LocalDate TUE = LocalDate.parse("2026-12-01");
    static final LocalDate WED = LocalDate.parse("2026-12-02");

    static Map<String, Object> task(String id, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", "Görev " + id);
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static Map<String, Object> tpl(Object... tasks) {
        return Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", List.of(tasks))));
    }

    static String fieldOf(Throwable e) {
        return e instanceof FieldValidationException f ? f.getFields().keySet().iterator().next() : e.getClass().getSimpleName();
    }

    // ── Şablon: katı / esnek / kanonik ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("katı okuma: ONCE günü zorunlu ve gerçek gün; koşul yalnız günlük görevde ve listedeki değerlerden")
    void strictRules() {
        Template ok = OnCallRoutineTemplate.parseStrict(tpl(
                task("o1", "frequency", "ONCE", "once_date", "2026-12-02"),
                task("c1", "condition", "AFTER_HOLIDAY"),
                task("c2", "frequency", "DAILY", "condition", "MAINTENANCE_DAY")));
        assertThat(ok.find("o1").task().onceDay()).isEqualTo(WED);
        assertThat(ok.find("c1").task().condition()).isEqualTo("AFTER_HOLIDAY");
        assertThat(ok.find("c2").task().condition()).isEqualTo("MAINTENANCE_DAY");

        assertThatThrownBy(() -> OnCallRoutineTemplate.parseStrict(tpl(task("o1", "frequency", "ONCE"))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.o1.once_date"));
        assertThatThrownBy(() -> OnCallRoutineTemplate.parseStrict(tpl(task("o1", "frequency", "ONCE", "once_date", "2026-02-31"))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.o1.once_date"));
        assertThatThrownBy(() -> OnCallRoutineTemplate.parseStrict(tpl(task("o1", "frequency", "ONCE", "once_date", "1.12.2026"))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.o1.once_date"));
        assertThatThrownBy(() -> OnCallRoutineTemplate.parseStrict(tpl(task("w1", "frequency", "WEEKLY", "weekday", 5,
                "condition", "AFTER_HOLIDAY"))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.w1.condition"));
        assertThatThrownBy(() -> OnCallRoutineTemplate.parseStrict(tpl(task("o1", "frequency", "ONCE", "once_date", "2026-12-02",
                "condition", "AFTER_HOLIDAY"))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.o1.condition"));
        assertThatThrownBy(() -> OnCallRoutineTemplate.parseStrict(tpl(task("c1", "condition", "AFTER_DEPLOY"))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.c1.condition"));
        // boş koşul = koşulsuz
        assertThat(OnCallRoutineTemplate.parseStrict(tpl(task("c1", "condition", ""))).find("c1").task().condition()).isNull();
    }

    @Test
    @DisplayName("esnek okuma: bozuk ONCE günü görevi korur (hiçbir gün gelmez); tanınmayan / yanlış türdeki koşul düşer")
    void lenientRules() {
        String json = "{\"sections\":[{\"id\":\"s1\",\"title\":\"Sabah\",\"tasks\":["
                + "{\"id\":\"o1\",\"title\":\"Tek\",\"frequency\":\"ONCE\",\"once_date\":\"bozuk\"},"
                + "{\"id\":\"c1\",\"title\":\"Koşul\",\"condition\":\"AFTER_DEPLOY\"},"
                + "{\"id\":\"w1\",\"title\":\"Haftalık\",\"frequency\":\"WEEKLY\",\"weekday\":5,\"condition\":\"AFTER_HOLIDAY\"}]}]}";
        OnCallRoutineTemplate.Read r = OnCallRoutineTemplate.readStored(json);
        assertThat(r.unreadable()).isFalse();
        assertThat(r.template().find("o1").task().frequency()).isEqualTo("ONCE");
        assertThat(r.template().find("o1").task().onceDay()).isNull();
        assertThat(r.template().find("c1").task().condition()).isNull();
        assertThat(r.template().find("w1").task().condition()).isNull();
        Sheet s = OnCallRoutinePlan.sheet(r.template(), S, Set.of(), WED, List.of(), false);
        assertThat(s.items()).extracting(Item::taskId).doesNotContain("o1").contains("c1");
    }

    @Test
    @DisplayName("kanonik JSON: esnek alanlar yalnız varken yazılır (eski şablon bayt bayt aynı) ve gidiş-dönüşte korunur")
    void canonicalRoundTrip() {
        Template plain = OnCallRoutineTemplate.parseStrict(tpl(task("d1"), task("w1", "frequency", "WEEKLY", "weekday", 5)));
        String plainJson = OnCallRoutineTemplate.toJson(plain);
        assertThat(plainJson).doesNotContain("once_date").doesNotContain("condition");

        Template flex = OnCallRoutineTemplate.parseStrict(tpl(
                task("o1", "frequency", "ONCE", "once_date", "2026-12-02"),
                task("c1", "condition", "AFTER_CRITICAL_ALERT")));
        String json = OnCallRoutineTemplate.toJson(flex);
        assertThat(json).contains("\"once_date\":\"2026-12-02\"").contains("\"condition\":\"AFTER_CRITICAL_ALERT\"");
        Template back = OnCallRoutineTemplate.readStored(json).template();
        assertThat(OnCallRoutineTemplate.toJson(back)).isEqualTo(json);
        assertThat(OnCallRoutineTemplate.toJson(OnCallRoutineTemplate.parseStrict(OnCallRoutineTemplate.toWire(back))))
                .isEqualTo(json);
    }

    // ── Plan doğruluk tabloları ──────────────────────────────────────────────────────────────────

    static Facts facts(Map<String, String> byCond) {
        return (c, d) -> byCond.getOrDefault(c, OnCallRoutineCodes.COND_UNKNOWN);
    }

    static Template condTemplate(String cond, boolean required) {
        return OnCallRoutineTemplate.parseStrict(tpl(task("c1", "condition", cond, "required", required), task("d1")));
    }

    @Test
    @DisplayName("tek seferlik: yalnız kendi gününde, zorunlu; başka gün yok; iş günü olmayan günde hiç gelmez")
    void oncePlan() {
        Template t = OnCallRoutineTemplate.parseStrict(tpl(task("o1", "frequency", "ONCE", "once_date", "2026-12-01")));
        assertThat(OnCallRoutinePlan.sheet(t, S, Set.of(), TUE, List.of(), false).find("DAY", "2026-12-01", "o1").required()).isTrue();
        assertThat(OnCallRoutinePlan.sheet(t, S, Set.of(), MON, List.of(), false).items()).isEmpty();
        assertThat(OnCallRoutinePlan.sheet(t, S, Set.of(), WED, List.of(), false).items()).isEmpty();
        assertThat(OnCallRoutinePlan.sheet(t, S, Set.of(TUE), TUE, List.of(), false).items()).as("tatil").isEmpty();
        assertThat(OnCallRoutinePlan.periodItems(t, S, Set.of(), "DAY", "2026-12-01", Facts.UNKNOWN))
                .extracting(Item::taskId).containsExactly("o1");
        assertThat(OnCallRoutinePlan.periodItems(t, S, Set.of(), "DAY", "2026-12-02", Facts.UNKNOWN)).isEmpty();
    }

    @Test
    @DisplayName("koşul tablosu: Y → görünür + zorunlu; N → yok; U → görünür, zorunlu değil, kaçırılmış listesine girmez")
    void conditionTruthTable() {
        for (String cond : OnCallRoutineCodes.CONDITIONS) {
            Template t = condTemplate(cond, true);
            Sheet yes = OnCallRoutinePlan.sheet(t, S, Set.of(), TUE, List.of(), false, facts(Map.of(cond, "Y")));
            Item y = yes.find("DAY", "2026-12-01", "c1");
            assertThat(y).as(cond).isNotNull();
            assertThat(y.required()).isTrue();
            assertThat(y.conditionState()).isEqualTo("Y");
            assertThat(y.conditionUnknown()).isFalse();

            Sheet no = OnCallRoutinePlan.sheet(t, S, Set.of(), TUE, List.of(), false, facts(Map.of(cond, "N")));
            assertThat(no.find("DAY", "2026-12-01", "c1")).as(cond).isNull();
            assertThat(no.find("DAY", "2026-12-01", "d1").required()).isTrue();

            Sheet unknown = OnCallRoutinePlan.sheet(t, S, Set.of(), TUE, List.of(), false, Facts.UNKNOWN);
            Item u = unknown.find("DAY", "2026-12-01", "c1");
            assertThat(u.required()).isFalse();
            assertThat(u.requiredFlag()).isFalse();
            assertThat(u.conditionUnknown()).isTrue();

            assertThat(OnCallRoutinePlan.periodItems(t, S, Set.of(), "DAY", "2026-12-01", facts(Map.of(cond, "Y"))))
                    .extracting(Item::taskId).contains("c1");
            assertThat(OnCallRoutinePlan.periodItems(t, S, Set.of(), "DAY", "2026-12-01", facts(Map.of(cond, "N"))))
                    .extracting(Item::taskId).doesNotContain("c1");
            assertThat(OnCallRoutinePlan.periodItems(t, S, Set.of(), "DAY", "2026-12-01", Facts.UNKNOWN))
                    .extracting(Item::taskId).doesNotContain("c1");
        }
        // isteğe bağlı koşullu görev Y iken de zorunlu değildir
        Sheet opt = OnCallRoutinePlan.sheet(condTemplate("AFTER_HOLIDAY", false), S, Set.of(), TUE, List.of(), false,
                facts(Map.of("AFTER_HOLIDAY", "Y")));
        assertThat(opt.find("DAY", "2026-12-01", "c1").required()).isFalse();
        // kaynak istisna fırlatırsa bilinmiyor
        Facts boom = (c, d) -> { throw new IllegalStateException("x"); };
        assertThat(OnCallRoutinePlan.conditionState(boom, "AFTER_HOLIDAY", TUE)).isEqualTo("U");
        assertThat(OnCallRoutinePlan.conditionState((c, d) -> "garip", "AFTER_HOLIDAY", TUE)).isEqualTo("U");
    }

    @Test
    @DisplayName("koşulu tutmayan günde işaretlenmiş satır kalır ama zorunlu değil; donmuş gün satırdan çizilir")
    void rowOfConditionNo() {
        Template t = condTemplate("AFTER_MAINTENANCE", true);
        Row r = new Row(10L, "c1", "s1", "DAY", "2026-12-01", "2026-12-01", "Görev c1", "Sabah", null, null, null, true, "DAILY",
                null, null, "PENDING", null, null, null, null, null, 0, null, null, 1, 0);
        Sheet s = OnCallRoutinePlan.sheet(t, S, Set.of(), TUE, List.of(r), false, facts(Map.of("AFTER_MAINTENANCE", "N")));
        Item i = s.find("DAY", "2026-12-01", "c1");
        assertThat(i).isNotNull();
        assertThat(i.removed()).isFalse();
        assertThat(i.required()).isFalse();
        assertThat(OnCallRoutineService.requiredDay(s)).extracting(Item::taskId).containsExactly("d1");
        Sheet frozen = OnCallRoutinePlan.sheet(t, S, Set.of(), TUE, List.of(r), true, facts(Map.of("AFTER_MAINTENANCE", "N")));
        assertThat(frozen.find("DAY", "2026-12-01", "c1").required()).as("donmuş: satırın bayrağı").isTrue();
    }

    @Test
    @DisplayName("notDueTaskIds: tarihi bu gün olmayan tek seferlik ve Y olmayan koşullu görev kaçırılmış yazılmaz")
    void notDue() {
        Template t = OnCallRoutineTemplate.parseStrict(tpl(
                task("o1", "frequency", "ONCE", "once_date", "2026-12-02"),
                task("o2", "frequency", "ONCE", "once_date", "2026-12-01"),
                task("cy", "condition", "AFTER_HOLIDAY"),
                task("cn", "condition", "AFTER_CRITICAL_ALERT"),
                task("cu", "condition", "MAINTENANCE_DAY"),
                task("d1")));
        Facts f = facts(Map.of("AFTER_HOLIDAY", "Y", "AFTER_CRITICAL_ALERT", "N"));
        assertThat(OnCallRoutineService.notDueTaskIds(t, TUE, f)).containsExactlyInAnyOrder("o1", "cn", "cu");
    }

    // ── Koşul kaynakları ─────────────────────────────────────────────────────────────────────────

    static class FakeSources implements Sources {
        boolean holidaysKnown = true;
        Set<LocalDate> alertDays = Set.of();
        LocalDate knownFrom;
        RuntimeException alertsFail;
        List<Instant[]> occ = new ArrayList<>();
        RuntimeException maintenanceFail;
        final AtomicInteger alertReads = new AtomicInteger();
        final AtomicInteger maintenanceReads = new AtomicInteger();

        @Override
        public boolean holidaysKnown() {
            return holidaysKnown;
        }

        @Override
        public AlertDays criticalAlertDays(long teamId, LocalDate from, LocalDate toExclusive) {
            alertReads.incrementAndGet();
            if (alertsFail != null) throw alertsFail;
            return new AlertDays(alertDays, knownFrom);
        }

        @Override
        public Occurrences maintenance(long teamId) {
            maintenanceReads.incrementAndGet();
            if (maintenanceFail != null) throw maintenanceFail;
            return (from, to) -> occ.stream().filter(o -> o[0].isBefore(to) && o[1].isAfter(from)).toList();
        }
    }

    static Instant at(LocalDate d, int h, int m) {
        return OnCallRoutineCalendar.at(d, LocalTime.of(h, m));
    }

    static OnCallRoutineConditions.LazyFacts lazy(FakeSources src, Set<LocalDate> holidays) {
        OnCallRoutineConditions c = new OnCallRoutineConditions();
        c.sources = src;
        return c.forTeam(7L, S, holidays);
    }

    @Test
    @DisplayName("tatil dönüşü: önceki gün(ler)de resmî tatil varsa Y; düz hafta sonu N; tatil takvimi okunamadıysa U")
    void afterHoliday() {
        FakeSources src = new FakeSources();
        LocalDate thuHoliday = LocalDate.parse("2026-11-26");
        assertThat(lazy(src, Set.of(thuHoliday)).state("AFTER_HOLIDAY", FRI)).isEqualTo("Y");
        // Pazartesi: önceki günler hafta sonu (tatil değil) → N
        assertThat(lazy(src, Set.of(thuHoliday)).state("AFTER_HOLIDAY", MON)).isEqualTo("N");
        // Cuma tatil, hafta sonu, Pazartesi → Y (hafta sonunun ötesindeki tatil)
        assertThat(lazy(src, Set.of(FRI)).state("AFTER_HOLIDAY", MON)).isEqualTo("Y");
        assertThat(lazy(src, Set.of()).state("AFTER_HOLIDAY", TUE)).isEqualTo("N");
        src.holidaysKnown = false;
        assertThat(lazy(src, Set.of(thuHoliday)).state("AFTER_HOLIDAY", FRI)).isEqualTo("U");
    }

    @Test
    @DisplayName("dün kritik alarm: önceki TAKVİM günü kritik alarm açıldıysa Y; yoksa N; okuma hatası / tavanın gerisi U; tek okuma")
    void afterCriticalAlert() {
        FakeSources src = new FakeSources();
        src.alertDays = Set.of(MON);
        OnCallRoutineConditions.LazyFacts f = lazy(src, Set.of());
        assertThat(f.state("AFTER_CRITICAL_ALERT", TUE)).isEqualTo("Y");
        assertThat(f.state("AFTER_CRITICAL_ALERT", WED)).isEqualTo("N");
        // Pazartesi: önceki takvim günü Pazar (hafta sonu da sayılır)
        src.alertDays = Set.of(LocalDate.parse("2026-11-29"));
        OnCallRoutineConditions.LazyFacts sunday = lazy(src, Set.of());
        assertThat(sunday.state("AFTER_CRITICAL_ALERT", MON)).isEqualTo("Y");
        // aynı blok bir kez okunur, sonuç bellekte
        int reads = src.alertReads.get();
        sunday.state("AFTER_CRITICAL_ALERT", MON);
        assertThat(src.alertReads.get()).isEqualTo(reads);

        src.alertDays = Set.of();
        src.knownFrom = WED;     // tavan kesti: Çarşamba'dan önceki günler bilinmiyor
        assertThat(lazy(src, Set.of()).state("AFTER_CRITICAL_ALERT", WED)).isEqualTo("U");
        src.knownFrom = null;
        src.alertsFail = new IllegalStateException("db");
        assertThat(lazy(src, Set.of()).state("AFTER_CRITICAL_ALERT", WED)).isEqualTo("U");
    }

    @Test
    @DisplayName("bakım sonrası: önceki iş gününün başından bu güne dek başlayan (ya da bu güne taşan) bakım Y; eski bakım N; hata U")
    void afterMaintenance() {
        FakeSources src = new FakeSources();
        // Cumartesi gecesi bakım → Pazartesi için Y (önceki iş günü Cuma)
        src.occ.add(new Instant[] {at(LocalDate.parse("2026-11-28"), 22, 0), at(LocalDate.parse("2026-11-28"), 23, 30)});
        OnCallRoutineConditions.LazyFacts f = lazy(src, Set.of());
        assertThat(f.state("AFTER_MAINTENANCE", MON)).isEqualTo("Y");
        assertThat(f.state("AFTER_MAINTENANCE", TUE)).as("önceki iş günü Pazartesi; bakım ondan önce").isEqualTo("N");
        assertThat(f.state("AFTER_MAINTENANCE", FRI)).as("bakım bu günden sonra").isEqualTo("N");
        // Perşembe'den başlayıp Cuma sabahına taşan bakım → Cuma Y (gün başında sürüyor)
        FakeSources src2 = new FakeSources();
        src2.occ.add(new Instant[] {at(LocalDate.parse("2026-11-25"), 20, 0), at(FRI, 2, 0)});
        assertThat(lazy(src2, Set.of()).state("AFTER_MAINTENANCE", FRI)).isEqualTo("Y");
        // pencereler bir kez okunur
        assertThat(src.maintenanceReads.get()).isEqualTo(1);
        src.maintenanceFail = new IllegalStateException("db");
        assertThat(lazy(src, Set.of()).state("AFTER_MAINTENANCE", MON)).isEqualTo("U");
    }

    @Test
    @DisplayName("bakım günü: o İstanbul gününe değen bakım Y; değmeyen N; okuma hatası U")
    void maintenanceDay() {
        FakeSources src = new FakeSources();
        src.occ.add(new Instant[] {at(TUE, 23, 0), at(WED, 1, 0)});
        OnCallRoutineConditions.LazyFacts f = lazy(src, Set.of());
        assertThat(f.state("MAINTENANCE_DAY", TUE)).isEqualTo("Y");
        assertThat(f.state("MAINTENANCE_DAY", WED)).isEqualTo("Y");
        assertThat(f.state("MAINTENANCE_DAY", MON)).isEqualTo("N");
        src.maintenanceFail = new IllegalStateException("db");
        assertThat(lazy(src, Set.of()).state("MAINTENANCE_DAY", TUE)).isEqualTo("U");
        assertThat(lazy(src, Set.of()).state("BILINMEYEN", TUE)).isEqualTo("U");
    }

    // ── Gün anlık görüntüsü ──────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("görüntü birleştirme: ilk karar kalıcı; gün sürerken bakım günü yalnız Y, diğerleri Y/N; U yalnız kesinleşince")
    void snapshotMerge() {
        Set<String> used = Set.of("AFTER_HOLIDAY", "MAINTENANCE_DAY", "AFTER_CRITICAL_ALERT");
        Facts live = facts(Map.of("AFTER_HOLIDAY", "Y", "MAINTENANCE_DAY", "N"));
        Map<String, String> ongoing = OnCallRoutineConditionSnapshot.merge(Map.of(), live, used, TUE, false, false);
        assertThat(ongoing).containsExactly(Map.entry("AFTER_HOLIDAY", "Y"));
        Map<String, String> ended = OnCallRoutineConditionSnapshot.merge(Map.of(), live, used, TUE, true, false);
        assertThat(ended).containsOnlyKeys("AFTER_HOLIDAY", "MAINTENANCE_DAY");
        Map<String, String> fin = OnCallRoutineConditionSnapshot.merge(ongoing, facts(Map.of("AFTER_HOLIDAY", "N")), used, TUE,
                true, true);
        assertThat(fin).containsEntry("AFTER_HOLIDAY", "Y")            // var olan korunur
                .containsEntry("MAINTENANCE_DAY", "U").containsEntry("AFTER_CRITICAL_ALERT", "U");

        String json = OnCallRoutineConditionSnapshot.write(fin);
        assertThat(json.length()).isLessThanOrEqualTo(OnCallRoutineConditionSnapshot.MAX_JSON);
        assertThat(OnCallRoutineConditionSnapshot.parse(json)).isEqualTo(fin);
        assertThat(OnCallRoutineConditionSnapshot.parse("{bozuk")).isEmpty();
        assertThat(OnCallRoutineConditionSnapshot.parse("{\"AFTER_HOLIDAY\":\"X\",\"OTHER\":\"Y\"}")).isEmpty();
        assertThat(OnCallRoutineConditionSnapshot.write(Map.of())).isNull();

        Map<String, String> snap = new HashMap<>(Map.of("AFTER_HOLIDAY", "N"));
        Facts over = OnCallRoutineConditionSnapshot.overlay(facts(Map.of("AFTER_HOLIDAY", "Y", "MAINTENANCE_DAY", "Y")), snap, TUE);
        assertThat(over.state("AFTER_HOLIDAY", TUE)).as("görüntü canlıdan önce").isEqualTo("N");
        assertThat(over.state("MAINTENANCE_DAY", TUE)).as("görüntüde yoksa canlı").isEqualTo("Y");
        assertThat(over.state("AFTER_HOLIDAY", WED)).as("başka gün canlı").isEqualTo("Y");

        Template t = OnCallRoutineTemplate.parseStrict(tpl(task("c1", "condition", "MAINTENANCE_DAY"),
                task("c2", "condition", "AFTER_HOLIDAY", "active", false), task("d1")));
        assertThat(OnCallRoutineConditionSnapshot.usedConditions(t)).containsExactly("MAINTENANCE_DAY");
    }

    // ── İnceleme 2026-12-24: işlem dışı okuma, paylaşılan önbellek, tavan → bilinmiyor, geçmiş tek seferlik görev ─────

    @Test
    @DisplayName("işlem içinde: bellekte olmayan koşul kaynağı OKUMAZ, U döner ve belleğe yazmaz; işlem dışında okunur")
    void noSourceReadInsideTransaction() {
        FakeSources src = new FakeSources();
        src.occ.add(new Instant[] {at(TUE, 10, 0), at(TUE, 11, 0)});
        src.alertDays = Set.of(MON);
        OnCallRoutineConditions c = new OnCallRoutineConditions();
        c.sources = src;
        OnCallRoutineConditions.LazyFacts f = c.forTeam(7L, S, Set.of());
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThat(f.state("MAINTENANCE_DAY", TUE)).isEqualTo("U");
            assertThat(f.state("AFTER_CRITICAL_ALERT", TUE)).isEqualTo("U");
            assertThat(f.state("AFTER_MAINTENANCE", WED)).isEqualTo("U");
            assertThat(src.maintenanceReads.get()).isZero();
            assertThat(src.alertReads.get()).isZero();
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertThat(f.state("MAINTENANCE_DAY", TUE)).as("işlem dışında kaynak okunur, U kalıcı değildi").isEqualTo("Y");
        assertThat(f.state("AFTER_CRITICAL_ALERT", TUE)).isEqualTo("Y");
        // ısıtılmış karar işlem içinde bellekten gelir
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThat(f.state("MAINTENANCE_DAY", TUE)).isEqualTo("Y");
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    @DisplayName("paylaşılan önbellek: aynı takım × koşul × gün iki bağlamda tek kaynak okuması; süre dolunca yeniden; U önbelleğe girmez")
    void sharedCacheOneRead() {
        FakeSources src = new FakeSources();
        src.occ.add(new Instant[] {at(TUE, 10, 0), at(TUE, 11, 0)});
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        OnCallRoutineConditions c = new OnCallRoutineConditions();
        c.sources = src;
        c.clock = now::get;
        assertThat(c.forTeam(7L, S, Set.of()).state("MAINTENANCE_DAY", TUE)).isEqualTo("Y");
        assertThat(c.forTeam(7L, S, Set.of()).state("MAINTENANCE_DAY", TUE)).isEqualTo("Y");
        assertThat(src.maintenanceReads.get()).isEqualTo(1);
        // başka takım ayrı anahtar
        c.forTeam(8L, S, Set.of()).state("MAINTENANCE_DAY", TUE);
        assertThat(src.maintenanceReads.get()).isEqualTo(2);
        now.addAndGet(OnCallRoutineConditions.CACHE_TTL_MS + 1);
        c.forTeam(7L, S, Set.of()).state("MAINTENANCE_DAY", TUE);
        assertThat(src.maintenanceReads.get()).as("süre doldu, yeniden okunur").isEqualTo(3);

        FakeSources failing = new FakeSources();
        failing.maintenanceFail = new IllegalStateException("db");
        OnCallRoutineConditions c2 = new OnCallRoutineConditions();
        c2.sources = failing;
        assertThat(c2.forTeam(7L, S, Set.of()).state("MAINTENANCE_DAY", TUE)).isEqualTo("U");
        failing.maintenanceFail = null;
        failing.occ.add(new Instant[] {at(TUE, 10, 0), at(TUE, 11, 0)});
        assertThat(c2.forTeam(7L, S, Set.of()).state("MAINTENANCE_DAY", TUE)).as("hata önbelleğe girmedi").isEqualTo("Y");
        assertThat(c2.cacheSize()).isEqualTo(1);

        c2.cacheTtlMs = 0;
        int before = failing.maintenanceReads.get();
        c2.forTeam(9L, S, Set.of()).state("MAINTENANCE_DAY", TUE);
        c2.forTeam(9L, S, Set.of()).state("MAINTENANCE_DAY", TUE);
        assertThat(failing.maintenanceReads.get()).as("önbellek kapalı").isEqualTo(before + 2);
    }

    @Test
    @DisplayName("bakım kaynağı bilinmiyor (pencere ya da oluşum tavanı aşıldı, between null) → U, asla N")
    void maintenanceUnknownWhenCapped() {
        FakeSources src = new FakeSources() {
            @Override
            public Occurrences maintenance(long teamId) {
                maintenanceReads.incrementAndGet();
                return (from, to) -> null;
            }
        };
        OnCallRoutineConditions.LazyFacts f = lazy(src, Set.of());
        assertThat(f.state("MAINTENANCE_DAY", TUE)).isEqualTo("U");
        assertThat(f.state("AFTER_MAINTENANCE", WED)).isEqualTo("U");
    }

    @Test
    @DisplayName("geçmiş tek seferlik görev: günü düzenleme penceresinden eski olan etkin / bölüm sınırına sayılmaz; toplam sınır sayar")
    void spentOnceTasksDoNotFillLimits() {
        LocalDate today = LocalDate.parse("2026-12-24");
        String spent = today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS + 1L).toString();
        String edge = today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS).toString();
        List<Object> full = new ArrayList<>();
        for (int i = 0; i < OnCallRoutineTemplate.MAX_TASKS_PER_SECTION; i++) full.add(task("d" + i));
        List<Object> withSpent = new ArrayList<>(full);
        for (int i = 0; i < 5; i++) withSpent.add(task("o" + i, "frequency", "ONCE", "once_date", spent));
        Map<String, Object> raw = Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", withSpent)));
        Template t = OnCallRoutineTemplate.parseStrict(raw, today);
        assertThat(t.sections().get(0).tasks()).hasSize(OnCallRoutineTemplate.MAX_TASKS_PER_SECTION + 5);
        // bugünsüz katı okuma her görevi sayar (eski davranış)
        assertThatThrownBy(() -> OnCallRoutineTemplate.parseStrict(raw))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.tasks"));
        // penceredeki (değiştirilebilir) tek seferlik görev sayılır
        List<Object> withEdge = new ArrayList<>(full);
        withEdge.add(task("oe", "frequency", "ONCE", "once_date", edge));
        assertThatThrownBy(() -> OnCallRoutineTemplate.parseStrict(
                Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", withEdge))), today))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.tasks"))
                .hasMessageContaining(String.valueOf(OnCallRoutineCodes.EDIT_WINDOW_DAYS));
        // esnek okuma katının kabul ettiğini düşürmez
        Template back = OnCallRoutineTemplate.readStored(OnCallRoutineTemplate.toJson(t)).template();
        assertThat(back.sections().get(0).tasks()).hasSize(OnCallRoutineTemplate.MAX_TASKS_PER_SECTION + 5);

        // etkin sınır: 200 etkin + geçmiş tek seferlik etkin görevler kabul
        List<Object> secs = new ArrayList<>();
        int n = 0;
        int[] sizes = {70, 70, OnCallRoutineTemplate.MAX_ACTIVE_TASKS - 140};
        for (int sIdx = 0; sIdx < sizes.length; sIdx++) {
            List<Object> tasks = new ArrayList<>();
            for (int i = 0; i < sizes[sIdx]; i++) tasks.add(task("a" + (n++)));
            if (sIdx == sizes.length - 1) tasks.add(task("os", "frequency", "ONCE", "once_date", spent));
            secs.add(Map.of("id", "s" + sIdx, "title", "B" + sIdx, "tasks", tasks));
        }
        Template active = OnCallRoutineTemplate.parseStrict(Map.of("sections", secs), today);
        assertThat(active.activeCount()).isEqualTo(OnCallRoutineTemplate.MAX_ACTIVE_TASKS + 1);
        assertThatThrownBy(() -> OnCallRoutineTemplate.parseStrict(Map.of("sections", secs)))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template"));
        assertThat(OnCallRoutineTemplate.readStored(OnCallRoutineTemplate.toJson(active)).template().activeCount())
                .isEqualTo(OnCallRoutineTemplate.MAX_ACTIVE_TASKS + 1);
    }
}
