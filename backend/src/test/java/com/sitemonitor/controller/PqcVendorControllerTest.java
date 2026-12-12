package com.sitemonitor.controller;

import com.sitemonitor.service.*;
import com.sitemonitor.service.crypto.PqcVendorService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kuantum tedarikçi takibi uçları (paket G2) — kapsam matrisi: USER (üye), TEAM_ADMIN, kapsamlı yönetici, AUDIT, erişim
 * paylaşımı (VIEW / EDIT) ve 7/24 operatörü. Okuma = Tüm Sertifikalar kapsamı; yazma = kaydın KENDİ takım kapsamı
 * (paylaşım ve 7/24 yazmayı açmaz); görünmeyen kayıt 404, görünür ama yazılamaz 403; denetimde değerler yok.
 */
@WebMvcTest(PqcVendorController.class)
class PqcVendorControllerTest {

    @Autowired MockMvc mvc;
    @MockitoBean PqcVendorService vendors;
    @MockitoBean InventoryVisibility inventoryVisibility;
    @MockitoBean PermissionService permissionService;
    @MockitoBean AuditService auditService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean HttpMetricsService httpMetricsService;
    @MockitoBean AuthController authController;

    @BeforeEach
    void setUp() {
        doThrow(new SecurityException("no perm")).when(permissionService)
                .require(argThat((HttpSession s) -> s != null && s.getAttribute("perm") == null), anyString(), anyString());
        doThrow(new SecurityException("no edit")).when(permissionService)
                .require(argThat((HttpSession s) -> s != null && "view".equals(s.getAttribute("perm"))), eq("inventory.crud"), eq("edit"));
        when(permissionService.allows(argThat((HttpSession s) -> s != null && "edit".equals(s.getAttribute("perm"))),
                eq("inventory.crud"), eq("edit"))).thenReturn(true);
        when(vendors.list(any())).thenAnswer(inv -> listData());
        when(vendors.ref(41L)).thenReturn(new PqcVendorService.InventoryRef(41L, "odeme.example.com", 4L, true, true));
        when(vendors.ref(99L)).thenReturn(new PqcVendorService.InventoryRef(99L, "tedarik.example.com", 9L, true, true));
        Map<String, Object> req = new LinkedHashMap<>(Map.of("id", 1L, "inventory_id", 41L, "status", "CONTACTED",
                "vendor_name", "Gizli Tedarikçi A.Ş.", "version", 1L));
        when(vendors.save(any(), any(), any())).thenReturn(new PqcVendorService.Saved(req, true, List.of("status", "vendor_name")));
    }

    private static Map<String, Object> listData() {
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(new LinkedHashMap<>(Map.of("inventory_id", 41L, "team_id", 4L, "domain", "odeme.example.com")));
        items.add(new LinkedHashMap<>(Map.of("inventory_id", 99L, "team_id", 9L, "domain", "tedarik.example.com")));
        return new LinkedHashMap<>(Map.of("items", items, "statuses", PqcVendorService.STATUSES));
    }

