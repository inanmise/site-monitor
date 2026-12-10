package com.sitemonitor.controller;

import com.sitemonitor.model.MonitorGuide;
import com.sitemonitor.model.MonitorNote;
import com.sitemonitor.repository.MonitorGuideRepository;
import com.sitemonitor.repository.MonitorNoteRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(MonitorNotesController.class)
@org.springframework.context.annotation.Import(com.sitemonitor.service.MonitorTargetTeams.class)   // GERÇEK hedef yetki kuralı
class MonitorNotesControllerTest {

    @Autowired MockMvc mvc;
    @Autowired com.sitemonitor.service.MonitorTargetTeams targetTeams;

    @MockitoBean MonitorGuideRepository guideRepo;
    @MockitoBean MonitorNoteRepository noteRepo;
    @MockitoBean PermissionService permissionService;   // require(...) mock → no-op
    @MockitoBean AuditService auditService;
    // MonitorTargetTeams bağımlılıkları (rehber hedef yetkisi, 2026-09-28)
    @MockitoBean com.sitemonitor.repository.HttpMonitorRepository httpRepo;
    @MockitoBean com.sitemonitor.repository.KeywordMonitorRepository keywordRepo;
    @MockitoBean com.sitemonitor.repository.PageMonitorRepository pageRepo;
    @MockitoBean com.sitemonitor.repository.PageSpeedMonitorRepository pageSpeedRepo;
    @MockitoBean com.sitemonitor.repository.PingMonitorRepository pingRepo;
    @MockitoBean com.sitemonitor.repository.PortMonitorRepository portRepo;
    @MockitoBean com.sitemonitor.repository.DnsMonitorRepository dnsRepo;
    @MockitoBean com.sitemonitor.repository.DomainMonitorRepository domainRepo;
    @MockitoBean com.sitemonitor.repository.ScriptedMonitorRepository scriptedRepo;
    @MockitoBean com.sitemonitor.repository.DbQueryMonitorRepository dbQueryRepo;
    @MockitoBean com.sitemonitor.repository.HeartbeatMonitorRepository heartbeatRepo;
    @MockitoBean com.sitemonitor.repository.CertificateInventoryRepository inventoryRepo;
    @MockitoBean com.sitemonitor.repository.TeamGuideRepository teamGuideRepo;   // İ3 §13 devralınan takım kılavuzu
    @MockitoBean com.sitemonitor.repository.TeamRepository teamRepo;

