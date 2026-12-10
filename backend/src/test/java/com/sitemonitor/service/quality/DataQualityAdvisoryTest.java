package com.sitemonitor.service.quality;

import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.service.noc.NocType;
import com.sitemonitor.service.quality.DataQualityEvaluator.Advice;
import com.sitemonitor.service.quality.DataQualityEvaluator.AdvisoryFinding;
import com.sitemonitor.service.quality.DataQualityEvaluator.Bucket;
import com.sitemonitor.service.quality.DataQualityEvaluator.Evaluation;
import com.sitemonitor.service.quality.DataQualitySource.ContactLink;
import com.sitemonitor.service.quality.DataQualitySource.MonitorFact;
import com.sitemonitor.service.quality.DataQualitySource.TeamFact;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Öneri 13 — danışma denetimleri: doğruluk tablosu, kovalar ve PUANA HİÇ GİRMEMESİ (kullanıcı kararı). Puan
 * alanlarının danışma girdisinden bağımsız olduğu, aynı girdinin danışma bulgulu ve bulgusuz hâlinin birebir aynı
 * puan / bulgu sayısı / kural sayaçları ürettiğiyle pinlenir.
 */
class DataQualityAdvisoryTest {

    private static final Instant NOW = Instant.parse("2026-12-10T09:00:00Z");

    private static Evaluation eval(DataQualityFixtures fx) {
        return DataQualityEvaluator.evaluate(fx.facts(), NOW);
    }

    private static Advice adv(Bucket b, DataQualityAdvisory a) {
        return b.advisories().get(a);
    }

    private static MonitorFact silent(DataQualityFixtures fx, long id, Long team, boolean active, boolean silent) {
        MonitorFact m = new MonitorFact(NocType.HTTP, id, "m" + id, "https://m" + id + ".example.com", team, active,
                true, "G", null, null, silent);
        fx.add(m);
        return m;
    }

    @Test
    @DisplayName("PUAN DEĞİŞMEZ: her danışma bulgusu açıkken ve kapalıyken kural sayaçları, puan ve bulgu sayısı birebir aynı")
    void advisoriesNeverChangeTheScore() {
        DataQualityFixtures bad = scenario();
        DataQualityFixtures good = scenario();
        good.certGuideTeams.add(1L);
        good.oncallTeams.add(1L);
        good.contactLinks.clear();
        good.monitors.replaceAll(m -> new MonitorFact(m.type(), m.id(), m.name(), m.target(), m.teamId(), m.active(),
                m.standalone(), m.groupName(), m.dupKey(), m.updatedAt(), false));
        Evaluation a = eval(bad);
        Evaluation b = eval(good);
        assertThat(a.team(1L).advisories().values().stream().mapToInt(Advice::failing).sum()).isEqualTo(4);
        assertThat(b.team(1L).advisories().values().stream().mapToInt(Advice::failing).sum()).isZero();
        for (Bucket[] pair : new Bucket[][]{{a.org(), b.org()}, {a.team(1L), b.team(1L)}, {a.unassigned(), b.unassigned()}}) {
            assertThat(pair[0].counts()).isEqualTo(pair[1].counts());
            assertThat(pair[0].score()).isEqualTo(pair[1].score());
            assertThat(pair[0].findingCount()).isEqualTo(pair[1].findingCount());
            assertThat(pair[0].items()).isEqualTo(pair[1].items());
        }
        // danışma kodu kural sayaçlarında asla yok
        assertThat(a.org().counts().keySet()).extracting(Enum::name)
                .doesNotContainAnyElementsOf(DataQualityAdvisory.CODES);
    }

    private static DataQualityFixtures scenario() {
        DataQualityFixtures fx = new DataQualityFixtures().team(1, "Ödeme");
        CertificateInventory r = fx.inv(10, "pay.example.com", 1L);
        r.setTier(1);
        silent(fx, 5, 1L, true, true);
        fx.contactLinks.add(new ContactLink(70, 1L, true, false));
        return fx;
    }

