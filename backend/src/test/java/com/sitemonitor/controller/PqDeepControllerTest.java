package com.sitemonitor.controller;

import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.crypto.PqDeepFacts;
import com.sitemonitor.service.crypto.PqDeepMeasureJob;
import com.sitemonitor.service.crypto.PqGroupMatrix;
import com.sitemonitor.service.crypto.PqcReadiness;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Elle derin PQ ölçümü ucu (2026-12-25, paket K-A): okuma kapısı (görülemeyen kayıt 404 + güvenlik olayı),
 * {@code diagnostics.run} + takımı işletebilme (403), yüklenen sertifikada 409, dakikalık sınır (429), düğüm seçeneği
 * ölçüme aynen geçer, sonuç yalnız {@code latest_checks} satırı varken yazılır, denetim {@code CERT_PQ_DEEP_MEASURE}.
 */
@WebMvcTest(PqDeepController.class)
class PqDeepControllerTest {

    @Autowired MockMvc mvc;

    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    @MockitoBean CertificateInventoryRepository inventoryRepo;
    @MockitoBean LatestCheckRepository latestCheckRepo;
    @MockitoBean PqDeepMeasureJob deepJob;
    @MockitoBean PermissionService permissionService;
    @MockitoBean AuditService auditService;

    private static PqDeepMeasureJob.Measured measured() {
        Map<String, String> groups = new LinkedHashMap<>();
        groups.put(PqGroupMatrix.G_X25519MLKEM768, PqGroupMatrix.YES);
        PqGroupMatrix.Result g = new PqGroupMatrix.Result(PqGroupMatrix.ST_OK, groups, PqGroupMatrix.NO, Boolean.FALSE);
        PqDeepFacts.Nodes n = new PqDeepFacts.Nodes(PqDeepFacts.N_OK, 2, List.of(
                new PqDeepFacts.Node("10.0.0.1", true, "HYBRID", "X25519MLKEM768", "ok", PqcReadiness.READY),
                new PqDeepFacts.Node("10.0.0.2", true, "HYBRID", "X25519MLKEM768", "ok", PqcReadiness.READY)));
        return new PqDeepMeasureJob.Measured(g, n,
                java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
    }

    @BeforeEach
    void defaults() {
        when(permissionService.allows(any(HttpSession.class), eq("diagnostics.run"), eq("execute"))).thenReturn(true);
        when(inventoryRepo.findByDomain("a.example.com")).thenReturn(Optional.of(inv("a.example.com", 5L, false)));
        when(inventoryRepo.findByDomain("up.example.com")).thenReturn(Optional.of(inv("up.example.com", 5L, true)));
        when(inventoryRepo.findByDomain("missing.example.com")).thenReturn(Optional.empty());
        when(latestCheckRepo.findById(anyString())).thenReturn(Optional.empty());
        when(deepJob.measure(any(), anyBoolean())).thenReturn(measured());
        when(deepJob.deepOf(anyString(), any())).thenReturn(PqDeepFacts.deep(null, null, null, java.time.Instant.now()));
    }

    private static CertificateInventory inv(String domain, Long team, boolean manual) {
        CertificateInventory i = new CertificateInventory();
        i.setId(Math.abs((long) domain.hashCode()));
        i.setDomain(domain);
        i.setTeamId(team);
        i.setActive(true);
        if (manual) i.setCertSource(CertificateInventory.SOURCE_MANUAL);
        return i;
    }

    private static MockHttpSession session(String role, Long teamId, Long userId) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "user" + userId);
        s.setAttribute("userId", userId);
        s.setAttribute("systemRole", role);
        if (teamId != null) {
            s.setAttribute("teamId", teamId);
            s.setAttribute("viewTeamIds", List.of(teamId));
            s.setAttribute("memberTeamIds", List.of(teamId));
        }
        return s;
    }

    @Test
    @DisplayName("İzin yoksa 403, ölçüm başlamaz")
    void needsPermission() throws Exception {
        when(permissionService.allows(any(HttpSession.class), eq("diagnostics.run"), eq("execute"))).thenReturn(false);
        mvc.perform(post("/api/certificates/a.example.com/pq-deep").session(session("USER", 5L, 1L)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error", containsString("diagnostics.run")));
        verify(deepJob, never()).measure(any(), anyBoolean());
    }

    @Test
    @DisplayName("Başka takımın kaydı → 404 + güvenlik olayı; olmayan kayıt → 404")
    void otherTeamIsNotFound() throws Exception {
        mvc.perform(post("/api/certificates/a.example.com/pq-deep").session(session("USER", 2L, 2L)))
                .andExpect(status().isNotFound());
        verify(auditService).recordSecurityEvent(eq("CERT_HEALTH_DENIED"), any(), any(), eq("CERTIFICATE"),
                eq("a.example.com"), anyString());
        mvc.perform(post("/api/certificates/missing.example.com/pq-deep").session(session("ADMIN", null, 3L)))
                .andExpect(status().isNotFound());
        verify(deepJob, never()).measure(any(), anyBoolean());
    }

    @Test
    @DisplayName("Yüklenen sertifika → 409 MANUAL_CERT")
    void manualConflict() throws Exception {
        mvc.perform(post("/api/certificates/up.example.com/pq-deep").session(session("ADMIN", null, 4L)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MANUAL_CERT"));
        verify(deepJob, never()).measure(any(), anyBoolean());
    }

    @Test
    @DisplayName("Kontrol satırı yoksa ölçer ama yazmaz (stored=false); ?nodes=false ölçüme geçer; denetim yazılır")
    void measureWithoutRowIsNotStored() throws Exception {
        mvc.perform(post("/api/certificates/a.example.com/pq-deep?nodes=false").session(session("ADMIN", null, 5L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stored").value(false))
                .andExpect(jsonPath("$.data.pq_groups.status").value("ok"))
                .andExpect(jsonPath("$.data.pq_nodes.ready").value(2));
        verify(deepJob).measure(any(), eq(false));
        verify(deepJob, never()).store(anyString(), any());
        verify(auditService).recordAction(eq("CERT_PQ_DEEP_MEASURE"), any(HttpSession.class), eq("CERTIFICATE"),
                eq("a.example.com"), anyString(), isNull());
    }

    @Test
    @DisplayName("Kontrol satırı varsa sonuç yazılır (stored=true) ve değişen ölçüm liste önbelleğini boşaltır")
    void measureWithRowIsStored() throws Exception {
        when(inventoryRepo.findByDomain("st.example.com")).thenReturn(Optional.of(inv("st.example.com", 5L, false)));
        LatestCheck lc = new LatestCheck();
        lc.setDomain("st.example.com");
        when(latestCheckRepo.findById("st.example.com")).thenReturn(Optional.of(lc));
        mvc.perform(post("/api/certificates/st.example.com/pq-deep").session(session("USER", 5L, 6L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stored").value(true));
        verify(deepJob).measure(any(), eq(true));
        verify(deepJob).store(eq("st.example.com"), any());
        verify(deepJob).evictLatestList();
    }

    @Test
    @DisplayName("Aynı alan adında dakikada 4. istek → 429 (İngilizce ileti)")
    void rateLimited() throws Exception {
        when(inventoryRepo.findByDomain("rl.example.com")).thenReturn(Optional.of(inv("rl.example.com", 5L, false)));
        for (long u = 10; u < 13; u++) {
            mvc.perform(post("/api/certificates/rl.example.com/pq-deep").session(session("ADMIN", null, u)))
                    .andExpect(status().isOk());
        }
        mvc.perform(post("/api/certificates/rl.example.com/pq-deep").session(session("ADMIN", null, 13L))
                        .header("X-Lang", "en"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.error", containsString("per minute")));
    }
}
