package com.sitemonitor.service;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.IncidentImage;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.IncidentImageRepository;
import com.sitemonitor.repository.TeamRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * IncidentNotificationService.doNotify — takım e-postası + müdür çözümü, konu öneki,
 * alıcı/CTA üretimi. EmailNotificationService + repolar mock; doNotify senkron çağrılır.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IncidentNotificationServiceTest {

    @Mock EmailNotificationService emailService;
    @Mock TeamRepository teamRepo;
    @Mock AppUserRepository userRepo;
    @Mock IncidentImageRepository imageRepo;
    @Mock AppSettingsService appSettings;
    /** Bilerek STUB'LANMAZ: null donus = "hic grup yok" -> eski Team.email yolu isler (birinci yasa). */
    @Mock NotificationGroupService notificationGroups;

    IncidentNotificationService service;

    @BeforeEach
    void setUp() {
        service = new IncidentNotificationService(emailService, teamRepo, userRepo, imageRepo, appSettings,
                notificationGroups);
        ReflectionTestUtils.setField(service, "appBaseUrl", "https://cm.example.com/");
        // Canlı DB değeri yok → getString fallback (@Value = reflection ile set edilen appBaseUrl) döner.
        when(appSettings.getString(eq("site.monitor.app.base-url"), any())).thenAnswer(inv -> inv.getArgument(1));
        // 2026-11-20 ("Hızlı Giriş") görsel planı + 2026-12-03 alıcı kaynakları: gönderim ve önizleme 7 argümanlı kurucuyu çağırır
        when(emailService.buildIncidentNotificationHtml(anyMap(), any(), anyString(), anyString(), anyBoolean(), any(), any()))
                .thenReturn("<html/>");
        when(emailService.sendHtml(any(), any(), anyString(), anyString(), any())).thenReturn("SENT");
    }

    private Map<String, Object> dto() {
        Map<String, Object> m = new HashMap<>();
        m.put("title", "DB pool tükendi");
        m.put("team_id", 7);
        m.put("status", "OPEN");
        return m;
    }

    private Team team(String email, Long leaderId) {
        Team t = new Team();
        t.setId(7L);
        t.setName("Dijital SY");
        t.setEmail(email);
        t.setLeaderId(leaderId);
        return t;
    }

    @Test
    @DisplayName("NEW: takım + müdür alıcı, konu öneki 'Yeni Olay', CTA incident-history, müdür adı geçer")
    void notify_recipientsAndSubject() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", 42L)));
        AppUser mgr = new AppUser();
        mgr.setId(42L);
        mgr.setDisplayName("Müdür Bey");
        mgr.setEmail("mudur@bank.com");
        when(userRepo.findById(42L)).thenReturn(Optional.of(mgr));

        service.doNotify(dto(), "NEW");

        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendHtml(to.capture(), isNull(), subject.capture(), anyString(), isNull());
        assertThat(to.getValue()).containsExactlyInAnyOrder("takim@bank.com", "mudur@bank.com");
        assertThat(subject.getValue()).contains("Yeni Olay").contains("DB pool tükendi").contains("Dijital SY");

        ArgumentCaptor<String> mgrName = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> cta = ArgumentCaptor.forClass(String.class);
        verify(emailService).buildIncidentNotificationHtml(anyMap(), mgrName.capture(), eq("NEW"), cta.capture(), eq(true), any(), any());
        assertThat(mgrName.getValue()).isEqualTo("Müdür Bey");
        assertThat(cta.getValue()).isEqualTo("https://cm.example.com/?tab=incident-history"); // trailing / kırpıldı
    }

    @Test
    @DisplayName("Takımın varsayılan bildirim grubu, takım mailinin YERİNE geçer — müdür YİNE eklenir")
    void notify_defaultGroupReplacesTeamEmail() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", 42L)));
        AppUser mgr = new AppUser();
        mgr.setId(42L);
        mgr.setDisplayName("Müdür Bey");
        mgr.setEmail("mudur@bank.com");
        when(userRepo.findById(42L)).thenReturn(Optional.of(mgr));
        // Olay bildiriminde DAMGA yoktur: olayın monitörü yok, çözüm takım seviyesindedir.
        when(notificationGroups.overrideFor(7L)).thenReturn(new NotificationGroupService.Override(
                java.util.List.of("nobet@bank.com", "yedek@bank.com"),
                NotificationGroupService.Source.TEAM_DEFAULT_GROUP, 20L, "Takım Nöbet"));

        service.doNotify(dto(), "NEW");

        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendHtml(to.capture(), isNull(), anyString(), anyString(), isNull());
        // Grup takım adresinin YERİNE geçer...
        assertThat(to.getValue()).contains("nobet@bank.com", "yedek@bank.com");
        assertThat(to.getValue()).doesNotContain("takim@bank.com");
        // ...ama müdür ÜSTÜNE eklenmeye devam eder (K4): grup müdürün haberini KESMEZ.
        assertThat(to.getValue()).contains("mudur@bank.com");
    }

    @Test
    @DisplayName("Grup yoksa davranış BUGÜNKÜNÜN AYNISI — takım maili kullanılır")
    void notify_noGroup_keepsTeamEmail() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", null)));
        when(notificationGroups.overrideFor(7L)).thenReturn(NotificationGroupService.Override.NONE);

        service.doNotify(dto(), "NEW");

        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendHtml(to.capture(), isNull(), anyString(), anyString(), isNull());
        assertThat(to.getValue()).containsExactly("takim@bank.com");
    }

    @Test
    @DisplayName("RESOLVED: konu öneki 'Olay Çözüldü'")
    void notify_resolvedSubject() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", null)));

        service.doNotify(dto(), "RESOLVED");

        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendHtml(any(), isNull(), subject.capture(), anyString(), isNull());
        assertThat(subject.getValue()).contains("Olay Çözüldü");
    }

    @Test
    @DisplayName("Görsel ref'li olay → sendHtml CID inline ekleriyle çağrılır (eski: görseller silinip null geçiliyordu)")
    void notify_inlineImagesAttached() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", null)));
        IncidentImage img = new IncidentImage();
        img.setId(5L); img.setContentType("image/png"); img.setData(IncidentMailImagePlanTest.png(40, 30));
        img.setIncidentId(1L);   // gerçek akış: kaydedilen olayın görseli o olaya bağlıdır (Y-1 süzgeci)
        when(imageRepo.findById(5L)).thenReturn(Optional.of(img));

        Map<String, Object> d = dto();
        d.put("id", 1L);
        d.put("resolution_steps", "Düzeltildi.\n\n![web.config](/api/incidents/images/5)");

        service.doNotify(d, "RESOLVED");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<EmailNotificationService.InlineImage>> inlineCap =
                ArgumentCaptor.forClass(java.util.List.class);
        verify(emailService).sendHtml(any(), isNull(), anyString(), anyString(), inlineCap.capture());
        assertThat(inlineCap.getValue()).hasSize(1);
        assertThat(inlineCap.getValue().get(0).cid()).isEqualTo("incimg5");
        assertThat(inlineCap.getValue().get(0).contentType()).isEqualTo("image/png");
    }

    @Test
    @DisplayName("Y-1: YALNIZ bu olayın görseli eklenir — başka olayın ve taslağın görseli maille dışarı gitmez")
    void notify_foreignImagesNotAttached() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@example.com", null)));
        IncidentImage own = new IncidentImage();
        own.setId(5L); own.setIncidentId(1L); own.setContentType("image/png"); own.setData(IncidentMailImagePlanTest.png(20, 20));
        IncidentImage foreign = new IncidentImage();
        foreign.setId(6L); foreign.setIncidentId(2L); foreign.setContentType("image/png"); foreign.setData(IncidentMailImagePlanTest.png(20, 20));
        IncidentImage draft = new IncidentImage();
        draft.setId(7L); draft.setIncidentId(null); draft.setContentType("image/png"); draft.setData(IncidentMailImagePlanTest.png(20, 20));
        when(imageRepo.findById(5L)).thenReturn(Optional.of(own));
        when(imageRepo.findById(6L)).thenReturn(Optional.of(foreign));
        when(imageRepo.findById(7L)).thenReturn(Optional.of(draft));

        Map<String, Object> d = dto();
        d.put("id", 1L);
        d.put("description", "![a](/api/incidents/images/5) ![b](/api/incidents/images/6) ![c](/api/incidents/images/7)");

        service.doNotify(d, "NEW");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<EmailNotificationService.InlineImage>> inlineCap =
                ArgumentCaptor.forClass(java.util.List.class);
        verify(emailService).sendHtml(any(), isNull(), anyString(), anyString(), inlineCap.capture());
        assertThat(inlineCap.getValue()).extracting(EmailNotificationService.InlineImage::cid)
                .containsExactly("incimg5");
    }

    @Test
    @DisplayName("team_id yoksa hiç mail gönderilmez")
    void notify_noTeamId_skips() {
        Map<String, Object> d = dto();
        d.remove("team_id");
        service.doNotify(d, "NEW");
        verify(emailService, never()).sendHtml(any(), any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("takım e-postası yok + müdür yok → alıcı boş → mail gönderilmez")
    void notify_noRecipient_skips() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team(null, null)));
        service.doNotify(dto(), "NEW");
        verify(emailService, never()).sendHtml(any(), any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("Pasif takım lideri (2026-10-02): alıcı OLMAZ ve e-postada müdür adı geçmez; takım adresi yine gider")
    void notify_passiveLeader_skipped() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", 42L)));
        AppUser mgr = new AppUser();
        mgr.setId(42L);
        mgr.setUsername("MUDUR");
        mgr.setDisplayName("Müdür Bey");
        mgr.setEmail("mudur@bank.com");
        mgr.setActive(false);
        when(userRepo.findById(42L)).thenReturn(Optional.of(mgr));

        service.doNotify(dto(), "NEW");

        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendHtml(to.capture(), isNull(), anyString(), anyString(), isNull());
        assertThat(to.getValue()).containsExactly("takim@bank.com");
        verify(emailService).buildIncidentNotificationHtml(anyMap(), isNull(), eq("NEW"), anyString(), eq(true), any(), any());
    }

    @Test
    @DisplayName("Takım adresi yok + lider PASİF → alıcı kalmaz → mail gönderilmez")
    void notify_passiveLeaderOnly_noMail() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team(null, 42L)));
        AppUser mgr = new AppUser();
        mgr.setId(42L);
        mgr.setEmail("mudur@bank.com");
        mgr.setActive(false);
        when(userRepo.findById(42L)).thenReturn(Optional.of(mgr));

        service.doNotify(dto(), "NEW");

        verify(emailService, never()).sendHtml(any(), any(), anyString(), anyString(), any());
    }

    // ── Alıcı kaynakları (2026-12-03): alt bilginin "neden aldınız" cümlesi GERÇEKTEN kullanılan kaynaklardan ──────────

    private AppUser leader(boolean active, String email) {
        AppUser mgr = new AppUser();
        mgr.setId(42L);
        mgr.setUsername("MUDUR");
        mgr.setDisplayName("Müdür Bey");
        mgr.setEmail(email);
        mgr.setActive(active);
        return mgr;
    }

    /** Gönderimde e-posta kurucusuna geçen alıcı kaynakları. */
    private com.sitemonitor.service.mail.IncidentRecordMail.Recipients sentSources() {
        ArgumentCaptor<com.sitemonitor.service.mail.IncidentRecordMail.Recipients> src =
                ArgumentCaptor.forClass(com.sitemonitor.service.mail.IncidentRecordMail.Recipients.class);
        verify(emailService).buildIncidentNotificationHtml(anyMap(), any(), anyString(), anyString(), eq(true), any(), src.capture());
        return src.getValue();
    }

    @Test
    @DisplayName("Alıcı kaynakları: takım adresi + etkin lider → (adres, lider)")
    void sources_teamAddressAndLeader() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", 42L)));
        when(userRepo.findById(42L)).thenReturn(Optional.of(leader(true, "mudur@bank.com")));
        service.doNotify(dto(), "NEW");
        assertThat(sentSources()).isEqualTo(new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(false, true, true));
    }

    @Test
    @DisplayName("Alıcı kaynakları: varsayılan bildirim grubu takım adresinin YERİNE + lider → (grup, lider)")
    void sources_groupAndLeader() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", 42L)));
        when(userRepo.findById(42L)).thenReturn(Optional.of(leader(true, "mudur@bank.com")));
        when(notificationGroups.overrideFor(7L)).thenReturn(new NotificationGroupService.Override(
                java.util.List.of("nobet@bank.com"), NotificationGroupService.Source.TEAM_DEFAULT_GROUP, 20L, "Nöbet"));
        service.doNotify(dto(), "NEW");
        assertThat(sentSources()).isEqualTo(new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(true, false, true));
    }

    @Test
    @DisplayName("Alıcı kaynakları: yalnız takım adresi (lider yok / e-postasız / pasif) → (adres)")
    void sources_teamAddressOnly() {
        // lider yok
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", null)));
        service.doNotify(dto(), "NEW");
        assertThat(sentSources()).isEqualTo(new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(false, true, false));

        // lider var ama e-postası yok → alıcı değil, adı postada geçer (selamlama), kaynak sayılmaz
        reset(emailService);
        when(emailService.buildIncidentNotificationHtml(anyMap(), any(), anyString(), anyString(), anyBoolean(), any(), any()))
                .thenReturn("<html/>");
        when(emailService.sendHtml(any(), any(), anyString(), anyString(), any())).thenReturn("SENT");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", 42L)));
        when(userRepo.findById(42L)).thenReturn(Optional.of(leader(true, "  ")));
        service.doNotify(dto(), "NEW");
        assertThat(sentSources()).isEqualTo(new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(false, true, false));

        // pasif lider → ne alıcı ne kaynak
        reset(emailService);
        when(emailService.buildIncidentNotificationHtml(anyMap(), any(), anyString(), anyString(), anyBoolean(), any(), any()))
                .thenReturn("<html/>");
        when(emailService.sendHtml(any(), any(), anyString(), anyString(), any())).thenReturn("SENT");
        when(userRepo.findById(42L)).thenReturn(Optional.of(leader(false, "mudur@bank.com")));
        service.doNotify(dto(), "NEW");
        assertThat(sentSources()).isEqualTo(new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(false, true, false));
    }

    @Test
    @DisplayName("Alıcı kaynakları: takım adresi ve grup yok, yalnız lider → (lider)")
    void sources_leaderOnly() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team(null, 42L)));
        when(userRepo.findById(42L)).thenReturn(Optional.of(leader(true, "mudur@bank.com")));
        service.doNotify(dto(), "NEW");
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendHtml(to.capture(), isNull(), anyString(), anyString(), isNull());
        assertThat(to.getValue()).containsExactly("mudur@bank.com");
        assertThat(sentSources()).isEqualTo(new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(false, false, true));
    }

    @Test
    @DisplayName("Önizleme gönderimle AYNI çözümü kullanır: kaynaklar ve pasif liderin adı geçmez; takımsız önizleme → kaynak bilinmiyor (null)")
    void preview_usesSameResolution() {
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team("takim@bank.com", 42L)));
        when(userRepo.findById(42L)).thenReturn(Optional.of(leader(true, "mudur@bank.com")));
        service.previewHtml(dto(), "NEW", null);
        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> cta = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<com.sitemonitor.service.mail.IncidentRecordMail.Recipients> src =
                ArgumentCaptor.forClass(com.sitemonitor.service.mail.IncidentRecordMail.Recipients.class);
        verify(emailService).buildIncidentNotificationHtml(anyMap(), name.capture(), eq("NEW"), cta.capture(), eq(false), any(), src.capture());
        assertThat(name.getValue()).isEqualTo("Müdür Bey");
        assertThat(cta.getValue()).isEqualTo("https://cm.example.com/?tab=incident-history");   // önizleme de gerçek bağlantı
        assertThat(src.getValue()).isEqualTo(new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(false, true, true));

        // pasif lider: gönderimdeki gibi adı geçmez, kaynak sayılmaz
        reset(emailService);
        when(emailService.buildIncidentNotificationHtml(anyMap(), any(), anyString(), anyString(), anyBoolean(), any(), any()))
                .thenReturn("<html/>");
        when(userRepo.findById(42L)).thenReturn(Optional.of(leader(false, "mudur@bank.com")));
        service.previewHtml(dto(), "NEW", null);
        verify(emailService).buildIncidentNotificationHtml(anyMap(), isNull(), eq("NEW"), anyString(), eq(false), any(),
                eq(new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(false, true, false)));

        // takım seçilmemiş form → kaynak bilinmiyor (null) → nötr cümle
        reset(emailService);
        when(emailService.buildIncidentNotificationHtml(anyMap(), any(), anyString(), anyString(), anyBoolean(), any(), any()))
                .thenReturn("<html/>");
        Map<String, Object> noTeam = dto();
        noTeam.remove("team_id");
        service.previewHtml(noTeam, "NEW", null);
        verify(emailService).buildIncidentNotificationHtml(anyMap(), isNull(), eq("NEW"), anyString(), eq(false), any(), isNull());
    }
}
