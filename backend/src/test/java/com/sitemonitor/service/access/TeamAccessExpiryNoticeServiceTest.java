package com.sitemonitor.service.access;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.adsync.UserLifecycleSettings;
import com.sitemonitor.service.userlife.UserLifecycleQueries;
import com.sitemonitor.service.userlife.UserLifecycleQueries.TeamRow;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Süresi yaklaşan erişim paylaşımı hatırlatması (Y2 §9): kapalı = hiçbir okuma; paylaşım × aşama BİR KEZ; süre uzatılırsa yeni
 * tarih için yeniden; bakım susturması sahiplenmez, iz bırakır.
 */
class TeamAccessExpiryNoticeServiceTest {

    static final Instant NOW = Instant.parse("2026-12-03T06:10:00Z");   // 09:10 İstanbul
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    AppSettingsService settings;
    UserLifecycleQueries q;
    EmailNotificationService email;
    NotificationLogRepository logs;
    JdbcTemplate jdbc;
    TeamAccessExpiryNoticeService svc;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:taen" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE team_access_grants (id BIGINT PRIMARY KEY, owner_team_id BIGINT, grantee_type VARCHAR(10), "
                + "grantee_team_id BIGINT, grantee_user_id BIGINT, access_level VARCHAR(10), expires_at VARCHAR(30), "
                + "expiry_notice_7_for VARCHAR(30), expiry_notice_1_for VARCHAR(30))");
        settings = mock(AppSettingsService.class);
        when(settings.getBoolean(eq(UserLifecycleSettings.KEY_GRANT_NOTICE), anyBoolean())).thenReturn(true);
        when(settings.getString(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        q = mock(UserLifecycleQueries.class);
        when(q.allUsers()).thenReturn(List.of(
                new UserRow(10, "N10", "Takım Lideri", "lider@x.com", "TEAM_ADMIN", "LDAP", true, 1L, null, null, null, null),
                new UserRow(20, "N20", "Alan Kişi", "alan@x.com", "USER", "LDAP", true, 2L, null, null, null, null),
                new UserRow(30, "admin", "Kurulum", "admin@x.com", "ADMIN", "LOCAL", true, null, null, null, null, null)));
        when(q.teams()).thenReturn(List.of(
                new TeamRow(1, "Ödeme Sistemleri", true, 10L, null, "odeme@x.com"),
                new TeamRow(2, "Kart", true, null, null, null),
                new TeamRow(3, "Kapanan Takım", false, null, null, null)));
        email = mock(EmailNotificationService.class);
        when(email.sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any())).thenReturn("SENT");
        logs = mock(NotificationLogRepository.class);
        svc = new TeamAccessExpiryNoticeService(settings, jdbc, q, email, logs);
        svc.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
    }

    void grant(long id, long owner, String type, Long gTeam, Long gUser, String level, Instant expires) {
        jdbc.update("INSERT INTO team_access_grants (id, owner_team_id, grantee_type, grantee_team_id, grantee_user_id, "
                + "access_level, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)", id, owner, type, gTeam, gUser, level,
                expires == null ? null : ISO.format(expires));
    }

    @Test
    void off_readsNothing() {
        when(settings.getBoolean(eq(UserLifecycleSettings.KEY_GRANT_NOTICE), anyBoolean())).thenReturn(false);
        jdbc.execute("DROP TABLE team_access_grants");     // okunsaydı hata verirdi
        assertThat(svc.run()).isEqualTo(new TeamAccessExpiryNoticeService.Result(0, 0, 0, 0));
        svc.tick();
        verifyNoInteractions(q, email, logs);
    }

    @Test
    void eachGrantAndStageOnce_renewedExpiryNotifiesAgain() {
        grant(1, 1, "TEAM", 2L, null, "EDIT", NOW.plus(5, ChronoUnit.DAYS));     // 7 aşaması
        grant(2, 1, "USER", null, 20L, "VIEW", NOW.plus(1, ChronoUnit.DAYS));    // 1 aşaması
        grant(3, 1, "TEAM", 2L, null, "VIEW", NOW.plus(20, ChronoUnit.DAYS));    // ufuk dışı
        grant(4, 1, "TEAM", 2L, null, "VIEW", null);                            // süresiz
        grant(5, 3, "TEAM", 2L, null, "VIEW", NOW.plus(2, ChronoUnit.DAYS));     // pasif sahip takım
        grant(6, 1, "TEAM", 2L, null, "VIEW", NOW.minus(1, ChronoUnit.HOURS));   // süresi dolmuş

        TeamAccessExpiryNoticeService.Result r = svc.run();
        assertThat(r.claimed()).isEqualTo(2);
        assertThat(r.mails()).isEqualTo(2);     // takım lideri tek özet (iki satır) + kişi paylaşımında alan kişi
        verify(email).sendHtml(argThat(a -> a.length == 1 && "lider@x.com".equals(a[0])), any(), any(), any(), any(), any(),
                anyBoolean(), any());
        verify(email).sendHtml(argThat(a -> a.length == 1 && "alan@x.com".equals(a[0])), any(), any(), any(), any(), any(),
                anyBoolean(), any());
        verify(email, never()).sendHtml(argThat(a -> a.length == 1 && "admin@x.com".equals(a[0])), any(), any(), any(), any(),
                any(), anyBoolean(), any());
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs, times(2)).save(log.capture());
        assertThat(log.getAllValues()).allSatisfy(n -> assertThat(n.getTrigger()).isEqualTo(TeamAccessExpiryNoticeService.TRIGGER));

        // Aynı gün ikinci tur: yeni posta yok.
        assertThat(svc.run().claimed()).isZero();
        verify(email, times(2)).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());

        // Süre uzatıldı (yine 7 gün içinde) → yeni tarih için bir kez daha.
        jdbc.update("UPDATE team_access_grants SET expires_at = ? WHERE id = 1", ISO.format(NOW.plus(6, ChronoUnit.DAYS)));
        assertThat(svc.run().claimed()).isEqualTo(1);
    }

    @Test
    void passiveOrDeletedOrAddresslessRecipients_skippedWithTrace_activeOneStillMailed() {
        // Takım 1'i yönetenler: 10 pasif lider, 12 adressiz TEAM_ADMIN, 13 etkin TEAM_ADMIN; 20 pasif alan kişi; 99 silinmiş.
        when(q.allUsers()).thenReturn(List.of(
                new UserRow(10, "N10", "Pasif Lider", "lider@x.com", "TEAM_ADMIN", "LDAP", false, 1L, null, null, null, null),
                new UserRow(12, "N12", "Adressiz Yönetici", "  ", "TEAM_ADMIN", "LDAP", true, 1L, null, null, null, null),
                new UserRow(13, "N13", "Etkin Yönetici", "etkin@x.com", "TEAM_ADMIN", "LDAP", true, 1L, null, null, null, null),
                new UserRow(20, "N20", "Pasif Alan", "alan@x.com", "USER", "LDAP", false, 2L, null, null, null, null),
                new UserRow(30, "admin", "Kurulum", "admin@x.com", "ADMIN", "LOCAL", true, null, null, null, null, null)));
        grant(1, 1, "TEAM", 2L, null, "EDIT", NOW.plus(5, ChronoUnit.DAYS));
        grant(2, 1, "USER", null, 20L, "VIEW", NOW.plus(1, ChronoUnit.DAYS));
        grant(3, 1, "USER", null, 99L, "VIEW", NOW.plus(1, ChronoUnit.DAYS));

        TeamAccessExpiryNoticeService.Result r = svc.run();

        assertThat(r.claimed()).isEqualTo(3);
        assertThat(r.mails()).isEqualTo(1);                   // yalnız etkin, adresi olan yönetici
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email, times(1)).sendHtml(to.capture(), any(), any(), html.capture(), any(), any(), anyBoolean(), any());
        assertThat(to.getValue()).containsExactly("etkin@x.com");
        assertThat(html.getValue()).contains("Silinmiş kullanıcı").contains("Pasif Alan");
        verify(email, never()).sendHtml(argThat(a -> a != null && a.length == 1
                        && ("lider@x.com".equals(a[0]) || "alan@x.com".equals(a[0]) || "admin@x.com".equals(a[0]))),
                any(), any(), any(), any(), any(), anyBoolean(), any());

        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs, times(5)).save(log.capture());
        assertThat(log.getAllValues()).extracting(n -> n.getRecipientRole() + "|" + n.getRecipientName() + "|"
                        + n.getEmailStatus())
                .containsExactlyInAnyOrder(
                        "TEAM_MANAGER|Pasif Lider|SKIPPED: pasif kullanıcı",
                        "TEAM_MANAGER|Adressiz Yönetici|SKIPPED: e-posta adresi yok",
                        "TEAM_MANAGER|Etkin Yönetici|SENT",
                        "GRANTEE|Pasif Alan|SKIPPED: pasif kullanıcı",
                        "GRANTEE|-|SKIPPED: kullanıcı yok");
        assertThat(log.getAllValues()).allSatisfy(n -> assertThat(n.getTrigger()).isEqualTo(TeamAccessExpiryNoticeService.TRIGGER));
        // Atlanan alıcılar da paylaşımı sahiplenmiş sayar: aynı gün yeniden denenmez (bir kez kuralı).
        assertThat(svc.run().claimed()).isZero();
        verify(email, times(1)).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void mutedMaintenance_noClaim_traceRow_thenSentWhenUnmuted() {
        grant(1, 1, "TEAM", 2L, null, "EDIT", NOW.plus(3, ChronoUnit.DAYS));
        SystemMaintenanceService sm = mock(SystemMaintenanceService.class);
        when(sm.notificationsMuted()).thenReturn(true);
        svc.setMaintenance(sm);

        TeamAccessExpiryNoticeService.Result r = svc.run();
        assertThat(r.claimed()).isZero();
        assertThat(r.skipped()).isEqualTo(1);
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs, atLeastOnce()).save(log.capture());
        assertThat(log.getValue().getEmailStatus()).startsWith("SKIPPED: sistem bakımı");

        when(sm.notificationsMuted()).thenReturn(false);
        assertThat(svc.run().claimed()).isEqualTo(1);
    }

    @Test
    void twoManagerAccountsSharingAnAddress_oneMailWithBothTeamsRows() {
        // Aynı kişinin iki hesabı (farklı takımları yönetiyor), aynı adres: ikinci hesabın satırları DÜŞMEZ — tek posta, iki takım.
        when(q.allUsers()).thenReturn(List.of(
                new UserRow(10, "N10", "Takım Lideri", "lider@x.com", "TEAM_ADMIN", "LDAP", true, 1L, null, null, null, null),
                new UserRow(40, "MP10", "Takım Lideri (MP)", "LIDER@x.com", "TEAM_ADMIN", "LDAP", true, 4L, null, null, null, null)));
        when(q.teams()).thenReturn(List.of(
                new TeamRow(1, "Ödeme Sistemleri", true, 10L, null, "odeme@x.com"),
                new TeamRow(2, "Kart", true, null, null, null),
                new TeamRow(4, "Kasa Operasyonları", true, 40L, null, null)));
        grant(1, 1, "TEAM", 2L, null, "EDIT", NOW.plus(5, ChronoUnit.DAYS));
        grant(7, 4, "TEAM", 2L, null, "VIEW", NOW.plus(3, ChronoUnit.DAYS));

        TeamAccessExpiryNoticeService.Result r = svc.run();
        assertThat(r.claimed()).isEqualTo(2);
        assertThat(r.mails()).isEqualTo(1);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(email, times(1)).sendHtml(argThat(a -> a.length == 1 && "lider@x.com".equalsIgnoreCase(a[0])), any(), any(), any(),
                text.capture(), any(), anyBoolean(), any());
        assertThat(text.getValue()).contains("Ödeme Sistemleri").contains("Kasa Operasyonları");
        verify(logs, times(1)).save(any(NotificationLog.class));
    }

    @Test
    void sendException_logsClassNameNotRawMessage() {
        grant(1, 1, "TEAM", 2L, null, "EDIT", NOW.plus(3, ChronoUnit.DAYS));
        when(email.sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any()))
                .thenThrow(new IllegalStateException("smtp.internal.example:25 bağlantı reddedildi"))
                .thenThrow(new IllegalStateException());
        svc.run();
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs, atLeastOnce()).save(log.capture());
        assertThat(log.getValue().getEmailStatus()).isEqualTo("FAILED: IllegalStateException");

        // mesajsız istisna da "FAILED: null" yazmaz
        jdbc.update("UPDATE team_access_grants SET expires_at = ? WHERE id = 1", ISO.format(NOW.plus(4, ChronoUnit.DAYS)));
        svc.run();
        verify(logs, atLeastOnce()).save(log.capture());
        assertThat(log.getValue().getEmailStatus()).isEqualTo("FAILED: IllegalStateException");
    }

    @Test
    void claimIsConditional_secondClaimLoses() {
        grant(1, 1, "TEAM", 2L, null, "EDIT", NOW.plus(3, ChronoUnit.DAYS));
        String exp = ISO.format(NOW.plus(3, ChronoUnit.DAYS));
        assertThat(svc.claim(1, "7", exp)).isEqualTo(1);
        assertThat(svc.claim(1, "7", exp)).isZero();
        assertThat(svc.claim(1, "1", exp)).isEqualTo(1);
        assertThat(svc.claim(1, "7", "2027-01-01T00:00:00")).isZero();   // satırın süresi değişmiş → sahiplenilmez
    }

    @Test
    void stageOf_istanbulDays() {
        LocalDate today = LocalDate.parse("2026-12-03");
        assertThat(TeamAccessExpiryNoticeService.stageOf("2026-12-03T20:59:59", today)).isEqualTo("1");   // bugün (İstanbul 23:59)
        assertThat(TeamAccessExpiryNoticeService.stageOf("2026-12-03T21:00:00", today)).isEqualTo("1");   // yarın 00:00
        assertThat(TeamAccessExpiryNoticeService.stageOf("2026-12-05T20:59:59", today)).isEqualTo("7");
        assertThat(TeamAccessExpiryNoticeService.stageOf("2026-12-10T20:59:59", today)).isEqualTo("7");
        assertThat(TeamAccessExpiryNoticeService.stageOf("2026-12-11T20:59:59", today)).isNull();
        assertThat(TeamAccessExpiryNoticeService.stageOf("2026-12-02T20:59:59", today)).isNull();
        assertThat(TeamAccessExpiryNoticeService.stageOf("bozuk", today)).isNull();
        assertThat(TeamAccessExpiryNoticeService.stageOf(null, today)).isNull();
    }
}
