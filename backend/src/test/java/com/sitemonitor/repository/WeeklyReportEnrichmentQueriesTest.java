package com.sitemonitor.repository;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.WeeklyReport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Haftalık rapor zenginleştirme sorguları (2026-11-26, P1 / P3 / P5 / P16) — gerçek JPQL (H2), test işlemi KAPALI
 * ({@code NOT_SUPPORTED}): her yazma kendi işleminde kesinleşir, depo yöntemlerinin {@code @Transactional}'ı gerçekten
 * gerekir (yoksa "No EntityManager with actual transaction" — mock testleri bunu göremez).
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class WeeklyReportEnrichmentQueriesTest {

    @Autowired WeeklyReportRepository reportRepo;
    @Autowired AppUserRepository userRepo;

    /**
     * Hem önce hem sonra: test işlemi kapalı, yazılanlar KESİNLEŞİR ve aynı Spring bağlamını paylaşan öteki `@DataJpaTest`
     * sınıflarına sızar (PerformanceProjectionQueriesTest `ux_weekly_report_team_week` tekil dizinine takıldı).
     */
    @BeforeEach
    @AfterEach
    void clean() {
        reportRepo.deleteAll();
        userRepo.deleteAll();
    }

    private WeeklyReport report(Long team, int week, String status, String token) {
        WeeklyReport r = new WeeklyReport();
        r.setTeamId(team); r.setReportYear(2026); r.setWeekNo(week); r.setWeekLabel("W" + week);
        r.setStatus(status); r.setContentJson("{}"); r.setVersion(3);
        r.setApprovalToken(token);
        r.setApprovalTokenExpiresAt(token == null ? null : "2099-01-01T00:00:00");
        r.setSubmittedAt("2026-11-20T10:00:00");
        return reportRepo.save(r);
    }

    @Test
    @DisplayName("claimWithdraw: yalnız PENDING_APPROVAL → DRAFT; sürüm +1, süre NULL, belirteç KALIR; ikinci çağrı 0 satır")
    void claimWithdraw() {
        Long id = report(2L, 40, "PENDING_APPROVAL", "TOK").getId();
        assertThat(reportRepo.claimWithdraw(id, "Kullanıcı", "2026-11-21T09:00:00")).isEqualTo(1);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getStatus()).isEqualTo("DRAFT");
        assertThat(db.getVersion()).isEqualTo(4);
        assertThat(db.getApprovalToken()).isEqualTo("TOK");
        assertThat(db.getApprovalTokenExpiresAt()).isNull();
        assertThat(db.getUpdatedBy()).isEqualTo("Kullanıcı");
        assertThat(db.getUpdatedAt()).isEqualTo("2026-11-21T09:00:00");
        assertThat(reportRepo.claimWithdraw(id, "Kullanıcı", "2026-11-21T09:00:01")).isZero();
        // Geri çekilmiş raporda belirteç sahiplenmeleri (PENDING ister) karar veremez
        assertThat(reportRepo.claimApproveByToken(id, "TOK", "PO", "2026-11-21T09:01:00")).isZero();
        assertThat(reportRepo.claimRejectByToken(id, "TOK", "not", "PO", "2026-11-21T09:01:00")).isZero();
        assertThat(reportRepo.findById(id).orElseThrow().getStatus()).isEqualTo("DRAFT");

        Long approved = report(2L, 41, "APPROVED", null).getId();
        assertThat(reportRepo.claimWithdraw(approved, "x", "2026-11-21T09:00:00")).isZero();
    }

    @Test
    @DisplayName("writeKpiSnapshot: yalnız aynı gönderim (PENDING + aynı submitted_at + AYNI belirteç, D11); claimSubmit görüntüyü temizler")
    void kpiSnapshot() {
        Long id = report(2L, 40, "PENDING_APPROVAL", "TOK").getId();
        assertThat(reportRepo.writeKpiSnapshot(id, "2026-11-19T10:00:00", "TOK", "{\"v\":1}")).as("başka gönderim anı").isZero();
        assertThat(reportRepo.writeKpiSnapshot(id, "2026-11-20T10:00:00", "ESKI", "{\"v\":1}")).as("başka gönderimin belirteci").isZero();
        assertThat(reportRepo.writeKpiSnapshot(id, "2026-11-20T10:00:00", "TOK", "{\"v\":1}")).isEqualTo(1);
        assertThat(reportRepo.findById(id).orElseThrow().getKpiSnapshot()).isEqualTo("{\"v\":1}");

        // Varlık kaydı görüntüyü ezmez / yazmaz (insertable / updatable = false)
        WeeklyReport stale = reportRepo.findById(id).orElseThrow();
        stale.setKpiSnapshot("{\"v\":99}");
        stale.setWeekLabel("yeni etiket");
        reportRepo.save(stale);
        assertThat(reportRepo.findById(id).orElseThrow().getKpiSnapshot()).isEqualTo("{\"v\":1}");

        // Geri çek → yeniden gönder: claimSubmit eski görüntüyü siler
        assertThat(reportRepo.claimWithdraw(id, "u", "2026-11-21T09:00:00")).isEqualTo(1);
        assertThat(reportRepo.writeKpiSnapshot(id, "2026-11-20T10:00:00", "TOK", "{\"v\":2}")).as("DRAFT").isZero();
        assertThat(reportRepo.claimSubmit(id, "u", "2026-11-21T10:00:00", "NEW", "2099-01-01T00:00:00", 80)).isEqualTo(1);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getKpiSnapshot()).isNull();
        assertThat(db.getApprovalToken()).isEqualTo("NEW");
        // D11: yeni gönderimle aynı anı taşısa bile ESKİ gönderimin geç kalan yazımı (eski belirteç) yeni döngüye yazamaz
        assertThat(reportRepo.writeKpiSnapshot(id, "2026-11-21T10:00:00", "TOK", "{\"v\":2}")).as("eski belirteç").isZero();
        assertThat(reportRepo.writeKpiSnapshot(id, "2026-11-21T10:00:00", "NEW", "{\"v\":3}")).isEqualTo(1);

        // D2: devir görüntüyü siler; ikinci çağrı 0 satır (zaten boş)
        assertThat(reportRepo.clearKpiSnapshot(id)).isEqualTo(1);
        assertThat(reportRepo.findById(id).orElseThrow().getKpiSnapshot()).isNull();
        assertThat(reportRepo.clearKpiSnapshot(id)).isZero();
    }

    @Test
    @DisplayName("claim*AtVersion (O1 / D1): yalnız açılan sürüm hâlâ onay bekliyorsa; eski sürümle karar / geri çekme 0 satır")
    void claimsAtVersion() {
        Long id = report(2L, 40, "PENDING_APPROVAL", "TOK").getId();   // sürüm 3
        assertThat(reportRepo.claimApproveAtVersion(id, 2, "PO", "2026-11-21T09:00:00")).as("eski sürüm").isZero();
        assertThat(reportRepo.claimRejectAtVersion(id, 4, "not", "PO", "2026-11-21T09:00:00")).as("başka sürüm").isZero();
        assertThat(reportRepo.claimWithdrawAtVersion(id, 2, "u", "2026-11-21T09:00:00")).as("eski sürüm").isZero();
        assertThat(reportRepo.findById(id).orElseThrow().getStatus()).isEqualTo("PENDING_APPROVAL");

        assertThat(reportRepo.claimApproveAtVersion(id, 3, "PO", "2026-11-21T09:00:00")).isEqualTo(1);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getStatus()).isEqualTo("APPROVED");
        assertThat(db.getVersion()).isEqualTo(4);
        assertThat(db.getApprovedBy()).isEqualTo("PO");
        assertThat(db.getApprovalToken()).isNull();

        Long r2 = report(2L, 41, "PENDING_APPROVAL", "T2").getId();
        assertThat(reportRepo.claimRejectAtVersion(r2, 3, "eksik", "PO", "2026-11-21T09:00:00")).isEqualTo(1);
        WeeklyReport rj = reportRepo.findById(r2).orElseThrow();
        assertThat(rj.getStatus()).isEqualTo("REJECTED");
        assertThat(rj.getRejectNote()).isEqualTo("eksik");
        assertThat(rj.getRejectedAt()).isEqualTo("2026-11-21T09:00:00");

        Long r3 = report(2L, 42, "PENDING_APPROVAL", "T3").getId();
        assertThat(reportRepo.claimWithdrawAtVersion(r3, 3, "u", "2026-11-21T09:00:00")).isEqualTo(1);
        assertThat(reportRepo.findById(r3).orElseThrow().getStatus()).isEqualTo("DRAFT");
        assertThat(reportRepo.claimWithdrawAtVersion(r3, 4, "u", "2026-11-21T09:00:01")).as("artık DRAFT").isZero();
    }

    @Test
    @DisplayName("supersededApprovalToken (D4): yeniden gönderim eski belirteci saklar; zincir korunur; varlık kaydı yazmaz")
    void supersededToken() {
        Long id = report(2L, 40, "PENDING_APPROVAL", "TOK1").getId();
        assertThat(reportRepo.findFirstBySupersededApprovalToken("TOK1")).isEmpty();
        assertThat(reportRepo.claimWithdraw(id, "u", "2026-11-21T09:00:00")).isEqualTo(1);
        assertThat(reportRepo.claimSubmit(id, "u", "2026-11-21T10:00:00", "TOK2", "2099-01-01T00:00:00", 80)).isEqualTo(1);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getApprovalToken()).isEqualTo("TOK2");
        assertThat(db.getSupersededApprovalToken()).isEqualTo("TOK1");
        assertThat(reportRepo.findByApprovalToken("TOK1")).isEmpty();
        assertThat(reportRepo.findFirstBySupersededApprovalToken("TOK1")).map(WeeklyReport::getId).contains(id);

        // Onay belirteci siler (approvalToken = null) → sonraki gönderim eski yerine geçeni KORUR (COALESCE)
        assertThat(reportRepo.claimApprove(id, "PO", "2026-11-21T11:00:00")).isEqualTo(1);
        assertThat(reportRepo.claimReopen(id, "admin", "2026-11-21T12:00:00")).isEqualTo(1);
        assertThat(reportRepo.claimSubmit(id, "u", "2026-11-21T13:00:00", "TOK3", "2099-01-01T00:00:00", 80)).isEqualTo(1);
        assertThat(reportRepo.findById(id).orElseThrow().getSupersededApprovalToken()).isEqualTo("TOK1");

        // Varlık kaydı kolonu yazmaz (insertable / updatable = false)
        WeeklyReport stale = reportRepo.findById(id).orElseThrow();
        stale.setSupersededApprovalToken("SAHTE");
        stale.setWeekLabel("x");
        reportRepo.save(stale);
        assertThat(reportRepo.findById(id).orElseThrow().getSupersededApprovalToken()).isEqualTo("TOK1");
    }

    @Test
    @DisplayName("findInboxOpenRows: onay bekleyenler + son penceredeki iadeler; dar sütunlar; tavan; en yeni önce")
    void inboxOpenRows() {
        WeeklyReport p = report(2L, 40, "PENDING_APPROVAL", "T1");
        WeeklyReport rejectedNew = report(3L, 40, "REJECTED", null);
        rejectedNew.setRejectedAt("2026-11-20T08:00:00"); rejectedNew.setRejectedBy("PO");
        reportRepo.save(rejectedNew);
        WeeklyReport rejectedOld = report(4L, 30, "REJECTED", null);
        rejectedOld.setRejectedAt("2026-08-01T08:00:00");
        reportRepo.save(rejectedOld);
        report(5L, 40, "DRAFT", null);
        report(6L, 40, "APPROVED", null);

        List<Object[]> rows = reportRepo.findInboxOpenRows("2026-10-01T00:00:00", PageRequest.of(0, 500));
        assertThat(rows).extracting(r -> r[0]).containsExactly(rejectedNew.getId(), p.getId());
        Object[] rej = rows.get(0);
        assertThat(rej).hasSize(9);
        assertThat(rej[1]).isEqualTo(3L);
        assertThat(rej[4]).isEqualTo("REJECTED");
        assertThat(rej[7]).isEqualTo("2026-11-20T08:00:00");
        assertThat(rej[8]).isEqualTo("PO");
        assertThat(rows.get(1)[5]).isEqualTo("2026-11-20T10:00:00");

        assertThat(reportRepo.findInboxOpenRows("2026-10-01T00:00:00", PageRequest.of(0, 1))).hasSize(1);
    }

    private AppUser user(String username, Long team, boolean active, String orgRole, String systemRole, String email) {
        AppUser u = new AppUser();
        u.setUsername(username); u.setTeamId(team); u.setActive(active); u.setOrgRole(orgRole);
        u.setSystemRole(systemRole); u.setEmail(email); u.setDisplayName(username.toUpperCase());
        return userRepo.save(u);
    }

    @Test
    @DisplayName("findActiveApproverRowsByTeam: yalnız takımın BİRİNCİL üyesi aktif kullanıcılar; dar sütunlar; tavan")
    void approverRows() {
        AppUser po = user("po", 2L, true, "PO", "USER", "po@x.com");
        AppUser ta = user("ta", 2L, true, null, "TEAM_ADMIN", "ta@x.com");
        user("pasif", 2L, false, "PO", "USER", "p@x.com");
        user("baska", 3L, true, "PO", "USER", "b@x.com");

        List<Object[]> rows = userRepo.findActiveApproverRowsByTeam(2L, PageRequest.of(0, 500));
        assertThat(rows).extracting(r -> r[0]).containsExactly(po.getId(), ta.getId());
        assertThat(rows.get(0)).hasSize(8);
        assertThat(rows.get(0)[1]).isEqualTo("po");
        assertThat(rows.get(0)[2]).isEqualTo("PO");
        assertThat(rows.get(0)[5]).isEqualTo("po@x.com");
        assertThat(rows.get(0)[6]).isEqualTo("PO");
        assertThat(rows.get(1)[7]).isEqualTo("TEAM_ADMIN");
        assertThat(userRepo.findActiveApproverRowsByTeam(2L, PageRequest.of(0, 1))).hasSize(1);
    }

    @Test
    @DisplayName("dar kullanıcı okumaları (O2 / D10): org rolü, PO yedek alıcıları, üyelerin müdür kimlikleri, müdür satırları")
    void narrowUserProjections() {
        AppUser mgr1 = user("mgr1", 9L, true, null, "USER", "m1@x.com");
        AppUser mgr2 = user("mgr2", 9L, true, null, "USER", null);           // e-postasız → satır yok
        AppUser mgrPasif = user("mgrp", 9L, false, null, "USER", "mp@x.com");
        AppUser po = user("po", 2L, true, "PO", "USER", "po@x.com");
        po.setFirstName("Ayşe"); po.setLastName("Yılmaz"); po.setPhotoBase64("AAAA"); userRepo.save(po);
        user("popasif", 2L, false, "PO", "USER", "pp@x.com");
        user("pobaska", 3L, true, "PO", "USER", "pb@x.com");
        AppUser a = user("a", 2L, true, null, "USER", "a@x.com"); a.setManagerId(mgr2.getId()); userRepo.save(a);
        AppUser b = user("b", 2L, true, null, "USER", "b@x.com"); b.setManagerId(mgr1.getId()); userRepo.save(b);
        AppUser c = user("c", 2L, true, null, "USER", "c@x.com"); c.setManagerId(mgr1.getId()); userRepo.save(c);
        AppUser d = user("d", 2L, false, null, "USER", "d@x.com"); d.setManagerId(mgrPasif.getId()); userRepo.save(d);

        assertThat(userRepo.findOrgRoleById(po.getId())).containsExactly("PO");
        assertThat(userRepo.findOrgRoleById(a.getId())).hasSize(1).containsOnlyNulls();
        assertThat(userRepo.findOrgRoleById(999_999L)).isEmpty();

        List<Object[]> poRows = userRepo.findActivePoRecipientRows(2L, PageRequest.of(0, 200));
        assertThat(poRows).hasSize(1);
        assertThat(poRows.get(0)).hasSize(5).containsExactly("po", "PO", "Ayşe", "Yılmaz", "po@x.com");

        // aktif üyelerin müdürleri, kullanıcı adı sırasıyla (a → mgr2, b → mgr1, c → mgr1); pasif üye d sayılmaz
        assertThat(userRepo.findActiveMemberManagerIds(2L, PageRequest.of(0, 5000)))
                .containsExactly(mgr2.getId(), mgr1.getId(), mgr1.getId());
        assertThat(userRepo.findActiveMemberManagerIds(2L, PageRequest.of(0, 1))).hasSize(1);

        List<Object[]> rows = userRepo.findActiveContactRowsByIds(List.of(mgr1.getId(), mgr2.getId(), mgrPasif.getId()));
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).hasSize(4).containsExactly(mgr1.getId(), "mgr1", "MGR1", "m1@x.com");
    }

    @Test
    @DisplayName("M2 findImageReferenceCandidates: yalnız aynı takım, kendisi hariç, yüklemeden sonra yazılmış (ya da tarihsiz) içerik; LIKE + kimlik sırası + anahtar kümeli sayfa")
    void imageReferenceCandidatesAreNarrow() {
        String ref = "{\"item1\":{\"notes_md\":\"![g](/api/weekly-reports/images/12)\"}}";
        WeeklyReport own = withContent(report(2L, 40, "DRAFT", null), ref, "2026-11-20T10:00:00");
        WeeklyReport after1 = withContent(report(2L, 41, "DRAFT", null), ref, "2026-11-20T11:00:00");
        WeeklyReport before = withContent(report(2L, 42, "DRAFT", null), ref, "2026-11-19T09:00:00");
        WeeklyReport otherTeam = withContent(report(3L, 41, "DRAFT", null), ref, "2026-11-20T11:00:00");
        WeeklyReport prefix = withContent(report(2L, 43, "DRAFT", null),
                "{\"n\":\"/api/weekly-reports/images/123\"}", "2026-11-21T08:00:00");
        WeeklyReport noRef = withContent(report(2L, 44, "DRAFT", null), "{\"n\":\"düz\"}", "2026-11-21T08:00:00");
        WeeklyReport undated = withContent(report(2L, 45, "DRAFT", null), ref, null);

        String pattern = "%/api/weekly-reports/images/12%";
        List<Object[]> rows = reportRepo.findImageReferenceCandidates(2L, own.getId(), 0L, "2026-11-20T09:50:00",
                pattern, PageRequest.of(0, 50));
        assertThat(rows).extracting(r -> r[0]).containsExactly(after1.getId(), prefix.getId(), undated.getId());
        assertThat(rows.get(0)).hasSize(3);
        assertThat(rows.get(0)[1]).isEqualTo("W41");
        assertThat(rows.get(0)[2].toString()).contains("images/12)");

        // anahtar kümeli sayfa: ilk satırdan sonrası, sayfa boyu sınırı
        assertThat(reportRepo.findImageReferenceCandidates(2L, own.getId(), after1.getId(), "2026-11-20T09:50:00",
                pattern, PageRequest.of(0, 1))).extracting(r -> r[0]).containsExactly(prefix.getId());
        // alt sınır yok ("") → yüklemeden önceki rapor da aday olur; diğer takım / bağlantısız rapor asla
        assertThat(reportRepo.findImageReferenceCandidates(2L, own.getId(), 0L, "", pattern, PageRequest.of(0, 50)))
                .extracting(r -> r[0]).containsExactly(after1.getId(), before.getId(), prefix.getId(), undated.getId())
                .doesNotContain(otherTeam.getId(), noRef.getId(), own.getId());
    }

    private WeeklyReport withContent(WeeklyReport r, String content, String updatedAt) {
        r.setContentJson(content);
        r.setUpdatedAt(updatedAt);
        return reportRepo.save(r);
    }

    @Test
    @DisplayName("P-B incelemesi (2026-12-25): findWeekStripRows — yalnız istenen takımların İKİ haftası, yıl sınırı dahil, dar sütunlar")
    void weekStripRows() {
        WeeklyReport now = report(2L, 1, "DRAFT", null);
        now.setReportYear(2027); now.setUpdatedBy("Ayşe"); now.setCreatedBy("Ayşe"); reportRepo.save(now);
        WeeklyReport prev = report(2L, 53, "APPROVED", null);
        prev.setApprovedBy("PO"); prev.setSentAt("2026-12-31T10:00:00"); reportRepo.save(prev);
        report(2L, 52, "APPROVED", null);            // başka hafta → gelmez
        report(3L, 53, "PENDING_APPROVAL", null);    // istenmeyen takım → gelmez
        WeeklyReport other = report(4L, 53, "REJECTED", null); other.setUpdatedBy("Can"); reportRepo.save(other);

        List<Object[]> rows = reportRepo.findWeekStripRows(List.of(2L, 4L), 2027, 1, 2026, 53);
        assertThat(rows).hasSize(3);
        assertThat(rows).allSatisfy(r -> assertThat(r).hasSize(11));
        assertThat(rows).extracting(r -> r[0] + "|" + r[1] + "|" + r[2] + "|" + r[4])
                .containsExactlyInAnyOrder("2|2027|1|DRAFT", "2|2026|53|APPROVED", "4|2026|53|REJECTED");
        Object[] p = rows.stream().filter(r -> "APPROVED".equals(r[4])).findFirst().orElseThrow();
        assertThat(p[3]).isEqualTo(prev.getId());
        assertThat(p[6]).isEqualTo("2026-12-31T10:00:00");
        assertThat(p[8]).isEqualTo("PO");
        assertThat(reportRepo.findWeekStripRows(List.of(9L), 2027, 1, 2026, 53)).isEmpty();
    }

    @Test
    @DisplayName("findWeekLabelRows dar (4 sütun, içerik yok); updateWeekLabelIfDifferent yalnız farklıysa 1 satır, başka kolona dokunmaz")
    void weekLabelBackfillQueries() {
        WeeklyReport a = report(2L, 40, "DRAFT", null);
        a.setContentJson("{\"x\":1}");
        a = reportRepo.save(a);
        List<Object[]> rows = reportRepo.findWeekLabelRows();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).hasSize(4);
        assertThat(((Number) rows.get(0)[0]).longValue()).isEqualTo(a.getId());
        assertThat(((Number) rows.get(0)[1]).intValue()).isEqualTo(2026);
        assertThat(((Number) rows.get(0)[2]).intValue()).isEqualTo(40);
        assertThat(rows.get(0)[3]).isEqualTo("W40");

        assertThat(reportRepo.updateWeekLabelIfDifferent(a.getId(), "W40")).as("aynı etiket").isZero();
        assertThat(reportRepo.updateWeekLabelIfDifferent(a.getId(), "2026-W40 (yeni)")).isEqualTo(1);
        assertThat(reportRepo.updateWeekLabelIfDifferent(a.getId(), "2026-W40 (yeni)")).as("ikinci kez").isZero();
        WeeklyReport db = reportRepo.findById(a.getId()).orElseThrow();
        assertThat(db.getWeekLabel()).isEqualTo("2026-W40 (yeni)");
        assertThat(db.getContentJson()).isEqualTo("{\"x\":1}");
        assertThat(db.getVersion()).isEqualTo(3);
        assertThat(db.getStatus()).isEqualTo("DRAFT");
    }
}
