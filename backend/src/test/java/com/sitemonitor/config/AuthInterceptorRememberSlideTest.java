package com.sitemonitor.config;

import com.sitemonitor.controller.AuthController;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Sürgülü hatırlama (2026-12-11, kullanıcı kararı "her kullanımda 7 gün uzasın"): çerezle dönen giriş ve çerez taşıyan canlı
 * oturum belirtecin bitişini ilerletir ve çerezi yeni Max-Age ile yeniden yazar; canlı oturumda en çok saatte bir.
 */
@ExtendWith(MockitoExtension.class)
class AuthInterceptorRememberSlideTest {

    @Mock RememberMeService rememberMeService;
    @Mock UserService userService;
    @Mock AuthController authController;
    @Mock AuditService auditService;
    @InjectMocks AuthInterceptor interceptor;

    private static MockHttpServletRequest liveRequest(MockHttpSession s, String cookieToken) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRequestURI("/api/certificates");
        s.setAttribute("authenticated", true);
        s.setAttribute("username", "ALICE");
        req.setSession(s);
        if (cookieToken != null) req.setCookies(new Cookie(RememberMeService.COOKIE_NAME, cookieToken));
        return req;
    }

    private static List<String> setCookies(MockHttpServletResponse res) {
        return res.getHeaders(HttpHeaders.SET_COOKIE);
    }

    @Test
    @DisplayName("canlı oturum + çerez: belirteç uzar, çerez yeni Max-Age ile yazılır, deneme anı oturuma düşer")
    void liveSessionSlides() throws Exception {
        MockHttpSession s = new MockHttpSession();
        MockHttpServletRequest req = liveRequest(s, "tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        when(rememberMeService.slide("tok", "ALICE")).thenReturn(OptionalLong.of(604800));

        assertThat(interceptor.preHandle(req, res, new Object())).isTrue();

        assertThat(setCookies(res)).anySatisfy(c -> assertThat(c)
                .startsWith(RememberMeService.COOKIE_NAME + "=tok").contains("Max-Age=604800")
                .contains("SameSite=Strict").contains("HttpOnly"));
        assertThat(s.getAttribute(AuthInterceptor.ATTR_REMEMBER_SLID_AT)).isInstanceOf(Long.class);
    }

    @Test
    @DisplayName("canlı oturumda son uzatmadan bu yana bir saat geçmediyse veritabanına gidilmez")
    void liveSessionThrottled() throws Exception {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute(AuthInterceptor.ATTR_REMEMBER_SLID_AT, System.currentTimeMillis() - 60_000L);
        MockHttpServletRequest req = liveRequest(s, "tok");
        MockHttpServletResponse res = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(req, res, new Object())).isTrue();

        verify(rememberMeService, never()).slide(anyString(), anyString());
        assertThat(setCookies(res)).isEmpty();
    }

    @Test
    @DisplayName("bir saati geçen son uzatma: yeniden denenir")
    void liveSessionSlidesAgainAfterInterval() throws Exception {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute(AuthInterceptor.ATTR_REMEMBER_SLID_AT,
                System.currentTimeMillis() - AuthInterceptor.REMEMBER_SLIDE_INTERVAL_MS - 1);
        MockHttpServletRequest req = liveRequest(s, "tok");
        when(rememberMeService.slide("tok", "ALICE")).thenReturn(OptionalLong.empty());

        assertThat(interceptor.preHandle(req, new MockHttpServletResponse(), new Object())).isTrue();

        verify(rememberMeService).slide("tok", "ALICE");
    }

    @Test
    @DisplayName("çerezsiz canlı oturum (beni hatırla seçilmemiş): uzatma da çerez de yok")
    void liveSessionWithoutCookie() throws Exception {
        MockHttpSession s = new MockHttpSession();
        MockHttpServletRequest req = liveRequest(s, null);
        MockHttpServletResponse res = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(req, res, new Object())).isTrue();

        verify(rememberMeService, never()).slide(any(), any());
        assertThat(setCookies(res)).isEmpty();
        assertThat(s.getAttribute(AuthInterceptor.ATTR_REMEMBER_SLID_AT)).isNull();
    }

    @Test
    @DisplayName("uzatılamadı (tavan, başkasının belirteci) → çerez yazılmaz; uzatma hatası isteği düşürmez")
    void noExtensionNoCookieAndErrorsSwallowed() throws Exception {
        MockHttpSession s = new MockHttpSession();
        MockHttpServletRequest req = liveRequest(s, "tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        when(rememberMeService.slide("tok", "ALICE")).thenReturn(OptionalLong.empty());

        assertThat(interceptor.preHandle(req, res, new Object())).isTrue();
        assertThat(setCookies(res)).isEmpty();

        MockHttpSession s2 = new MockHttpSession();
        MockHttpServletRequest req2 = liveRequest(s2, "tok");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        when(rememberMeService.slide("tok", "ALICE")).thenThrow(new RuntimeException("db down"));
        assertThat(interceptor.preHandle(req2, res2, new Object())).isTrue();
        assertThat(res2.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("çerezle geri dönen giriş: oturum kurulur, belirteç uzar, çerez yeniden yazılır")
    void restoreSlides() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRequestURI("/api/certificates");
        req.setCookies(new Cookie(RememberMeService.COOKIE_NAME, "tok"));
        MockHttpServletResponse res = new MockHttpServletResponse();
        AppUser u = new AppUser();
        u.setUsername("alice");
        u.setActive(true);
        when(rememberMeService.validate(eq("tok"), any())).thenReturn(Optional.of("alice"));
        when(userService.findByUsername("alice")).thenReturn(Optional.of(u));
        when(userService.checkLockout("alice")).thenReturn(new UserService.LockoutStatus(false, 0));
        when(rememberMeService.slide("tok", "alice")).thenReturn(OptionalLong.of(604800));

        assertThat(interceptor.preHandle(req, res, new Object())).isTrue();

        assertThat(setCookies(res)).anySatisfy(c -> assertThat(c).contains("Max-Age=604800"));
        assertThat(req.getSession(false).getAttribute(AuthInterceptor.ATTR_REMEMBER_SLID_AT)).isNotNull();
    }

    @Test
    @DisplayName("prod kapısı 2026-12-24: çerezle geri dönüşte istekteki kimliksiz oturumun kimliği değişir — eski (yerleştirilmiş) kimlik kimlik doğrulanmış oturuma dönüşmez")
    void restoreChangesExistingAnonymousSessionId() throws Exception {
        MockHttpSession planted = new MockHttpSession();
        String plantedId = planted.getId();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRequestURI("/api/certificates");
        req.setSession(planted);
        req.setCookies(new Cookie(RememberMeService.COOKIE_NAME, "tok"));
        AppUser u = new AppUser();
        u.setUsername("alice");
        u.setActive(true);
        when(rememberMeService.validate(eq("tok"), any())).thenReturn(Optional.of("alice"));
        when(userService.findByUsername("alice")).thenReturn(Optional.of(u));
        when(userService.checkLockout("alice")).thenReturn(new UserService.LockoutStatus(false, 0));
        when(rememberMeService.slide("tok", "alice")).thenReturn(OptionalLong.empty());

        assertThat(interceptor.preHandle(req, new MockHttpServletResponse(), new Object())).isTrue();

        String authId = req.getSession(false).getId();
        assertThat(authId).isNotEqualTo(plantedId);
        verify(userService).recordSuccessfulLogin(eq("alice"), eq(authId), any(), eq(UserService.LoginMethod.REMEMBER_ME));
        verify(userService, never()).recordSuccessfulLogin(any(), eq(plantedId), any(), any());
    }

    @Test
    @DisplayName("pasif hesabın çerezi: uzatılmaz, belirteçler silinir")
    void inactiveCookieNeverSlides() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRequestURI("/api/certificates");
        req.setCookies(new Cookie(RememberMeService.COOKIE_NAME, "tok"));
        AppUser u = new AppUser();
        u.setUsername("alice");
        u.setActive(false);
        when(rememberMeService.validate(eq("tok"), any())).thenReturn(Optional.of("alice"));
        when(userService.findByUsername("alice")).thenReturn(Optional.of(u));

        assertThat(interceptor.preHandle(req, new MockHttpServletResponse(), new Object())).isFalse();

        verify(rememberMeService, never()).slide(any(), any());
        verify(rememberMeService).invalidateAllForUser("alice");
    }
}
