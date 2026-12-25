package com.sitemonitor.controller;

import com.sitemonitor.service.*;
import com.sitemonitor.service.crypto.PqcBulkScanService;
import com.sitemonitor.service.crypto.PqcHostList;
import com.sitemonitor.service.crypto.PqcWatchService;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kuantum geçişi paket B uçları: okuma {@code inventory.list/view}, başlatma / düzenleme {@code inventory.crud/edit};
 * toplu tarama kişisel (başkasınınki 404); tedarikçi listesi kendi takım kapsamı (paylaşım / 7/24 açmaz); sonuç kodları.
 */
@WebMvcTest(PqcBulkController.class)
class PqcBulkControllerTest {

    @Autowired MockMvc mvc;
    @MockitoBean PqcBulkScanService bulk;
    @MockitoBean PqcWatchService watch;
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
    }

    private MockHttpSession session(String role, List<Long> viewTeamIds, String perm) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u");
        s.setAttribute("displayName", "Ayşe Yılmaz");
        s.setAttribute("userId", 7L);
        s.setAttribute("systemRole", role);
        if (viewTeamIds != null) {
            s.setAttribute("viewTeamIds", viewTeamIds);
            s.setAttribute("memberTeamIds", viewTeamIds);
        }
        if (perm != null) s.setAttribute("perm", perm);
        return s;
    }

    private static PqcHostList.Parsed parsed(int n) {
        List<PqcHostList.Entry> e = new ArrayList<>();
        for (int i = 0; i < n; i++) e.add(new PqcHostList.Entry(i + 1, "h" + i + ".example.com", 443));
        return new PqcHostList.Parsed(e, List.of(new PqcHostList.LineError(9, "bad_host", "INVALID_HOST")), 2, false);
    }

    @Test
    @DisplayName("başlatma: okuma izni yetmez (403); başarı → tarama + ayrıştırma özeti, denetimde yalnız sayılar")
    void startGatesAndAudit() throws Exception {
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"a.example.com\"}")
                .session(session("USER", List.of(4L), "view"))).andExpect(status().isForbidden());
        verifyNoInteractions(bulk);
        Map<String, Object> scan = new LinkedHashMap<>(Map.of("id", 5L, "status", "RUNNING"));
        when(bulk.start(eq(7L), eq("Ayşe Yılmaz"), anyString(), eq(true))).thenReturn(
                new PqcBulkScanService.StartResult(PqcBulkScanService.Outcome.STARTED, scan, parsed(3), 0, 5L));
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"a.example.com\",\"use_proxy\":true}").session(session("USER", List.of(4L), "edit")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scan.id").value(5))
                .andExpect(jsonPath("$.data.parsed.hosts").value(3))
                .andExpect(jsonPath("$.data.parsed.duplicates").value(2))
                .andExpect(jsonPath("$.data.parsed.errors[0].code").value("INVALID_HOST"));
        verify(auditService).recordAction(eq("PQC_BULK_SCAN_START"), any(HttpSession.class), eq("PQC_BULK_SCAN"), eq("5"),
                argThat((String d) -> d.contains("\"hosts\":3") && !d.contains("example.com")), isNull());
    }

    @Test
    @DisplayName("başlatma sonuç kodları: 400 boş liste, 409 koşan tarama, 429 sınır / meşgul, 503 kapanış; metin tavanı")
    void startOutcomes() throws Exception {
        MockHttpSession s = session("USER", List.of(4L), "edit");
        when(bulk.start(anyLong(), any(), anyString(), anyBoolean())).thenReturn(
                new PqcBulkScanService.StartResult(PqcBulkScanService.Outcome.NO_HOSTS, null, parsed(0), 0, null));
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"x\"}").session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("text"))
                .andExpect(jsonPath("$.parsed.error_count").value(1));
        when(bulk.start(anyLong(), any(), anyString(), anyBoolean())).thenReturn(
                new PqcBulkScanService.StartResult(PqcBulkScanService.Outcome.RUNNING_EXISTS, null, parsed(1), 0, 11L));
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"x\"}").session(s))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PQC_SCAN_RUNNING"))
                .andExpect(jsonPath("$.running_id").value(11));
        when(bulk.start(anyLong(), any(), anyString(), anyBoolean())).thenReturn(
                new PqcBulkScanService.StartResult(PqcBulkScanService.Outcome.RATE_LIMITED, null, parsed(1), 120, null));
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"x\"}").session(s))
                .andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "120"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED")).andExpect(jsonPath("$.retry_after_seconds").value(120));
        when(bulk.start(anyLong(), any(), anyString(), anyBoolean())).thenReturn(
                new PqcBulkScanService.StartResult(PqcBulkScanService.Outcome.BUSY, null, parsed(1), 5, null));
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"x\"}").session(s))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("PQC_SCAN_BUSY"));
        when(bulk.start(anyLong(), any(), anyString(), anyBoolean())).thenReturn(
                new PqcBulkScanService.StartResult(PqcBulkScanService.Outcome.CLOSING, null, parsed(1), 0, null));
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"x\"}").session(s))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("PQC_SCAN_UNAVAILABLE"));
        String huge = "a".repeat(PqcHostList.MAX_INPUT_CHARS + 1);
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"" + huge + "\"}").session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("text"));
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON).content("{\"text\":5}").session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("text"));
    }

    @Test
    @DisplayName("okuma / iptal kişisel: başkasının taraması 404; liste kendi kullanıcı kimliğiyle")
    void readAndCancelOwn() throws Exception {
        MockHttpSession s = session("USER", List.of(4L), "view");
        when(bulk.get(7L, 5L, 0L)).thenReturn(Map.of("scan", Map.of("id", 5), "results", List.of(), "complete", false));
        when(bulk.get(eq(7L), eq(6L), anyLong())).thenReturn(null);   // başkasının ya da yok
        mvc.perform(get("/api/pqc/bulk-scans/5").session(s)).andExpect(status().isOk()).andExpect(jsonPath("$.data.scan.id").value(5));
        mvc.perform(get("/api/pqc/bulk-scans/6").session(s)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PQC_NOT_FOUND"));
        mvc.perform(post("/api/pqc/bulk-scans/6/cancel").session(s)).andExpect(status().isNotFound());
        verify(bulk, never()).cancel(anyLong(), eq(6L));
        when(bulk.get(7L, 5L, Long.MAX_VALUE)).thenReturn(Map.of("scan", Map.of("id", 5)));
        when(bulk.cancel(7L, 5L)).thenReturn(true);
        mvc.perform(post("/api/pqc/bulk-scans/5/cancel").session(s)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.requested").value(true));
        when(bulk.list(7L)).thenReturn(List.of());
        mvc.perform(get("/api/pqc/bulk-scans").session(s)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.limits.max_hosts").value(PqcHostList.MAX_HOSTS))
                .andExpect(jsonPath("$.data.can_start").value(false));
    }

    @Test
    @DisplayName("tedarikçi listesi: okuma kendi görüş kapsamı; yazma kendi takımında; başka takım kaydı 404")
    void watchScope() throws Exception {
        MockHttpSession s = session("USER", List.of(4L), "edit");
        Map<String, Object> listData = new LinkedHashMap<>();
        List<Map<String, Object>> hosts = new ArrayList<>();
        hosts.add(new LinkedHashMap<>(Map.of("id", 1L, "team_id", 4L, "host", "a.example.com")));
        listData.put("hosts", hosts);
        when(watch.list(eq(List.of(4L)), isNull(), anyLong())).thenReturn(listData);
        mvc.perform(get("/api/pqc/watch").session(s)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hosts[0].can_edit").value(true))
                .andExpect(jsonPath("$.data.write_team_ids[0]").value(4));
        // görmediği takım süzgeci → hiçbir şey (−1)
        when(watch.list(eq(List.of(4L)), eq(-1L), anyLong())).thenReturn(new LinkedHashMap<>(Map.of("hosts", new ArrayList<>())));
        mvc.perform(get("/api/pqc/watch?team=9").session(s)).andExpect(status().isOk());
        verify(watch).list(eq(List.of(4L)), eq(-1L), anyLong());

        mvc.perform(post("/api/pqc/watch").contentType(MediaType.APPLICATION_JSON)
                .content("{\"team_id\":9,\"host\":\"b.example.com\"}").session(s)).andExpect(status().isForbidden());
        mvc.perform(post("/api/pqc/watch").contentType(MediaType.APPLICATION_JSON)
                .content("{\"host\":\"b.example.com\"}").session(s)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("team_id"));
        when(watch.add(eq(4L), eq("b.example.com"), eq(false), isNull(), eq("Ayşe Yılmaz"))).thenReturn(
                new PqcWatchService.Saved(Map.of("id", 2L, "team_id", 4L, "host", "b.example.com", "port", 443), true));
        mvc.perform(post("/api/pqc/watch").contentType(MediaType.APPLICATION_JSON)
                .content("{\"team_id\":4,\"host\":\"b.example.com\"}").session(s)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.host.id").value(2));
        verify(auditService).recordAction(eq("PQC_WATCH_ADD"), any(HttpSession.class), eq("PQC_WATCH_HOST"), eq("2"), anyString(), isNull());

        when(watch.row(3L)).thenReturn(Map.of("id", 3L, "team_id", 9L, "host", "x.example.com", "port", 443));
        mvc.perform(delete("/api/pqc/watch/3").session(s)).andExpect(status().isNotFound());
        mvc.perform(put("/api/pqc/watch/3").contentType(MediaType.APPLICATION_JSON).content("{\"use_proxy\":true}").session(s))
                .andExpect(status().isNotFound());
        verify(watch, never()).delete(3L);
        when(watch.row(2L)).thenReturn(Map.of("id", 2L, "team_id", 4L, "host", "b.example.com", "port", 443));
        when(watch.delete(2L)).thenReturn(true);
        mvc.perform(delete("/api/pqc/watch/2").session(s)).andExpect(status().isOk()).andExpect(jsonPath("$.data.removed").value(true));
        mvc.perform(put("/api/pqc/watch/2").contentType(MediaType.APPLICATION_JSON).content("{\"use_proxy\":\"yes\"}").session(s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("use_proxy"));
    }

    @Test
    @DisplayName("global görüntüleyici tüm takımları okur; AUDIT düzenleyemez")
    void globalViewer() throws Exception {
        MockHttpSession s = session("AUDIT", null, "view");
        when(watch.list(isNull(), isNull(), anyLong())).thenReturn(new LinkedHashMap<>(Map.of("hosts", new ArrayList<>())));
        mvc.perform(get("/api/pqc/watch").session(s)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.can_edit").value(false))
                .andExpect(jsonPath("$.data.write_team_ids").isEmpty());
        mvc.perform(post("/api/pqc/watch").contentType(MediaType.APPLICATION_JSON)
                .content("{\"team_id\":4,\"host\":\"b.example.com\"}").session(s)).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("paket K-B: ayrıştırma özeti ve başlatma denetimi türe göre sayıları taşır (sıfırlar dahil)")
    void startCarriesKinds() throws Exception {
        List<PqcHostList.Entry> e = List.of(new PqcHostList.Entry(1, "a.example.com", 443, PqcHostList.KIND_TLS),
                new PqcHostList.Entry(2, "b.example.com", 22, PqcHostList.KIND_SSH),
                new PqcHostList.Entry(3, "c.example.com", 22, PqcHostList.KIND_SSH));
        PqcHostList.Parsed p = new PqcHostList.Parsed(e, List.of(), 0, false);
        when(bulk.start(eq(7L), any(), anyString(), anyBoolean())).thenReturn(new PqcBulkScanService.StartResult(
                PqcBulkScanService.Outcome.STARTED, new LinkedHashMap<>(Map.of("id", 9L)), p, 0, 9L));
        mvc.perform(post("/api/pqc/bulk-scans").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"x\"}")
                        .session(session("USER", List.of(4L), "edit")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.parsed.kinds.tls").value(1))
                .andExpect(jsonPath("$.data.parsed.kinds.ssh").value(2))
                .andExpect(jsonPath("$.data.parsed.kinds.mail").value(0));
        verify(auditService).recordAction(eq("PQC_BULK_SCAN_START"), any(HttpSession.class), eq("PQC_BULK_SCAN"), eq("9"),
                argThat((String d) -> d.contains("\"ssh\":2") && d.contains("\"mail\":0")), isNull());
    }
}
