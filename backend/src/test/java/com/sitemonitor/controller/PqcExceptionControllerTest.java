package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.service.*;
import com.sitemonitor.service.crypto.PqcExceptionService;
import com.sitemonitor.service.crypto.PqcOverviewService;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kuantum kabul edilmiş risk kaydı uçları (paket K-D) — kapsam matrisi: USER (üye), kapsamlı yönetici, AUDIT, erişim
 * paylaşımı (VIEW / EDIT) ve 7/24 operatörü. Okuma = Kuantum sayfası kapsamı; yazma = kaydın KENDİ takım kapsamı
 * (paylaşım ve 7/24 yazmayı açmaz); görünmeyen kayıt 404, görünür ama yazılamaz 403; denetimde gerekçe metni yok.
 */
@WebMvcTest(PqcExceptionController.class)
class PqcExceptionControllerTest {

    @Autowired MockMvc mvc;
    @MockitoBean PqcExceptionService exceptions;
    @MockitoBean PqcOverviewService overviewService;
    @MockitoBean InventoryVisibility inventoryVisibility;
    @MockitoBean PermissionService permissionService;
    @MockitoBean AuditService auditService;
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean HttpMetricsService httpMetricsService;
    @MockitoBean AuthController authController;

    static final PqcExceptionService.InventoryRef OWN = new PqcExceptionService.InventoryRef(41L, "odeme.example.com", 4L, true);
    static final PqcExceptionService.InventoryRef OTHER = new PqcExceptionService.InventoryRef(99L, "tedarik.example.com", 9L, true);

    @BeforeEach
    void setUp() {
        doThrow(new SecurityException("no perm")).when(permissionService)
                .require(argThat((HttpSession s) -> s != null && s.getAttribute("perm") == null), anyString(), anyString());
        doThrow(new SecurityException("no edit")).when(permissionService)
                .require(argThat((HttpSession s) -> s != null && "view".equals(s.getAttribute("perm"))), eq("inventory.crud"), eq("edit"));
        when(permissionService.allows(argThat((HttpSession s) -> s != null && "edit".equals(s.getAttribute("perm"))),
                eq("inventory.crud"), eq("edit"))).thenReturn(true);
        when(exceptions.list(any())).thenAnswer(inv -> listData());
        // Mockito boş Map döner; "istisna yok" = null
        when(exceptions.get(anyLong())).thenReturn(null);
        when(exceptions.delete(any(), anyLong())).thenReturn(null);
        when(exceptions.ref(41L)).thenReturn(OWN);
        when(exceptions.ref(99L)).thenReturn(OTHER);
        when(exceptions.refByDomain("odeme.example.com")).thenReturn(OWN);
        when(exceptions.refByDomain("tedarik.example.com")).thenReturn(OTHER);
        Map<String, Object> row = new LinkedHashMap<>(Map.of("id", 1L, "inventory_id", 41L, "end_date", "2027-06-30",
                "reason", "Gizli gerekçe metni", "version", 1L));
        when(exceptions.save(any(), any(), any(), any()))
                .thenReturn(new PqcExceptionService.Saved(row, true, List.of("reason", "owner_user_id", "end_date"), true));
    }