    // Web-context altyapısı (interceptor/filter) için gerekli mock'lar
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    private MockHttpSession session(String role) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("systemRole", role);
        return s;
    }

    @Test
    @DisplayName("GET /notes: ADMIN → 200, guide+notes döner")
    void get_asAdmin_returns200() throws Exception {
        when(guideRepo.findByMonitorTypeAndTarget("PING", "1.2.3.4")).thenReturn(Optional.empty());
        when(noteRepo.findByMonitorTypeAndTargetAndDeletedAtIsNullOrderByCreatedAtDesc("PING", "1.2.3.4"))
                .thenReturn(List.of());
        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("SOZLESME: katalogdaki HER izleme turu Notlar sekmesinde gecerli (cert haric)")
    void everyCatalogType_isAcceptedByNotes() throws Exception {
        // Tip listesi ELLE yaziliydi ve hicbir kapi ona bakmiyordu: yeni bir izleme turu
        // eklendiginde o turun Notlar sekmesi sessizce "Gecersiz izleme tipi" (400) donuyordu.
        // Gercekten yasandi (PAGE, 2026-08-03). Liste artik MonitorTypeCatalog'dan turetiliyor;
        // bu kapi da UCTAN UCA dogruluyor — katalog buyudugunde burasi da buyumus olmali.
        java.util.List<String> rejected = new java.util.ArrayList<>();
        for (String type : com.sitemonitor.service.MonitorTypeCatalog.ORDER) {
            if (MonitorNotesController.NOTE_EXCLUDED_TYPES.contains(type)) continue;
            String upper = type.toUpperCase(java.util.Locale.ROOT);
            when(guideRepo.findByMonitorTypeAndTarget(upper, "hedef")).thenReturn(Optional.empty());
            when(noteRepo.findByMonitorTypeAndTargetAndDeletedAtIsNullOrderByCreatedAtDesc(upper, "hedef"))
                    .thenReturn(List.of());

            int status = mvc.perform(get("/api/monitoring/notes?type=" + upper + "&target=hedef")
                            .session(session("ADMIN")))
                    .andReturn().getResponse().getStatus();
            if (status != 200) rejected.add(upper + " → " + status);
        }
        org.assertj.core.api.Assertions.assertThat(rejected)
                .as("Notlar sekmesinin reddettigi katalog turleri")
                .isEmpty();
    }

    @Test
    @DisplayName("cert BILEREK disarida — sertifikalarin kendi not yuzeyi var")
    void certType_isRejected_deliberately() throws Exception {
        // Muafiyetin KASITLI oldugunu pinler: biri cert'i listeye eklerse bu test kirilir ve
        // karari bilerek vermek zorunda kalir.
        assertThat(MonitorNotesController.NOTE_EXCLUDED_TYPES).containsExactly("cert");
        mvc.perform(get("/api/monitoring/notes?type=CERT&target=x").session(session("ADMIN")))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /notes: geçersiz tip → 400")
    void get_invalidType_returns400() throws Exception {
        mvc.perform(get("/api/monitoring/notes?type=FOO&target=x").session(session("ADMIN")))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /notes: PAGE tipi geçerli → 200 (Sayfa Bütünlüğü Notlar sekmesi regresyonu)")
    void get_pageType_returns200() throws Exception {
        when(guideRepo.findByMonitorTypeAndTarget("PAGE", "https://x")).thenReturn(Optional.empty());
        when(noteRepo.findByMonitorTypeAndTargetAndDeletedAtIsNullOrderByCreatedAtDesc("PAGE", "https://x"))
                .thenReturn(List.of());
        mvc.perform(get("/api/monitoring/notes?type=PAGE&target=https://x").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("POST /notes: geçerli → 200, not kaydedilir")
    void addNote_valid_returns200() throws Exception {
        when(noteRepo.save(any(MonitorNote.class)))
                .thenAnswer(a -> { MonitorNote n = a.getArgument(0); n.setId(7L); return n; });
        mvc.perform(post("/api/monitoring/notes").session(session("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"KEYWORD\",\"target\":\"https://x\",\"problem\":\"500 hata\",\"action_taken\":\"pod restart\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.problem").value("500 hata"));
    }

    @Test
    @DisplayName("POST /notes: problem boş → 400")
    void addNote_blankProblem_returns400() throws Exception {
        mvc.perform(post("/api/monitoring/notes").session(session("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"PING\",\"target\":\"1.2.3.4\",\"problem\":\"  \"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("PUT /guide: upsert → 200")
    void saveGuide_returns200() throws Exception {
        when(guideRepo.findByMonitorTypeAndTarget("PING", "1.2.3.4")).thenReturn(Optional.empty());
        when(guideRepo.save(any(MonitorGuide.class)))
                .thenAnswer(a -> { MonitorGuide g = a.getArgument(0); g.setId(3L); return g; });
        mvc.perform(put("/api/monitoring/notes/guide").session(session("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"PING\",\"target\":\"1.2.3.4\",\"guide\":\"# Rehber\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.guide").value("# Rehber"));
    }

    @Test
    @DisplayName("DELETE /notes/{id}: notu ekleyen (USER) → 200 soft-delete")
    void deleteNote_author_returns200() throws Exception {
        MonitorNote n = new MonitorNote();
        n.setId(9L); n.setMonitorType("PING"); n.setTarget("1.2.3.4"); n.setProblem("x");
        n.setAuthorUsername("u");   // session username = "u"
        when(noteRepo.findById(9L)).thenReturn(Optional.of(n));
        when(noteRepo.save(any(MonitorNote.class))).thenAnswer(a -> a.getArgument(0));
        mvc.perform(delete("/api/monitoring/notes/9").session(session("USER")))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("DELETE /notes/{id}: yazar değil + USER → 403")
    void deleteNote_notAuthorUser_returns403() throws Exception {
        MonitorNote n = new MonitorNote();
        n.setId(9L); n.setAuthorUsername("someone-else");
        when(noteRepo.findById(9L)).thenReturn(Optional.of(n));
        mvc.perform(delete("/api/monitoring/notes/9").session(session("USER")))
                .andExpect(status().isForbidden());
    }

    // ── Takım izolasyonu ─────────────────────────────────────────────
    //
    // Not içeriği operasyoneldir ("Sorun / Yapılan işlem / Kök neden / Bakılacak yerler") — başka
    // bir takımın iç altyapı bilgisi. Kayıt oluşturulurken takım ZATEN damgalanıyordu ama hiçbir
    // okuma/yazma yolunda kullanılmıyordu: okuma tamamen kapsamsızdı, yazma kapısı ise yalnız ROL
    // DİZESİNE bakıyordu ("TEAM_ADMIN".equals(role)) — hangi takım olduğuna değil.

    /** Takım kapsamlı oturum: görüş ve yönetim yalnız verilen takımda. */
    private MockHttpSession teamSession(String role, Long teamId) {
        MockHttpSession s = session(role);
        s.setAttribute("viewTeamIds", List.of(teamId));
        s.setAttribute("manageTeamIds", List.of(teamId));
        s.setAttribute("teamId", teamId);
        return s;
    }

    private MonitorNote note(long id, Long teamId, String author) {
        MonitorNote n = new MonitorNote();
        n.setId(id); n.setMonitorType("PING"); n.setTarget("1.2.3.4");
        n.setProblem("p-" + id); n.setTeamId(teamId); n.setAuthorUsername(author);
        return n;
    }

    /** 1.2.3.4'ü izleyen ping izlemeleri — verilen takımlar (hedef yetkisi bunlardan türer). */
    private void pingOwnedBy(Long... teams) {
        List<com.sitemonitor.model.PingMonitor> rows = new java.util.ArrayList<>();
        for (Long t : teams) {
            com.sitemonitor.model.PingMonitor m = new com.sitemonitor.model.PingMonitor();
            m.setHost("1.2.3.4"); m.setTeamId(t);
            rows.add(m);
        }
        when(pingRepo.findByHost("1.2.3.4")).thenReturn(rows);
    }

    @Test
    @DisplayName("İ3 §13: izleme rehberi yoksa sahip takımın aile kılavuzu 'team_guide' olarak döner; rehber varsa dönmez")
    void get_inheritedTeamGuide() throws Exception {
        pingOwnedBy(1L);
        when(noteRepo.findByMonitorTypeAndTargetAndDeletedAtIsNullOrderByCreatedAtDesc("PING", "1.2.3.4")).thenReturn(List.of());
        com.sitemonitor.model.TeamGuide tg = new com.sitemonitor.model.TeamGuide();
        tg.setTeamId(1L); tg.setFamily("ping"); tg.setGuide("Takımın ping adımı"); tg.setUpdatedBy("Mehmet Kaya");
        when(teamGuideRepo.findByTeamIdInAndFamily(any(), org.mockito.ArgumentMatchers.eq("ping"))).thenReturn(List.of(tg));
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(1L); team.setName("Altyapı Ağ ve Güvenlik Operasyonları Takımı");
        when(teamRepo.findById(1L)).thenReturn(Optional.of(team));

        when(guideRepo.findByMonitorTypeAndTarget("PING", "1.2.3.4")).thenReturn(Optional.empty());
        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4").session(teamSession("USER", 1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_guide.guide").value("Takımın ping adımı"))
                .andExpect(jsonPath("$.data.team_guide.team_id").value(1))
                .andExpect(jsonPath("$.data.team_guide.team_name").value("Altyapı Ağ ve Güvenlik Operasyonları Takımı"))
                .andExpect(jsonPath("$.data.team_guide.family").value("ping"));

        MonitorGuide own = new MonitorGuide();
        own.setGuide("Kendi rehberi");
        when(guideRepo.findByMonitorTypeAndTarget("PING", "1.2.3.4")).thenReturn(Optional.of(own));
        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4").session(teamSession("USER", 1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_guide").doesNotExist());
    }

    @Test
    @DisplayName("İ3 inceleme #1: A ve B aynı hedefi izler, kılavuz yalnız B'de → A'nın üyesi B'nin kılavuzunu GÖRMEZ "
            + "(team_id ile de, team_id'siz de); B'nin üyesi kendi izlemesinde görür; iki sahipli hedefte team_id yoksa hiçbiri")
    void inheritedTeamGuide_neverLeaksOtherTeam() throws Exception {
        pingOwnedBy(1L, 2L);
        when(noteRepo.findByMonitorTypeAndTargetAndDeletedAtIsNullOrderByCreatedAtDesc("PING", "1.2.3.4")).thenReturn(List.of());
        when(guideRepo.findByMonitorTypeAndTarget("PING", "1.2.3.4")).thenReturn(Optional.empty());
        com.sitemonitor.model.TeamGuide b = new com.sitemonitor.model.TeamGuide();
        b.setTeamId(2L); b.setFamily("ping"); b.setGuide("B takımının iç adımı"); b.setUpdatedBy("B Kişisi");
        when(teamGuideRepo.findByTeamIdInAndFamily(any(), org.mockito.ArgumentMatchers.eq("ping"))).thenAnswer(i -> {
            java.util.Collection<?> asked = i.getArgument(0);
            return asked.contains(2L) ? List.of(b) : List.of();
        });

        // A'nın üyesi kendi izlemesini açtı (team_id=1)
        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4&team_id=1").session(teamSession("USER", 1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_guide").doesNotExist());
        // A'nın üyesi B'nin takım kimliğini uydurdu: B'yi göremez → yine yok
        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4&team_id=2").session(teamSession("USER", 1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_guide").doesNotExist());
        // eski istemci (team_id yok), iki sahip → hangisi olduğu belirsiz: kılavuz yok
        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4").session(teamSession("USER", 1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_guide").doesNotExist());
        // B'nin üyesi kendi izlemesinde görür
        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4&team_id=2").session(teamSession("USER", 2L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_guide.guide").value("B takımının iç adımı"))
                .andExpect(jsonPath("$.data.team_guide.team_id").value(2));
        // hedefi izlemeyen takım kimliği → hiçbir şey (istemciye güvenilmez)
        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4&team_id=9").session(session("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_guide").doesNotExist());
    }

    @Test
    @DisplayName("GET /notes: başka takımın notu listeden elenir, kendi takımınınki kalır")
    void get_otherTeamNote_filteredOut() throws Exception {
        pingOwnedBy(1L);
        when(guideRepo.findByMonitorTypeAndTarget("PING", "1.2.3.4")).thenReturn(Optional.empty());
        when(noteRepo.findByMonitorTypeAndTargetAndDeletedAtIsNullOrderByCreatedAtDesc("PING", "1.2.3.4"))
                .thenReturn(List.of(note(1L, 1L, "a"), note(2L, 2L, "b")));

        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4")
                        .session(teamSession("USER", 1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.notes.length()").value(1))
                .andExpect(jsonPath("$.data.notes[0].problem").value("p-1"));
    }

    @Test
    @DisplayName("GET /notes: takımsız (eski) not görünür kalır — mevcut içerik sessizce yok olmaz")
    void get_legacyNoteWithoutTeam_stillVisible() throws Exception {
        pingOwnedBy(1L);
        when(guideRepo.findByMonitorTypeAndTarget("PING", "1.2.3.4")).thenReturn(Optional.empty());
        when(noteRepo.findByMonitorTypeAndTargetAndDeletedAtIsNullOrderByCreatedAtDesc("PING", "1.2.3.4"))
                .thenReturn(List.of(note(1L, null, "a")));

        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4")
                        .session(teamSession("USER", 1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.notes.length()").value(1));
    }

    @Test
    @DisplayName("DELETE /notes/{id}: A takımı yöneticisi B takımının notunu SİLEMEZ -> 403")
    void deleteNote_otherTeamAdmin_returns403() throws Exception {
        when(noteRepo.findById(9L)).thenReturn(Optional.of(note(9L, 2L, "b")));

        mvc.perform(delete("/api/monitoring/notes/9").session(teamSession("TEAM_ADMIN", 1L)))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("PUT /notes/{id}: A takımı yöneticisi B takımının notunu DÜZENLEYEMEZ -> 403")
    void updateNote_otherTeamAdmin_returns403() throws Exception {
        when(noteRepo.findById(9L)).thenReturn(Optional.of(note(9L, 2L, "b")));

        mvc.perform(put("/api/monitoring/notes/9").session(teamSession("TEAM_ADMIN", 1L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"problem\":\"ele geçirildi\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("DELETE /notes/{id}: KENDİ takımının notunu yönetici silebilir -> 200")
    void deleteNote_ownTeamAdmin_returns200() throws Exception {
        when(noteRepo.findById(9L)).thenReturn(Optional.of(note(9L, 1L, "b")));
        when(noteRepo.save(any(MonitorNote.class))).thenAnswer(a -> a.getArgument(0));

        mvc.perform(delete("/api/monitoring/notes/9").session(teamSession("TEAM_ADMIN", 1L)))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("DELETE /notes/{id}: kendi notunu kullanıcı, notun takımında hâlâ YAZABİLİYORSA silebilir (inceleme 5)")
    void deleteNote_ownNoteAcrossTeams_returns200() throws Exception {
        when(noteRepo.findById(9L)).thenReturn(Optional.of(note(9L, 2L, "u")));   // oturum username = "u"
        when(noteRepo.save(any(MonitorNote.class))).thenAnswer(a -> a.getArgument(0));

        // Takım 2'ye EDIT paylaşımıyla yazan kişi kendi notunu siler
        MockHttpSession s = teamSession("USER", 1L);
        s.setAttribute(SessionScope.ATTR_GRANT_VIEW, new java.util.ArrayList<>(List.of(2L)));
        s.setAttribute(SessionScope.ATTR_GRANT_EXECUTE, new java.util.ArrayList<>(List.of(2L)));
        s.setAttribute(SessionScope.ATTR_GRANT_EDIT, new java.util.ArrayList<>(List.of(2L)));
        mvc.perform(delete("/api/monitoring/notes/9").session(s)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("inceleme 5: paylaşım kaldırılınca (ya da takım değişince) yazar, artık yazamadığı takımın notunu "
            + "değiştiremez/silemez — not zaten listesinde görünmüyordu; takımsız eski notu yazarı yine değiştirir")
    void ownNote_afterAccessRevoked_returns403() throws Exception {
        when(noteRepo.findById(9L)).thenReturn(Optional.of(note(9L, 2L, "u")));
        mvc.perform(delete("/api/monitoring/notes/9").session(teamSession("USER", 1L)))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/monitoring/notes/9").session(teamSession("USER", 1L))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"problem\":\"değiştirildi\"}"))
                .andExpect(status().isForbidden());
        org.mockito.Mockito.verify(noteRepo, org.mockito.Mockito.never()).save(any(MonitorNote.class));

        MonitorNote legacy = note(10L, null, "u");
        when(noteRepo.findById(10L)).thenReturn(Optional.of(legacy));
        when(noteRepo.save(any(MonitorNote.class))).thenAnswer(a -> a.getArgument(0));
        mvc.perform(delete("/api/monitoring/notes/10").session(teamSession("USER", 1L)))
                .andExpect(status().isOk());
    }

    // ── Rehber HEDEF yetkisi (2026-09-28 regresyon taraması) ─────────────────────────────────
    // Rehber (tip, hedef) başına tek satır ve takımsız: monitoring.crud tek başına yetiyordu → bir takımın kullanıcısı
    // başka takımın rehberinin üzerine yazabiliyor, hedef adını bilen herkes okuyabiliyordu. Kural: hedefi izleyen
    // izlemelerden birini ÇALIŞTIRABİLEN yazar (canOperateTeam), GÖREBİLEN okur.

    private static final String GUIDE_BODY = "{\"type\":\"PING\",\"target\":\"1.2.3.4\",\"guide\":\"# ele geçirildi\"}";

    @Test
    @DisplayName("PUT /guide: hedefi YALNIZ başka takım izliyorsa USER → 403, rehber yazılmaz; GET de 403")
    void guide_otherTeamTarget_forbidden() throws Exception {
        pingOwnedBy(2L);
        mvc.perform(put("/api/monitoring/notes/guide").session(teamSession("USER", 1L))
                        .contentType(MediaType.APPLICATION_JSON).content(GUIDE_BODY))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/monitoring/notes?type=PING&target=1.2.3.4").session(teamSession("USER", 1L)))
                .andExpect(status().isForbidden());
        org.mockito.Mockito.verify(guideRepo, org.mockito.Mockito.never()).save(any(MonitorGuide.class));
    }

    @Test
    @DisplayName("PUT /guide: kapsamlı müdür (AD ADMIN) yönetmediği takımın hedefine 403; yönettiği takımınkine 200")
    void guide_scopedAdmin_onlyManagedTargets() throws Exception {
        when(guideRepo.save(any(MonitorGuide.class))).thenAnswer(a -> a.getArgument(0));
        pingOwnedBy(2L);
        mvc.perform(put("/api/monitoring/notes/guide").session(teamSession("ADMIN", 1L))
                        .contentType(MediaType.APPLICATION_JSON).content(GUIDE_BODY))
                .andExpect(status().isForbidden());
        pingOwnedBy(1L);
        mvc.perform(put("/api/monitoring/notes/guide").session(teamSession("ADMIN", 1L))
                        .contentType(MediaType.APPLICATION_JSON).content(GUIDE_BODY))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("PUT /guide: hedefi kendi takımı da izliyorsa (aynı host iki takımda) USER üyesi → 200")
    void guide_sharedTarget_memberAllowed() throws Exception {
        when(guideRepo.save(any(MonitorGuide.class))).thenAnswer(a -> a.getArgument(0));
        pingOwnedBy(2L, 1L);
        mvc.perform(put("/api/monitoring/notes/guide").session(teamSession("USER", 1L))
                        .contentType(MediaType.APPLICATION_JSON).content(GUIDE_BODY))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("PUT /guide: hedefi izleyen hiçbir izleme yoksa yalnız global yönetici yazar")
    void guide_noMatchingMonitor_onlyGlobalAdmin() throws Exception {
        when(guideRepo.save(any(MonitorGuide.class))).thenAnswer(a -> a.getArgument(0));
        mvc.perform(put("/api/monitoring/notes/guide").session(teamSession("USER", 1L))
                        .contentType(MediaType.APPLICATION_JSON).content(GUIDE_BODY))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/monitoring/notes/guide").session(session("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON).content(GUIDE_BODY))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("DNS ÇİFT KAYNAK: envanter-türevi satır (team_id null) takımını ENVANTERDEN alır — SY yazar, UG yalnız okur, yabancı ikisini de yapamaz")
    void guide_dnsInventoryDerived_usesInventoryTeam() throws Exception {
        when(guideRepo.save(any(MonitorGuide.class))).thenAnswer(a -> a.getArgument(0));
        com.sitemonitor.model.DnsMonitor derived = new com.sitemonitor.model.DnsMonitor();
        derived.setDomain("example.com"); derived.setStandalone(false); derived.setTeamId(null);
        when(dnsRepo.findByDomain("example.com")).thenReturn(List.of(derived));
        com.sitemonitor.model.CertificateInventory inv = new com.sitemonitor.model.CertificateInventory();
        inv.setDomain("example.com"); inv.setTeamId(1L); inv.setUgTeamId(3L);
        when(inventoryRepo.findByDomain("example.com")).thenReturn(Optional.of(inv));
        String body = "{\"type\":\"DNS\",\"target\":\"example.com\",\"guide\":\"# rehber\"}";

        mvc.perform(put("/api/monitoring/notes/guide").session(teamSession("USER", 1L))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        mvc.perform(put("/api/monitoring/notes/guide").session(teamSession("USER", 3L))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/monitoring/notes?type=DNS&target=example.com").session(teamSession("USER", 3L)))
                .andExpect(status().isOk());
        mvc.perform(get("/api/monitoring/notes?type=DNS&target=example.com").session(teamSession("USER", 2L)))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("SÖZLEŞME: Notlar'ın kabul ettiği HER tip hedef sahibini çözer (yeni tür eklenip burası unutulursa rehber herkese kilitlenir)")
    void everyNotesType_resolvesOwners() {
        com.sitemonitor.model.HttpMonitor h = new com.sitemonitor.model.HttpMonitor(); h.setTeamId(1L);
        com.sitemonitor.model.KeywordMonitor k = new com.sitemonitor.model.KeywordMonitor(); k.setTeamId(1L);
        com.sitemonitor.model.PageMonitor pg = new com.sitemonitor.model.PageMonitor(); pg.setTeamId(1L);
        com.sitemonitor.model.PageSpeedMonitor ps = new com.sitemonitor.model.PageSpeedMonitor(); ps.setTeamId(1L);
        com.sitemonitor.model.PingMonitor pi = new com.sitemonitor.model.PingMonitor(); pi.setTeamId(1L);
        com.sitemonitor.model.DomainMonitor d = new com.sitemonitor.model.DomainMonitor(); d.setTeamId(1L);
        com.sitemonitor.model.ScriptedMonitor s = new com.sitemonitor.model.ScriptedMonitor(); s.setTeamId(1L);
        com.sitemonitor.model.DbQueryMonitor dq = new com.sitemonitor.model.DbQueryMonitor(); dq.setTeamId(1L);
        com.sitemonitor.model.HeartbeatMonitor hb = new com.sitemonitor.model.HeartbeatMonitor(); hb.setTeamId(1L);
        com.sitemonitor.model.DnsMonitor dn = new com.sitemonitor.model.DnsMonitor(); dn.setStandalone(true); dn.setTeamId(1L);
        com.sitemonitor.model.PortMonitor po = new com.sitemonitor.model.PortMonitor(); po.setStandalone(true); po.setTeamId(1L);
        when(httpRepo.findByUrl("t")).thenReturn(List.of(h));
        when(keywordRepo.findByUrl("t")).thenReturn(List.of(k));
        when(pageRepo.findByUrl("t")).thenReturn(List.of(pg));
        when(pageSpeedRepo.findByUrl("t")).thenReturn(List.of(ps));
        when(pingRepo.findByHost("t")).thenReturn(List.of(pi));
        when(domainRepo.findByDomain("t")).thenReturn(List.of(d));
        when(scriptedRepo.findByName("t")).thenReturn(List.of(s));
        when(dbQueryRepo.findByName("t")).thenReturn(List.of(dq));
        when(heartbeatRepo.findByName("t")).thenReturn(List.of(hb));
        when(dnsRepo.findByDomain("t")).thenReturn(List.of(dn));
        when(portRepo.findByHostAndPortAndActiveTrue("t", 443)).thenReturn(List.of(po));

        List<String> unresolved = new java.util.ArrayList<>();
        for (String type : MonitorNotesController.TYPES) {
            String target = "PORT".equals(type) ? "t:443" : "t";
            if (targetTeams.owners(type, target).isEmpty()) unresolved.add(type);
        }
        assertThat(unresolved).as("hedef sahibi çözülemeyen Notlar tipleri").isEmpty();
    }
}
