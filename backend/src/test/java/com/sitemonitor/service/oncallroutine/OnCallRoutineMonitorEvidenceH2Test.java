package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedForbiddenException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.noc.NocMonitorDirectory;
import com.sitemonitor.service.noc.NocType;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Row;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Perms;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TickInput;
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

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.A;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.TEAM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * N-B (2026-12-25) — göreve bağlı izleme kanıtı, tik anı sinyalleri ve isteğe bağlı otomatik tamamlama. GERÇEK SQL (H2,
 * PostgreSQL kipi): kanıt kilit altında yazılır, tamamlanmış gün korunur, otomatik tamamlama iki pod'da bir kez ve insan
 * durumunu asla ezmez.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineMonitorEvidenceH2Test {

    static final LocalDate THU = LocalDate.parse("2026-11-26");
    static final String K = "2026-11-26";

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;

    OnCallRoutineTestRig rig;
    OnCallRoutineService svc;

    @BeforeEach
    void setUp() {
        rig = new OnCallRoutineTestRig(jdbc, txm);
        rig.clean();
        svc = rig.svc;
    }

    @AfterEach
    void tearDown() {
        rig.clean();
    }

    static String codeOf(Throwable e) {
        if (e instanceof CodedConflictException c) return c.getCode();
        if (e instanceof CodedNotFoundException n) return n.getCode();
        if (e instanceof CodedForbiddenException f) return f.getCode();
        if (e instanceof FieldValidationException f) return f.getFields().keySet().iterator().next();
        return e.getClass().getSimpleName();
    }

    static Map<String, Object> task(String id, String title, Map<String, Object> extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", title);
        m.putAll(extra);
        return m;
    }

    /** hb: nabız izlemesine bağlı, otomatik tamamlamalı; px: HTTP bağlı (elle); sig: sinyalli; plain: düz. */
    static Map<String, Object> monitorTemplate() {
        return Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", List.of(
                task("hb", "Gece yedeği bitti mi", Map.of("monitor",
                        Map.of("type", "heartbeat", "id", 5, "auto_complete", true))),
                task("px", "Portal açılıyor mu", Map.of("monitor", Map.of("type", "http", "id", 9))),
                task("sig", "Açık alarmlara bak", Map.of("signals", List.of("open_alerts"))),
                task("plain", "Düz görev", Map.of())))));
    }

    TeamCtx configured() {
        rig.saveTemplate(monitorTemplate());
        return rig.ctx();
    }

    Row item(String taskId) {
        return rig.store.item(TEAM, "DAY", K, taskId);
    }

    static String evidenceOf(Row r) {
        return r == null || r.ex() == null ? null : r.ex().evidenceJson();
    }

    static String signalsOf(Row r) {
        return r == null || r.ex() == null ? null : r.ex().signalsJson();
    }

    static Map<String, Object> evidence(String status) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("monitor_type", "heartbeat");
        ev.put("monitor_id", 5L);
        ev.put("checked_at", "2026-11-26T06:20:00Z");
        ev.put("status", status);
        ev.put("summary", "Son başarılı sinyal 06:20");
        return ev;
    }

    void markDay(String status) {
        jdbc.update("UPDATE oncall_routine_days SET status = ? WHERE team_id = ? AND routine_day = ?", status, TEAM, K);
    }

    OnCallRoutineService secondPod() {
        OnCallRoutineService other = new OnCallRoutineService(rig.store, rig.teams, rig.users, txm);
        other.shareStore = rig.shares;
        other.assignedMemoMs = 0;
        other.clock = svc.clock;
        return other;
    }

    // ── kanıt ───────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("kanıt: kilit altında yazılır, kişinin adı + anı eklenir, 'auto' bayrağı elle kanıtta YOK, tek olay")
    void attachEvidenceWritesUnderLock() {
        TeamCtx c = configured();
        Map<String, Object> ev = evidence("up");
        ev.put("auto", true); // istemciden gelse bile elle kanıtta yazılmaz

        assertThat(svc.attachEvidence(c, THU, "px", "DAY", K, ev, A)).isTrue();

        Row r = item("px");
        Map<String, Object> stored = OnCallRoutineEvidence.read(evidenceOf(r));
        assertThat(stored).containsEntry("status", "up").containsEntry("by_name", "Kişi A")
                .containsKey("at").doesNotContainKey("auto");
        assertThat(r.state()).isEqualTo("PENDING"); // kanıt görevi işaretlemez
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_EVIDENCE)).isEqualTo(1);

        // ikinci kanıt öncekinin yerine geçer; sürüm ARTMAZ (açık bir tiki ITEM_CHANGED ile bozmaz)
        int version = r.version();
        assertThat(svc.attachEvidence(c, THU, "px", "DAY", K, evidence("down"), A)).isTrue();
        Row again = item("px");
        assertThat(OnCallRoutineEvidence.read(evidenceOf(again))).containsEntry("status", "down");
        assertThat(again.version()).isEqualTo(version);
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_EVIDENCE)).isEqualTo(2);
    }

    @Test
    @DisplayName("kanıt: tamamlanmış günün günlük görevine yazılmaz; önceki kanıt ve tik korunur")
    void completedDayKeepsEvidence() {
        TeamCtx c = configured();
        svc.attachEvidence(c, THU, "px", "DAY", K, evidence("up"), A);
        svc.applyState(c, THU, "px", "DAY", K, "DONE", null, null, A, true);
        String before = evidenceOf(item("px"));
        markDay("COMPLETED");

        assertThatThrownBy(() -> svc.checkEvidenceWritable(c, THU, "px", "DAY", K))
                .extracting(OnCallRoutineMonitorEvidenceH2Test::codeOf).isEqualTo("DAY_COMPLETED");
        assertThatThrownBy(() -> svc.attachEvidence(c, THU, "px", "DAY", K, evidence("down"), A))
                .extracting(OnCallRoutineMonitorEvidenceH2Test::codeOf).isEqualTo("DAY_COMPLETED");

        Row r = item("px");
        assertThat(evidenceOf(r)).isEqualTo(before);
        assertThat(r.state()).isEqualTo("DONE");
    }

    @Test
    @DisplayName("kanıt: planlanmamış görev reddedilir")
    void unknownTaskRefused() {
        TeamCtx c = configured();
        assertThatThrownBy(() -> svc.checkEvidenceWritable(c, THU, "nope", "DAY", K))
                .isInstanceOf(RuntimeException.class);
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_EVIDENCE)).isZero();
    }

    // ── tik anı sinyalleri ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("tik anı sinyalleri: 'yapıldı' ile yazılır, geri alma / atlama temizler; bilinmeyen 0 sayılmaz")
    void signalsAtTick() {
        TeamCtx c = configured();
        String snap = OnCallRoutineEvidence.signalsSnapshot(List.of("open_alerts"), null);
        assertThat(snap).contains("unknown").doesNotContain("\"value\":0");

        svc.applyState(c, THU, "sig", "DAY", K, "DONE", null, null, A, true,
                new TickInput(null, false, null, false, snap));
        assertThat(signalsOf(item("sig"))).isEqualTo(snap);

        svc.applyState(c, THU, "sig", "DAY", K, "PENDING", null, null, A, true);
        assertThat(signalsOf(item("sig"))).isNull();

        svc.applyState(c, THU, "sig", "DAY", K, "SKIPPED", null, "Bugün gerek yok", A, true,
                new TickInput(null, false, null, false, snap));
        assertThat(signalsOf(item("sig"))).as("yalnız 'yapıldı' sinyal yazar").isNull();
    }

    @Test
    @DisplayName("tik anı sinyalleri: N-B öncesi 4 bağımsız değişkenli TickInput sinyal yazmaz")
    void legacyTickInputWritesNoSignals() {
        TeamCtx c = configured();
        svc.applyState(c, THU, "plain", "DAY", K, "DONE", null, null, A, true, new TickInput(null, false, null, false));
        assertThat(signalsOf(item("plain"))).isNull();
    }

    // ── otomatik tamamlama ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("otomatik tamamlama: bekleyen görevi 'SiteMonitor (otomatik)' adına işaretler, kanıt auto:true, tek olay")
    void autoCompleteMarksDone() {
        TeamCtx c = configured();
        assertThat(svc.autoComplete(c, THU, "hb", "DAY", K, evidence("up"))).isTrue();

        Row r = item("hb");
        assertThat(r.state()).isEqualTo("DONE");
        assertThat(r.stateById()).isNull();
        assertThat(r.stateByName()).isEqualTo(OnCallRoutineService.AUTO_ACTOR_NAME);
        assertThat(OnCallRoutineEvidence.read(evidenceOf(r))).containsEntry("auto", true)
                .containsEntry("by_name", OnCallRoutineService.AUTO_ACTOR_NAME).containsEntry("status", "up");
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_AUTO_DONE)).isEqualTo(1);

        // satır başına bir kez — ikinci çağrı yazmaz
        assertThat(svc.autoComplete(c, THU, "hb", "DAY", K, evidence("up"))).isFalse();
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_AUTO_DONE)).isEqualTo(1);
    }

    @Test
    @DisplayName("otomatik tamamlama: iki pod ardışık / eşzamanlı — tam bir kez")
    void autoCompleteOnceAcrossTwoPods() throws Exception {
        TeamCtx c = configured();
        OnCallRoutineService other = secondPod();

        assertThat(svc.autoComplete(c, THU, "hb", "DAY", K, evidence("up"))).isTrue();
        assertThat(other.autoComplete(other.ctx(TEAM), THU, "hb", "DAY", K, evidence("up"))).isFalse();
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_AUTO_DONE)).isEqualTo(1);

        // eşzamanlı yarış: temiz başlangıç (satır yok) — iki pod aynı anda
        rig.clean();
        TeamCtx c2 = configured();
        OnCallRoutineService pod2 = secondPod();
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Boolean>> jobs = List.of(
                    () -> { start.await(5, TimeUnit.SECONDS); return svc.autoComplete(c2, THU, "hb", "DAY", K, evidence("up")); },
                    () -> { start.await(5, TimeUnit.SECONDS); return pod2.autoComplete(pod2.ctx(TEAM), THU, "hb", "DAY", K, evidence("up")); });
            List<Future<Boolean>> fs = new ArrayList<>();
            for (Callable<Boolean> j : jobs) fs.add(pool.submit(j));
            start.countDown();
            for (Future<Boolean> f : fs) {
                try {
                    if (Boolean.TRUE.equals(f.get(30, TimeUnit.SECONDS))) wins.incrementAndGet();
                } catch (java.util.concurrent.ExecutionException e) {
                    // kilit çatışması kaybeden tarafta hata olabilir — kazanan yine tektir
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(wins.get()).isEqualTo(1);
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_AUTO_DONE)).isEqualTo(1);
        assertThat(item("hb").state()).isEqualTo("DONE");
    }

    @Test
    @DisplayName("otomatik tamamlama: insanın durumunu asla ezmez (yapıldı, atlandı, geri alındı, tamamlanmış gün)")
    void neverOverridesHumanState() {
        TeamCtx c = configured();

        svc.applyState(c, THU, "hb", "DAY", K, "DONE", null, null, A, true);
        assertThat(svc.autoComplete(c, THU, "hb", "DAY", K, evidence("up"))).isFalse();
        assertThat(item("hb").stateByName()).isEqualTo("Kişi A");

        svc.applyState(c, THU, "hb", "DAY", K, "PENDING", null, null, A, true);
        assertThat(item("hb").stateAt()).as("geri alındı — kişi dokundu").isNotNull();
        assertThat(svc.autoComplete(c, THU, "hb", "DAY", K, evidence("up"))).isFalse();
        assertThat(item("hb").state()).isEqualTo("PENDING");

        svc.applyState(c, THU, "px", "DAY", K, "SKIPPED", null, "Bugün bakım var", A, true);
        assertThat(svc.autoComplete(c, THU, "px", "DAY", K, evidence("up"))).isFalse();
        assertThat(item("px").state()).isEqualTo("SKIPPED");

        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_AUTO_DONE)).isZero();
    }

    @Test
    @DisplayName("otomatik tamamlama: tamamlanmış / kapanmış günde işaretlemez")
    void neverOnClosedDay() {
        TeamCtx c = configured();
        svc.attachEvidence(c, THU, "px", "DAY", K, evidence("up"), A); // gün satırını oluşturur
        markDay("COMPLETED");
        assertThat(svc.autoComplete(c, THU, "hb", "DAY", K, evidence("up"))).isFalse();
        markDay("INCOMPLETE");
        assertThat(svc.autoComplete(c, THU, "hb", "DAY", K, evidence("up"))).isFalse();
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_AUTO_DONE)).isZero();
    }

    // ── otomatik tamamlama işi (rutin işinin içinde) ─────────────────────────────────────────────────────────────────

    OnCallRoutineAutoComplete job(OnCallRoutineService s, NocMonitorDirectory.Row row, Map<String, Object> healthy) {
        OnCallRoutineAutoComplete j = new OnCallRoutineAutoComplete(s, rig.store);
        OnCallRoutineProblemLinks links = mock(OnCallRoutineProblemLinks.class);
        when(links.monitorRows(anyMap(), any())).thenReturn(row == null ? List.of() : List.of(row));
        OnCallRoutineMonitorEvidence ev = mock(OnCallRoutineMonitorEvidence.class);
        when(ev.healthyIn(any(), any(), any(), any())).thenReturn(healthy);
        j.links = links;
        j.evidence = ev;
        return j;
    }

    static NocMonitorDirectory.Row heartbeatRow(Long teamId) {
        return new NocMonitorDirectory.Row(NocType.HEARTBEAT, 5L, "Gece yedeği", null, teamId, null, true, false, null, false);
    }

    void autoSetting(boolean on) {
        svc.saveSettings(TEAM, rig.store.team(TEAM).settingsVersion(), Map.of("auto_complete", on), A);
    }

    @Test
    @DisplayName("iş: ayar KAPALI (varsayılan) → hiç değerlendirmez, dizin okunmaz")
    void jobOffByDefault() {
        configured();
        OnCallRoutineAutoComplete j = job(svc, heartbeatRow(TEAM), evidence("up"));
        assertThat(OnCallRoutineAutoComplete.teamGate(rig.ctx())).isFalse();
        assertThat(j.run(List.of(rig.ctx()), Instant.parse("2026-11-26T06:30:00Z"), () -> false, new int[] {100})).isZero();
        verify(j.links, never()).monitorRows(anyMap(), any());
        assertThat(item("hb")).isNull();
    }

    @Test
    @DisplayName("iş: ayar açık + sağlıklı sonuç → bir kez; iki pod'un işi aynı turda yine tek işaret")
    void jobCompletesOnceAcrossPods() {
        configured();
        autoSetting(true);
        TeamCtx c = rig.ctx();
        assertThat(OnCallRoutineAutoComplete.teamGate(c)).isTrue();
        Instant now = Instant.parse("2026-11-26T06:30:00Z");

        OnCallRoutineAutoComplete j1 = job(svc, heartbeatRow(TEAM), evidence("up"));
        OnCallRoutineService other = secondPod();
        OnCallRoutineAutoComplete j2 = job(other, heartbeatRow(TEAM), evidence("up"));

        int done = j1.run(List.of(c), now, () -> false, new int[] {100})
                + j2.run(List.of(other.ctx(TEAM)), now, () -> false, new int[] {100});
        assertThat(done).isEqualTo(1);
        assertThat(item("hb").state()).isEqualTo("DONE");
        assertThat(item("px")).as("otomatik tamamlama seçilmemiş görev dokunulmaz").isNull();
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_AUTO_DONE)).isEqualTo(1);
    }

    @Test
    @DisplayName("iş: sağlıklı sonuç yoksa ya da izleme başka takımınsa işaretlemez")
    void jobNeedsHealthyOwnMonitor() {
        configured();
        autoSetting(true);
        Instant now = Instant.parse("2026-11-26T06:30:00Z");

        OnCallRoutineAutoComplete noHealth = job(svc, heartbeatRow(TEAM), null);
        assertThat(noHealth.run(List.of(rig.ctx()), now, () -> false, new int[] {100})).isZero();

        OnCallRoutineAutoComplete foreign = job(svc, heartbeatRow(99L), evidence("up"));
        assertThat(foreign.run(List.of(rig.ctx()), now, () -> false, new int[] {100})).isZero();
        verify(foreign.evidence, never()).healthyIn(any(), any(), any(), any());

        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ITEM_AUTO_DONE)).isZero();
    }

    @Test
    @DisplayName("iş: bütçe biterse ve kapanışta durur")
    void jobBudgetAndStopping() {
        configured();
        autoSetting(true);
        Instant now = Instant.parse("2026-11-26T06:30:00Z");
        OnCallRoutineAutoComplete j = job(svc, heartbeatRow(TEAM), evidence("up"));
        assertThat(j.run(List.of(rig.ctx()), now, () -> true, new int[] {100})).isZero();
        assertThat(j.run(List.of(rig.ctx()), now, () -> false, new int[] {0})).isZero();
        assertThat(item("hb")).isNull();
    }

    // ── şablon kaydında bağ doğrulaması ─────────────────────────────────────────────────────────────────────────────

    OnCallRoutineProblemLinks directory(Collection<NocMonitorDirectory.Row> rows, NocType failing) {
        OnCallRoutineProblemLinks links = mock(OnCallRoutineProblemLinks.class);
        when(links.monitorRows(anyMap(), any())).thenAnswer(inv -> {
            if (failing != null) {
                @SuppressWarnings("unchecked") Set<NocType> failed = (Set<NocType>) inv.getArgument(1);
                failed.add(failing);
            }
            return List.copyOf(rows);
        });
        return links;
    }

    static NocMonitorDirectory.Row httpRow(Long teamId) {
        return new NocMonitorDirectory.Row(NocType.HTTP, 9L, "Portal", "https://portal.example.com/", teamId, null, true,
                false, null, false);
    }

    @Test
    @DisplayName("şablon kaydı: takımın izlemesi kabul, başka takımınki ve okunamayan dizin alan adlı 400")
    void templateMonitorRefsChecked() {
        svc.problemLinks = directory(List.of(heartbeatRow(TEAM), httpRow(TEAM)), null);
        rig.saveTemplate(monitorTemplate());
        assertThat(rig.ctx().template()).isNotNull();

        // değişmeyen bağ yeniden denetlenmez (dizin artık boş dönse de kayıt geçer)
        svc.problemLinks = directory(List.of(), null);
        rig.saveTemplate(monitorTemplate());

        Map<String, Object> moved = Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", List.of(
                task("hb", "Gece yedeği bitti mi", Map.of("monitor", Map.of("type", "heartbeat", "id", 6)))))));
        svc.problemLinks = directory(List.of(new NocMonitorDirectory.Row(NocType.HEARTBEAT, 6L, "Başka", null, 99L, null,
                true, false, null, false)), null);
        assertThatThrownBy(() -> rig.saveTemplate(moved)).extracting(OnCallRoutineMonitorEvidenceH2Test::codeOf)
                .isEqualTo("template.s1.hb.monitor");

        svc.problemLinks = directory(List.of(), NocType.HEARTBEAT);
        assertThatThrownBy(() -> rig.saveTemplate(moved)).extracting(OnCallRoutineMonitorEvidenceH2Test::codeOf)
                .isEqualTo("template.s1.hb.monitor");

        // UG takımı olarak sahip olunan izleme de takımındır
        svc.problemLinks = directory(List.of(new NocMonitorDirectory.Row(NocType.HEARTBEAT, 6L, "UG", null, 99L, TEAM,
                true, false, null, false)), null);
        rig.saveTemplate(moved);
    }

    @Test
    @DisplayName("şablon kaydı: kaydeden izlemeyi göremiyorsa (viewer) alan adlı 400")
    void templateMonitorRefsNeedVisibility() {
        svc.problemLinks = directory(List.of(httpRow(TEAM)), null);
        Map<String, Object> tpl = Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", List.of(
                task("px", "Portal açılıyor mu", Map.of("monitor", Map.of("type", "http", "id", 9)))))));
        OnCallRoutineProblemLinks.Viewer blind = new OnCallRoutineProblemLinks.Viewer() {
            @Override public boolean monitor(Long teamId, Long ugTeamId) { return false; }
            @Override public boolean alert(Set<Long> owners) { return false; }
        };
        Integer v = rig.store.team(TEAM) == null ? 0 : rig.store.team(TEAM).templateVersion();
        assertThatThrownBy(() -> svc.saveTemplate(TEAM, v, tpl, "EDITOR", A, blind))
                .extracting(OnCallRoutineMonitorEvidenceH2Test::codeOf).isEqualTo("template.s1.px.monitor");
    }

    @Test
    @DisplayName("gün sayfası: bağ ve kanıt telde; dizin yoksa izleme 'unavailable', kontrol düğmesi yok")
    void daySheetWire() {
        TeamCtx c = configured();
        svc.attachEvidence(c, THU, "px", "DAY", K, evidence("up"), A);
        Perms p = new Perms(true, true, false, true, A.id(), (a, b) -> false);
        @SuppressWarnings("unchecked")
        Map<String, Object> w = (Map<String, Object>) svc.afterWrite(c, p, THU, "DAY", K, "px").get("item");
        assertThat(w).containsKey("monitor");
        @SuppressWarnings("unchecked") Map<String, Object> mon = (Map<String, Object>) w.get("monitor");
        assertThat(mon).containsEntry("type", "http").containsEntry("unavailable", true);
        assertThat(w.get("can_check")).isEqualTo(false);
    }
}
