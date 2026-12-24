package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.oncallroutine.OnCallRoutineConditions.AlertDays;
import com.sitemonitor.service.oncallroutine.OnCallRoutineConditions.Occurrences;
import com.sitemonitor.service.oncallroutine.OnCallRoutineConditions.Sources;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.CloseResult;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Perms;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.DayRow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.A;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.MON_0900;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.TEAM;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.THU_0930;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Esnek görevler (2026-12-24, N-A) — GERÇEK SQL (H2, PostgreSQL kipi): tek seferlik görev günü denetimi (kayıtta), yalnız
 * kendi gününde gelmesi ve kapanışı; koşul kararlarının gün satırına yazılması, kapanışta kesinleşmesi, girdiler sonradan
 * değişince sayfa / kapanış / istatistiğin aynı kalması; okunamayan koşulun zorunlu ve kaçırılmış sayılmaması.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineFlexibleTasksH2Test {

    static final LocalDate MON = LocalDate.parse("2026-11-23");
    static final LocalDate TUE = LocalDate.parse("2026-11-24");
    static final LocalDate WED = LocalDate.parse("2026-11-25");
    static final LocalDate THU = LocalDate.parse("2026-11-26");
    static final LocalDate FRI = LocalDate.parse("2026-11-27");
    static final Instant TUE_1000 = Instant.parse("2026-11-24T07:00:00Z");
    static final Instant FRI_1000 = Instant.parse("2026-11-27T07:00:00Z");
    static final Instant MON2_0900 = Instant.parse("2026-11-30T06:00:00Z");
    static final Perms WORKER = new Perms(true, true, false, true, 10L, (a, b) -> false);

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;

    OnCallRoutineTestRig rig;
    OnCallRoutineService svc;
    OnCallRoutineStore store;
    OnCallRoutineConditions conditions;
    final FakeSources src = new FakeSources();

    /** Değiştirilebilir koşul kaynakları (her {@code rig.ctx()} yeni tembel girdi kurar — değişiklik görünür). */
    static final class FakeSources implements Sources {
        volatile Set<LocalDate> alertDays = Set.of();
        volatile boolean alertsFail;
        volatile List<Instant[]> occ = new ArrayList<>();
        volatile boolean maintenanceFail;
        /** Bir veritabanı işlemi açıkken yapılan kaynak okumaları (inceleme 2026-12-24 #1: hep 0 olmalı). */
        final AtomicInteger inTxCalls = new AtomicInteger();
        final AtomicInteger maintenanceReads = new AtomicInteger();

        private void noteTx() {
            if (TransactionSynchronizationManager.isActualTransactionActive()) inTxCalls.incrementAndGet();
        }

        @Override
        public boolean holidaysKnown() {
            noteTx();
            return true;
        }

        @Override
        public AlertDays criticalAlertDays(long teamId, LocalDate from, LocalDate toExclusive) {
            noteTx();
            if (alertsFail) throw new IllegalStateException("db");
            return new AlertDays(alertDays, null);
        }

        @Override
        public Occurrences maintenance(long teamId) {
            noteTx();
            maintenanceReads.incrementAndGet();
            if (maintenanceFail) throw new IllegalStateException("db");
            List<Instant[]> snap = List.copyOf(occ);
            return (from, to) -> snap.stream().filter(o -> o[0].isBefore(to) && o[1].isAfter(from)).toList();
        }
    }

    @BeforeEach
    void setUp() {
        rig = new OnCallRoutineTestRig(jdbc, txm);
        rig.clean();
        svc = rig.svc;
        store = rig.store;
        conditions = new OnCallRoutineConditions();
        conditions.sources = src;
        // testler kaynakları aynı saniyede değiştirir; paylaşılan önbellek ayrı testte açılır
        conditions.cacheTtlMs = 0;
        svc.conditions = conditions;
    }

    @AfterEach
    void tearDown() {
        rig.clean();
        assertThat(src.inTxCalls.get()).as("koşul kaynağı bir veritabanı işleminin içinde okunmadı").isZero();
    }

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

    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Object>> itemsOf(Object node) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        collect(node, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    static void collect(Object node, Map<String, Map<String, Object>> out) {
        if (node instanceof Map<?, ?> m) {
            if (m.get("task_id") instanceof String id && m.containsKey("state")) out.putIfAbsent(id, (Map<String, Object>) m);
            for (Object v : m.values()) collect(v, out);
        } else if (node instanceof List<?> l) {
            for (Object v : l) collect(v, out);
        }
    }

    static Instant at(LocalDate d, int h) {
        return OnCallRoutineCalendar.at(d, LocalTime.of(h, 0));
    }

    // ── Tek seferlik görev ───────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("tek seferlik görev günü kayıtta denetlenir: boş / geçmiş / 366 günden ileri / iş günü değil → alan hatası; değişmeyen geçmiş görev kalır")
    void onceDateIsValidatedOnSave() {
        rig.at(THU_0930);
        assertThatThrownBy(() -> rig.saveTemplate(tpl(task("d1"), task("o1", "frequency", "ONCE", "once_date", "2026-11-25"))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.o1.once_date"))
                .hasMessageContaining("geçmiş");
        assertThatThrownBy(() -> rig.saveTemplate(tpl(task("d1"), task("o1", "frequency", "ONCE", "once_date", "2026-11-28"))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.o1.once_date"))
                .hasMessageContaining("iş günü");
        assertThatThrownBy(() -> rig.saveTemplate(tpl(task("d1"), task("o1", "frequency", "ONCE", "once_date",
                THU.plusDays(OnCallRoutineCodes.ONCE_MAX_AHEAD_DAYS + 1).toString()))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.o1.once_date"));
        assertThat(rig.count("oncall_routine_template_versions")).as("hiçbiri kaydedilmedi").isZero();

        // bugün geçerli
        rig.saveTemplate(tpl(task("d1"), task("o1", "frequency", "ONCE", "once_date", "2026-11-26")));
        // bir hafta sonra: o1 geçmişte kaldı ama değişmediği için şablonun başka bir değişikliği kaydedilebilir
        rig.at(Instant.parse("2026-12-03T07:00:00Z"));
        rig.saveTemplate(tpl(task("d1"), task("d2"), task("o1", "frequency", "ONCE", "once_date", "2026-11-26")));
        assertThat(rig.ctx().template().find("d2")).isNotNull();
        // günü DEĞİŞTİRİLEN geçmiş tek seferlik görev denetlenir
        assertThatThrownBy(() -> rig.saveTemplate(tpl(task("d1"), task("d2"), task("o1", "frequency", "ONCE",
                "once_date", "2026-11-27"))))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.o1.once_date"));
    }

    @Test
    @DisplayName("tek seferlik görev yalnız kendi gününün sayfasında zorunlu; yapılmazsa o gün kaçırılmış, başka gün hiç yazılmaz")
    void onceTaskOnlyOnItsDay() {
        rig.at(MON_0900);
        rig.saveTemplate(tpl(task("d1"), task("o1", "frequency", "ONCE", "once_date", "2026-11-27")));
        rig.at(THU_0930);
        Map<String, Map<String, Object>> thu = itemsOf(svc.day(rig.ctx(), WORKER, THU));
        assertThat(thu).containsKey("d1").doesNotContainKey("o1");
        rig.at(FRI_1000);
        Map<String, Map<String, Object>> fri = itemsOf(svc.day(rig.ctx(), WORKER, FRI));
        assertThat(fri.get("o1")).containsEntry("required", true).containsEntry("once_date", "2026-11-27")
                .containsEntry("frequency", "ONCE");
        svc.applyState(rig.ctx(), FRI, "d1", "DAY", "2026-11-27", "DONE", null, null, A, true);

        rig.at(MON2_0900);
        TeamCtx c = rig.ctx();
        assertThat(svc.closeDayResult(c, FRI)).isEqualTo(CloseResult.CLOSED);
        DayRow row = store.day(TEAM, "2026-11-27");
        assertThat(row.status()).isEqualTo("INCOMPLETE");
        assertThat(store.item(TEAM, "DAY", "2026-11-27", "o1").state()).isEqualTo("MISSED");
        // Perşembe kapanışında o1 yok (yalnız d1 → MISSED)
        assertThat(svc.closeDayResult(c, THU)).isEqualTo(CloseResult.CLOSED);
        assertThat(store.itemsOfPeriod(TEAM, "DAY", "2026-11-26")).extracting(OnCallRoutinePlan.Row::taskId)
                .containsExactly("d1");
    }

    // ── Koşullu görev ────────────────────────────────────────────────────────────────────────────

    static Map<String, Object> conditionalTemplate() {
        return tpl(task("d1"),
                task("ca", "condition", "AFTER_CRITICAL_ALERT"),
                task("cm", "condition", "MAINTENANCE_DAY"),
                task("cp", "condition", "AFTER_MAINTENANCE"));
    }

    @Test
    @DisplayName("koşul kararları gün satırına yazılır; girdiler sonradan değişince sayfa, kapanış ve istatistik aynı kalır")
    void snapshotKeepsDecisionsAfterInputsChange() {
        rig.at(MON_0900);
        rig.saveTemplate(conditionalTemplate());
        src.alertDays = Set.of(MON);                                          // Pazartesi kritik alarm → Salı Y
        src.occ = List.<Instant[]>of(new Instant[] {at(TUE, 14), at(TUE, 15)});          // Salı bakım → bakım günü Y

        rig.at(TUE_1000);
        Map<String, Map<String, Object>> tue = itemsOf(svc.day(rig.ctx(), WORKER, TUE));
        assertThat(tue.get("ca")).containsEntry("required", true).containsEntry("condition_state", "Y");
        assertThat(tue.get("cm")).containsEntry("required", true).containsEntry("condition_state", "Y");
        assertThat(tue).as("önceki iş gününden beri bakım yok → koşul tutmadı").doesNotContainKey("cp");
        svc.applyState(rig.ctx(), TUE, "d1", "DAY", "2026-11-24", "DONE", null, null, A, true);
        Map<String, String> snap = OnCallRoutineConditionSnapshot.parse(store.day(TEAM, "2026-11-24").conditionsJson());
        assertThat(snap).containsEntry("AFTER_CRITICAL_ALERT", "Y").containsEntry("MAINTENANCE_DAY", "Y")
                .containsEntry("AFTER_MAINTENANCE", "N");

        // girdiler değişti: alarm sınıfı değişti, bakım silindi, ama Salı için önceki iş günü bakımı var gibi görünüyor
        src.alertDays = Set.of();
        src.occ = List.<Instant[]>of(new Instant[] {at(MON, 20), at(MON, 21)});
        Map<String, Map<String, Object>> again = itemsOf(svc.day(rig.ctx(), WORKER, TUE));
        assertThat(again.keySet()).containsExactlyInAnyOrderElementsOf(tue.keySet());
        assertThat(again.get("ca")).containsEntry("required", true);

        OnCallRoutineStatsService stats = new OnCallRoutineStatsService(svc, store);
        rig.at(THU_0930);
        TeamCtx c = rig.ctx();
        assertThat(svc.closeDayResult(c, TUE)).isEqualTo(CloseResult.CLOSED);
        DayRow closed = store.day(TEAM, "2026-11-24");
        assertThat(closed.status()).isEqualTo("INCOMPLETE");
        assertThat(closed.requiredCount()).isEqualTo(3);
        assertThat(store.item(TEAM, "DAY", "2026-11-24", "ca").state()).isEqualTo("MISSED");
        assertThat(store.item(TEAM, "DAY", "2026-11-24", "cm").state()).isEqualTo("MISSED");
        assertThat(store.item(TEAM, "DAY", "2026-11-24", "cp")).as("kapanış koşulu tutmayan görevi yazmaz").isNull();
        Map<String, Object> before = stats.stats(c, MON, WED);

        src.alertDays = Set.of(MON, TUE, WED);
        src.occ = List.<Instant[]>of(new Instant[] {at(TUE, 1), at(WED, 23)});
        TeamCtx c2 = rig.ctx();
        assertThat(stats.stats(c2, MON, WED)).isEqualTo(before);
        Map<String, Map<String, Object>> frozen = itemsOf(svc.day(c2, WORKER, TUE));
        assertThat(frozen.keySet()).containsExactlyInAnyOrder("d1", "ca", "cm");
        assertThat(frozen.get("ca")).containsEntry("state", "MISSED");
    }

    @Test
    @DisplayName("bakım günü gün sürerken yalnız EVET olarak kalıcılaşır: öğleden sonra eklenen bakım görevi aynı gün getirir")
    void maintenanceDayAddedLaterTheSameDay() {
        rig.at(MON_0900);
        rig.saveTemplate(conditionalTemplate());
        rig.at(TUE_1000);
        svc.applyState(rig.ctx(), TUE, "d1", "DAY", "2026-11-24", "DONE", null, null, A, true);
        assertThat(OnCallRoutineConditionSnapshot.parse(store.day(TEAM, "2026-11-24").conditionsJson()))
                .doesNotContainKey("MAINTENANCE_DAY");
        assertThat(itemsOf(svc.day(rig.ctx(), WORKER, TUE))).doesNotContainKey("cm");
        src.occ = List.<Instant[]>of(new Instant[] {at(TUE, 16), at(TUE, 17)});
        assertThat(itemsOf(svc.day(rig.ctx(), WORKER, TUE)).get("cm")).containsEntry("required", true);
        svc.applyState(rig.ctx(), TUE, "cm", "DAY", "2026-11-24", "DONE", null, null, A, true);
        assertThat(OnCallRoutineConditionSnapshot.parse(store.day(TEAM, "2026-11-24").conditionsJson()))
                .containsEntry("MAINTENANCE_DAY", "Y");
    }

    @Test
    @DisplayName("okunamayan koşul: görev gösterilir ama zorunlu değil; kapanış kaçırılmış yazmaz, gün tamamlanır, U kesinleşir")
    void unknownConditionIsNotRequiredNorMissed() {
        rig.at(MON_0900);
        rig.saveTemplate(tpl(task("d1"), task("ca", "condition", "AFTER_CRITICAL_ALERT")));
        src.alertsFail = true;
        rig.at(TUE_1000);
        Map<String, Map<String, Object>> tue = itemsOf(svc.day(rig.ctx(), WORKER, TUE));
        assertThat(tue.get("ca")).containsEntry("required", false).containsEntry("condition_state", "U");
        svc.applyState(rig.ctx(), TUE, "d1", "DAY", "2026-11-24", "DONE", null, null, A, true);
        assertThat(store.day(TEAM, "2026-11-24").conditionsJson()).as("gün sürerken U yazılmaz").isNull();

        rig.at(THU_0930);
        assertThat(svc.closeDayResult(rig.ctx(), TUE)).isEqualTo(CloseResult.CLOSED);
        DayRow row = store.day(TEAM, "2026-11-24");
        assertThat(row.status()).isEqualTo("COMPLETED");
        assertThat(row.requiredCount()).isEqualTo(1);
        assertThat(OnCallRoutineConditionSnapshot.parse(row.conditionsJson())).containsEntry("AFTER_CRITICAL_ALERT", "U");
        assertThat(store.itemsOfPeriod(TEAM, "DAY", "2026-11-24")).extracting(OnCallRoutinePlan.Row::state)
                .doesNotContain("MISSED");
        // kaynak sonra okunur olsa da donmuş gün değişmez
        src.alertsFail = false;
        src.alertDays = Set.of(MON);
        Map<String, Map<String, Object>> after = itemsOf(svc.day(rig.ctx(), WORKER, TUE));
        if (after.get("ca") != null) assertThat(after.get("ca")).containsEntry("required", false);
        assertThat(store.day(TEAM, "2026-11-24").status()).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("açık kalan günde koşulsuz U satırı sonra kapanışta EVET çıkarsa zorunlu sayılır; tutmayan koşullu satır kaçırılmaz")
    void closeSettlesRequiredFlags() {
        rig.at(MON_0900);
        rig.saveTemplate(tpl(task("d1"), task("ca", "condition", "AFTER_CRITICAL_ALERT")));
        src.alertsFail = true;
        rig.at(TUE_1000);
        // koşul okunamazken görev notla maddeleşir (zorunsuz satır)
        svc.saveItemNote(rig.ctx(), TUE, "ca", "DAY", "2026-11-24", "Bakılacak", 0, A);
        assertThat(store.item(TEAM, "DAY", "2026-11-24", "ca").required()).isFalse();
        src.alertsFail = false;
        src.alertDays = Set.of(MON);
        rig.at(THU_0930);
        assertThat(svc.closeDayResult(rig.ctx(), TUE)).isEqualTo(CloseResult.CLOSED);
        assertThat(store.item(TEAM, "DAY", "2026-11-24", "ca").required()).isTrue();
        assertThat(store.item(TEAM, "DAY", "2026-11-24", "ca").state()).isEqualTo("MISSED");
        assertThat(store.day(TEAM, "2026-11-24").requiredCount()).isEqualTo(2);

        // Çarşamba: koşul okunamazken satır açıldı; kapanışta koşul TUTMADI (Salı kritik alarm yok) → kaçırılmış değil, zorunlu değil
        src.alertsFail = true;
        rig.at(Instant.parse("2026-11-25T07:00:00Z"));
        svc.saveItemNote(rig.ctx(), WED, "ca", "DAY", "2026-11-25", "Bakılacak", 0, A);
        src.alertsFail = false;
        src.alertDays = Set.of(MON);
        rig.at(THU_0930);
        assertThat(svc.closeDayResult(rig.ctx(), WED)).isEqualTo(CloseResult.CLOSED);
        OnCallRoutinePlan.Row wedRow = store.item(TEAM, "DAY", "2026-11-25", "ca");
        assertThat(wedRow.state()).isEqualTo("PENDING");
        assertThat(wedRow.required()).isFalse();
        assertThat(store.item(TEAM, "DAY", "2026-11-25", "d1").state()).isEqualTo("MISSED");
        assertThat(store.day(TEAM, "2026-11-25").requiredCount()).isEqualTo(1);
        assertThat(OnCallRoutineConditionSnapshot.parse(store.day(TEAM, "2026-11-25").conditionsJson()))
                .containsEntry("AFTER_CRITICAL_ALERT", "N");
    }

    @Test
    @DisplayName("yalnız koşullu görevli şablon: koşul tutmayan geçmiş gün satır açmaz (NOTHING_DUE)")
    void onlyConditionalNothingDue() {
        rig.at(MON_0900);
        rig.saveTemplate(tpl(task("ca", "condition", "AFTER_CRITICAL_ALERT")));
        rig.at(THU_0930);
        assertThat(svc.closeDayResult(rig.ctx(), TUE)).isEqualTo(CloseResult.NOTHING_DUE);
        assertThat(store.day(TEAM, "2026-11-24")).isNull();
        src.alertDays = Set.of(TUE);
        assertThat(svc.closeDayResult(rig.ctx(), WED)).isEqualTo(CloseResult.CLOSED);
        assertThat(store.day(TEAM, "2026-11-25").status()).isEqualTo("MISSED");
        Map<String, String> snap = new HashMap<>(OnCallRoutineConditionSnapshot.parse(store.day(TEAM, "2026-11-25").conditionsJson()));
        assertThat(snap).containsEntry("AFTER_CRITICAL_ALERT", "Y");
    }

    // ── İnceleme 2026-12-24 ──────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("tamamlama koşulları kesinleştirir (finalize): gün içinde bile N ve okunamayan U yazılır; işlem içinde kaynak okunmaz")
    void completeDayFinalizesConditions() {
        rig.at(MON_0900);
        rig.saveTemplate(tpl(task("d1"), task("cm", "condition", "MAINTENANCE_DAY"), task("ca", "condition", "AFTER_CRITICAL_ALERT")));
        src.alertsFail = true;
        rig.at(TUE_1000);
        svc.applyState(rig.ctx(), TUE, "d1", "DAY", "2026-11-24", "DONE", null, null, A, true);
        assertThat(OnCallRoutineConditionSnapshot.parse(store.day(TEAM, "2026-11-24").conditionsJson()))
                .as("gün sürerken N / U yazılmaz").isEmpty();
        int v = store.day(TEAM, "2026-11-24").version();
        OnCallRoutineService.Completion done = svc.completeDay(rig.ctx(), TUE, v, null, null, A);
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(OnCallRoutineConditionSnapshot.parse(store.day(TEAM, "2026-11-24").conditionsJson()))
                .containsEntry("MAINTENANCE_DAY", "N").containsEntry("AFTER_CRITICAL_ALERT", "U");
        // kaynak sonradan değişse de tamamlanmış gün aynı kalır
        src.alertsFail = false;
        src.alertDays = Set.of(MON);
        src.occ = List.<Instant[]>of(new Instant[] {at(TUE, 14), at(TUE, 15)});
        Map<String, Map<String, Object>> after = itemsOf(svc.day(rig.ctx(), WORKER, TUE));
        assertThat(after).doesNotContainKey("cm");
        assertThat(after.get("ca")).containsEntry("required", false);
    }

    @Test
    @DisplayName("paylaşılan önbellek: aynı gün iki sayfa açılışı tek bakım okuması yapar")
    void sharedCacheOneSourceRead() {
        conditions.cacheTtlMs = OnCallRoutineConditions.CACHE_TTL_MS;
        rig.at(MON_0900);
        rig.saveTemplate(tpl(task("d1"), task("cm", "condition", "MAINTENANCE_DAY")));
        src.occ = List.<Instant[]>of(new Instant[] {at(TUE, 14), at(TUE, 15)});
        rig.at(TUE_1000);
        int before = src.maintenanceReads.get();
        assertThat(itemsOf(svc.day(rig.ctx(), WORKER, TUE)).get("cm")).containsEntry("required", true);
        int afterFirst = src.maintenanceReads.get();
        assertThat(afterFirst).isGreaterThan(before);
        assertThat(store.day(TEAM, "2026-11-24")).as("gün satırı yok — karar görüntüden değil önbellekten gelmeli").isNull();
        assertThat(itemsOf(svc.day(rig.ctx(), WORKER, TUE)).get("cm")).containsEntry("required", true);
        assertThat(src.maintenanceReads.get()).as("ikinci açılış kaynağı yeniden okumaz").isEqualTo(afterFirst);
    }

    @Test
    @DisplayName("geçmiş tek seferlik görev bölüm / etkin sınırına sayılmaz (günü düzenleme penceresinden eskiyse); penceredeyse sayılır")
    void spentOnceTaskDoesNotFillSectionLimit() {
        rig.at(MON_0900);
        List<Object> base = new ArrayList<>();
        for (int i = 0; i < OnCallRoutineTemplate.MAX_TASKS_PER_SECTION - 1; i++) base.add(task("d" + i));
        List<Object> first = new ArrayList<>(base);
        first.add(task("o1", "frequency", "ONCE", "once_date", "2026-11-23"));
        rig.saveTemplate(Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", first))));

        List<Object> grown = new ArrayList<>(first);
        grown.add(task("dx"));
        Map<String, Object> grownTpl = Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", grown)));
        // 7 gün sonra (Pazartesi 30 Kasım): 23 Kasım hâlâ pencerede → sayılır → bölüm sınırı
        rig.at(MON2_0900);
        assertThatThrownBy(() -> rig.saveTemplate(grownTpl))
                .satisfies(e -> assertThat(fieldOf(e)).isEqualTo("template.s1.tasks"));
        // 9 gün sonra (2 Aralık): pencere dışı → sayılmaz → kayıt geçer
        rig.at(Instant.parse("2026-12-02T07:00:00Z"));
        rig.saveTemplate(grownTpl);
        assertThat(rig.ctx().template().sections().get(0).tasks()).hasSize(OnCallRoutineTemplate.MAX_TASKS_PER_SECTION + 1);
    }

    @Test
    @DisplayName("tatil takvimi okunamıyorsa tek seferlik görev günü engellenmez; yanıt uyarı taşır (sessizce kabul edilmez)")
    void unknownHolidayCalendarWarns() {
        com.sitemonitor.service.dbquery.HolidayCalendarService hol =
                org.mockito.Mockito.mock(com.sitemonitor.service.dbquery.HolidayCalendarService.class);
        org.mockito.Mockito.when(hol.known()).thenReturn(false);
        org.mockito.Mockito.when(hol.days()).thenReturn(Set.of());
        svc.holidays = hol;
        rig.at(MON_0900);
        OnCallRoutineService.SaveResult r = rig.saveTemplate(tpl(task("d1"), task("o1", "frequency", "ONCE", "once_date", "2026-11-25")));
        assertThat(r.changed()).isTrue();
        assertThat(r.data().get("warnings")).isEqualTo(List.of(Map.of("code", OnCallRoutineCodes.WARN_ONCE_HOLIDAY_UNCHECKED,
                "field", "template.s1.o1.once_date")));
        // değişmeyen görev yeniden denetlenmez → uyarı yok
        OnCallRoutineService.SaveResult again = rig.saveTemplate(tpl(task("d1"), task("d2"),
                task("o1", "frequency", "ONCE", "once_date", "2026-11-25")));
        assertThat(again.data()).doesNotContainKey("warnings");
        // takvim okunuyorsa uyarı yok
        org.mockito.Mockito.when(hol.known()).thenReturn(true);
        OnCallRoutineService.SaveResult known = rig.saveTemplate(tpl(task("d1"), task("d2"),
                task("o1", "frequency", "ONCE", "once_date", "2026-11-26")));
        assertThat(known.data()).doesNotContainKey("warnings");
    }
}
