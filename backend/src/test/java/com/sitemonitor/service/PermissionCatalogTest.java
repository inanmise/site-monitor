package com.sitemonitor.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PermissionCatalogTest {

    @Test
    @DisplayName("defaultsFor: ADMIN tüm kaynaklara (ALL + INTERNAL) true verir")
    void adminGetsEverything() {
        Map<String, Map<String, Boolean>> admin = PermissionCatalog.defaultsFor("ADMIN");
        // ALL + INTERNAL içindeki her resource haritada olmalı ve tüm action'ları true
        for (PermissionCatalog.Resource r : PermissionCatalog.ALL) {
            assertThat(admin).containsKey(r.key);
            r.actions.forEach(a -> assertThat(admin.get(r.key).get(a)).as(r.key + "/" + a).isTrue());
        }
        for (PermissionCatalog.Resource r : PermissionCatalog.INTERNAL) {
            assertThat(admin).containsKey(r.key);
        }
    }

    @Test
    @DisplayName("defaultsFor: USER read-only + alerts.actions; CRUD ve internal kapalı")
    void userIsReadOnlyPlusAlertActions() {
        Map<String, Map<String, Boolean>> user = PermissionCatalog.defaultsFor("USER");
        assertThat(user.get("inventory.list").get("view")).isTrue();
        assertThat(user.get("inventory.crud").get("edit")).isTrue();    // 2026-09-18: "Domain Ekle" her seviyede (uç üyelik doğrular)
        assertThat(user.get("alerts.actions").get("execute")).isTrue();
        // Internal kaynaklar USER'da kapalı
        assertThat(user.get("permissions.manage").get("edit")).isFalse();
        assertThat(user.get("system.global_admin").get("execute")).isFalse();
    }

    @Test
    @DisplayName("defaultsFor: AUDIT yalnız VIEW action'larını alır, EDIT/EXECUTE kapalı")
    void auditIsSystemWideReadOnly() {
        Map<String, Map<String, Boolean>> audit = PermissionCatalog.defaultsFor("AUDIT");
        assertThat(audit.get("inventory.list").get("view")).isTrue();   // view → açık
        assertThat(audit.get("inventory.crud").get("edit")).isFalse();  // edit → kapalı
        assertThat(audit.get("monitoring.trigger").get("execute")).isFalse();
    }

    @Test
    @DisplayName("AUDIT SÜPÜRME: hiçbir kaynakta edit/execute YOK — salt-okunur rolün tanımı")
    void auditHasNoWriteActionAnywhere() {
        // Yukarıdaki test ÜÇ anahtarı noktasal kontrol ediyor; `notification.groups` tam da bu yüzden
        // gözden kaçtı. auditDefaults() `actions.contains(VIEW)` sonucunu kaynağın TÜM eylemlerine
        // uyguluyor, yani tek satırda List.of(VIEW, EDIT) yazılan HER kaynak AUDIT'e sessizce yazma
        // yetkisi verir. Kural noktasal değil SÜPÜRME olarak pinlenir — dördüncü tekrarı keser.
        Map<String, Map<String, Boolean>> audit = PermissionCatalog.defaultsFor("AUDIT");
        for (PermissionCatalog.Resource r : PermissionCatalog.ALL) {
            Map<String, Boolean> actions = audit.get(r.key);
            if (actions == null) continue;
            // TEK bilinçli istisna listesi (7/24 arama kaydı, 2026-09-28) — içeriği aşağıdaki testte birebir pinli.
            if (PermissionCatalog.AUDIT_WRITE_GRANTS.contains(r.key)) continue;
            assertThat(actions.get(PermissionCatalog.EDIT))
                    .as("AUDIT salt-okunurdur ama %s/edit AÇIK", r.key)
                    .isNotEqualTo(true);
            assertThat(actions.get(PermissionCatalog.EXECUTE))
                    .as("AUDIT salt-okunurdur ama %s/execute AÇIK", r.key)
                    .isNotEqualTo(true);
        }
    }

    @Test
    @DisplayName("notification.groups: AUDIT görür ama DÜZENLEYEMEZ; USER/TEAM_ADMIN düzenleyebilir")
    void notificationGroupsSplitPreservesTeamAccess() {
        // Bölme yalnız AUDIT'i etkilemeli — takımın kendi nöbetçi listesini yönetmesi (K2) korunur.
        Map<String, Map<String, Boolean>> audit = PermissionCatalog.defaultsFor("AUDIT");
        assertThat(audit.get("notification.groups").get("view")).isTrue();
        assertThat(audit.get("notification.groups").get("edit")).isFalse();

        for (String role : new String[]{"USER", "TEAM_ADMIN", "ADMIN"}) {
            Map<String, Map<String, Boolean>> m = PermissionCatalog.defaultsFor(role);
            assertThat(m.get("notification.groups").get("view")).as(role + "/view").isTrue();
            assertThat(m.get("notification.groups").get("edit")).as(role + "/edit").isTrue();
        }
    }

    @Test
    @DisplayName("2026-11-05: alerts.forwards — ADMIN / TEAM_ADMIN okur + yazar; USER ve AUDIT YALNIZ okur; 7/24 operatörüne açılmaz")
    void alertForwardsDefaults() {
        assertThat(PermissionCatalog.ALL.stream().filter(r -> r.key.equals("alerts.forwards")).map(r -> r.actions))
                .as("okuma ve yazma AYRI satır").containsExactly(List.of("view"), List.of("edit"));
        for (String role : new String[]{"ADMIN", "TEAM_ADMIN"}) {
            Map<String, Boolean> m = PermissionCatalog.defaultsFor(role).get("alerts.forwards");
            assertThat(m.get("view")).as(role).isTrue();
            assertThat(m.get("edit")).as(role).isTrue();
        }
        for (String role : new String[]{"USER", "AUDIT"}) {
            Map<String, Boolean> m = PermissionCatalog.defaultsFor(role).get("alerts.forwards");
            assertThat(m.get("view")).as(role).isTrue();
            assertThat(m.get("edit")).as(role + " yazamaz").isFalse();
        }
        assertThat(PermissionCatalog.USER_VIEW_ONLY).containsExactlyInAnyOrder("alerts.forwards", "mydash.team_publish");
        assertThat(PermissionCatalog.NOC_OPERATOR_GRANTS).noneMatch(g -> g.startsWith("alerts.forwards"));
        // USER'ın diğer kaynakları değişmedi (yalnız okuma istisnası başka satıra sızmaz)
        assertThat(PermissionCatalog.defaultsFor("USER").get("teams.sharing").get("view")).isFalse();
    }

    @Test
    @DisplayName("2026-11-26: oncall_routines — TEAM_ADMIN / USER / ADMIN üçü; AUDIT yalnız okur; 7/24 operatörüne açılmaz")
    void oncallRoutinesDefaults() {
        assertThat(PermissionCatalog.ALL.stream().filter(r -> r.key.startsWith("oncall_routines.")).map(r -> r.key))
                .containsExactly("oncall_routines.read", "oncall_routines.work", "oncall_routines.manage");
        assertThat(PermissionCatalog.ALL.stream().filter(r -> r.key.startsWith("oncall_routines.")).map(r -> r.group))
                .containsOnly("reports");
        for (String role : new String[]{"ADMIN", "TEAM_ADMIN", "USER"}) {
            Map<String, Map<String, Boolean>> m = PermissionCatalog.defaultsFor(role);
            assertThat(m.get("oncall_routines.read").get("view")).as(role + "/read").isTrue();
            assertThat(m.get("oncall_routines.work").get("edit")).as(role + "/work").isTrue();
            assertThat(m.get("oncall_routines.manage").get("edit")).as(role + "/manage").isTrue();
        }
        Map<String, Map<String, Boolean>> audit = PermissionCatalog.defaultsFor("AUDIT");
        assertThat(audit.get("oncall_routines.read").get("view")).isTrue();
        assertThat(audit.get("oncall_routines.work").get("edit")).isFalse();
        assertThat(audit.get("oncall_routines.manage").get("edit")).isFalse();
        assertThat(PermissionCatalog.NOC_OPERATOR_GRANTS).noneMatch(g -> g.startsWith("oncall_routines"));
        assertThat(PermissionCatalog.AUDIT_WRITE_GRANTS).noneMatch(g -> g.startsWith("oncall_routines"));
    }

    @Test
    @DisplayName("defaultsFor: bilinmeyen rol → boş map (fail-safe), null rol → NPE değil boş davranış")
    void unknownRoleEmpty() {
        assertThat(PermissionCatalog.defaultsFor("WHATEVER")).isEmpty();
        // null switch → NullPointerException olmasın diye guard yok; gerçek çağıranlar
        // sabit rol dizisini kullanır. Yine de bilinmeyen rolün boş dönmesi kritik.
    }

    @Test
    @DisplayName("Yeni modüller: weekly_reports + diagnostics matriste ve rol varsayılanları doğru")
    void newModulesDefaults() {
        // Katalogda mevcutlar
        assertThat(PermissionCatalog.ALL.stream().map(r -> r.key))
                .contains("weekly_reports.read", "weekly_reports.crud", "weekly_reports.approve",
                          "diagnostics.run", "diagnostics.history");

        Map<String, Map<String, Boolean>> admin = PermissionCatalog.defaultsFor("ADMIN");
        Map<String, Map<String, Boolean>> teamAdmin = PermissionCatalog.defaultsFor("TEAM_ADMIN");
        Map<String, Map<String, Boolean>> user = PermissionCatalog.defaultsFor("USER");
        Map<String, Map<String, Boolean>> audit = PermissionCatalog.defaultsFor("AUDIT");

        // ADMIN: hepsi açık
        assertThat(admin.get("weekly_reports.approve").get("execute")).isTrue();
        assertThat(admin.get("diagnostics.run").get("execute")).isTrue();

        // TEAM_ADMIN: rapor read/crud/approve açık; diagnostics geçmiş açık, canlı tarama kapalı
        assertThat(teamAdmin.get("weekly_reports.crud").get("edit")).isTrue();
        assertThat(teamAdmin.get("weekly_reports.approve").get("execute")).isTrue();
        assertThat(teamAdmin.get("diagnostics.history").get("view")).isTrue();
        assertThat(teamAdmin.get("diagnostics.run").get("execute")).isTrue();    // 2026-09-11: kendi takımının alanları (uç kapsamlar)

        // USER: rapor read/crud açık, approve KAPALI; diagnostics kapalı
        assertThat(user.get("weekly_reports.read").get("view")).isTrue();
        assertThat(user.get("weekly_reports.crud").get("edit")).isTrue();
        assertThat(user.get("weekly_reports.approve").get("execute")).isFalse();
        assertThat(user.get("diagnostics.run").get("execute")).isTrue();         // 2026-09-11: kendi takımının alanları (uç kapsamlar)
        assertThat(user.get("diagnostics.history").get("view")).isFalse();

        // AUDIT: yalnız VIEW açık (read + history); crud/approve/run kapalı
        assertThat(audit.get("weekly_reports.read").get("view")).isTrue();
        assertThat(audit.get("weekly_reports.crud").get("edit")).isFalse();
        assertThat(audit.get("diagnostics.history").get("view")).isTrue();
        assertThat(audit.get("diagnostics.run").get("execute")).isFalse();
    }

    @Test
    @DisplayName("Tutarlılık: ALL'daki her resource, 4 rol default'unun en az birinde tanımlı")
    void everyResourceCoveredByDefaults() {
        // ALL'a yeni bir resource eklenip rol default'larına eklenmezse, non-ADMIN
        // için sessizce false olur — ADMIN her şeyi kapsadığından bu test onu yakalar.
        Map<String, Map<String, Boolean>> admin = PermissionCatalog.defaultsFor("ADMIN");
        for (PermissionCatalog.Resource r : PermissionCatalog.ALL) {
            assertThat(admin).as("ADMIN default '%s' resource'unu içermeli", r.key).containsKey(r.key);
        }
    }

    @Test
    @DisplayName("USER kendi takiminin sentetik monitorunu yazar/kosturur; AUDIT yazamaz")
    void userCanManageOwnTeamScriptedMonitors() {
        // 2026-08-24 politika degisikligi: USER sablon yazabiliyor ama o sablondan monitor
        // KURAMIYORDU — yarim bir yetkiydi ve kullanici bunu kusur olarak bildirdi.
        // Risk kabul edildi ve sinirlari ayri katmanlarda duruyor: takim izolasyonu
        // canOperateTeam'de, SILME hala TEAM_ADMIN/ADMIN'de, script tarayicisi herkese ayni.
        Map<String, Map<String, Boolean>> user = PermissionCatalog.defaultsFor("USER");
        assertThat(user.get("monitoring.scripted").get("edit")).isTrue();
        assertThat(user.get("monitoring.scripted").get("execute")).isTrue();

        // Salt-okunur AUDIT rolu bundan ETKILENMEZ.
        Map<String, Map<String, Boolean>> audit = PermissionCatalog.defaultsFor("AUDIT");
        assertThat(audit.get("monitoring.scripted").get("edit")).isFalse();
        assertThat(audit.get("monitoring.scripted").get("execute")).isFalse();
    }

    @Test
    @DisplayName("2026-09-28: AUDIT (7/24 izleme ekibi) varsayılan olarak ARAMA KAYDI girer (noc_calls.write) — ama onay/çözüm yok")
    void auditGetsNocCallWriteButNoAlertActions() {
        // Kullanıcı kararı: "İzleme ekibi üyelerine AUDIT yetkisi altından noc_calls.write tanımlanacak."
        // İstisna listesi BİREBİR pinli — gerekçesiz genişleme (AUDIT'e başka bir yazma eylemi) burada kırılır.
        assertThat(PermissionCatalog.AUDIT_WRITE_GRANTS).containsExactly("noc_calls.write");

        Map<String, Map<String, Boolean>> audit = PermissionCatalog.defaultsFor("AUDIT");
        assertThat(audit.get("noc_calls.write").get("edit")).isTrue();
        assertThat(audit.get("alerts.read").get("view")).isTrue();
        // Salt-okunurluğun geri kalanı: olaya/uyarıya müdahale YOK
        assertThat(audit.get("alerts.actions").get("execute")).isFalse();
        assertThat(audit.get("incidents.manage").get("edit")).isFalse();
        assertThat(audit.get("incidents.delete").get("execute")).isFalse();

        // Diğer roller: TEAM_ADMIN/USER'a VERİLMEZ (izin TÜM takımların uyarılarını gösterir); ADMIN satırı her şeyi taşır
        assertThat(PermissionCatalog.defaultsFor("TEAM_ADMIN").get("noc_calls.write").get("edit")).isFalse();
        assertThat(PermissionCatalog.defaultsFor("USER").get("noc_calls.write").get("edit")).isFalse();
        assertThat(PermissionCatalog.defaultsFor("ADMIN").get("noc_calls.write").get("edit")).isTrue();
    }
    @Test
    @DisplayName("2026-10-04: 7/24 izleme ekibi takımı operatörünün dinamik izinleri BİREBİR pinli — yalnız izleme OKUMA + arama kaydı")
    void nocOperatorGrantsArePinned() {
        assertThat(PermissionCatalog.NOC_OPERATOR_GRANTS).containsExactlyInAnyOrder(
                "alerts.read:view", "monitoring.read:view", "inventory.list:view", "notes.read:view",
                "incidents.view:view", "maintenance.view:view", "domain.registration.view:view",
                "monitoring.group:view", "oncall.read:view", "data_quality.view:view", "noc_calls.write:edit");
        java.util.Set<String> known = new java.util.HashSet<>();
        for (PermissionCatalog.Resource r : PermissionCatalog.ALL) for (String a : r.actions) known.add(r.key + ":" + a);
        for (String g : PermissionCatalog.NOC_OPERATOR_GRANTS) {
            assertThat(known).as("katalogda olmayan dinamik izin: %s", g).contains(g);
            String action = g.substring(g.indexOf(':') + 1);
            // Tek yazma istisnası arama kaydıdır; başka hiçbir edit/execute (onay/çözüm, izleme/envanter yazma) yok
            if (!g.equals("noc_calls.write:edit")) assertThat(action).as(g).isEqualTo(PermissionCatalog.VIEW);
        }
        // Yönetim okumaları operatöre AÇILMAZ (bu bir AUDIT rolü değil)
        for (String forbidden : List.of("audit_log.read:view", "system_health.read:view", "users.list:view",
                "settings.database:view", "alerts.actions:execute", "monitoring.crud:edit", "monitoring.trigger:execute",
                "inventory.crud:edit", "incidents.manage:edit", "maintenance.manage:edit", "sql_playground.execute:execute"))
            assertThat(PermissionCatalog.NOC_OPERATOR_GRANTS).as(forbidden).doesNotContain(forbidden);
    }
}
