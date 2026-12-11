package com.sitemonitor.controller;

import com.sitemonitor.service.*;
import com.sitemonitor.service.crypto.PqcOverviewService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Kuantum geçişi analiz ucu (paket D): {@code inventory.list/view} kapısı, kapsam Tüm Sertifikalar tablosuyla aynı. */
@WebMvcTest(PqcController.class)
class PqcControllerTest {

    @Autowired MockMvc mvc;
    @MockitoBean PqcOverviewService overviewService;
    @MockitoBean PermissionService permissionService;
    @MockitoBean InventoryVisibility inventoryVisibility;
    @MockitoBean AuditService auditService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean HttpMetricsService httpMetricsService;
    @MockitoBean AuthController authController;

    @BeforeEach
    void setUp() {
        doThrow(new SecurityException("no perm")).when(permissionService)
                .require(argThat((HttpSession s) -> s != null && !"ok".equals(s.getAttribute("perm"))),
                        eq("inventory.list"), eq("view"));
        when(overviewService.overview(any(), anyBoolean())).thenReturn(Map.of("total", 4));
    }

    private MockHttpSession session(String role, List<Long> viewTeamIds, boolean perm) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("systemRole", role);
        if (viewTeamIds != null) s.setAttribute("viewTeamIds", viewTeamIds);
        if (perm) s.setAttribute("perm", "ok");
        return s;
    }

    @Test
    @DisplayName("oturumsuz → 401; inventory.list yok → 403, servis çağrılmaz")
    void gates() throws Exception {
        mvc.perform(get("/api/pqc/overview")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/pqc/overview").session(session("USER", List.of(4L), false))).andExpect(status().isForbidden());
        verifyNoInteractions(overviewService);
    }

    @Test
    @DisplayName("kapsam: varsayılan mine → izleme kapsamı; scope=all + görünürlük açık → null; fresh geçer")
    void scope() throws Exception {
        mvc.perform(get("/api/pqc/overview").session(session("USER", List.of(7L, 9L), true)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(4))
                .andExpect(jsonPath("$.data.scope").value("mine"))
                .andExpect(jsonPath("$.data.visible_to_all").value(false));
        verify(overviewService).overview(eq(List.of(7L, 9L)), eq(false));
        when(inventoryVisibility.enabledFor(any())).thenReturn(true);

        when(inventoryVisibility.wantsAll(any(), eq("all"))).thenReturn(true);
        mvc.perform(get("/api/pqc/overview?scope=all&fresh=1").session(session("USER", List.of(7L), true)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.scope").value("all"))
                .andExpect(jsonPath("$.data.visible_to_all").value(true));
        verify(overviewService).overview(isNull(), eq(true));

        when(inventoryVisibility.wantsAll(any(), eq("all"))).thenReturn(false);
        mvc.perform(get("/api/pqc/overview?scope=all").session(session("USER", List.of(5L), true)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.scope").value("mine"));
        verify(overviewService).overview(eq(List.of(5L)), eq(false));
    }
}
