package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.noc.NocType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Göreve bağlı izleme (N-B, 2026-12-25): katı / esnek okuma ve kanonik biçim. */
class OnCallRoutineMonitorRefTest {

    private static final String P = "template.s1.t1.";

    private static Map<String, Object> task(Object monitor) {
        Map<String, Object> m = new HashMap<>();
        if (monitor != null) m.put("monitor", monitor);
        return m;
    }

    private static Map<String, Object> mon(Object type, Object id, Object auto) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (type != null) m.put("type", type);
        if (id != null) m.put("id", id);
        if (auto != null) m.put("auto_complete", auto);
        return m;
    }

    private static String fieldOf(Throwable t) {
        assertThat(t).isInstanceOf(FieldValidationException.class);
        return ((FieldValidationException) t).getFields().keySet().iterator().next();
    }

    @Test
    void typesFollowNocTypeOrder() {
        List<String> expected = new ArrayList<>();
        for (NocType t : NocType.values()) expected.add(t.name().toLowerCase(Locale.ROOT));
        assertThat(OnCallRoutineMonitorRef.TYPES).isEqualTo(expected).hasSize(12)
                .contains("ssl", "dbquery", "heartbeat", "http", "port", "dns");
        assertThat(OnCallRoutineMonitorRef.NO_AUTO_COMPLETE_TYPES).containsExactly("ssl");
    }

    @Test
    void everyTypeParsesWithEveryIdForm() {
        for (String type : OnCallRoutineMonitorRef.TYPES) {
            for (Object id : List.of(5, 5L, 5.0d, "5", " 5 ")) {
                OnCallRoutineMonitorRef.Ref r = OnCallRoutineMonitorRef.parse(task(mon(type, id, null)), P, true, false);
                assertThat(r).as(type + " / " + id).isNotNull();
                assertThat(r.type()).isEqualTo(type);
                assertThat(r.id()).isEqualTo(5L);
                assertThat(r.autoComplete()).isFalse();
                assertThat(r.nocType().name().toLowerCase(Locale.ROOT)).isEqualTo(type);
            }
        }
        // tür büyük harf / boşluklu da okunur
        assertThat(OnCallRoutineMonitorRef.parse(task(mon(" HTTP ", 3, null)), P, true, false).type()).isEqualTo("http");
    }

    @Test
    void absentOrEmptyIsNoLink() {
        assertThat(OnCallRoutineMonitorRef.parse(task(null), P, true, false)).isNull();
        assertThat(OnCallRoutineMonitorRef.parse(task(Map.of()), P, true, false)).isNull();
    }

    @Test
    void strictFieldErrors() {
        assertThat(fieldOf(catchIt(() -> OnCallRoutineMonitorRef.parse(task("http:5"), P, true, false))))
                .isEqualTo(P + "monitor");
        assertThat(fieldOf(catchIt(() -> OnCallRoutineMonitorRef.parse(task(mon("smtp", 5, null)), P, true, false))))
                .isEqualTo(P + "monitor.type");
        assertThat(fieldOf(catchIt(() -> OnCallRoutineMonitorRef.parse(task(mon(null, 5, null)), P, true, false))))
                .isEqualTo(P + "monitor.type");
        for (Object badId : List.of(0, -3, 1.5d, "x", "", "1234567890123456789")) {
            assertThat(fieldOf(catchIt(() -> OnCallRoutineMonitorRef.parse(task(mon("http", badId, null)), P, true, false))))
                    .as(String.valueOf(badId)).isEqualTo(P + "monitor.id");
        }
        assertThat(fieldOf(catchIt(() -> OnCallRoutineMonitorRef.parse(task(mon("http", null, null)), P, true, false))))
                .isEqualTo(P + "monitor.id");
        assertThat(fieldOf(catchIt(() -> OnCallRoutineMonitorRef.parse(task(mon("http", 5, "yes")), P, true, false))))
                .isEqualTo(P + "monitor.auto_complete");
        // sertifika kaydı otomatik tamamlanamaz
        assertThat(fieldOf(catchIt(() -> OnCallRoutineMonitorRef.parse(task(mon("ssl", 5, true)), P, true, false))))
                .isEqualTo(P + "monitor.auto_complete");
        // insan tiki isteyen görev otomatik tamamlanamaz
        assertThat(fieldOf(catchIt(() -> OnCallRoutineMonitorRef.parse(task(mon("http", 5, true)), P, true, true))))
                .isEqualTo(P + "monitor.auto_complete");
    }

    @Test
    void lenientDropsBrokenLinksAndBlockedAuto() {
        assertThat(OnCallRoutineMonitorRef.parse(task("http:5"), P, false, false)).isNull();
        assertThat(OnCallRoutineMonitorRef.parse(task(mon("smtp", 5, null)), P, false, false)).isNull();
        assertThat(OnCallRoutineMonitorRef.parse(task(mon("http", 0, null)), P, false, false)).isNull();
        OnCallRoutineMonitorRef.Ref ssl = OnCallRoutineMonitorRef.parse(task(mon("ssl", 5, true)), P, false, false);
        assertThat(ssl).isNotNull();
        assertThat(ssl.autoComplete()).isFalse();
        OnCallRoutineMonitorRef.Ref blocked = OnCallRoutineMonitorRef.parse(task(mon("http", 5, true)), P, false, true);
        assertThat(blocked.autoComplete()).isFalse();
        OnCallRoutineMonitorRef.Ref junk = OnCallRoutineMonitorRef.parse(task(mon("http", 5, "yes")), P, false, false);
        assertThat(junk.autoComplete()).isFalse();
        OnCallRoutineMonitorRef.Ref ok = OnCallRoutineMonitorRef.parse(task(mon("heartbeat", 9, true)), P, false, false);
        assertThat(ok.autoComplete()).isTrue();
    }

    @Test
    void wireIsCanonical() {
        Map<String, Object> m = new LinkedHashMap<>();
        OnCallRoutineMonitorRef.putWire(m, null);
        assertThat(m).isEmpty();
        OnCallRoutineMonitorRef.putWire(m, new OnCallRoutineMonitorRef.Ref("http", 5, false));
        assertThat(m.get("monitor")).isEqualTo(Map.of("type", "http", "id", 5L));
        OnCallRoutineMonitorRef.putWire(m, new OnCallRoutineMonitorRef.Ref("dbquery", 7, true));
        assertThat(m.get("monitor")).isEqualTo(Map.of("type", "dbquery", "id", 7L, "auto_complete", true));
    }

    @Test
    void sameMonitorIgnoresAutoFlag() {
        OnCallRoutineMonitorRef.Ref a = new OnCallRoutineMonitorRef.Ref("http", 5, false);
        assertThat(a.sameMonitor(new OnCallRoutineMonitorRef.Ref("http", 5, true))).isTrue();
        assertThat(a.sameMonitor(new OnCallRoutineMonitorRef.Ref("keyword", 5, false))).isFalse();
        assertThat(a.sameMonitor(new OnCallRoutineMonitorRef.Ref("http", 6, false))).isFalse();
        assertThat(a.sameMonitor(null)).isFalse();
    }

    @Test
    void templateStrictParseCarriesTheLink() {
        Map<String, Object> t1 = OnCallRoutineTemplateTest.task("t1", "Web sitesi");
        t1.put("monitor", Map.of("type", "http", "id", 12, "auto_complete", true));
        Map<String, Object> t2 = OnCallRoutineTemplateTest.task("t2", "Kayıtsız");
        Map<String, Object> root = OnCallRoutineTemplateTest.tpl(List.of(OnCallRoutineTemplateTest.section("s1", "Sabah",
                List.of(t1, t2))));
        OnCallRoutineTemplate.Template parsed = OnCallRoutineTemplate.parseStrict(root);
        String canon = OnCallRoutineTemplate.toJson(parsed);
        assertThat(canon).contains("\"monitor\":{\"type\":\"http\",\"id\":12,\"auto_complete\":true}");
        // bağsız görevde anahtar yok
        assertThat(canon.indexOf("\"monitor\"")).isEqualTo(canon.lastIndexOf("\"monitor\""));
        assertThat(parsed.sections().get(0).tasks().get(1).monitor()).isNull();
        // esnek okuma aynı bağı geri verir
        OnCallRoutineTemplate.Read back = OnCallRoutineTemplate.readStored(canon);
        assertThat(back.unreadable()).isFalse();
        assertThat(OnCallRoutineTemplate.toJson(back.template())).isEqualTo(canon);
    }

    @Test
    void templateStrictRejectsAutoOnEvidenceTask() {
        Map<String, Object> t1 = OnCallRoutineTemplateTest.task("t1", "Yedek");
        t1.put("evidence", "note");
        t1.put("monitor", Map.of("type", "http", "id", 12, "auto_complete", true));
        Map<String, Object> root = OnCallRoutineTemplateTest.one(t1);
        assertThat(fieldOf(catchIt(() -> OnCallRoutineTemplate.parseStrict(root))))
                .isEqualTo("template.s1.t1.monitor.auto_complete");
        t1.put("monitor", Map.of("type", "http", "id", 12));
        assertThat(OnCallRoutineTemplate.parseStrict(OnCallRoutineTemplateTest.one(t1)).sections().get(0).tasks().get(0)
                .monitor()).isNotNull();
    }

    private static Throwable catchIt(Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            return t;
        }
        throw new AssertionError("hata bekleniyordu");
    }
}
