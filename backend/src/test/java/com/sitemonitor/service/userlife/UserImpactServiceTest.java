package com.sitemonitor.service.userlife;

import com.sitemonitor.service.userlife.UserImpactService.Analysis;
import com.sitemonitor.service.userlife.UserImpactService.Item;
import com.sitemonitor.service.userlife.UserImpactService.UserImpact;
import com.sitemonitor.service.userlife.UserLifecycleQueries.ContactRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.GroupRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.ScheduleRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.TeamRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Ayrılış etki analizi (Y2 §5): ciddiyet kuralları (tek kişi = critical, rol el değiştirir = warning, pasif kayıt = info),
 * küme / ortak kutu kuralı, kablo biçiminde başka takımın kalemleri yalnız SAYI ({@code hidden}) olarak döner, okunamayan
 * bölümler adıyla {@code unreadable} listesine yazılır — "yok" demez.
 */
class UserImpactServiceTest {

    UserLifecycleQueries q;
    UserImpactService svc;

    static UserRow user(long id, String email, Long team) {
        return new UserRow(id, "N" + id, "Ad " + id, email, "USER", "LDAP", true, team, null, null, null, null);
    }

    static ContactRow contact(long id, Long userId, Long teamId, String email, String level, boolean active) {
        return new ContactRow(id, userId, teamId, "Kişi " + id, email, level, active);
    }

    @BeforeEach
    void setUp() {
        q = mock(UserLifecycleQueries.class);
        svc = new UserImpactService(q);
        svc.setClock(Clock.fixed(Instant.parse("2026-12-03T08:00:00Z"), ZoneOffset.UTC));
        when(q.users(anyCollection())).thenReturn(List.of(user(4, "A4@x.com", 1L), user(5, "shared@x.com", 2L)));
        when(q.teams()).thenReturn(List.of(
                new TeamRow(1, "Ödeme", true, 4L, null, null),
                new TeamRow(2, "Kart", true, null, 4L, "kart@x.com, a4@x.com"),
                new TeamRow(3, "Altyapı", true, null, null, "a4@x.com")));
        // a4 yalnız kümedeki 4'ün; shared@x.com kümede OLMAYAN etkin 9'un da adresi → gitmez.
        when(q.activeOwnersOfEmails(anyCollection())).thenReturn(Map.of("a4@x.com", Set.of(4L), "shared@x.com", Set.of(5L, 9L)));
        when(q.contactsOf(anyCollection(), anyCollection())).thenReturn(List.of(
                contact(10, 4L, 1L, null, "WARNING", true),
                contact(12, 4L, 2L, null, "HIGH", true),
                contact(14, 4L, 3L, null, "WARNING", false),
                contact(20, null, 3L, "shared@x.com", "WARNING", true)));
        when(q.contactsOfTeams(anyCollection())).thenReturn(List.of(
                contact(10, 4L, 1L, null, "WARNING", true),
                contact(11, 8L, 1L, null, "WARNING", true),          // pasif kişiye bağlı → sayılmaz
                contact(12, 4L, 2L, null, "HIGH", true),
                contact(13, null, 2L, "other@x.com", "WARNING", true), // takım 2'de kalan teslim edilebilir kişi
                contact(14, 4L, 3L, null, "WARNING", false),
                contact(20, null, 3L, "shared@x.com", "WARNING", true)));
        when(q.activeFlags(anyCollection())).thenReturn(Map.of(4L, true, 8L, false));
        when(q.activeGroups()).thenReturn(List.of(
                new GroupRow(30, 1, "Yalnız A4", "a4@x.com", true),
                new GroupRow(31, 1, "Ortak", "a4@x.com, shared@x.com", false)));
    }

    static List<String> rows(UserImpact ui) {
        return ui.items().stream().map(i -> i.category() + ":" + i.severity() + ":" + i.teamId()).toList();
    }

