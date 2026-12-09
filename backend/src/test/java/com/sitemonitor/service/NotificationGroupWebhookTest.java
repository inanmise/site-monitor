package com.sitemonitor.service;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.NotificationGroup;
import com.sitemonitor.repository.NotificationGroupRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * İ3 §9 (2026-12-03): bildirim grubunun Teams / Slack kanal adresi — doğrulama (https, ana makine, boşluk / kimlik bilgisi
 * yok, ≤ 2000), şifreli ve HEDEFLİ yazım (düz metin depoya / yanıta girmez), "kanal var mı" kapısı (kapalıyken sorgu yok),
 * gönderim zinciri {@code overrideFor} ile AYNI grup.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NotificationGroupWebhookTest {

    @Mock NotificationGroupRepository groupRepo;
    NotificationGroupService service;
    SecretCipher cipher;

    static final String WF = "https://prod-1.westeurope.logic.azure.com/workflows/abc/triggers/manual/paths/invoke?sig=GIZLI";

    @BeforeEach
    void setUp() {
        cipher = new SecretCipher();
        cipher.init();
        service = new NotificationGroupService(groupRepo);
        service.setCipher(cipher);
    }

    private static NotificationGroup group(long id, long teamId, String emails) {
        NotificationGroup g = new NotificationGroup();
        g.setId(id); g.setTeamId(teamId); g.setName("Ödeme-Nöbet"); g.setEmails(emails);
        g.setIsDefault(true); g.setActive(true);
        return g;
    }

    private static Map<String, String> fieldsOf(Throwable e) {
        return ((GlobalExceptionHandler.FieldValidationException) e).getFields();
    }

    // ── doğrulama ─────────────────────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource(delimiter = '|', value = {
            "https://prod-1.westeurope.logic.azure.com/workflows/x | TEAMS_WORKFLOW",
            "https://x.powerautomate.com/a                        | TEAMS_WORKFLOW",
            "https://hooks.slack.com/services/T/B/c                 | SLACK",
            "https://contoso.webhook.office.com/webhookb2/a         | TEAMS",
    })
    @DisplayName("tür verilmezse adresten çıkarılır")
    void typeInferred(String url, String type) {
        var in = NotificationGroupService.validateWebhook(url.trim(), null);
        assertThat(in.clear()).isFalse();
        assertThat(in.type()).isEqualTo(type);
        assertThat(in.url()).isEqualTo(url.trim());
        assertThat(in.host()).isEqualTo(java.net.URI.create(url.trim()).getHost());
        assertThat(in.toString()).doesNotContain(url.trim());
    }

    @Test
    @DisplayName("boş / null → kanal kaldırılır; açıkça verilen tür büyük/küçük harf duyarsız")
    void blankClearsAndExplicitType() {
        assertThat(NotificationGroupService.validateWebhook(null, null).clear()).isTrue();
        assertThat(NotificationGroupService.validateWebhook("   ", "SLACK").clear()).isTrue();
        assertThat(NotificationGroupService.validateWebhook("https://a.example.com/h", "slack").type()).isEqualTo("SLACK");
        assertThat(NotificationGroupService.validateWebhook(" https://a.example.com/h ", "").type()).isEqualTo("TEAMS");
    }

    @ParameterizedTest(name = "[{index}] {1}")
    @CsvSource(delimiter = '|', value = {
            "http://hooks.slack.com/services/x       | webhook_url",
            "ftp://a.example.com/x                   | webhook_url",
            "https:///yol                            | webhook_url",
            "https://kullanici:parola@a.example.com/ | webhook_url",
            "https://a.example.com/b c               | webhook_url",
            "hooks.slack.com/services/x              | webhook_url",
    })
    @DisplayName("geçersiz adres → 400 alan 'webhook_url'")
    void invalidUrls(String url, String field) {
        assertThatThrownBy(() -> NotificationGroupService.validateWebhook(url.trim(), null))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class)
                .satisfies(e -> assertThat(((GlobalExceptionHandler.FieldValidationException) e).getFields()).containsKey(field.trim()));
    }

    @Test
    @DisplayName("çok uzun, denetim karakteri, metin olmayan adres ve bilinmeyen tür → alan adlı 400")
    void otherValidation() {
        String longUrl = "https://a.example.com/" + "x".repeat(NotificationGroupService.MAX_WEBHOOK_URL);
        assertThatThrownBy(() -> NotificationGroupService.validateWebhook(longUrl, null)).satisfies(e -> assertThat(fieldsOf(e)).containsKey("webhook_url"));
        assertThatThrownBy(() -> NotificationGroupService.validateWebhook("https://a.example.com/a\u0007b", null))
                .satisfies(e -> assertThat(fieldsOf(e)).containsKey("webhook_url"));
        assertThatThrownBy(() -> NotificationGroupService.validateWebhook(42, null)).satisfies(e -> assertThat(fieldsOf(e)).containsKey("webhook_url"));
        assertThatThrownBy(() -> NotificationGroupService.validateWebhook("https://a.example.com/h", "DISCORD"))
                .satisfies(e -> assertThat(fieldsOf(e)).containsKey("webhook_type"));
        assertThatThrownBy(() -> NotificationGroupService.validateWebhook("https://a.example.com/h", 3))
                .satisfies(e -> assertThat(fieldsOf(e)).containsKey("webhook_type"));
    }

    // ── yazım ─────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("kaydet: ŞİFRELİ hedefli UPDATE (düz metin depoya gitmez); aynı adres + tür = değişmedi; kaldır = null'lar")
    void applyEncryptsAndDetectsNoChange() {
        NotificationGroup g = group(31L, 7L, "a@example.com");
        var in = NotificationGroupService.validateWebhook(WF, null);

        assertThat(service.applyWebhook(g, in)).isTrue();
        ArgumentCaptor<String> enc = ArgumentCaptor.forClass(String.class);
        verify(groupRepo).updateWebhook(eq(31L), enc.capture(), eq("TEAMS_WORKFLOW"), eq("prod-1.westeurope.logic.azure.com"));
        assertThat(enc.getValue()).startsWith("enc:v1:").doesNotContain("GIZLI");
        assertThat(cipher.decrypt(enc.getValue())).isEqualTo(WF);

        clearInvocations(groupRepo);
        assertThat(service.applyWebhook(g, NotificationGroupService.validateWebhook(WF, "TEAMS_WORKFLOW"))).isFalse();
        verify(groupRepo, never()).updateWebhook(any(), any(), any(), any());

        assertThat(service.applyWebhook(g, NotificationGroupService.validateWebhook(WF, "TEAMS"))).isTrue();
        assertThat(service.applyWebhook(g, NotificationGroupService.validateWebhook("", null))).isTrue();
        verify(groupRepo).updateWebhook(31L, null, null, null);
        assertThat(service.applyWebhook(g, NotificationGroupService.validateWebhook(null, null))).isFalse();
    }

    @ParameterizedTest(name = "{0} + {1} → {2}")
    @DisplayName("İ3 inceleme #3: tür adresle KESİN çelişirse alan adlı 400 webhook_type; bilinmeyen ana makinede her tür serbest")
    @CsvSource(delimiter = '|', value = {
            "https://hooks.slack.com/services/T/B/c                                 | TEAMS          | webhook_type",
            "https://hooks.slack.com/services/T/B/c                                 | TEAMS_WORKFLOW | webhook_type",
            "https://hooks.slack.com/services/T/B/c                                 | SLACK          | ok",
            "https://prod-1.westeurope.logic.azure.com/workflows/a/triggers/x       | SLACK          | webhook_type",
            "https://contoso.webhook.office.com/webhookb2/x                         | SLACK          | webhook_type",
            "https://contoso.webhook.office.com/webhookb2/x                         | TEAMS_WORKFLOW | ok",
            "https://prod-1.westeurope.logic.azure.com/workflows/a/triggers/x       | TEAMS          | ok",
            "https://chat.example.com/hooks/abc                                     | SLACK          | ok",
            "https://notslack.com/hooks/abc                                         | TEAMS          | ok",
    })
    void typeMustFitKnownHost(String url, String type, String expected) {
        if ("ok".equals(expected)) {
            assertThat(NotificationGroupService.validateWebhook(url.trim(), type.trim()).type()).isEqualTo(type.trim());
        } else {
            assertThatThrownBy(() -> NotificationGroupService.validateWebhook(url.trim(), type.trim()))
                    .satisfies(e -> assertThat(fieldsOf(e)).containsKey(expected));
        }
        // çıkarım "notslack.com"u Slack saymaz
        assertThat(NotificationGroupService.validateWebhook("https://notslack.com/x", null).type()).isEqualTo("TEAMS");
    }

    @Test
    @DisplayName("İ3 inceleme #5: yalnız tür değişikliği YALNIZ tür sütununu, okunan adres yerindeyse yazar; adres değiştiyse alan adlı hata")
    void typeOnlyChangeIsTargetedAndConditional() {
        NotificationGroup g = group(31L, 7L, "a@example.com");
        service.applyWebhook(g, NotificationGroupService.validateWebhook(WF, "TEAMS"));
        clearInvocations(groupRepo);
        String enc = g.getWebhookUrlEnc();
        when(groupRepo.updateWebhookTypeIfUnchanged(31L, "TEAMS_WORKFLOW", enc)).thenReturn(1);

        assertThat(service.changeWebhookType(g, "teams_workflow")).isTrue();
        verify(groupRepo).updateWebhookTypeIfUnchanged(31L, "TEAMS_WORKFLOW", enc);
        verify(groupRepo, never()).updateWebhook(any(), any(), any(), any());
        assertThat(g.getWebhookType()).isEqualTo("TEAMS_WORKFLOW");

        // bu arada adres değişti (0 satır) → kaydedilmedi, alan adlı hata
        g.setWebhookType("TEAMS");
        when(groupRepo.updateWebhookTypeIfUnchanged(31L, "TEAMS_WORKFLOW", enc)).thenReturn(0);
        assertThatThrownBy(() -> service.changeWebhookType(g, "TEAMS_WORKFLOW"))
                .satisfies(e -> assertThat(fieldsOf(e)).containsKey("webhook_url"));
        assertThat(g.getWebhookType()).isEqualTo("TEAMS");

        // Workflows adresine Slack türü: kayıttan ÖNCE alan adlı 400
        assertThatThrownBy(() -> service.changeWebhookType(g, "SLACK"))
                .satisfies(e -> assertThat(fieldsOf(e)).containsKey("webhook_type"));
    }

    @Test
    @DisplayName("şifreleyici yoksa düz metin ASLA yazılmaz (istisna)")
    void noCipher_neverPlaintext() {
        NotificationGroupService bare = new NotificationGroupService(groupRepo);
        NotificationGroup g = group(31L, 7L, "a@example.com");
        assertThatThrownBy(() -> bare.applyWebhook(g, NotificationGroupService.validateWebhook(WF, null)))
                .isInstanceOf(IllegalStateException.class);
        verify(groupRepo, never()).updateWebhook(any(), any(), any(), any());
    }

    @Test
    @DisplayName("DTO: adres DÖNMEZ — yalnız has_webhook, tür ve ana makine")
    void dtoNeverCarriesUrl() {
        NotificationGroup g = group(31L, 7L, "a@example.com");
        service.applyWebhook(g, NotificationGroupService.validateWebhook(WF, null));
        Map<String, Object> dto = service.toDto(g);
        assertThat(dto).containsEntry("has_webhook", true).containsEntry("webhook_type", "TEAMS_WORKFLOW")
                .containsEntry("webhook_host", "prod-1.westeurope.logic.azure.com");
        assertThat(dto.toString()).doesNotContain("GIZLI").doesNotContain("enc:v1:").doesNotContain("/workflows/");

        Map<String, Object> none = service.toDto(group(32L, 7L, "b@example.com"));
        assertThat(none).containsEntry("has_webhook", false).containsEntry("webhook_type", null).containsEntry("webhook_host", null);
    }

    // ── çözümleme ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("kapı kapalı (hiçbir grupta kanal yok): webhookFor grup deposuna HİÇ gitmez; kapı 60 sn önbellekli")
    void gateOff_noGroupReads() {
        when(groupRepo.anyActiveWebhook()).thenReturn(0);

        assertThat(service.webhookFor(7L, null)).isNull();
        assertThat(service.webhookFor(7L, 31L)).isNull();

        verify(groupRepo, times(1)).anyActiveWebhook();
        verify(groupRepo, never()).findById(any());
        verify(groupRepo, never()).findFirstByTeamIdAndIsDefaultTrueAndActiveTrue(any());
    }

    @Test
    @DisplayName("kapı okunamazsa 'var' sayılır (kanal kaçmaz); kaydetmek bu pod'un önbelleğini sıfırlar")
    void gateReadFailure_assumesConfigured() {
        when(groupRepo.anyActiveWebhook()).thenThrow(new RuntimeException("db"));
        assertThat(service.anyWebhookConfigured()).isTrue();

        NotificationGroupService s2 = new NotificationGroupService(groupRepo);
        s2.setCipher(cipher);
        reset(groupRepo);
        when(groupRepo.anyActiveWebhook()).thenReturn(0);
        assertThat(s2.anyWebhookConfigured()).isFalse();
        s2.applyWebhook(group(31L, 7L, "a@example.com"), NotificationGroupService.validateWebhook(WF, null));
        assertThat(s2.anyWebhookConfigured()).isTrue();
    }

    @Test
    @DisplayName("takım postasının gittiği grup (overrideFor zinciri) → o grubun kanalı; çözülemeyen adres url=null kayıt")
    void webhookFor_followsMailChain() {
        when(groupRepo.anyActiveWebhook()).thenReturn(1);
        NotificationGroup g = group(31L, 7L, "nobet@example.com, pasif-degil@example.com");
        service.applyWebhook(g, NotificationGroupService.validateWebhook(WF, null));
        when(groupRepo.findFirstByTeamIdAndIsDefaultTrueAndActiveTrue(7L)).thenReturn(Optional.of(g));
        when(groupRepo.findById(31L)).thenReturn(Optional.of(g));

        var gw = service.webhookFor(7L, null);
        assertThat(gw).isNotNull();
        assertThat(gw.url()).isEqualTo(WF);
        assertThat(gw.type()).isEqualTo("TEAMS_WORKFLOW");
        assertThat(gw.groupName()).isEqualTo("Ödeme-Nöbet");
        assertThat(gw.emails()).contains("nobet@example.com");
        assertThat(gw.toString()).doesNotContain("GIZLI");

        // anahtar değişti → çözülemez: kayıt döner, adres null (çağıran 'okunamadı' satırı yazar)
        g.setWebhookUrlEnc("enc:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");
        assertThat(service.webhookFor(7L, null).url()).isNull();

        // grubun kanalı yok → null
        g.setWebhookUrlEnc(null);
        assertThat(service.webhookFor(7L, null)).isNull();
    }

    @Test
    @DisplayName("grup uygulanmıyorsa (adresi yok → takım maili) kanal da yok: grup e-postası olmadan kanal kullanılmaz")
    void groupNotApplied_noChannel() {
        when(groupRepo.anyActiveWebhook()).thenReturn(1);
        NotificationGroup g = group(31L, 7L, "");
        service.applyWebhook(g, NotificationGroupService.validateWebhook(WF, null));
        when(groupRepo.findFirstByTeamIdAndIsDefaultTrueAndActiveTrue(7L)).thenReturn(Optional.of(g));

        assertThat(service.webhookFor(7L, null)).isNull();
        assertThat(service.webhookFor(null, null)).isNull();
    }
}
