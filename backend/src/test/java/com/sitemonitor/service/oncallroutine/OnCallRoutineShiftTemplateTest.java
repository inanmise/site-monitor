package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Template;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTemplateTest.fieldOf;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTemplateTest.section;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTemplateTest.task;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTemplateTest.tpl;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Nöbet rutini vardiyaları (2026-12-24, N-C): şablonda 0–4 vardiya; çakışma yasak, aralık serbest, yalnız SON vardiya gece
 * yarısını geçebilir ve ertesi günün ilk vardiyasına taşmaz; görev vardiyası yalnız günlük / tek seferlik görevde; varsayılan
 * sorumlu pozitif tam sayı. Kayıt KATI (alan adlı hata), okuma ESNEK (bozuk vardiya düşer). Vardiyasız şablonun kanonik JSON'u
 * N-C öncesiyle birebir aynıdır.
 */
class OnCallRoutineShiftTemplateTest {

    static Map<String, Object> shift(String id, String name, String start, String end) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("start", start);
        m.put("end", end);
        return m;
    }

    static Map<String, Object> withShifts(List<Map<String, Object>> shifts, List<Map<String, Object>> tasks) {
        Map<String, Object> root = tpl(List.of(section("s1", "Kontroller", tasks)));
        root.put("shifts", shifts);
        return root;
    }

    static Map<String, Object> withShifts(List<Map<String, Object>> shifts) {
        return withShifts(shifts, List.of(task("t1", "Kuyruklar")));
    }

    static Template strict(Map<String, Object> root) {
        return OnCallRoutineTemplate.parseStrict(root);
    }

    static String strictField(Map<String, Object> root) {
        try {
            strict(root);
        } catch (FieldValidationException e) {
            return fieldOf(e);
        }
        throw new AssertionError("hata bekleniyordu");
    }

    static Template lenient(Map<String, Object> root) throws Exception {
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(root);
        OnCallRoutineTemplate.Read r = OnCallRoutineTemplate.readStored(json);
        assertThat(r.unreadable()).isFalse();
        return r.template();
    }

    @Test
    @DisplayName("vardiyasız şablon: kanonik JSON'da 'shifts' anahtarı yok (N-C öncesi birebir)")
    void noShiftsIsByteIdentical() {
        Template t = strict(tpl(List.of(section("s1", "Kontroller", List.of(task("t1", "Kuyruklar"))))));
        assertThat(t.shifts()).isEmpty();
        String json = OnCallRoutineTemplate.toJson(t);
        assertThat(json).doesNotContain("shifts").doesNotContain("shift_id").doesNotContain("assignee_user_id");
    }

    @Test
    @DisplayName("geçerli vardiyalar sıralanır, aralık serbest, son vardiya gece yarısını geçebilir; gidiş-dönüş eşit")
    void validShiftsSortedAndRoundTrip() {
        Map<String, Object> d1 = task("d1", "Sabah kontrolü");
        d1.put("shift_id", "sabah");
        Map<String, Object> d2 = task("d2", "Gece kontrolü");
        d2.put("shift_id", "gece");
        d2.put("assignee_user_id", 21);
        Map<String, Object> root = withShifts(List.of(
                shift("gece", "Gece", "22:00", "06:00"),
                shift("sabah", "Sabah", "08:00", "16:00"),
                shift("aksam", "Akşam", "16:30", "21:00")), List.of(d1, d2));
        Template t = strict(root);
        assertThat(t.shifts()).extracting(OnCallRoutineTemplate.Shift::id).containsExactly("sabah", "aksam", "gece");
        assertThat(t.shift("gece").crossesMidnight()).isTrue();
        assertThat(t.shift("sabah").crossesMidnight()).isFalse();
        assertThat(t.find("d1").task().shiftId()).isEqualTo("sabah");
        assertThat(t.find("d2").task().assigneeUserId()).isEqualTo(21L);
        String json = OnCallRoutineTemplate.toJson(t);
        Template again = strict(OnCallRoutineTemplate.toWire(t));
        assertThat(OnCallRoutineTemplate.toJson(again)).isEqualTo(json);
        assertThat(json).contains("\"shift_id\":\"sabah\"").contains("\"assignee_user_id\":21");
    }

    @Test
    @DisplayName("çakışan vardiya → alan template.shifts.<id>.start")
    void overlapRejected() {
        String f = strictField(withShifts(List.of(
                shift("sabah", "Sabah", "08:00", "16:00"),
                shift("aksam", "Akşam", "15:00", "22:00"))));
        assertThat(f).isEqualTo("template.shifts.aksam.start");
    }

    @Test
    @DisplayName("bitişik vardiyalar (16:00 bitiş, 16:00 başlangıç) çakışma sayılmaz")
    void touchingIsAllowed() {
        Template t = strict(withShifts(List.of(
                shift("sabah", "Sabah", "08:00", "16:00"),
                shift("aksam", "Akşam", "16:00", "00:00"))));
        assertThat(t.shifts()).hasSize(2);
        assertThat(t.shift("aksam").crossesMidnight()).isTrue();
    }

    @Test
    @DisplayName("son olmayan vardiya gece yarısını geçemez → .end")
    void nonLastMidnightRejected() {
        String f = strictField(withShifts(List.of(
                shift("gece", "Gece", "20:00", "02:00"),
                shift("ikinci", "İkinci", "21:00", "23:00"))));
        assertThat(f).isEqualTo("template.shifts.gece.end");
    }

    @Test
    @DisplayName("gece yarısını geçen son vardiya ertesi günün ilk vardiyasına taşamaz → .end")
    void midnightOverlapsFirstRejected() {
        String f = strictField(withShifts(List.of(
                shift("sabah", "Sabah", "08:00", "16:00"),
                shift("gece", "Gece", "16:00", "09:00"))));
        assertThat(f).isEqualTo("template.shifts.gece.end");
        // ilk vardiyanın başlangıcına kadar ulaşabilir
        assertThat(strict(withShifts(List.of(
                shift("sabah", "Sabah", "08:00", "16:00"),
                shift("gece", "Gece", "16:00", "08:00")))).shifts()).hasSize(2);
    }

    @Test
    @DisplayName("tek vardiya gece yarısını geçebilir; başlangıç = bitiş reddedilir")
    void singleAndEqualTimes() {
        assertThat(strict(withShifts(List.of(shift("gece", "Gece", "22:00", "06:00")))).shifts()).hasSize(1);
        assertThat(strictField(withShifts(List.of(shift("sabah", "Sabah", "08:00", "08:00")))))
                .isEqualTo("template.shifts.sabah.end");
    }

    @Test
    @DisplayName("5 vardiya, bozuk kimlik, yinelenen kimlik, ad uzunluğu, eksik saat → alan adlı hata")
    void limitsAndFormat() {
        List<Map<String, Object>> five = new ArrayList<>();
        for (int i = 0; i < 5; i++) five.add(shift("v" + i, "V" + i, String.format("%02d:00", i * 2), String.format("%02d:00", i * 2 + 1)));
        assertThat(strictField(withShifts(five))).isEqualTo("template.shifts");
        assertThat(strictField(withShifts(List.of(shift("Bad Id!", "Sabah", "08:00", "16:00"))))).isEqualTo("template.shifts");
        assertThat(strictField(withShifts(List.of(shift("a", "A", "08:00", "10:00"), shift("a", "B", "11:00", "12:00")))))
                .isEqualTo("template.shifts");
        assertThat(strictField(withShifts(List.of(shift("a", "", "08:00", "10:00"))))).isEqualTo("template.shifts.a.name");
        assertThat(strictField(withShifts(List.of(shift("a", "x".repeat(41), "08:00", "10:00"))))).isEqualTo("template.shifts.a.name");
        assertThat(strictField(withShifts(List.of(shift("a", "A", null, "10:00"))))).isEqualTo("template.shifts.a.start");
        assertThat(strictField(withShifts(List.of(shift("a", "A", "08:00", "25:00"))))).startsWith("template.shifts.a.");
        // 40 karakter sınırda kabul
        assertThat(strict(withShifts(List.of(shift("a", "x".repeat(40), "08:00", "10:00")))).shifts()).hasSize(1);
        // bozuk liste
        Map<String, Object> broken = tpl(List.of(section("s1", "Kontroller", List.of(task("t1", "K")))));
        broken.put("shifts", "x");
        assertThat(strictField(broken)).isEqualTo("template.shifts");
    }

    @Test
    @DisplayName("görev vardiyası: haftalık görevde reddedilir, şablonda olmayan vardiya reddedilir, tek seferlik görevde kabul")
    void taskShiftRules() {
        Map<String, Object> w = task("w1", "Haftalık");
        w.put("frequency", "WEEKLY");
        w.put("shift_id", "sabah");
        assertThat(strictField(withShifts(List.of(shift("sabah", "Sabah", "08:00", "16:00")), List.of(w))))
                .isEqualTo("template.s1.w1.shift_id");
        Map<String, Object> d = task("d1", "Günlük");
        d.put("shift_id", "yok");
        assertThat(strictField(withShifts(List.of(shift("sabah", "Sabah", "08:00", "16:00")), List.of(d))))
                .isEqualTo("template.s1.d1.shift_id");
        // vardiyasız şablonda vardiyalı görev de reddedilir
        Map<String, Object> d2 = task("d2", "Günlük");
        d2.put("shift_id", "sabah");
        assertThat(strictField(tpl(List.of(section("s1", "K", List.of(d2)))))).isEqualTo("template.s1.d2.shift_id");
        // boş vardiya = bütün gün
        Map<String, Object> d3 = task("d3", "Günlük");
        d3.put("shift_id", "");
        assertThat(strict(withShifts(List.of(shift("sabah", "Sabah", "08:00", "16:00")), List.of(d3))).find("d3").task().shiftId()).isNull();
    }

    @Test
    @DisplayName("varsayılan sorumlu: pozitif tam sayı; metin, ondalık, sıfır, negatif reddedilir")
    void assigneeRules() {
        for (Object bad : new Object[]{"21", 1.5, 0, -3}) {
            Map<String, Object> d = task("d1", "Günlük");
            d.put("assignee_user_id", bad);
            assertThat(strictField(tpl(List.of(section("s1", "K", List.of(d))))))
                    .as("değer %s", bad).isEqualTo("template.s1.d1.assignee_user_id");
        }
        Map<String, Object> ok = task("d1", "Günlük");
        ok.put("assignee_user_id", 7);
        assertThat(strict(tpl(List.of(section("s1", "K", List.of(ok))))).find("d1").task().assigneeUserId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("esnek okuma: çakışan / gece yarısı kuralını bozan vardiya düşer, bozuk görev vardiyası bütün güne döner, asla fırlatmaz")
    void lenientDropsBadShifts() throws Exception {
        Map<String, Object> d = task("d1", "Günlük");
        d.put("shift_id", "aksam");
        Map<String, Object> d2 = task("d2", "Günlük");
        d2.put("assignee_user_id", "bozuk");
        Map<String, Object> root = withShifts(List.of(
                shift("sabah", "Sabah", "08:00", "16:00"),
                shift("aksam", "Akşam", "15:00", "22:00"),
                shift("gece", "Gece", "23:00", "09:00")), List.of(d, d2));
        Template t = lenient(root);
        assertThat(t.shifts()).extracting(OnCallRoutineTemplate.Shift::id).containsExactly("sabah");
        assertThat(t.find("d1").task().shiftId()).isNull();
        assertThat(t.find("d2").task().assigneeUserId()).isNull();
    }
}