    /** {@code view} = görüş kapsamı (null = genel), {@code member} üyelik, {@code manage} yönetim, paylaşım ve 7/24. */
    private MockHttpSession session(String role, List<Long> view, List<Long> member, List<Long> manage,
                                    List<Long> grantView, List<Long> grantEdit, boolean noc, String perm) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("displayName", "Ayşe Yılmaz");
        s.setAttribute("userId", 7L);
        s.setAttribute("systemRole", role);
        if (view != null) s.setAttribute("viewTeamIds", view);
        s.setAttribute("memberTeamIds", member == null ? List.of() : member);
        if (manage != null) s.setAttribute("manageTeamIds", manage);
        if (grantView != null) s.setAttribute(SessionScope.ATTR_GRANT_VIEW, grantView);
        if (grantEdit != null) s.setAttribute(SessionScope.ATTR_GRANT_EDIT, grantEdit);
        if (noc) s.setAttribute(SessionScope.ATTR_NOC_OPERATOR, Boolean.TRUE);
        if (perm != null) s.setAttribute("perm", perm);
        return s;
    }

    private MockHttpSession user(String perm) {
        return session("USER", List.of(4L), List.of(4L), List.of(), null, null, false, perm);
    }

    @Test
    @DisplayName("liste: izin yoksa 403; üye kendi takımını okur, satır can_edit kendi kapsamı; paylaşım okuma kapsamına girer ama yazmayı açmaz")
    void listScope() throws Exception {
        mvc.perform(get("/api/pqc/vendors").session(user(null))).andExpect(status().isForbidden());
        verifyNoInteractions(vendors);

        mvc.perform(get("/api/pqc/vendors").session(user("edit"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].can_edit").value(true))
                .andExpect(jsonPath("$.data.items[1].can_edit").value(false))
                .andExpect(jsonPath("$.data.scope").value("mine"))
                .andExpect(jsonPath("$.data.limits.note").value(PqcVendorService.NOTE_MAX));
        verify(vendors).list(eq(List.of(4L)));

        MockHttpSession grant = session("USER", List.of(4L), List.of(4L), List.of(), List.of(9L), List.of(9L), false, "edit");
        mvc.perform(get("/api/pqc/vendors").session(grant)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[1].can_edit").value(false));
        verify(vendors).list(eq(List.of(4L, 9L)));

        mvc.perform(get("/api/pqc/vendors").session(user("view"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.can_edit").value(false))
                .andExpect(jsonPath("$.data.items[0].can_edit").value(false));
    }

    @Test
    @DisplayName("liste: 7/24 operatörü ve AUDIT tüm takımları okur (null kapsam), yazamaz; scope=all yalnız görünürlük izniyle")
    void listWideReaders() throws Exception {
        MockHttpSession noc = session("USER", List.of(4L), List.of(4L), List.of(), null, null, true, "edit");
        mvc.perform(get("/api/pqc/vendors").session(noc)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[1].can_edit").value(false));
        MockHttpSession audit = session("AUDIT", null, List.of(), null, null, null, false, "view");
        mvc.perform(get("/api/pqc/vendors").session(audit)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].can_edit").value(false));
        verify(vendors, times(2)).list(isNull());

        when(inventoryVisibility.wantsAll(any(), eq("all"))).thenReturn(true);
        mvc.perform(get("/api/pqc/vendors?scope=all").session(user("edit"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scope").value("all"));
        verify(vendors, times(3)).list(isNull());
    }

    @Test
    @DisplayName("yazma: üye kendi kaydını yazar, denetimde yalnız durum + alan adları; okuma izni 403; olmayan / görünmeyen 404")
    void saveAsMember() throws Exception {
        String body = "{\"status\":\"CONTACTED\",\"vendor_name\":\"Gizli Tedarikçi A.Ş.\",\"version\":0}";
        mvc.perform(put("/api/pqc/vendors/41").contentType(MediaType.APPLICATION_JSON).content(body).session(user("view")))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/pqc/vendors/41").contentType(MediaType.APPLICATION_JSON).content(body).session(user("edit")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.fields[1]").value("vendor_name"))
                .andExpect(jsonPath("$.data.request.status").value("CONTACTED"));
        verify(vendors).save(argThat(r -> r.id() == 41L), argThat(b -> "CONTACTED".equals(b.get("status"))), eq("Ayşe Yılmaz"));
        verify(auditService).recordAction(eq("PQC_VENDOR_UPDATE"), any(HttpSession.class), eq("PQC_VENDOR_REQUEST"), eq("41"),
                argThat((String d) -> d.contains("\"status\":\"CONTACTED\"") && d.contains("vendor_name")
                        && d.contains("odeme.example.com") && !d.contains("Gizli")), isNull());

        when(vendors.ref(500L)).thenReturn(null);
        mvc.perform(put("/api/pqc/vendors/500").contentType(MediaType.APPLICATION_JSON).content(body).session(user("edit")))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PQC_NOT_FOUND"));
        mvc.perform(put("/api/pqc/vendors/99").contentType(MediaType.APPLICATION_JSON).content(body).session(user("edit")))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PQC_NOT_FOUND"));
        verify(vendors, never()).save(argThat(r -> r != null && r.id() == 99L), any(), any());
    }

    @Test
    @DisplayName("yazma: değişmeyen kayıt denetim yazmaz")
    void unchangedNoAudit() throws Exception {
        when(vendors.save(any(), any(), any())).thenReturn(new PqcVendorService.Saved(Map.of("status", "CONTACTED"), false, List.of()));
        mvc.perform(put("/api/pqc/vendors/41").contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"CONTACTED\"}")
                        .session(user("edit")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.changed").value(false));
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("yazma matrisi: paylaşım (VIEW / EDIT) ve 7/24 görür ama 403; AUDIT 403; TEAM_ADMIN ve kapsamlı yönetici kendi takımında yazar, dışında 404; genel yönetici yazar")
    void writeMatrix() throws Exception {
        String body = "{\"status\":\"PLANNED\"}";
        MockHttpSession grantView = session("USER", List.of(4L), List.of(4L), List.of(), List.of(9L), null, false, "edit");
        MockHttpSession grantEdit = session("USER", List.of(4L), List.of(4L), List.of(), List.of(9L), List.of(9L), false, "edit");
        MockHttpSession noc = session("USER", List.of(4L), List.of(4L), List.of(), null, null, true, "edit");
        MockHttpSession audit = session("AUDIT", null, List.of(), null, null, null, false, "edit");
        for (MockHttpSession s : List.of(grantView, grantEdit, noc, audit)) {
            mvc.perform(put("/api/pqc/vendors/99").contentType(MediaType.APPLICATION_JSON).content(body).session(s))
                    .andExpect(status().isForbidden());
        }
        verify(vendors, never()).save(any(), any(), any());

        MockHttpSession teamAdmin = session("TEAM_ADMIN", List.of(4L), List.of(), List.of(4L), null, null, false, "edit");
        mvc.perform(put("/api/pqc/vendors/41").contentType(MediaType.APPLICATION_JSON).content(body).session(teamAdmin))
                .andExpect(status().isOk());
        mvc.perform(put("/api/pqc/vendors/99").contentType(MediaType.APPLICATION_JSON).content(body).session(teamAdmin))
                .andExpect(status().isNotFound());

        MockHttpSession scoped = session("ADMIN", List.of(4L, 5L), List.of(), List.of(4L, 5L), null, null, false, "edit");
        mvc.perform(put("/api/pqc/vendors/41").contentType(MediaType.APPLICATION_JSON).content(body).session(scoped))
                .andExpect(status().isOk());
        mvc.perform(put("/api/pqc/vendors/99").contentType(MediaType.APPLICATION_JSON).content(body).session(scoped))
                .andExpect(status().isNotFound());

        MockHttpSession global = session("ADMIN", null, List.of(), null, null, null, false, "edit");
        mvc.perform(put("/api/pqc/vendors/99").contentType(MediaType.APPLICATION_JSON).content(body).session(global))
                .andExpect(status().isOk());
        verify(vendors, times(3)).save(any(), any(), any());
    }
}
