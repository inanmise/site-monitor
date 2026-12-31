package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.HttpMetricsService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.yearreview.YearReviewMailService;
import com.sitemonitor.service.yearreview.YearReviewService;
import com.sitemonitor.service.yearreview.YearReviewTexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Yıl Özeti ucu: okuma tüm ADMIN rolüne (genel + takım kapsamlı müdür), USER / TEAM_ADMIN / AUDIT 403; metin, yeniden
 * hesap, .eml ve test postası yalnız genel yönetici; denetim satırı yalnız gerçek değişiklikte; sınır 429, meşgul 503.
 */
@WebMvcTest(YearReviewController.class)
class YearReviewControllerTest {

    @Autowired MockMvc mvc;

    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean HttpMetricsService httpMetricsService;
    @MockitoBean AuditService auditService;
    @MockitoBean PermissionService permissionService;
    @MockitoBean YearReviewService reviews;
    @MockitoBean YearReviewTexts texts;
    @MockitoBean YearReviewMailService mails;

    private static MockHttpSession session(String role, List<Long> viewTeams) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "ornek.kisi");
        s.setAttribute("displayName", "Örnek Kişi");
        s.setAttribute("systemRole", role);
        if (viewTeams != null) s.setAttribute("viewTeamIds", new ArrayList<>(viewTeams));
        return s;
    }

    private static MockHttpSession globalAdmin() { return session("ADMIN", null); }
    private static MockHttpSession scopedAdmin() { return session("ADMIN", List.of(3L)); }

    private void stubReview() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("year", 2026);
        data.put("state", "live");
        data.put("sections", Map.of("usage", Map.of("state", "ok")));
        when(reviews.get(eq(2026), anyBoolean(), anyString())).thenReturn(data);
        when(reviews.validYear(2026)).thenReturn(true);
        when(reviews.currentYear()).thenReturn(2026);
        when(reviews.years()).thenReturn(List.of(Map.of("year", 2026, "state", "live")));
    }

    private static YearReviewTexts.Texts textsOf(long version, boolean custom) {
        return new YearReviewTexts.Texts("tr", "Giriş", "Teşekkür", "Davet", List.of(), version,
                custom ? "2026-12-31T10:00:00Z" : null, custom ? "Örnek Kişi" : null, custom);
    }

    @Test
    @DisplayName("genel yönetici ve takım kapsamlı müdür okur; düzenleme bayrakları yalnız genel yöneticide")
    void adminsRead() throws Exception {
        stubReview();
        mvc.perform(get("/api/year-review/2026").session(globalAdmin()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.year").value(2026))
                .andExpect(jsonPath("$.data.can_edit").value(true))
                .andExpect(jsonPath("$.data.can_recompute").value(true));
        mvc.perform(get("/api/year-review/2026").session(scopedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.can_edit").value(false))
                .andExpect(jsonPath("$.data.can_recompute").value(false));
        mvc.perform(get("/api/year-review/years").session(scopedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current_year").value(2026))
                .andExpect(jsonPath("$.data.first_year").value(YearReviewService.FIRST_YEAR))
                .andExpect(jsonPath("$.data.can_edit").value(false))
                .andExpect(jsonPath("$.data.years[0].year").value(2026));
        verify(permissionService, org.mockito.Mockito.atLeastOnce())
                .require(any(jakarta.servlet.http.HttpSession.class), eq("year_review.read"), eq("view"));
    }

    @Test
    @DisplayName("USER, TEAM_ADMIN ve AUDIT okuyamaz (403); hesap hiç çağrılmaz")
    void othersForbidden() throws Exception {
        stubReview();
        for (String role : List.of("USER", "TEAM_ADMIN", "AUDIT")) {
            MockHttpSession s = session(role, "AUDIT".equals(role) ? null : List.of(1L));
            mvc.perform(get("/api/year-review/2026").session(s)).andExpect(status().isForbidden());
            mvc.perform(get("/api/year-review/years").session(s)).andExpect(status().isForbidden());
            mvc.perform(get("/api/year-review/2026/texts").session(s)).andExpect(status().isForbidden());
        }
        verify(reviews, never()).get(anyInt(), anyBoolean(), anyString());
        verify(reviews, never()).years();
    }

    @Test
    @DisplayName("takım kapsamlı müdür metin kaydedemez, yeniden hesaplayamaz, .eml indiremez, test postası atamaz")
    void scopedAdminCannotWrite() throws Exception {
        stubReview();
        MockHttpSession s = scopedAdmin();
        mvc.perform(put("/api/year-review/2026/texts").session(s).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0,\"intro\":\"x\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/year-review/2026/recompute").session(s)).andExpect(status().isForbidden());
        mvc.perform(get("/api/year-review/2026/eml").session(s)).andExpect(status().isForbidden());
        mvc.perform(post("/api/year-review/2026/test-mail").session(s)).andExpect(status().isForbidden());
        verifyNoInteractions(texts, mails);
        verify(auditService, never()).recordAction(anyString(), any(), anyString(), anyString(), any(), any());
        verify(reviews, never()).recompute(anyInt(), any());
    }

    @Test
    @DisplayName("metin kaydı: değişiklik varsa denetim, yoksa denetim yok; yanıtta changed listesi")
    void saveTextsAuditsOnlyChanges() throws Exception {
        stubReview();
        when(texts.save(eq(2026), eq("en"), anyMap(), eq("Örnek Kişi")))
                .thenReturn(new YearReviewTexts.SaveResult(textsOf(2, true), List.of("intro")));
        mvc.perform(put("/api/year-review/2026/texts?lang=en").session(globalAdmin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":1,\"intro\":\"Merhaba\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(2))
                .andExpect(jsonPath("$.data.changed[0]").value("intro"))
                .andExpect(jsonPath("$.data.custom").value(true));
        verify(auditService).recordAction(eq("YEAR_REVIEW_TEXT_SAVE"), any(), eq("YEAR_REVIEW"), eq("2026"), any(), isNull());

        org.mockito.Mockito.clearInvocations(auditService);
        when(texts.save(eq(2026), eq("tr"), anyMap(), anyString()))
                .thenReturn(new YearReviewTexts.SaveResult(textsOf(2, true), List.of()));
        mvc.perform(put("/api/year-review/2026/texts").session(globalAdmin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":2,\"intro\":\"Giriş\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changed").isEmpty());
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("metin kaydı: alan hatası 400 + field, eski sürüm 409, geçersiz yıl 404")
    void saveTextsErrors() throws Exception {
        stubReview();
        when(texts.save(eq(2026), eq("tr"), anyMap(), anyString()))
                .thenThrow(new GlobalExceptionHandler.FieldValidationException("intro", "çok uzun"));
        mvc.perform(put("/api/year-review/2026/texts").session(globalAdmin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":0,\"intro\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.field").value("intro"));

        when(texts.save(eq(2026), eq("en"), anyMap(), anyString()))
                .thenThrow(new GlobalExceptionHandler.CodedConflictException("CONCURRENT_MODIFICATION", "değişti",
                        Map.of("current_version", 3L)));
        mvc.perform(put("/api/year-review/2026/texts?lang=en").session(globalAdmin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":0,\"intro\":\"x\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_MODIFICATION"))
                .andExpect(jsonPath("$.current_version").value(3));

        mvc.perform(put("/api/year-review/2019/texts").session(globalAdmin())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":0}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("YEAR_REVIEW_NOT_FOUND"));
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("yeniden hesap: genel yönetici, denetim satırı, yeni veriyle döner; meşgulse 503 + Retry-After")
    void recompute() throws Exception {
        stubReview();
        mvc.perform(post("/api/year-review/2026/recompute").session(globalAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.year").value(2026))
                .andExpect(jsonPath("$.data.can_recompute").value(true));
        verify(reviews).recompute(2026, "Örnek Kişi");
        verify(auditService).recordAction(eq("YEAR_REVIEW_RECOMPUTE"), any(), eq("YEAR_REVIEW"), eq("2026"), any(), isNull());

        when(reviews.get(eq(2026), anyBoolean(), anyString())).thenThrow(new YearReviewService.BusyException());
        mvc.perform(get("/api/year-review/2026").session(scopedAdmin()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.code").value("YEAR_REVIEW_BUSY"));
    }

    @Test
    @DisplayName("kişi adı (donduran / metni kaydeden) yalnız genel yöneticiye gider; takım kapsamlı müdür adsız görür")
    void namesOnlyForGlobalAdmin() throws Exception {
        stubReview();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("year", 2025);
        data.put("state", "frozen");
        data.put("frozen_at", "2026-01-01T03:40:00Z");
        data.put("frozen_by_name", "Örnek Kişi");
        data.put("texts", new LinkedHashMap<>(Map.of("intro", "Giriş", "updated_by_name", "Örnek Kişi")));
        when(reviews.get(eq(2025), anyBoolean(), anyString())).thenReturn(data);
        when(reviews.validYear(2025)).thenReturn(true);
        when(texts.read(2025, "tr")).thenReturn(textsOf(4, true));

        mvc.perform(get("/api/year-review/2025").session(globalAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.frozen_by_name").value("Örnek Kişi"))
                .andExpect(jsonPath("$.data.texts.updated_by_name").value("Örnek Kişi"));
        mvc.perform(get("/api/year-review/2025").session(scopedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.frozen_at").value("2026-01-01T03:40:00Z"))
                .andExpect(jsonPath("$.data.frozen_by_name").doesNotExist())
                .andExpect(jsonPath("$.data.texts.intro").value("Giriş"))
                .andExpect(jsonPath("$.data.texts.updated_by_name").doesNotExist());
        // Paylaşılan önbellek nesnesi bozulmaz: kapsamlı okuma sonrası genel yönetici yine adı görür.
        mvc.perform(get("/api/year-review/2025").session(globalAdmin()))
                .andExpect(jsonPath("$.data.frozen_by_name").value("Örnek Kişi"))
                .andExpect(jsonPath("$.data.texts.updated_by_name").value("Örnek Kişi"));

        mvc.perform(get("/api/year-review/2025/texts").session(globalAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.updated_by_name").value("Örnek Kişi"));
        mvc.perform(get("/api/year-review/2025/texts").session(scopedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(4))
                .andExpect(jsonPath("$.data.updated_by_name").doesNotExist());
    }

    @Test
    @DisplayName("gösterim adı yoksa kullanıcı adı (sicil olabilir) değil nötr 'Genel yönetici' etiketi saklanır")
    void actorIsNeverTheUsername() throws Exception {
        stubReview();
        MockHttpSession s = globalAdmin();
        s.removeAttribute("displayName");
        mvc.perform(post("/api/year-review/2026/recompute").session(s)).andExpect(status().isOk());
        verify(reviews).recompute(2026, YearReviewController.NEUTRAL_ACTOR);
        verify(reviews, never()).recompute(anyInt(), eq("ornek.kisi"));

        when(texts.save(eq(2026), eq("tr"), anyMap(), anyString()))
                .thenReturn(new YearReviewTexts.SaveResult(textsOf(2, true), List.of("intro")));
        mvc.perform(put("/api/year-review/2026/texts").session(s).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"intro\":\"x\"}")).andExpect(status().isOk());
        verify(texts).save(eq(2026), eq("tr"), anyMap(), eq(YearReviewController.NEUTRAL_ACTOR));

        MockHttpSession blank = globalAdmin();
        blank.setAttribute("displayName", "   ");
        org.assertj.core.api.Assertions.assertThat(YearReviewController.actor(blank))
                .isEqualTo(YearReviewController.NEUTRAL_ACTOR);
        org.assertj.core.api.Assertions.assertThat(YearReviewController.actor(globalAdmin())).isEqualTo("Örnek Kişi");
    }

    @Test
    @DisplayName("donmuş yılın yeniden hesabı: tazelenen bölümler yanıtta + denetimde; tümü okunmuşsa 409 YEAR_REVIEW_FROZEN")
    void recomputeFrozenYear() throws Exception {
        stubReview();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("year", 2025);
        data.put("state", "frozen");
        when(reviews.get(eq(2025), anyBoolean(), anyString())).thenReturn(data);
        when(reviews.recompute(eq(2025), anyString()))
                .thenReturn(new LinkedHashMap<>(Map.of("year", 2025, "refreshed_sections", List.of("usage"))));
        mvc.perform(post("/api/year-review/2025/recompute").session(globalAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.refreshed_sections[0]").value("usage"));
        verify(auditService).recordAction(eq("YEAR_REVIEW_RECOMPUTE"), any(), eq("YEAR_REVIEW"), eq("2025"),
                org.mockito.ArgumentMatchers.contains("refreshed"), isNull());

        org.mockito.Mockito.clearInvocations(auditService);
        org.mockito.Mockito.reset(reviews);
        stubReview();
        when(reviews.recompute(eq(2025), anyString())).thenThrow(new GlobalExceptionHandler.CodedConflictException(
                "YEAR_REVIEW_FROZEN", "donmuş"));
        mvc.perform(post("/api/year-review/2025/recompute").session(globalAdmin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("YEAR_REVIEW_FROZEN"));
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName(".eml: ek olarak indirilir (message/rfc822, dosya adı dile göre), denetim satırı bayt sayısıyla")
    void emlDownload() throws Exception {
        stubReview();
        byte[] bytes = "X-Unsent: 1\r\nSubject: test\r\n\r\nGövde".getBytes(StandardCharsets.UTF_8);
        when(mails.eml(2026, "tr")).thenReturn(bytes);
        when(mails.eml(2026, "en")).thenReturn(bytes);
        mvc.perform(get("/api/year-review/2026/eml").session(globalAdmin()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith("message/rfc822")))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"" + YearReviewMailService.emlFileName(2026, "tr") + "\""))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().bytes(bytes));
        verify(auditService).recordAction(eq("YEAR_REVIEW_EML_EXPORT"), any(), eq("YEAR_REVIEW"), eq("2026"), any(), isNull());
        mvc.perform(get("/api/year-review/2026/eml?lang=en").session(globalAdmin()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("year-in-review-2026.eml")));
    }

    @Test
    @DisplayName("test postası: sonuç sınıfı döner (ham SMTP metni yok); sınır 429 + Retry-After; adres yok 409")
    void testMail() throws Exception {
        stubReview();
        when(mails.sendTest(eq(2026), eq("tr"), eq("ornek.kisi"), eq("Örnek Kişi")))
                .thenReturn(new YearReviewMailService.TestResult("kisi@example.com", "SENT"));
        mvc.perform(post("/api/year-review/2026/test-mail").session(globalAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("sent"))
                .andExpect(jsonPath("$.data.to").value("kisi@example.com"));
        verify(auditService).recordAction(eq("YEAR_REVIEW_TEST_MAIL"), any(), eq("YEAR_REVIEW"), eq("2026"), any(), isNull());

        when(mails.sendTest(eq(2026), eq("tr"), anyString(), anyString()))
                .thenReturn(new YearReviewMailService.TestResult("kisi@example.com",
                        "FAILED: 550 mailbox unavailable smtp.example.com"));
        mvc.perform(post("/api/year-review/2026/test-mail").session(globalAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("failed"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("550"))));

        when(mails.sendTest(eq(2026), eq("en"), anyString(), anyString()))
                .thenThrow(new YearReviewMailService.RateLimitedException(42));
        mvc.perform(post("/api/year-review/2026/test-mail?lang=en").session(globalAdmin()))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "42"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.retry_after_seconds").value(42));

        org.mockito.Mockito.reset(mails);
        when(mails.sendTest(eq(2026), anyString(), anyString(), anyString()))
                .thenThrow(new GlobalExceptionHandler.CodedConflictException("NO_EMAIL", "adres yok"));
        mvc.perform(post("/api/year-review/2026/test-mail").session(globalAdmin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NO_EMAIL"));

        mvc.perform(post("/api/year-review/2019/test-mail").session(globalAdmin()))
                .andExpect(status().isNotFound());
    }
}