    @Test
    void severities_soleIsCritical_roleIsWarning_inactiveIsInfo_sortedBySeverity() {
        Analysis a = svc.analyze(List.of(4L, 5L));
        assertThat(a.unreadable()).isEmpty();
        UserImpact u4 = a.byUser().get(4L);
        assertThat(rows(u4)).containsExactly(
                "ESCALATION_CONTACT:critical:1",   // takım 1'de kalan etkin kişi yok (11 pasif hesaba bağlı)
                "NOTIFICATION_GROUP:critical:1",   // grubun tek teslim edilebilir adresi
                "TEAM_ADDRESS:critical:3",         // takım 3 adresinde başka adres yok
                "TEAM_LEADER:warning:1",
                "TEAM_MANAGER:warning:2",
                "ESCALATION_CONTACT:warning:2",    // takım 2'de 13 kalıyor
                "NOTIFICATION_GROUP:warning:1",    // ortak grupta shared@x.com kalıyor
                "TEAM_ADDRESS:warning:2",          // kart@x.com kalıyor
                "ESCALATION_CONTACT:info:3");      // zaten pasif kişi kaydı
        Item sole = u4.items().get(0);
        assertThat(sole.fields().get("sole_levels")).isEqualTo(List.of("WARNING", "HIGH", "CRITICAL"));
        assertThat(sole.fields().get("via")).isEqualTo("user");
        assertThat(u4.count(UserImpactService.SEV_CRITICAL)).isEqualTo(3);

        // 5'in adresi küme dışındaki etkin 9'da da var → adres eşleşmesiyle hiçbir şey etkilenmez.
        assertThat(a.byUser().get(5L).items()).isEmpty();
        assertThat(a.teamNames()).containsEntry(1L, "Ödeme").containsEntry(3L, "Altyapı");
    }

    @Test
    void clusterRule_twoPeopleTogetherEmptyALevel() {
        // Takım 2'de iki kişi aynı seviyede: tek tek ikisi de "tek" değil, birlikte gidince seviye boşalır.
        when(q.users(anyCollection())).thenReturn(List.of(user(4, "a4@x.com", 1L), user(6, "b6@x.com", 2L)));
        when(q.activeOwnersOfEmails(anyCollection())).thenReturn(Map.of("a4@x.com", Set.of(4L), "b6@x.com", Set.of(6L)));
        when(q.contactsOf(anyCollection(), anyCollection())).thenReturn(List.of(contact(40, 4L, 2L, null, "WARNING", true),
                contact(41, 6L, 2L, null, "WARNING", true)));
        when(q.contactsOfTeams(anyCollection())).thenReturn(List.of(contact(40, 4L, 2L, null, "WARNING", true),
                contact(41, 6L, 2L, null, "WARNING", true)));
        when(q.activeFlags(anyCollection())).thenReturn(Map.of(4L, true, 6L, true));
        when(q.activeGroups()).thenReturn(List.of());

        Analysis both = svc.analyze(List.of(4L, 6L));
        assertThat(both.byUser().get(4L).items()).filteredOn(i -> "ESCALATION_CONTACT".equals(i.category()))
                .extracting(Item::severity).containsExactly(UserImpactService.SEV_CRITICAL);
        assertThat(both.byUser().get(6L).items()).filteredOn(i -> "ESCALATION_CONTACT".equals(i.category()))
                .extracting(Item::severity).containsExactly(UserImpactService.SEV_CRITICAL);

        when(q.users(anyCollection())).thenReturn(List.of(user(4, "a4@x.com", 1L)));
        when(q.activeOwnersOfEmails(anyCollection())).thenReturn(Map.of("a4@x.com", Set.of(4L)));
        Analysis alone = svc.analyze(List.of(4L));
        assertThat(alone.byUser().get(4L).items()).filteredOn(i -> "ESCALATION_CONTACT".equals(i.category()))
                .extracting(Item::severity).containsExactly(UserImpactService.SEV_WARNING);
    }

    @Test
    void oncall_soleMemberCritical_disabledScheduleInfo() {
        when(q.schedules()).thenReturn(List.of(new ScheduleRow(1, true, "4,8"), new ScheduleRow(2, false, "4")));
        Analysis a = svc.analyze(List.of(4L));
        assertThat(rows(a.byUser().get(4L))).contains("ONCALL_MEMBER:critical:1", "ONCALL_MEMBER:info:2");
        Item on = a.byUser().get(4L).items().stream()
                .filter(i -> "ONCALL_MEMBER".equals(i.category()) && Long.valueOf(1L).equals(i.teamId())).findFirst().orElseThrow();
        assertThat(on.fields()).containsEntry("sole_member", true).containsEntry("remaining_active", 0);
    }

