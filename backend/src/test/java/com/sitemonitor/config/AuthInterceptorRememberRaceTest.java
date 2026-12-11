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
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

import jakarta.servlet.http.HttpSession;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Hatırlanan giriş yarışı (2026-12-11): oturum düşmüşken eşzamanlı istekler aynı hatırlama çereziyle ayrı oturumlar kurar;
 * tek-oturum kaydında son yazanın kimliği, tarayıcıda son gelen yanıtın çerezi kalır. Aynı geçerli çerezle kurulmuş kardeş
 * oturum sahiplenilir; diğer her durumda süpersede (401 + çerez silinir) aynen kalır.
 */
@ExtendWith(MockitoExtension.class)
class AuthInterceptorRememberRaceTest {

    @Mock RememberMeService rememberMeService;
    @Mock UserService userService;
    @Mock AuthController authController;
    @Mock AuditService auditService;
    @InjectMocks AuthInterceptor interceptor;

    private static MockHttpServletRequest siblingRequest(String rememberHash, String cookieToken) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRequestURI("/api/certificates");
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", true);
        s.setAttribute("username", "ALICE");
        if (rememberHash != null) s.setAttribute(AuthInterceptor.ATTR_REMEMBER_HASH, rememberHash);
        req.setSession(s);
        req.setAttribute("testSession", s);
        if (cookieToken != null) req.setCookies(new Cookie(RememberMeService.COOKIE_NAME, cookieToken));
        return req;
    }

    private static void assertSuperseded(MockHttpServletRequest req, MockHttpServletResponse res, boolean allowed)
            throws Exception {
        assertThat(allowed).isFalse();
        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(res.getContentAsString()).contains("Session superseded");
        assertThat(((MockHttpSession) req.getAttribute("testSession")).isInvalid()).isTrue();
        assertThat(res.getCookie(RememberMeService.COOKIE_NAME).getMaxAge()).isZero();
    }

    @Test
    @DisplayName("aynı geçerli çerezle kurulan kardeş oturum sahiplenilir: 401 yok, oturum açık, çerez silinmez")
    void siblingSessionOfSameCookieIsAdopted() throws Exception {
        MockHttpServletRequest req = siblingRequest("H", "tok");
        HttpSession session = req.getSession(false);
        MockHttpServletResponse res = new MockHttpServletResponse();
        when(userService.isSessionSuperseded("ALICE", session.getId())).thenReturn(true);
        when(rememberMeService.hashOf("tok")).thenReturn("H");
        when(rememberMeService.isValidFor("tok", "ALICE")).thenReturn(true);
        when(userService.adoptRememberedSession("ALICE", session.getId())).thenReturn(true);

        boolean allowed = interceptor.preHandle(req, res, new Object());

        assertThat(allowed).isTrue();
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(((MockHttpSession) session).isInvalid()).isFalse();
        assertThat(res.getCookie(RememberMeService.COOKIE_NAME)).isNull();
        verify(rememberMeService, never()).invalidateAllForUser(anyString());
    }

    @Test
    @DisplayName("parolayla açılmış oturum (çerez özeti yok) → bugünkü süpersede")
    void passwordSessionIsStillSuperseded() throws Exception {
        MockHttpServletRequest req = siblingRequest(null, "tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        when(userService.isSessionSuperseded(eq("ALICE"), any())).thenReturn(true);

        boolean allowed = interceptor.preHandle(req, res, new Object());

        assertSuperseded(req, res, allowed);
        verify(userService, never()).adoptRememberedSession(any(), any());
    }

    @Test
    @DisplayName("istekteki çerez oturumu kuran çerez değil (yeniden giriş yeni belirteç verdi) → süpersede")
    void differentCookieIsSuperseded() throws Exception {
        MockHttpServletRequest req = siblingRequest("H-old", "tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        when(userService.isSessionSuperseded(eq("ALICE"), any())).thenReturn(true);
        when(rememberMeService.hashOf("tok")).thenReturn("H-new");

        boolean allowed = interceptor.preHandle(req, res, new Object());

        assertSuperseded(req, res, allowed);
        verify(userService, never()).adoptRememberedSession(any(), any());
    }

    @Test
    @DisplayName("çerez yok → süpersede")
    void noCookieIsSuperseded() throws Exception {
        MockHttpServletRequest req = siblingRequest("H", null);
        MockHttpServletResponse res = new MockHttpServletResponse();
        when(userService.isSessionSuperseded(eq("ALICE"), any())).thenReturn(true);

        boolean allowed = interceptor.preHandle(req, res, new Object());

        assertSuperseded(req, res, allowed);
        verify(userService, never()).adoptRememberedSession(any(), any());
    }

    @Test
    @DisplayName("belirteç artık geçerli değil (başka yerde giriş / çıkış / yönetici sonlandırdı) → süpersede")
    void revokedTokenIsSuperseded() throws Exception {
        MockHttpServletRequest req = siblingRequest("H", "tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        when(userService.isSessionSuperseded(eq("ALICE"), any())).thenReturn(true);
        when(rememberMeService.hashOf("tok")).thenReturn("H");
        when(rememberMeService.isValidFor("tok", "ALICE")).thenReturn(false);

        boolean allowed = interceptor.preHandle(req, res, new Object());

        assertSuperseded(req, res, allowed);
        verify(userService, never()).adoptRememberedSession(any(), any());
    }

    @Test
    @DisplayName("kayıt kesim işareti taşıyor (sahiplenme 0 satır) → süpersede")
    void terminatedMarkerIsNotOverwritten() throws Exception {
        MockHttpServletRequest req = siblingRequest("H", "tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        when(userService.isSessionSuperseded(eq("ALICE"), any())).thenReturn(true);
        when(rememberMeService.hashOf("tok")).thenReturn("H");
        when(rememberMeService.isValidFor("tok", "ALICE")).thenReturn(true);
        when(userService.adoptRememberedSession(eq("ALICE"), any())).thenReturn(false);

        boolean allowed = interceptor.preHandle(req, res, new Object());

        assertSuperseded(req, res, allowed);
    }

    @Test
    @DisplayName("sahiplenme sırasında hata → kuşkuda süpersede (500 değil)")
    void adoptErrorFallsBackToSuperseded() throws Exception {
        MockHttpServletRequest req = siblingRequest("H", "tok");
        MockHttpServletResponse res = new MockHttpServletResponse();
        when(userService.isSessionSuperseded(eq("ALICE"), any())).thenReturn(true);
        when(rememberMeService.hashOf("tok")).thenReturn("H");
        when(rememberMeService.isValidFor("tok", "ALICE")).thenThrow(new RuntimeException("db down"));

        boolean allowed = interceptor.preHandle(req, res, new Object());

        assertSuperseded(req, res, allowed);
    }

    @Test
    @DisplayName("çerezle kurulan oturum, kurduğu çerezin ÖZETİNİ taşır (ham değeri değil)")
    void restoredSessionCarriesCookieHash() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRequestURI("/api/certificates");
        req.setCookies(new Cookie(RememberMeService.COOKIE_NAME, "tok"));
        MockHttpServletResponse res = new MockHttpServletResponse();
        AppUser u = new AppUser();
        u.setUsername("alice");
        u.setActive(true);
        when(rememberMeService.validate(eq("tok"), any())).thenReturn(Optional.of("alice"));
        when(rememberMeService.hashOf("tok")).thenReturn("H");
        when(userService.findByUsername("alice")).thenReturn(Optional.of(u));
        when(userService.checkLockout("alice")).thenReturn(new UserService.LockoutStatus(false, 0));

        assertThat(interceptor.preHandle(req, res, new Object())).isTrue();

        ArgumentCaptor<HttpSession> cap = ArgumentCaptor.forClass(HttpSession.class);
        verify(authController).populateSession(cap.capture(), any());
        assertThat(cap.getValue().getAttribute(AuthInterceptor.ATTR_REMEMBER_HASH)).isEqualTo("H");
    }
}
