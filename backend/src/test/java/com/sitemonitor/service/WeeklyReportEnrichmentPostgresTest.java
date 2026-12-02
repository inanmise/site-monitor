package com.sitemonitor.service;

import com.sitemonitor.it.PostgresIntegration;
import com.sitemonitor.it.PostgresIt;
import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.IncidentPostmortem;
import com.sitemonitor.model.IncidentRecord;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.IncidentPostmortemRepository;
import com.sitemonitor.repository.IncidentRecordRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Haftalık rapor zenginleştirme sorguları (2026-11-26, P3 / P5 / P14 / P15 / P16) GERÇEK PostgreSQL'de: geri çekme
 * sahiplenmesi kilidi bekleyip kazanandan sonra 0 satır alır; görüntü yazımı koşullu; bildirim kutusu ve onaylayıcı
 * satırları; olay sayıları / satırları; kesinti adayları (EXISTS + CASE … IN) ve "Sistemden ekle" uçtan uca.
 */
@PostgresIntegration
class WeeklyReportEnrichmentPostgresTest {

    private static final String AT = "2026-11-21T08:00:00";

    private static WeeklyReport report(long team, int week, String status) {
        WeeklyReport r = new WeeklyReport();
        r.setTeamId(team); r.setReportYear(2026); r.setWeekNo(week); r.setWeekLabel("2026-W" + week);
        r.setStatus(status); r.setContentJson("{\"version\":1}");
        return r;
    }

