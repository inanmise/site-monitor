package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Section;
import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Task;
import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Template;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Örnek nöbet rutini şablonu (2026-11-26): kullanıcı "Örnek şablonu yükle" deyince editöre gelen ve sonra AYNEN kaydedilen
 * şablon. Bu yüzden katı ayrıştırıcıdan (kayıt yolu) ve boyut sınırından geçmesi şart — geçmezse örneği yükleyen kullanıcı
 * kaydedemez. Ayrıca her çağrı taze, kalıba uyan, tekil kimlik üretmeli ve hiç bağlantı taşımamalı.
 */
class OnCallRoutineSampleTemplateTest {

    @ParameterizedTest
    @ValueSource(strings = {"tr", "en"})
    void passesTheStrictParserAndRoundTrips(String lang) {
        Template t = OnCallRoutineSampleTemplate.build(lang);
        Map<String, Object> wire = OnCallRoutineTemplate.toWire(t);

        Template parsed = OnCallRoutineTemplate.parseStrict(wire);

        // Kayıt yolu örneği değiştirmeden saklar (kanonik JSON birebir).
        assertThat(OnCallRoutineTemplate.toJson(parsed)).isEqualTo(OnCallRoutineTemplate.toJson(t));
        assertThat(parsed.taskCount()).isEqualTo(t.taskCount());
        assertThat(parsed.activeCount()).isEqualTo(t.activeCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"tr", "en"})
    void fitsEveryLimit(String lang) {
        Template t = OnCallRoutineSampleTemplate.build(lang);
        byte[] json = OnCallRoutineTemplate.toJson(t).getBytes(StandardCharsets.UTF_8);

        assertThatCode(() -> OnCallRoutineTemplate.checkSize(json.length)).doesNotThrowAnyException();
        assertThat(json.length).isLessThan(OnCallRoutineTemplate.MAX_JSON_BYTES);
        assertThat(t.sections()).isNotEmpty().hasSizeLessThanOrEqualTo(OnCallRoutineTemplate.MAX_SECTIONS);
        assertThat(t.taskCount()).isLessThanOrEqualTo(OnCallRoutineTemplate.MAX_TASKS);
        assertThat(t.activeCount()).isLessThanOrEqualTo(OnCallRoutineTemplate.MAX_ACTIVE_TASKS);

        for (Section s : t.sections()) {
            assertThat(s.title()).isNotBlank().hasSizeLessThanOrEqualTo(OnCallRoutineTemplate.MAX_SECTION_TITLE);
            assertThat(s.tasks()).isNotEmpty().hasSizeLessThanOrEqualTo(OnCallRoutineTemplate.MAX_TASKS_PER_SECTION);
            for (Task k : s.tasks()) {
                assertThat(k.title()).isNotBlank().hasSizeLessThanOrEqualTo(OnCallRoutineTemplate.MAX_TITLE);
                assertThat(k.signals()).hasSizeLessThanOrEqualTo(OnCallRoutineTemplate.MAX_SIGNALS_PER_TASK);
                assertThat(OnCallRoutineSignals.KEYS).containsAll(k.signals());
                // Örnek şablonda HİÇ bağlantı yok (sunucu adı, örnek adres bile).
                assertThat(k.links()).as("görev %s bağlantı taşımaz", k.title()).isEmpty();
                assertThat(k.contactUserIds()).isEmpty();
                assertThat(k.active()).isTrue();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"tr", "en"})
    void idsMatchThePatternAndAreUnique(String lang) {
        List<String> ids = idsOf(OnCallRoutineSampleTemplate.build(lang));

        assertThat(ids).allSatisfy(id -> assertThat(OnCallRoutineTemplate.ID.matcher(id).matches())
                .as("kimlik kalıbı: %s", id).isTrue());
        assertThat(new HashSet<>(ids)).hasSameSizeAs(ids);
    }

    @Test
    void everyBuildGivesFreshIds() {
        // Silinmiş bir görevin kimliği yeniden kullanılmasın: iki çağrı ortak kimlik paylaşmaz.
        Set<String> first = new HashSet<>(idsOf(OnCallRoutineSampleTemplate.build("tr")));
        List<String> second = idsOf(OnCallRoutineSampleTemplate.build("tr"));

        assertThat(second).doesNotContainAnyElementsOf(first);
    }

    @Test
    void languagesHaveTheSameShapeButOwnTitles() {
        Template tr = OnCallRoutineSampleTemplate.build("tr");
        Template en = OnCallRoutineSampleTemplate.build("EN");
        Template other = OnCallRoutineSampleTemplate.build("de");

        assertThat(en.sections()).hasSameSizeAs(tr.sections());
        assertThat(en.taskCount()).isEqualTo(tr.taskCount());
        assertThat(en.sections().get(0).title()).isEqualTo("Start of day");
        assertThat(tr.sections().get(0).title()).isEqualTo("Gün başlangıcı");
        // Bilinmeyen dil Türkçe örneği verir.
        assertThat(other.sections().get(0).title()).isEqualTo("Gün başlangıcı");
        // Sıklıklar dil bağımsız: haftalık / aylık görevler aynı yerde.
        for (int i = 0; i < tr.sections().size(); i++) {
            List<Task> a = tr.sections().get(i).tasks();
            List<Task> b = en.sections().get(i).tasks();
            assertThat(b).hasSameSizeAs(a);
            for (int j = 0; j < a.size(); j++) {
                assertThat(b.get(j).frequency()).isEqualTo(a.get(j).frequency());
                assertThat(b.get(j).weekday()).isEqualTo(a.get(j).weekday());
                assertThat(b.get(j).monthlyRule()).isEqualTo(a.get(j).monthlyRule());
                assertThat(b.get(j).signals()).isEqualTo(a.get(j).signals());
                assertThat(b.get(j).title()).isNotEqualTo(a.get(j).title());
            }
        }
    }

    private static List<String> idsOf(Template t) {
        List<String> ids = new ArrayList<>();
        for (Section s : t.sections()) {
            ids.add(s.id());
            for (Task k : s.tasks()) ids.add(k.id());
        }
        return ids;
    }
}