    private static Map<String, Object> listData() {
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(new LinkedHashMap<>(Map.of("inventory_id", 41L, "team_id", 4L, "domain", "odeme.example.com",
                "expired", true, "end_date", "2026-12-01")));
        items.add(new LinkedHashMap<>(Map.of("inventory_id", 99L, "team_id", 9L, "domain", "tedarik.example.com",
                "expired", false, "end_date", "2027-06-30")));
        return new LinkedHashMap<>(Map.of("items", items, "counts", Map.of("total", 2, "expired", 1)));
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

    private static final String CREATE_OWN = "{\"domain\":\"odeme.example.com\",\"reason\":\"Tedarikçi Mart'ta değiştirecek\","
            + "\"owner_user_id\":5,\"end_date\":\"2027-06-30\"}";
    private static final String CREATE_OTHER = CREATE_OWN.replace("odeme.example.com", "tedarik.example.com");

    @Test
    @DisplayName("liste: izin yoksa 403; üye kendi takımını okur, satır can_edit kendi kapsamı; bitmiş istisna listede kalır")
    void listScope() throws Exception {
        mvc.perform(get("/api/pqc/exceptions").session(user(null))).andExpect(status().isForbidden());
        verifyNoInteractions(exceptions);

        mvc.perform(get("/api/pqc/exceptions").session(user("edit"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].can_edit").value(true))
                .andExpect(jsonPath("$.data.items[0].expired").value(true))
                .andExpect(jsonPath("$.data.items[1].can_edit").value(false))
                .andExpect(jsonPath("$.data.scope").value("mine"))
                .andExpect(jsonPath("$.data.can_edit").value(true));
        verify(exceptions).list(eq(List.of(4L)));

        MockHttpSession grant = session("USER", List.of(4L), List.of(4L), List.of(), List.of(9L), List.of(9L), false, "edit");
        mvc.perform(get("/api/pqc/exceptions").session(grant)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[1].can_edit").value(false));
        verify(exceptions).list(argThat((List<Long> l) -> l != null && l.size() == 2 && l.containsAll(List.of(4L, 9L))));

        mvc.perform(get("/api/pqc/exceptions").session(user("view"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.can_edit").value(false))
                .andExpect(jsonPath("$.data.items[0].can_edit").value(false));
    }

    @Test
    @DisplayName("liste: 7/24 operatörü ve AUDIT tüm takımları okur, yazamaz; scope=all yalnız görünürlük izniyle")
    void listWideReaders() throws Exception {
        MockHttpSession noc = session("USER", List.of(4L), List.of(4L), List.of(), null, null, true, "edit");
        mvc.perform(get("/api/pqc/exceptions").session(noc)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[1].can_edit").value(false));
        MockHttpSession audit = session("AUDIT", null, List.of(), null, null, null, false, "view");
        mvc.perform(get("/api/pqc/exceptions").session(audit)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].can_edit").value(false));
        verify(exceptions, times(2)).list(isNull());

        when(inventoryVisibility.wantsAll(any(), eq("all"))).thenReturn(true);
        mvc.perform(get("/api/pqc/exceptions?scope=all").session(user("edit"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scope").value("all"));
        verify(exceptions, times(3)).list(isNull());
    }

    private static Map<String, Object> peopleRow(long inv, long team) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("inventory_id", inv);
        m.put("team_id", team);
        m.put("domain", inv + ".example.com");
        m.put("reason", "Gizli gerekçe metni");
        m.put("owner_user_id", 5L);
        m.put("owner_name", "Sorumlu Kişi");
        m.put("owner_active", true);
        m.put("owner_deleted", false);
        m.put("owner_assigned", true);
        m.put("created_by_name", "Yazan Kişi");
        m.put("updated_by_name", "Güncelleyen Kişi");
        m.put("end_date", "2027-06-30");
        return m;
    }

    @Test
    @DisplayName("liste (K-D inceleme #8): paylaşım ya da 7/24 ile okunan satırda sorumlu, gerekçe ve yazan adı gizli; kendi takımında açık")
    void listMasksPeopleForGrantAndNoc() throws Exception {
        when(exceptions.list(any())).thenAnswer(inv -> {
            List<Map<String, Object>> items = new ArrayList<>(List.of(peopleRow(41L, 4L), peopleRow(99L, 9L)));
            return new LinkedHashMap<>(Map.of("items", items, "counts", Map.of("total", 2)));
        });
        MockHttpSession grant = session("USER", List.of(4L), List.of(4L), List.of(), List.of(9L), null, false, "view");
        mvc.perform(get("/api/pqc/exceptions").session(grant)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].owner_name").value("Sorumlu Kişi"))
                .andExpect(jsonPath("$.data.items[0].reason").value("Gizli gerekçe metni"))
                .andExpect(jsonPath("$.data.items[0].people_hidden").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].people_hidden").value(true))
                .andExpect(jsonPath("$.data.items[1].owner_name").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].owner_user_id").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].owner_assigned").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].owner_assigned").value(true))
                .andExpect(jsonPath("$.data.items[1].reason").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].created_by_name").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].updated_by_name").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].end_date").value("2027-06-30"));
        MockHttpSession noc = session("USER", List.of(4L), List.of(4L), List.of(), null, null, true, "view");
        mvc.perform(get("/api/pqc/exceptions").session(noc)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].owner_name").value("Sorumlu Kişi"))
                .andExpect(jsonPath("$.data.items[1].people_hidden").value(true))
                .andExpect(jsonPath("$.data.items[1].reason").doesNotExist());
        MockHttpSession audit = session("AUDIT", null, List.of(), null, null, null, false, "view");
        mvc.perform(get("/api/pqc/exceptions").session(audit)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[1].owner_name").value("Sorumlu Kişi"))
                .andExpect(jsonPath("$.data.items[1].people_hidden").doesNotExist());
    }

    @Test
    @DisplayName("oluştur: üye kendi kaydını yazar (sürüm 0, sorumlu kimliği çözülür), denetimde gerekçe metni yok, özet temizlenir")
    void createAsMember() throws Exception {
        mvc.perform(post("/api/pqc/exceptions").contentType(MediaType.APPLICATION_JSON).content(CREATE_OWN).session(user("view")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/pqc/exceptions").contentType(MediaType.APPLICATION_JSON).content(CREATE_OWN).session(user("edit")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changed").value(true))
                .andExpect(jsonPath("$.data.exception.can_edit").value(true));
        verify(exceptions).save(eq(OWN), argThat(m -> Integer.valueOf(0).equals(m.get("version"))
                && m.containsKey("reason") && m.containsKey("end_date")), eq(5L), eq("Ayşe Yılmaz"));
        verify(overviewService).invalidate();
        verify(auditService).recordAction(eq("PQC_EXCEPTION_CREATE"), any(), eq("PQC_EXCEPTION"), eq("41"),
                argThat((String d) -> d.contains("odeme.example.com") && d.contains("2027-06-30") && !d.contains("Gizli gerekçe")),
                isNull());
    }

    @Test
    @DisplayName("oluştur: zaten varsa 409 PQC_EXCEPTION_EXISTS; görünmeyen kayıt 404; bilinmeyen alan adı 404")
    void createRefusals() throws Exception {
        when(exceptions.get(41L)).thenReturn(Map.of("version", 1L));
        mvc.perform(post("/api/pqc/exceptions").contentType(MediaType.APPLICATION_JSON).content(CREATE_OWN).session(user("edit")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PQC_EXCEPTION_EXISTS"))
                .andExpect(jsonPath("$.inventory_id").value(41));
        mvc.perform(post("/api/pqc/exceptions").contentType(MediaType.APPLICATION_JSON).content(CREATE_OTHER).session(user("edit")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PQC_NOT_FOUND"));
        mvc.perform(post("/api/pqc/exceptions").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"yok.example.com\"}").session(user("edit")))
                .andExpect(status().isNotFound());
        verify(exceptions, never()).save(any(), any(), any(), any());
    }

    @Test
    @DisplayName("erişim paylaşımı (EDIT dahil) ve 7/24 operatörü başka takımın kaydını GÖRÜR ama yazamaz: 403")
    void grantAndNocCannotWrite() throws Exception {
        MockHttpSession grantEdit = session("USER", List.of(4L), List.of(4L), List.of(), List.of(9L), List.of(9L), false, "edit");
        mvc.perform(post("/api/pqc/exceptions").contentType(MediaType.APPLICATION_JSON).content(CREATE_OTHER).session(grantEdit))
                .andExpect(status().isForbidden());
        MockHttpSession noc = session("USER", List.of(4L), List.of(4L), List.of(), null, null, true, "edit");
        mvc.perform(post("/api/pqc/exceptions").contentType(MediaType.APPLICATION_JSON).content(CREATE_OTHER).session(noc))
                .andExpect(status().isForbidden());
        when(exceptions.get(99L)).thenReturn(Map.of("version", 1L));
        mvc.perform(put("/api/pqc/exceptions/99").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"reason\":\"x\"}").session(grantEdit))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/pqc/exceptions/99?version=1").session(noc)).andExpect(status().isForbidden());
        verify(exceptions, never()).save(any(), any(), any(), any());
        verify(exceptions, never()).delete(any(), any());
        verify(auditService, never()).recordAction(anyString(), any(), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("kapsamlı yönetici yönettiği takımın kaydını yazar; AUDIT okuma izniyle yazamaz")
    void scopedAdminAndAudit() throws Exception {
        MockHttpSession admin = session("ADMIN", List.of(9L), List.of(), List.of(9L), null, null, false, "edit");
        mvc.perform(post("/api/pqc/exceptions").contentType(MediaType.APPLICATION_JSON).content(CREATE_OTHER).session(admin))
                .andExpect(status().isOk());
        MockHttpSession audit = session("AUDIT", null, List.of(), null, null, null, false, "view");
        mvc.perform(post("/api/pqc/exceptions").contentType(MediaType.APPLICATION_JSON).content(CREATE_OTHER).session(audit))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("güncelle: sürüm zorunlu (400), istisna yoksa 404, değişmeyen kayıt denetlenmez; bitmiş istisna güncellenebilir")
    void update() throws Exception {
        mvc.perform(put("/api/pqc/exceptions/41").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"end_date\":\"2027-09-30\"}").session(user("edit")))
                .andExpect(status().isNotFound());
        when(exceptions.get(41L)).thenReturn(Map.of("version", 3L, "expired", true));
        mvc.perform(put("/api/pqc/exceptions/41").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"end_date\":\"2027-09-30\"}").session(user("edit")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("version"));

        when(exceptions.save(any(), any(), any(), any())).thenReturn(new PqcExceptionService.Saved(
                Map.of("inventory_id", 41L, "end_date", "2027-09-30", "version", 4L), true, List.of("end_date"), false));
        mvc.perform(put("/api/pqc/exceptions/41").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":3,\"end_date\":\"2027-09-30\",\"ignored\":1}").session(user("edit")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fields[0]").value("end_date"));
        verify(exceptions).save(eq(OWN), argThat(m -> m.size() == 2 && Integer.valueOf(3).equals(m.get("version"))
                && "2027-09-30".equals(m.get("end_date"))), isNull(), any());
        verify(auditService).recordAction(eq("PQC_EXCEPTION_UPDATE"), any(), eq("PQC_EXCEPTION"), eq("41"),
                argThat((String d) -> d.contains("end_date")), isNull());

        clearInvocations(auditService, overviewService);
        when(exceptions.save(any(), any(), any(), any())).thenReturn(new PqcExceptionService.Saved(
                Map.of("inventory_id", 41L, "version", 4L), false, List.of(), false));
        mvc.perform(put("/api/pqc/exceptions/41").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":4,\"end_date\":\"2027-09-30\"}").session(user("edit")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changed").value(false));
        verify(auditService, never()).recordAction(anyString(), any(), anyString(), anyString(), anyString(), any());
        verify(overviewService, never()).invalidate();
    }

    @Test
    @DisplayName("sürüm çakışması 409 CONCURRENT_MODIFICATION + kim değiştirdi")
    void conflict() throws Exception {
        when(exceptions.get(41L)).thenReturn(Map.of("version", 3L));
        when(exceptions.save(any(), any(), any(), any())).thenThrow(new CodedConflictException("CONCURRENT_MODIFICATION",
                "değişti", Map.of("current_version", 4L, "updated_by", "Can")));
        mvc.perform(put("/api/pqc/exceptions/41").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":3,\"reason\":\"y\"}").session(user("edit")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_MODIFICATION"))
                .andExpect(jsonPath("$.current_version").value(4))
                .andExpect(jsonPath("$.updated_by").value("Can"));
    }

    @Test
    @DisplayName("sil: sürüm zorunlu, silinen satır denetlenir; yoksa 404")
    void deleteFlow() throws Exception {
        mvc.perform(delete("/api/pqc/exceptions/41").session(user("edit"))).andExpect(status().isBadRequest());
        when(exceptions.delete(OWN, 2L)).thenReturn(Map.of("end_date", "2027-06-30", "version", 2L));
        mvc.perform(delete("/api/pqc/exceptions/41?version=2").session(user("edit"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true));
        verify(auditService).recordAction(eq("PQC_EXCEPTION_DELETE"), any(), eq("PQC_EXCEPTION"), eq("41"), anyString(), isNull());
        verify(overviewService).invalidate();
        mvc.perform(delete("/api/pqc/exceptions/41?version=3").session(user("edit"))).andExpect(status().isNotFound());
    }
}