    @Test
    @DisplayName("geri çekme: kilidi bekleyen claimWithdraw, onay kesinleşince 0 satır; kazanan geri çekmede belirteç kalır, bağlantı karar veremez; görüntü koşullu")
    void withdrawClaimOnPostgres() throws Exception {
        WeeklyReportRepository reports = PostgresIt.app().bean(WeeklyReportRepository.class);
        TransactionTemplate tx = new TransactionTemplate(PostgresIt.app().bean(PlatformTransactionManager.class));
        var jdbc = PostgresIt.app().jdbc();
        long team = 931_000L + (long) (Math.random() * 10_000);
        Long id = reports.saveAndFlush(report(team, 44, "DRAFT")).getId();
        assertThat(reports.claimSubmit(id, "Ekip", AT, "TOK", "2026-11-28T08:00:00", null)).isEqualTo(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch locked = new CountDownLatch(1);
            Future<?> holder = pool.submit(() -> tx.execute(st -> {
                jdbc.queryForList("SELECT id FROM weekly_reports WHERE id = ? FOR UPDATE", id);
                jdbc.update("UPDATE weekly_reports SET status = 'APPROVED', version = version + 1 WHERE id = ?", id);
                locked.countDown();
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            long t0 = System.nanoTime();
            int n = reports.claimWithdraw(id, "Ekip", AT);
            assertThat((System.nanoTime() - t0) / 1_000_000L).as("kilidi bekledi").isGreaterThanOrEqualTo(300L);
            holder.get(10, TimeUnit.SECONDS);
            assertThat(n).as("onay kesinleşti: WHERE yeniden değerlendirildi").isZero();
            assertThat(reports.findById(id).orElseThrow().getStatus()).isEqualTo("APPROVED");
        } finally {
            pool.shutdownNow();
        }

        Long id2 = reports.saveAndFlush(report(team, 45, "DRAFT")).getId();
        assertThat(reports.claimSubmit(id2, "Ekip", AT, "TOK2", "2026-11-28T08:00:00", 80)).isEqualTo(1);
        assertThat(reports.writeKpiSnapshot(id2, AT, "TOK2", "{\"v\":1}")).isEqualTo(1);
        assertThat(reports.writeKpiSnapshot(id2, "2026-11-20T08:00:00", "TOK2", "{\"v\":9}")).as("başka gönderim").isZero();
        assertThat(reports.claimWithdraw(id2, "Ekip", "2026-11-21T09:00:00")).isEqualTo(1);
        WeeklyReport db = reports.findById(id2).orElseThrow();
        assertThat(db.getStatus()).isEqualTo("DRAFT");
        assertThat(db.getApprovalToken()).isEqualTo("TOK2");
        assertThat(db.getApprovalTokenExpiresAt()).isNull();
        assertThat(db.getKpiSnapshot()).isEqualTo("{\"v\":1}");
        assertThat(reports.claimApproveByToken(id2, "TOK2", "PO", "2026-11-21T09:01:00")).isZero();
        assertThat(reports.claimRejectByToken(id2, "TOK2", "not", "PO", "2026-11-21T09:01:00")).isZero();
        assertThat(reports.writeKpiSnapshot(id2, AT, "TOK2", "{\"v\":2}")).as("DRAFT").isZero();
        assertThat(reports.claimSubmit(id2, "Ekip", "2026-11-21T10:00:00", "TOK3", "2026-11-28T10:00:00", null)).isEqualTo(1);
        WeeklyReport re = reports.findById(id2).orElseThrow();
        assertThat(re.getKpiSnapshot()).as("yeniden gönderim temizler").isNull();
        // D4: eski belirteç "yerini yenisine bıraktı" olarak saklanır (SET eski satır değerini okur — PostgreSQL'de de)
        assertThat(re.getApprovalToken()).isEqualTo("TOK3");
        assertThat(re.getSupersededApprovalToken()).isEqualTo("TOK2");
        assertThat(reports.findFirstBySupersededApprovalToken("TOK2")).map(WeeklyReport::getId).contains(id2);
        // D11: eski gönderimin belirteciyle görüntü yeni döngüye yazılamaz
        assertThat(reports.writeKpiSnapshot(id2, "2026-11-21T10:00:00", "TOK2", "{\"v\":3}")).isZero();
        // O1 / D1: eski sürümle karar / geri çekme 0 satır; açılan sürüm kazanır
        int v = re.getVersion();
        assertThat(reports.claimWithdrawAtVersion(id2, v - 2, "Ekip", "2026-11-21T10:01:00")).isZero();
        assertThat(reports.claimApproveAtVersion(id2, v - 2, "PO", "2026-11-21T10:01:00")).isZero();
        assertThat(reports.claimRejectAtVersion(id2, v + 1, "not", "PO", "2026-11-21T10:01:00")).isZero();
        assertThat(reports.claimApproveAtVersion(id2, v, "PO", "2026-11-21T10:01:00")).isEqualTo(1);
        assertThat(reports.findById(id2).orElseThrow().getStatus()).isEqualTo("APPROVED");
    }

    @Test
    @DisplayName("bildirim kutusu + onaylayıcı satırları: dar sütunlar, sayfa tavanı, PostgreSQL'de bağlanır")
    void inboxAndApproverRowsOnPostgres() {
        WeeklyReportRepository reports = PostgresIt.app().bean(WeeklyReportRepository.class);
        AppUserRepository users = PostgresIt.app().bean(AppUserRepository.class);
        long team = 941_000L + (long) (Math.random() * 10_000);
        WeeklyReport p = report(team, 40, "PENDING_APPROVAL");
        p.setSubmittedAt(AT); p.setSubmittedBy("Ali");
        Long pid = reports.saveAndFlush(p).getId();
        WeeklyReport rej = report(team, 41, "REJECTED");
        rej.setRejectedAt(AT); rej.setRejectedBy("PO");
        Long rid = reports.saveAndFlush(rej).getId();

        List<Object[]> rows = reports.findInboxOpenRows("2026-10-01T00:00:00", PageRequest.of(0, 500));
        List<Object[]> mine = rows.stream().filter(r -> r[1] != null && ((Number) r[1]).longValue() == team).toList();
        assertThat(mine).extracting(r -> ((Number) r[0]).longValue()).containsExactly(rid, pid);
        assertThat(mine.get(0)).hasSize(9);
        assertThat(mine.get(0)[7]).isEqualTo(AT);

        AppUser u = new AppUser();
        u.setUsername("wr-pg-po-" + team); u.setTeamId(team); u.setActive(true); u.setOrgRole("PO"); u.setSystemRole("USER");
        u.setEmail("po-" + team + "@example.com"); u.setDisplayName("PO Kişi");
        Long uid = users.saveAndFlush(u).getId();
        List<Object[]> ap = users.findActiveApproverRowsByTeam(team, PageRequest.of(0, 500));
        assertThat(ap).hasSize(1);
        assertThat(((Number) ap.get(0)[0]).longValue()).isEqualTo(uid);
        assertThat(ap.get(0)[6]).isEqualTo("PO");
    }

    @Test
    @DisplayName("olaylar + kesintiler + 'Sistemden ekle' uçtan uca PostgreSQL'de (EXISTS envanter ön süzgeci, CASE … IN bağlamı)")
    void factsOnPostgres() {
        IncidentRecordRepository incidents = PostgresIt.app().bean(IncidentRecordRepository.class);
        IncidentPostmortemRepository postmortems = PostgresIt.app().bean(IncidentPostmortemRepository.class);
        AlertEventRepository alerts = PostgresIt.app().bean(AlertEventRepository.class);
        CertificateInventoryRepository inventory = PostgresIt.app().bean(CertificateInventoryRepository.class);
        WeeklyReportFactsService facts = PostgresIt.app().bean(WeeklyReportFactsService.class);
        long team = 951_000L + (long) (Math.random() * 10_000);
        // 2026-W46: Pzt 9 Kasım 00:00 İstanbul = 8 Kasım 21:00 UTC
        String from = "2026-11-08T21:00:00", to = "2026-11-15T21:00:00";

        IncidentRecord i = new IncidentRecord();
        i.setTitle("PG olay"); i.setOccurredAt("2026-11-10T10:00:00"); i.setSeverity("HIGH"); i.setStatus("RESOLVED");
        i.setCategory("APPLICATION"); i.setTeamId(team); i.setSlaBreached(true); i.setDurationMinutes(null);
        Long iid = incidents.saveAndFlush(i).getId();
        IncidentPostmortem pm = new IncidentPostmortem();
        pm.setIncidentId(iid); pm.setStatus("DRAFT");
        postmortems.saveAndFlush(pm);
        assertThat(incidents.countWeeklySlaBreached(team, from, to)).isEqualTo(1L);
        assertThat(incidents.countWeeklyOpenPostmortems(team, from, to)).isEqualTo(1L);
        assertThat(incidents.findWeeklyFacts(team, from, to, PageRequest.of(0, 51))).hasSize(1);

        String host = "wr-pg-" + team + ".example.com";
        CertificateInventory c = new CertificateInventory();
        c.setDomain(host); c.setPort(443); c.setTeamId(team + 1); c.setUgTeamId(team); c.setActive(true);
        inventory.saveAndFlush(c);
        AlertEvent port = new AlertEvent();
        port.setDomain(host); port.setAlertType("PORT_DOWN"); port.setAlertLevel("HIGH"); port.setAcknowledged(false);
        port.setResolved(true); port.setCreatedAt("2026-11-10T07:00:00"); port.setResolvedAt("2026-11-10T08:00:00");
        port.setContextJson("{}");
        Long portId = alerts.saveAndFlush(port).getId();
        AlertEvent other = new AlertEvent();
        other.setDomain(host); other.setAlertType("HTTP_DOWN"); other.setAlertLevel("HIGH"); other.setAcknowledged(false);
        other.setResolved(false); other.setCreatedAt("2026-11-10T07:00:00"); other.setTeamId(team + 2);
        other.setContextJson("{\"team_id\":" + (team + 2) + "}");
        alerts.saveAndFlush(other);

        WeeklyReport r = report(team, 46, "DRAFT");
        r.setId(1L);
        Map<String, Object> inc = facts.facts(r, "incidents");
        @SuppressWarnings("unchecked") List<Map<String, Object>> incRows = (List<Map<String, Object>>) inc.get("rows");
        assertThat(incRows).hasSize(1);
        assertThat(incRows.get(0)).containsEntry("id", iid).containsEntry("postmortem_status", "DRAFT")
                .containsEntry("sla_breached", true);
        assertThat(incRows.get(0).get("duration_minutes")).isNull();

        Map<String, Object> out = facts.facts(r, "outages");
        @SuppressWarnings("unchecked") List<Map<String, Object>> outRows = (List<Map<String, Object>>) out.get("rows");
        assertThat(outRows).extracting(m -> m.get("alert_id")).as("UG takımı türev Port'u görür, başka takımın HTTP'sini değil")
                .containsExactly(portId);
        assertThat(outRows.get(0)).containsEntry("minutes_in_week", 60L);

        assertThat(facts.facts(r, "maintenance").get("rows")).isNotNull();
        assertThat(facts.facts(r, "renewals").get("rows")).isNotNull();
    }

    @Test
    @DisplayName("M2 görsel kullanım adayları PostgreSQL'de: TEXT üzerinde LIKE, takım + kendisi hariç + yükleme sonrası, anahtar kümeli sayfa; zaman aşımı ipucu bağlanır")
    void imageReferenceCandidatesOnPostgres() {
        WeeklyReportRepository reports = PostgresIt.app().bean(WeeklyReportRepository.class);
        long team = 951_000L + (long) (Math.random() * 10_000);
        String ref = "{\"item1\":{\"notes_md\":\"![g](/api/weekly-reports/images/12)\"}}";
        WeeklyReport own = report(team, 40, "DRAFT"); own.setContentJson(ref); own.setUpdatedAt("2026-11-20T10:00:00");
        Long ownId = reports.saveAndFlush(own).getId();
        WeeklyReport a = report(team, 41, "DRAFT"); a.setContentJson(ref); a.setUpdatedAt("2026-11-20T11:00:00");
        Long aId = reports.saveAndFlush(a).getId();
        WeeklyReport old = report(team, 42, "DRAFT"); old.setContentJson(ref); old.setUpdatedAt("2026-11-19T09:00:00");
        Long oldId = reports.saveAndFlush(old).getId();
        WeeklyReport other = report(team + 1, 41, "DRAFT"); other.setContentJson(ref); other.setUpdatedAt("2026-11-20T11:00:00");
        reports.saveAndFlush(other);
        WeeklyReport pre = report(team, 43, "DRAFT");
        pre.setContentJson("{\"n\":\"/api/weekly-reports/images/123\"}"); pre.setUpdatedAt("2026-11-21T08:00:00");
        Long preId = reports.saveAndFlush(pre).getId();

        String pattern = "%/api/weekly-reports/images/12%";
        assertThat(reports.findImageReferenceCandidates(team, ownId, 0L, "2026-11-20T09:50:00", pattern, PageRequest.of(0, 50)))
                .extracting(r -> ((Number) r[0]).longValue()).containsExactly(aId, preId);
        assertThat(reports.findImageReferenceCandidates(team, ownId, aId, "2026-11-20T09:50:00", pattern, PageRequest.of(0, 1)))
                .extracting(r -> ((Number) r[0]).longValue()).containsExactly(preId);
        assertThat(reports.findImageReferenceCandidates(team, ownId, 0L, "", pattern, PageRequest.of(0, 50)))
                .extracting(r -> ((Number) r[0]).longValue()).containsExactly(aId, oldId, preId);
        // doğrulama: önek eşleşmesi (123) Java'da elenir
        List<Object[]> rows = reports.findImageReferenceCandidates(team, ownId, 0L, "", pattern, PageRequest.of(0, 50));
        assertThat(rows.stream().filter(r -> WeeklyReportService.referencesImage(String.valueOf(r[2]), 12L)).count()).isEqualTo(2);
    }
}