    @Test
    @DisplayName("MON_SILENT: yalnız aktif izleme payda; sessiz olan bulgu; sahipsiz izleme Sahipsiz kovasında")
    void monSilent() {
        DataQualityFixtures fx = new DataQualityFixtures().team(1, "A");
        silent(fx, 1, 1L, true, true);
        silent(fx, 2, 1L, true, false);
        silent(fx, 3, 1L, false, true);   // duraklatılmış — sayılmaz
        silent(fx, 4, null, true, true);  // sahipsiz
        Evaluation e = eval(fx);
        assertThat(adv(e.team(1L), DataQualityAdvisory.MON_SILENT)).extracting(Advice::eligible, Advice::failing)
                .containsExactly(2, 1);
        assertThat(adv(e.team(1L), DataQualityAdvisory.MON_SILENT).findings()).extracting(AdvisoryFinding::id)
                .containsExactly(1L);
        assertThat(adv(e.unassigned(), DataQualityAdvisory.MON_SILENT).failing()).isEqualTo(1);
        assertThat(adv(e.org(), DataQualityAdvisory.MON_SILENT)).extracting(Advice::eligible, Advice::failing)
                .containsExactly(3, 2);
        AdvisoryFinding f = adv(e.team(1L), DataQualityAdvisory.MON_SILENT).findings().get(0);
        assertThat(f.kind()).isEqualTo("monitor");
        assertThat(f.type()).isEqualTo("HTTP");
    }

    @Test
    @DisplayName("INV_NO_RUNBOOK: katman 1–2 aktif kayıt; SY ya da UG takımında cert kılavuzu varsa temiz; katman 3 / pasif / sahipsiz sayılmaz")
    void invNoRunbook() {
        DataQualityFixtures fx = new DataQualityFixtures().team(1, "A").team(2, "B");
        fx.certGuideTeams.add(2L);
        fx.inv(10, "a.example.com", 1L).setTier(1);                  // kılavuzsuz → bulgu
        CertificateInventory ug = fx.inv(11, "b.example.com", 1L);   // UG takımında kılavuz var → temiz
        ug.setUgTeamId(2L);
        fx.inv(12, "c.example.com", 2L);                             // SY kılavuzlu → temiz
        fx.inv(13, "d.example.com", 1L).setTier(3);                  // katman 3 → yok
        fx.inv(14, "e.example.com", 1L).setActive(false);            // pasif → yok
        fx.inv(15, "f.example.com", null).setTier(1);                // sahipsiz → yok (INV_NO_TEAM kapsar)
        Evaluation e = eval(fx);
        Advice a = adv(e.team(1L), DataQualityAdvisory.INV_NO_RUNBOOK);
        assertThat(a).extracting(Advice::eligible, Advice::failing).containsExactly(2, 1);
        assertThat(a.findings()).extracting(AdvisoryFinding::name).containsExactly("a.example.com");
        assertThat(a.findings().get(0).detail()).containsEntry("tier", 1);
        assertThat(adv(e.team(2L), DataQualityAdvisory.INV_NO_RUNBOOK).failing()).isZero();
        assertThat(e.unassigned().advisories()).doesNotContainKey(DataQualityAdvisory.INV_NO_RUNBOOK);
    }

    @Test
    @DisplayName("TEAM_NO_ONCALL: katman 1 aktif kaydı (SY ya da UG) olan takım payda; etkin çizelgesi yoksa bulgu")
    void teamNoOncall() {
        DataQualityFixtures fx = new DataQualityFixtures().team(1, "A").team(2, "B").team(3, "C");
        fx.oncallTeams.add(2L);
        CertificateInventory r = fx.inv(10, "a.example.com", 1L);
        r.setTier(1);
        r.setUgTeamId(2L);
        fx.inv(11, "c.example.com", 3L);   // katman 2 → C payda dışı
        Evaluation e = eval(fx);
        assertThat(adv(e.team(1L), DataQualityAdvisory.TEAM_NO_ONCALL)).extracting(Advice::eligible, Advice::failing)
                .containsExactly(1, 1);
        assertThat(adv(e.team(1L), DataQualityAdvisory.TEAM_NO_ONCALL).findings().get(0).detail()).containsEntry("tier1", 1);
        assertThat(adv(e.team(2L), DataQualityAdvisory.TEAM_NO_ONCALL).failing()).isZero();
        assertThat(e.team(3L).advisories()).doesNotContainKey(DataQualityAdvisory.TEAM_NO_ONCALL);
    }