    @Test
    void unreadableSections_namedNotEmpty_otherSectionsStillRead() {
        when(q.activeOwnersOfEmails(anyCollection())).thenThrow(new IllegalStateException("db"));
        when(q.schedules()).thenThrow(new IllegalStateException("db"));
        when(q.nocEntriesOf(anyCollection())).thenThrow(new IllegalStateException("db"));
        Analysis a = svc.analyze(List.of(4L, 5L));
        // Adres sahipleri okunamayınca eskalasyon VE grup bölümleri "okunamadı" — sessizce "yok" değil.
        assertThat(a.unreadable()).containsExactly("escalation", "oncall", "noc", "groups");
        assertThat(a.unreadable()).allSatisfy(s -> assertThat(UserImpactService.SECTIONS).contains(s));
        // Takım liderliği / müdürlüğü okunmaya devam eder.
        assertThat(rows(a.byUser().get(4L))).containsExactly("TEAM_LEADER:warning:1", "TEAM_MANAGER:warning:2");

        Map<String, Object> wire = UserImpactService.toWire(a.byUser().get(4L), a, t -> true, true);
        assertThat(wire.get("unreadable")).isEqualTo(List.of("escalation", "oncall", "noc", "groups"));
    }

    @Test
    void emptyInput_noQueries_noItems() {
        Analysis a = svc.analyze(List.of());
        assertThat(a.byUser()).isEmpty();
        assertThat(a.unreadable()).isEmpty();
    }

    @Test
    void toWire_otherTeamsItemsOnlyCounted_teamlessAlwaysVisible() {
        Analysis a = svc.analyze(List.of(4L, 5L));
        Map<String, Object> wire = UserImpactService.toWire(a.byUser().get(4L), a, t -> t == 1L, true);
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) wire.get("counts");
        // Görünen: takım 1'deki eskalasyon (critical), grup (critical), lider (warning), ortak grup (warning).
        assertThat(counts).containsEntry("critical", 2).containsEntry("warning", 2).containsEntry("info", 0)
                .containsEntry("hidden", 5);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) wire.get("items");
        assertThat(items).allSatisfy(r -> assertThat(r.get("team_id")).isEqualTo(1L));
        assertThat(items).allSatisfy(r -> assertThat(r.get("team_name")).isEqualTo("Ödeme"));
        // Başka takımın grup / kişi adları sızmaz.
        assertThat(wire.toString()).doesNotContain("Kart").doesNotContain("Altyapı");

        // Takımsız kalem (olay aksiyonları) kapsam ne olursa olsun görünür; başlıklar yalnız istenince.
        UserImpact ui = new UserImpact(a.byUser().get(4L).user(), List.of(new Item("INCIDENT_ACTIONS",
                UserImpactService.SEV_WARNING, null, Map.of("open", 2, "actions", List.of(Map.of("title", "Gizli başlık"))))));
        Map<String, Object> hiddenTitles = UserImpactService.toWire(ui, a, t -> false, false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) hiddenTitles.get("items");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("open", 2).doesNotContainKey("actions");
        assertThat(UserImpactService.toWire(ui, a, t -> false, true).toString()).contains("Gizli başlık");
    }

    @Test
    void summaryOf_countsAndCodesWithoutInfo() {
        Analysis a = svc.analyze(List.of(4L, 5L));
        Map<String, Object> s = UserImpactService.summaryOf(a.byUser().get(4L));
        assertThat(s).containsEntry("critical", 3).containsEntry("warning", 5).containsEntry("info", 1);
        assertThat(s.get("codes")).isEqualTo(List.of("ESCALATION_CONTACT:critical", "NOTIFICATION_GROUP:critical",
                "TEAM_ADDRESS:critical", "TEAM_LEADER", "TEAM_MANAGER", "ESCALATION_CONTACT"));
    }
}
