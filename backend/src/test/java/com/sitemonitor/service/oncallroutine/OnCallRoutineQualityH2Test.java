package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedForbiddenException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Actor;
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

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.A;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.B;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.TEAM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Paket A (2026-12-11) — ölçüm, kanıt, adımlar, sistem doğrulaması, dört göz. GERÇEK SQL (H2, PostgreSQL kipi).
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineQualityH2Test {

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

    /** m: ölçüm (zorunlu, 0–100); n: not kanıtı; i: görsel kanıtı; s: adımlı; v: doğrulamalı; f: dört göz; plain: düz. */
    static Map<String, Object> qualityTemplate() {
        return Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", List.of(
                task("m", "Disk doluluğu", Map.of("measure", Map.of("type", "percent", "unit", "%", "min", 0, "max", 80,
                        "required", true))),
                task("n", "Not kanıtlı", Map.of("evidence", "note")),
                task("i", "Görsel kanıtlı", Map.of("evidence", "image")),
                task("s", "Adımlı", Map.of("instructions", "**Önce** konsolu açın.", "steps", List.of(
                        Map.of("id", "a1", "text", "Konsolu aç"), Map.of("id", "a2", "text", "Kuyruğu oku")))),
                task("v", "Açık alarm yok", Map.of("verify", Map.of("signal", "open_alerts", "op", "eq", "value", 0))),
                task("f", "Dört göz", Map.of("four_eyes", true)),
                task("plain", "Düz görev", Map.of())))));
    }

    TeamCtx configured() {
        rig.saveTemplate(qualityTemplate());
        return rig.ctx();
    }

    static TickInput measure(Object v) {
        return new TickInput(v, false, null, false);
    }

    Perms member(Long me) {
        return new Perms(true, true, false, true, me, (a, b) -> false);
    }

    @Test
    @DisplayName("şablon: kalite alanları kanonik saklanır, kalite tanımsız görev eski biçimle birebir")
    void templateCanonical() {
        configured();
        Map<String, Object> tpl = OnCallRoutineTemplate.toWire(rig.ctx().template());
        String json = OnCallRoutineTemplate.JSON.writeValueAsString(tpl);
        assertThat(json).contains("\"measure\":{\"type\":\"percent\",\"unit\":\"%\",\"min\":0,\"max\":80,\"required\":true}");
        assertThat(json).contains("\"four_eyes\":true");
        // düz görevde hiçbir yeni anahtar yok
        int idx = json.indexOf("\"id\":\"plain\"");
        String plain = json.substring(idx, json.indexOf('}', idx));
        assertThat(plain).doesNotContain("measure", "evidence", "steps", "verify", "four_eyes", "instructions");
    }

    @Test
    @DisplayName("ölçüm: zorunlu değer yoksa measure_value alan hatası; aralık dışı yalnız uyarı, tik engellenmez")
    void measureRequiredAndAlert() {
        TeamCtx c = configured();
        assertThatThrownBy(() -> svc.applyState(c, THU, "m", "DAY", K, "DONE", null, null, A, true, TickInput.NONE))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("measure_value"));
        assertThatThrownBy(() -> svc.applyState(c, THU, "m", "DAY", K, "DONE", null, null, A, true, measure("abc")))
                .isInstanceOf(FieldValidationException.class);
        var r = svc.applyState(c, THU, "m", "DAY", K, "DONE", null, null, A, true, measure("92,5"));
        assertThat(r.row().state()).isEqualTo("DONE");
        assertThat(r.row().ex().measureValue()).isEqualTo("92.5");
        assertThat(r.row().ex().measureAlert()).isTrue();
        // geri alma ölçümü siler
        var back = svc.applyState(c, THU, "m", "DAY", K, "PENDING", null, null, A, true);
        assertThat(back.row().ex().measureValue()).isNull();
        var ok = svc.applyState(c, THU, "m", "DAY", K, "DONE", null, null, A, true, measure(40));
        assertThat(ok.row().ex().measureValue()).isEqualTo("40");
        assertThat(ok.row().ex().measureAlert()).isFalse();
        // olay geçmişinde değer
        String det = jdbc.queryForObject("SELECT detail_json FROM oncall_routine_events WHERE kind = 'ITEM_DONE' ORDER BY id DESC "
                + "LIMIT 1", String.class);
        assertThat(det).contains("\"measure_value\":\"40\"");
        // tel biçimi
        Map<String, Object> wire = svc.afterWrite(c, member(A.id()), THU, "DAY", K, "m");
        @SuppressWarnings("unchecked") Map<String, Object> item = (Map<String, Object>) wire.get("item");
        assertThat(item).containsEntry("measure_value", "40").containsEntry("measure_alert", false);
        assertThat(item.get("quality")).isNotNull();
    }

    @Test
    @DisplayName("kanıt: notsuz / görselsiz DONE reddedilir (EVIDENCE_REQUIRED), not ya da görselden sonra kabul; atlama etkilenmez")
    void evidence() {
        TeamCtx c = configured();
        assertThatThrownBy(() -> svc.applyState(c, THU, "n", "DAY", K, "DONE", null, null, A, true))
                .satisfies(e -> {
                    assertThat(codeOf(e)).isEqualTo("EVIDENCE_REQUIRED");
                    assertThat(((CodedConflictException) e).getExtra()).containsEntry("evidence", "note");
                });
        assertThat(svc.applyState(c, THU, "n", "DAY", K, "SKIPPED", null, "Bugün gerek yok", A, true).status()).isEqualTo("done");
        svc.applyState(c, THU, "n", "DAY", K, "PENDING", null, null, A, true);
        svc.saveItemNote(c, THU, "n", "DAY", K, "Kontrol ettim, sorun yok.", 0, A);
        assertThat(svc.applyState(c, THU, "n", "DAY", K, "DONE", null, null, A, true).row().state()).isEqualTo("DONE");

        assertThatThrownBy(() -> svc.applyState(c, THU, "i", "DAY", K, "DONE", null, null, A, true))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("EVIDENCE_REQUIRED"));
        var meta = svc.uploadItemImage(c, THU, "i", "DAY", K, OnCallRoutineTestRig.png(40), "ekran.png", A);
        assertThat(meta.itemId()).isNotNull();
        assertThat(svc.applyState(c, THU, "i", "DAY", K, "DONE", null, null, A, true).row().state()).isEqualTo("DONE");
        // görsel kabul etmeyen göreve yükleme reddedilir
        assertThatThrownBy(() -> svc.uploadItemImage(c, THU, "plain", "DAY", K, OnCallRoutineTestRig.png(40), "x.png", A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("file"));
        // en çok 4 görsel
        for (int k = 0; k < 3; k++) svc.uploadItemImage(c, THU, "i", "DAY", K, OnCallRoutineTestRig.png(40), "e.png", A);
        assertThatThrownBy(() -> svc.uploadItemImage(c, THU, "i", "DAY", K, OnCallRoutineTestRig.png(40), "e.png", A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ITEM_IMAGE_LIMIT"));
        Map<String, Object> wire = svc.afterWrite(c, member(A.id()), THU, "DAY", K, "i");
        @SuppressWarnings("unchecked") Map<String, Object> item = (Map<String, Object>) wire.get("item");
        assertThat((List<?>) item.get("evidence_images")).hasSize(4);
        // görsel silme
        svc.deleteItemImage(c, THU, svc.itemById(meta.itemId()), meta.id(), A);
        assertThat(rig.count("oncall_routine_item_images")).isEqualTo(3);
    }

    @Test
    @DisplayName("adımlar: CAS ile işaretlenir, aynı durum değişmez, beklenen durum tutmazsa ITEM_CHANGED; DONE için zorunlu değil")
    void steps() {
        TeamCtx c = configured();
        assertThat(svc.setStep(c, THU, "s", "DAY", K, "a1", true, false, A)).isTrue();
        assertThat(svc.setStep(c, THU, "s", "DAY", K, "a1", true, null, B)).isFalse();
        assertThatThrownBy(() -> svc.setStep(c, THU, "s", "DAY", K, "a1", false, false, B))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ITEM_CHANGED"));
        assertThatThrownBy(() -> svc.setStep(c, THU, "s", "DAY", K, "zz", true, null, B))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("STEP_NOT_FOUND"));
        Map<String, Object> wire = svc.afterWrite(c, member(A.id()), THU, "DAY", K, "s");
        @SuppressWarnings("unchecked") Map<String, Object> item = (Map<String, Object>) wire.get("item");
        @SuppressWarnings("unchecked") Map<String, Object> done = (Map<String, Object>) item.get("steps_done");
        assertThat(done).containsOnlyKeys("a1");
        assertThat(svc.applyState(c, THU, "s", "DAY", K, "DONE", null, null, A, true).row().state()).isEqualTo("DONE");
        assertThat(svc.setStep(c, THU, "s", "DAY", K, "a1", false, true, B)).isTrue();
    }

    @Test
    @DisplayName("doğrulama: okunamayan sinyal VERIFY_UNAVAILABLE, koşul sağlanmazsa VERIFY_NOT_MET, sağlanınca değer kaydedilir")
    void verify() {
        TeamCtx c = configured();
        assertThatThrownBy(() -> svc.applyState(c, THU, "v", "DAY", K, "DONE", null, null, A, true,
                new TickInput(null, true, null, false)))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("VERIFY_UNAVAILABLE"));
        assertThatThrownBy(() -> svc.applyState(c, THU, "v", "DAY", K, "DONE", null, null, A, true,
                new TickInput(null, true, 3L, true)))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("VERIFY_NOT_MET"));
        // doğrulama tanımı olmayan görev için istek reddedilir
        assertThatThrownBy(() -> svc.applyState(c, THU, "plain", "DAY", K, "DONE", null, null, A, true,
                new TickInput(null, true, 0L, true)))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("VERIFY_UNAVAILABLE"));
        var r = svc.applyState(c, THU, "v", "DAY", K, "DONE", null, null, A, true, new TickInput(null, true, 0L, true));
        assertThat(r.row().ex().verifiedSignal()).isEqualTo("open_alerts");
        assertThat(r.row().ex().verifiedValue()).isZero();
        // normal tik (doğrulamasız) da mümkün — kendiliğinden tik yok
        svc.applyState(c, THU, "v", "DAY", K, "PENDING", null, null, A, true);
        assertThat(svc.applyState(c, THU, "v", "DAY", K, "DONE", null, null, A, true).row().ex().verifiedSignal()).isNull();
    }

    @Test
    @DisplayName("dört göz: işaretleyen onaylayamaz (başka hesabıyla da), başkası onaylar; onay bekleyen gün tamamlanamaz")
    void fourEyes() {
        TeamCtx c = configured();
        // aynı kişinin ikinci hesabı (MP10: aynı e-posta, aynı ad)
        rig.people.put(12L, new Object[] {12L, "MP10", "Kişi A (MP)", "n10@example.com", true});
        rig.members.put(12L, true);
        svc.applyState(c, THU, "f", "DAY", K, "DONE", null, null, A, true);
        assertThatThrownBy(() -> svc.setApproval(c, member(A.id()), THU, "f", "DAY", K, true, null, A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("APPROVAL_SAME_PERSON"));
        Actor alt = new Actor(12L, "Kişi A (MP)", "MP10");
        assertThatThrownBy(() -> svc.setApproval(c, member(12L), THU, "f", "DAY", K, true, null, alt))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("APPROVAL_SAME_PERSON"));
        // üye olmayan ve yönetici olmayan onaylayamaz
        Perms outsider = new Perms(true, false, false, false, 99L, (a, b) -> false);
        assertThatThrownBy(() -> svc.setApproval(c, outsider, THU, "f", "DAY", K, true, null, new Actor(99L, "X", "X")))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("APPROVAL_NOT_ALLOWED"));

        // diğer görevleri bitir; onay bekleyen görev günü bekletir
        svc.applyState(c, THU, "m", "DAY", K, "DONE", null, null, A, true, measure(10));
        svc.saveItemNote(c, THU, "n", "DAY", K, "not", 0, A);
        svc.applyState(c, THU, "n", "DAY", K, "DONE", null, null, A, true);
        svc.uploadItemImage(c, THU, "i", "DAY", K, OnCallRoutineTestRig.png(40), "e.png", A);
        svc.applyState(c, THU, "i", "DAY", K, "DONE", null, null, A, true);
        svc.applyState(c, THU, "s", "DAY", K, "DONE", null, null, A, true);
        svc.applyState(c, THU, "v", "DAY", K, "DONE", null, null, A, true);
        svc.applyState(c, THU, "plain", "DAY", K, "DONE", null, null, A, true);
        int ver = svc.dayRow(TEAM, THU).version();
        assertThatThrownBy(() -> svc.completeDay(c, THU, ver, null, null, A))
                .satisfies(e -> {
                    assertThat(codeOf(e)).isEqualTo("DAY_NOT_READY");
                    assertThat(((CodedConflictException) e).getExtra().toString()).contains("awaiting_approval=true", "Dört göz");
                });

        assertThat(svc.setApproval(c, member(B.id()), THU, "f", "DAY", K, true, null, B)).isTrue();
        assertThat(svc.setApproval(c, member(B.id()), THU, "f", "DAY", K, true, null, B)).isFalse();
        assertThat(rig.countEvents("ITEM_APPROVED")).isEqualTo(1);
        // onayı başkası geri alamaz (yönetici değil)
        assertThatThrownBy(() -> svc.setApproval(c, member(A.id()), THU, "f", "DAY", K, false, null, A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("APPROVAL_NOT_ALLOWED"));
        var done = svc.completeDay(c, THU, svc.dayRow(TEAM, THU).version(), null, null, A);
        assertThat(done.status()).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("dört göz: 'eksiklerle tamamla' gerekçesiyle gün tamamlanır, onaysız görev ATLANMAZ, onaysız sayılır")
    void fourEyesPartialCompletion() {
        TeamCtx c = configured();
        svc.applyState(c, THU, "f", "DAY", K, "DONE", null, null, A, true);
        var done = svc.completeDay(c, THU, svc.dayRow(TEAM, THU).version(), "Onaylayan yok", null, A);
        assertThat(done.status()).isEqualTo("COMPLETED_PARTIAL");
        assertThat(done.audit()).containsEntry("unapproved", 1);
        assertThat(jdbc.queryForObject("SELECT state FROM oncall_routine_items WHERE task_id = 'f'", String.class))
                .isEqualTo("DONE");
    }

    @Test
    @DisplayName("kapanış: onay bekleyen görev MISSED yapılmaz, gün INCOMPLETE kapanır (kendiliğinden tamamlanmaz)")
    void closeWithAwaiting() {
        rig.saveTemplate(Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", List.of(
                task("f", "Dört göz", Map.of("four_eyes", true)), task("plain", "Düz görev", Map.of()))))));
        TeamCtx c = rig.ctx();
        rig.at(java.time.Instant.parse("2026-11-26T08:00:00Z"));
        svc.applyState(c, THU, "plain", "DAY", K, "DONE", null, null, A, true);
        svc.applyState(c, THU, "f", "DAY", K, "DONE", null, null, A, true);
        rig.at(java.time.Instant.parse("2026-11-27T06:00:00Z"));
        assertThat(svc.closeDay(rig.ctx(), THU)).isTrue();
        assertThat(svc.dayRow(TEAM, THU).status()).isEqualTo("INCOMPLETE");
        assertThat(jdbc.queryForObject("SELECT state FROM oncall_routine_items WHERE task_id = 'f'", String.class))
                .isEqualTo("DONE");
        String det = jdbc.queryForObject("SELECT detail_json FROM oncall_routine_events WHERE kind = 'DAY_CLOSE'", String.class);
        assertThat(det).contains("\"unapproved\":1");
    }

    static final LocalDate WED = LocalDate.parse("2026-11-25");
    static final String KW = "2026-11-25";

    @Test
    @DisplayName("inceleme 2026-12-11 #1: başka günün kanıt görseli bugünün tarihiyle silinemez; tamamlanmış günde kendi tarihiyle de")
    void deleteImageOfAnotherDayRefused() {
        TeamCtx c = configured();
        var meta = svc.uploadItemImage(c, WED, "i", "DAY", KW, OnCallRoutineTestRig.png(40), "e.png", A);
        jdbc.update("UPDATE oncall_routine_days SET status = 'COMPLETED' WHERE team_id = ? AND routine_day = ?", TEAM, KW);
        var old = svc.itemById(meta.itemId());
        assertThatThrownBy(() -> svc.deleteItemImage(c, THU, old, meta.id(), A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("period_key"));
        assertThatThrownBy(() -> svc.deleteItemImage(c, WED, old, meta.id(), A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("DAY_COMPLETED"));
        assertThat(rig.count("oncall_routine_item_images")).isEqualTo(1);
        assertThat(rig.countEvents("ITEM_IMAGE")).isEqualTo(1);
    }

    @Test
    @DisplayName("inceleme 2026-12-11 #2: başka günün dört göz görevi bugünün tarihiyle onaylanamaz / onayı geri alınamaz")
    void approvalOfAnotherDayRefused() {
        TeamCtx c = configured();
        svc.applyState(c, WED, "f", "DAY", KW, "DONE", null, null, A, true);
        assertThatThrownBy(() -> svc.setApproval(c, member(B.id()), THU, "f", "DAY", KW, true, null, B))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("period_key"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_items WHERE task_id = 'f' AND approved_at IS NULL",
                Integer.class)).isEqualTo(1);
        assertThat(svc.setApproval(c, member(B.id()), WED, "f", "DAY", KW, true, null, B)).isTrue();
        jdbc.update("UPDATE oncall_routine_days SET status = 'INCOMPLETE' WHERE team_id = ? AND routine_day = ?", TEAM, KW);
        Perms boss = new Perms(true, true, true, true, B.id(), (a, b) -> false);
        assertThatThrownBy(() -> svc.setApproval(c, boss, THU, "f", "DAY", KW, false, null, B))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("period_key"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_items WHERE task_id = 'f' AND approved_at IS NOT NULL",
                Integer.class)).isEqualTo(1);
        assertThat(rig.countEvents("ITEM_UNAPPROVED")).isZero();
    }

    @Test
    @DisplayName("inceleme 2026-12-11 #7: reddedilen görsel yüklemesi gün / görev satırı bırakmaz")
    void rejectedUploadLeavesNoRows() {
        TeamCtx c = configured();
        assertThatThrownBy(() -> svc.uploadItemImage(c, THU, "plain", "DAY", K, OnCallRoutineTestRig.png(40), "x.png", A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("file"));
        assertThat(rig.count("oncall_routine_days")).isZero();
        assertThat(rig.count("oncall_routine_items")).isZero();
    }

    @Test
    @DisplayName("perf 2026-12-11: aynı kişi denetimi tam AppUser okumaz (dar satır)")
    void samePersonUsesNarrowRows() {
        TeamCtx c = configured();
        svc.applyState(c, THU, "f", "DAY", K, "DONE", null, null, A, true);
        org.mockito.Mockito.clearInvocations(rig.users);
        assertThat(svc.setApproval(c, member(B.id()), THU, "f", "DAY", K, true, null, B)).isTrue();
        org.mockito.Mockito.verify(rig.users, org.mockito.Mockito.never()).findById(org.mockito.ArgumentMatchers.anyLong());
        org.mockito.Mockito.verify(rig.users).findShareUserRows(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("tel: kalite tanımı olmayan görev eski biçimle birebir (yeni anahtar yok); görsel sorgusu yalnız görsel kabul edende")
    void wireUnchangedForPlainTasks() {
        TeamCtx c = configured();
        svc.applyState(c, THU, "plain", "DAY", K, "DONE", null, null, A, true);
        Map<String, Object> wire = svc.afterWrite(c, member(A.id()), THU, "DAY", K, "plain");
        @SuppressWarnings("unchecked") Map<String, Object> item = (Map<String, Object>) wire.get("item");
        assertThat(item).doesNotContainKeys("quality", "measure_value", "verified_signal", "approved_at", "awaiting_approval",
                "steps_done", "evidence_images");
        @SuppressWarnings("unchecked") Map<String, Object> progress = (Map<String, Object>) wire.get("progress");
        assertThat(progress).doesNotContainKey("awaiting_approval");
    }
}