    @Test
    @DisplayName("TEAM_ESCALATION_PASSIVE: pasif ve silinmiş hesap ayrı sayılır; hepsi aktifse temiz; bağlı kişisi olmayan takım payda dışı")
    void teamEscalationPassive() {
        DataQualityFixtures fx = new DataQualityFixtures().team(1, "A").team(2, "B").team(3, "C");
        fx.contactLinks.add(new ContactLink(1, 1L, true, false));
        fx.contactLinks.add(new ContactLink(2, 1L, false, false));
        fx.contactLinks.add(new ContactLink(3, 1L, true, true));
        fx.contactLinks.add(new ContactLink(4, 2L, true, true));
        Evaluation e = eval(fx);
        Advice a = adv(e.team(1L), DataQualityAdvisory.TEAM_ESCALATION_PASSIVE);
        assertThat(a).extracting(Advice::eligible, Advice::failing).containsExactly(1, 1);
        assertThat(a.findings().get(0).detail()).containsEntry("passive", 1).containsEntry("deleted", 1);
        assertThat(a.findings().get(0).kind()).isEqualTo("team");
        assertThat(adv(e.team(2L), DataQualityAdvisory.TEAM_ESCALATION_PASSIVE).failing()).isZero();
        assertThat(e.team(3L).advisories()).doesNotContainKey(DataQualityAdvisory.TEAM_ESCALATION_PASSIVE);
    }

    @Test
    @DisplayName("okunamayan girdi → öneri bilinmiyor (sayılmaz, hiçbir kovada 'temiz' değil); MON_SILENT her zaman bilinir")
    void unknownInputs() {
        DataQualityFixtures fx = new DataQualityFixtures().team(1, "A");
        fx.inv(10, "a.example.com", 1L).setTier(1);
        fx.contactLinks.add(new ContactLink(1, 1L, true, false));
        fx.certGuideTeams = null;
        fx.oncallTeams = null;
        fx.contactLinks = null;
        Evaluation e = eval(fx);
        assertThat(e.unknownAdvisories()).containsExactlyInAnyOrder(DataQualityAdvisory.INV_NO_RUNBOOK,
                DataQualityAdvisory.TEAM_NO_ONCALL, DataQualityAdvisory.TEAM_ESCALATION_PASSIVE);
        assertThat(e.team(1L).advisories().keySet()).doesNotContain(DataQualityAdvisory.INV_NO_RUNBOOK,
                DataQualityAdvisory.TEAM_NO_ONCALL, DataQualityAdvisory.TEAM_ESCALATION_PASSIVE);
    }

    @Test
    @DisplayName("eski Facts kurucusu (danışma girdisiz) → üç öneri bilinmiyor, hesap aynı")
    void legacyFactsConstructor() {
        DataQualityFixtures fx = new DataQualityFixtures().team(1, "A");
        fx.inv(10, "a.example.com", 1L);
        DataQualitySource.Facts full = fx.facts();
        DataQualitySource.Facts legacy = new DataQualitySource.Facts(full.teams(), full.activeMembers(), full.escalation(),
                full.teamsWithGroupAddress(), full.inventory(), full.hygieneCodes(), full.hygieneErrors(), full.errorCounts(),
                full.monitors(), full.pausedSince(), full.noc());
        Evaluation e = DataQualityEvaluator.evaluate(legacy, NOW);
        assertThat(e.unknownAdvisories()).hasSize(3);
        assertThat(e.team(1L).score()).isEqualTo(eval(fx).team(1L).score());
    }

    @Test
    @DisplayName("pasif takım sıralamaya girmez; ayrıntıda kullanıcı kimliği yok")
    void passiveTeamAndNoUserIds() {
        DataQualityFixtures fx = new DataQualityFixtures().team(1, "A");
        fx.teamFact(new TeamFact(2, "Eski", false, true, true, true, false, false));
        fx.contactLinks.add(new ContactLink(1, 2L, true, false));
        fx.contactLinks.add(new ContactLink(2, 1L, false, false));
        Evaluation e = eval(fx);
        assertThat(e.team(2L)).isNull();
        for (Advice a : e.team(1L).advisories().values()) {
            for (AdvisoryFinding f : a.findings()) {
                assertThat(f.detail().keySet()).doesNotContain("user_id", "contact_id");
                for (Object v : f.detail().values()) assertThat(v).isNotInstanceOf(Map.class);
            }
        }
        assertThat(Set.copyOf(DataQualityAdvisory.CODES)).hasSize(4);
        assertThat(List.copyOf(DataQualityAdvisory.CODES)).containsExactly("MON_SILENT", "INV_NO_RUNBOOK",
                "TEAM_NO_ONCALL", "TEAM_ESCALATION_PASSIVE");
    }
}
